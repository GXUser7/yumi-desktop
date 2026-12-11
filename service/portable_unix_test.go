//go:build unix

package main

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func TestUnixPortableSocketValidationAndStateIsolation(t *testing.T) {
	origPortable, origState, origIPC := portableMode, stateDirOverride, ipcEndpointOverride
	t.Cleanup(func() { portableMode, stateDirOverride, ipcEndpointOverride = origPortable, origState, origIPC })

	portableMode = true
	dir := filepath.Join(t.TempDir(), "state")
	stateDirOverride = dir

	if got := systemStateDirectory(); got != dir {
		t.Fatalf("systemStateDirectory=%q, want %q", got, dir)
	}
	if got := geoDirectory(); got != filepath.Join(dir, "geo") {
		t.Fatalf("geoDirectory=%q", got)
	}
	if isDarwin() {
		got := tunAdapterName()
		unit, err := strconv.Atoi(strings.TrimPrefix(got, "utun"))
		if !strings.HasPrefix(got, "utun") || err != nil || unit < darwinTunMinUnit || unit > darwinTunMaxUnit {
			t.Fatalf("darwin portable adapter=%q, want utun69..utun89", got)
		}
	} else {
		if got := tunAdapterName(); got != "YumiPort" {
			t.Fatalf("linux portable adapter=%q, want YumiPort", got)
		}
	}

	if !validatePortableSocketPath("/tmp/yumi-p-1234/t.sock") {
		t.Fatal("rejected valid portable unix socket")
	}
	for _, bad := range []string{"", "relative.sock", "/run/yumi/tunnel.sock", "/var/run/yumi/tunnel.sock", "/" + strings.Repeat("a", 104)} {
		if validatePortableSocketPath(bad) {
			t.Fatalf("accepted invalid portable unix socket %q", bad)
		}
	}
}

func TestUnixSystemProxyGSettingsSnapshotRestoreAndDarwinFallback(t *testing.T) {
	origPortable, origState := portableMode, stateDirOverride
	t.Cleanup(func() { portableMode, stateDirOverride = origPortable, origState })
	portableMode = true
	stateDirOverride = filepath.Join(t.TempDir(), "state")

	// macOS unprivileged proxy mode stays strictly local without prompting or failing.
	note, err := applySystemProxyUnix("127.0.0.1:18080", "127.0.0.1:18081", true, true, func(string, ...string) (string, error) {
		t.Fatal("darwin unprivileged proxy must not invoke commands")
		return "", nil
	})
	if err != nil || note != "local_proxy_only" {
		t.Fatalf("unexpected darwin proxy result: note=%q err=%v", note, err)
	}

	store := map[string]string{
		"org.gnome.system.proxy mode":        "'none'",
		"org.gnome.system.proxy.http host":   "''",
		"org.gnome.system.proxy.http port":   "8080",
		"org.gnome.system.proxy.https host":  "''",
		"org.gnome.system.proxy.https port":  "0",
		"org.gnome.system.proxy.socks host":  "''",
		"org.gnome.system.proxy.socks port":  "0",
		"org.gnome.system.proxy ignore-hosts": "['localhost']",
	}
	mockRun := func(name string, args ...string) (string, error) {
		if name != "gsettings" || len(args) < 3 {
			t.Fatalf("unexpected command: %s %v", name, args)
		}
		key := args[1] + " " + args[2]
		if args[0] == "get" {
			return store[key], nil
		}
		if args[0] == "set" && len(args) == 4 {
			store[key] = args[3]
			return "", nil
		}
		t.Fatalf("unexpected gsettings call: %v", args)
		return "", nil
	}

	note, err = applySystemProxyUnix("127.0.0.1:18080", "127.0.0.1:18081", true, false, mockRun)
	if err != nil || note != "" {
		t.Fatalf("applySystemProxyUnix failed: note=%q err=%v", note, err)
	}
	if store["org.gnome.system.proxy mode"] != "manual" || store["org.gnome.system.proxy.http port"] != "18080" || store["org.gnome.system.proxy.socks port"] != "18081" {
		t.Fatalf("unexpected gsettings after apply: %v", store)
	}
	if _, err := os.Stat(proxyStatePath()); err != nil {
		t.Fatalf("missing proxy-state.json: %v", err)
	}

	if err := restoreSystemProxyUnix(mockRun); err != nil {
		t.Fatal(err)
	}
	if store["org.gnome.system.proxy mode"] != "'none'" || store["org.gnome.system.proxy.http port"] != "8080" {
		t.Fatalf("gsettings not restored: %v", store)
	}
	if _, err := os.Stat(proxyStatePath()); !os.IsNotExist(err) {
		t.Fatalf("proxy-state.json still present after restore: %v", err)
	}
}

func TestGnomeIgnoreHostsIncludesRadminAndCGNAT(t *testing.T) {
	on := gnomeIgnoreHosts(true)
	for _, want := range []string{"'10.0.0.0/8'", "'172.16.0.0/12'", "'192.168.0.0/16'", "'169.254.0.0/16'", "'100.64.0.0/10'", "'26.0.0.0/8'"} {
		if !strings.Contains(on, want) {
			t.Fatalf("gnomeIgnoreHosts(true) missing %s: %s", want, on)
		}
	}
	off := gnomeIgnoreHosts(false)
	for _, forbidden := range []string{"10.0.0.0/8", "192.168.0.0/16", "169.254.0.0/16", "100.64.0.0/10", "26.0.0.0/8"} {
		if strings.Contains(off, forbidden) {
			t.Fatalf("gnomeIgnoreHosts(false) leaked %s: %s", forbidden, off)
		}
	}
}
