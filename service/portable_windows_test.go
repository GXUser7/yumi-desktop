//go:build windows

package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWindowsPortableStateDirectoryIsolation(t *testing.T) {
	origPortable, origProxy, origState, origIPC := portableMode, proxyMode, stateDirOverride, ipcEndpointOverride
	t.Cleanup(func() {
		portableMode, proxyMode, stateDirOverride, ipcEndpointOverride = origPortable, origProxy, origState, origIPC
	})
	portableDir := filepath.Join(t.TempDir(), "portable-state")
	fakeProgramData := t.TempDir()
	t.Setenv("ProgramData", fakeProgramData)

	portableMode = true
	proxyMode = true
	stateDirOverride = portableDir

	if got := dataRoot(); got != portableDir {
		t.Fatalf("dataRoot=%q, want %q", got, portableDir)
	}
	if got := geoDirectory(); got != filepath.Join(portableDir, "geo") {
		t.Fatalf("geoDirectory=%q", got)
	}
	if got := sysStatePath(); got != filepath.Join(portableDir, "state", "sysstate.json") {
		t.Fatalf("sysStatePath=%q", got)
	}
	if got := proxyStatePath(); got != filepath.Join(portableDir, "state", "proxy-state.json") {
		t.Fatalf("proxyStatePath=%q", got)
	}
	if got := tunAdapterName(); got != "YumiPortable" {
		t.Fatalf("tunAdapterName=%q, want YumiPortable", got)
	}
	if err := ensureProgramDataTree(); err != nil {
		t.Fatalf("portable ensureProgramDataTree failed: %v", err)
	}
	if j := workerJournal(); j == nil {
		t.Fatal("portable workerJournal returned nil")
	} else {
		name := j.Name()
		_ = j.Close()
		if !strings.HasPrefix(name, portableDir) {
			t.Fatalf("journal leaked outside portable dir: %q", name)
		}
	}
	entries, err := os.ReadDir(fakeProgramData)
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 0 {
		t.Fatalf("portable mode wrote to ProgramData: %v", entries)
	}
}

func TestWindowsPortablePipeValidationAndSDDL(t *testing.T) {
	origPortable, origProxy := portableMode, proxyMode
	t.Cleanup(func() { portableMode, proxyMode = origPortable, origProxy })

	for _, good := range []string{`\\.\pipe\YumiPortable-0123456789abcdef`, `\\.\pipe\YumiPortable-session_1.2`} {
		if !validatePortablePipeName(good) {
			t.Fatalf("rejected valid portable pipe %q", good)
		}
	}
	for _, bad := range []string{"", pipeName, `\\.\pipe\YumiPortable-short`, `\\.\pipe\YumiPortable-bad\slash`, `\\.\pipe\Other-0123456789`} {
		if validatePortablePipeName(bad) {
			t.Fatalf("accepted invalid portable pipe %q", bad)
		}
	}

	portableMode = true
	proxyMode = true
	if got := pipeSecurityDescriptor("S-1-5-21-1-2-3-1001"); got != "D:P(A;;GA;;;S-1-5-21-1-2-3-1001)" {
		t.Fatalf("unexpected proxy SDDL: %q", got)
	}
	proxyMode = false
	if got := pipeSecurityDescriptor("S-1-5-21-1-2-3-1001"); !strings.Contains(got, "(A;;GA;;;BA)") || !strings.Contains(got, "(A;;0x12019b;;;S-1-5-21-1-2-3-1001)") {
		t.Fatalf("unexpected elevated portable SDDL: %q", got)
	}
}

func TestWindowsSystemProxySnapshotAndRestore(t *testing.T) {
	origPortable, origState := portableMode, stateDirOverride
	t.Cleanup(func() { portableMode, stateDirOverride = origPortable, origState })
	portableMode = true
	stateDirOverride = filepath.Join(t.TempDir(), "state")

	enabled := uint32(0)
	server := ""
	override := ""
	notified := 0
	mock := windowsProxyBackend{
		capture: func() (*proxyState, error) {
			return &proxyState{
				Active:           true,
				Mode:             "windows",
				WinEnablePresent: true,
				WinEnable:        enabled,
				WinServerPresent: server != "",
				WinServer:        server,
			}, nil
		},
		apply: func(httpAddr, ov string) error {
			enabled = 1
			server = httpAddr
			override = ov
			return nil
		},
		restore: func(st *proxyState) error {
			enabled = st.WinEnable
			server = st.WinServer
			override = st.WinOverride
			return nil
		},
		notify: func() { notified++ },
	}

	if _, err := applySystemProxyWithBackend(mock, "127.0.0.1:18080", true); err != nil {
		t.Fatal(err)
	}
	if enabled != 1 || server != "127.0.0.1:18080" || !strings.Contains(override, "192.168.*") || notified != 1 {
		t.Fatalf("unexpected applied proxy: enabled=%d server=%q override=%q notified=%d", enabled, server, override, notified)
	}
	if _, err := os.Stat(proxyStatePath()); err != nil {
		t.Fatalf("proxy state file not written inside portable dir: %v", err)
	}

	if err := restoreSystemProxyWithBackend(mock); err != nil {
		t.Fatal(err)
	}
	if enabled != 0 || server != "" || notified != 2 {
		t.Fatalf("proxy not restored: enabled=%d server=%q notified=%d", enabled, server, notified)
	}
	if _, err := os.Stat(proxyStatePath()); !os.IsNotExist(err) {
		t.Fatalf("proxy state file should be removed after restore, err=%v", err)
	}
}

func TestWindowsProxyOverrideIncludesRadminAndCGNAT(t *testing.T) {
	on := strings.Split(windowsProxyOverride(true), ";")
	has := func(list []string, target string) bool {
		for _, item := range list {
			if item == target {
				return true
			}
		}
		return false
	}
	for _, want := range []string{"<local>", "localhost", "127.*", "10.*", "172.16.*", "172.31.*", "192.168.*", "169.254.*", "100.64.*", "100.127.*", "26.*", "[::1]"} {
		if !has(on, want) {
			t.Fatalf("windowsProxyOverride(true) missing %q", want)
		}
	}
	for _, unwanted := range []string{"100.63.*", "100.128.*", "172.15.*", "172.32.*"} {
		if has(on, unwanted) {
			t.Fatalf("windowsProxyOverride(true) unexpectedly included %q", unwanted)
		}
	}

	off := strings.Split(windowsProxyOverride(false), ";")
	for _, forbidden := range []string{"10.*", "192.168.*", "169.254.*", "100.64.*", "26.*"} {
		if has(off, forbidden) {
			t.Fatalf("windowsProxyOverride(false) leaked %q", forbidden)
		}
	}
}
