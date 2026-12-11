package main

import (
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"testing"
)

func dnsFixture(t *testing.T) dnsManager {
	t.Helper()
	dir := t.TempDir()
	path := filepath.Join(dir, "resolv.conf")
	if err := os.WriteFile(path, []byte("nameserver 192.0.2.53\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	return dnsManager{directory: dir, resolvPath: path, interfaceExists: func(string) bool { return true }}
}

func TestMacDNSBackupHandlesDHCPAndSurvivesWorkerDeath(t *testing.T) {
	m := dnsFixture(t)
	var set []string
	flushes := 0
	m.flush = func() { flushes++ }
	m.run = func(name string, args ...string) (string, error) {
		switch args[0] {
		case "-listallnetworkservices":
			return "An asterisk denotes disabled services\nWi-Fi\nEthernet\n*Disabled", nil
		case "-getdnsservers":
			if args[1] == "Wi-Fi" {
				return "192.0.2.1\n2001:db8::53", nil
			}
			return "There aren't any DNS Servers set on Ethernet.", nil
		case "-setdnsservers":
			if _, err := os.Stat(m.path()); err != nil {
				t.Fatal("changed DNS before persisting its original state")
			}
			set = append(set, strings.Join(args[1:], " "))
			return "", nil
		}
		t.Fatalf("unexpected command %s %v", name, args)
		return "", nil
	}
	if err := m.applyMac(); err != nil {
		t.Fatal(err)
	}
	if flushes != 1 {
		t.Fatalf("expected 1 DNS cache flush after applyMac, got %d", flushes)
	}
	replacement := m // New process: only the durable file, no in-memory backup.
	if err := replacement.restore(); err != nil {
		t.Fatal(err)
	}
	if flushes != 2 {
		t.Fatalf("expected DNS cache flush after restore, got %d", flushes)
	}
	macDNS := tunDNSV4ForOS("darwin")
	if macDNS != "172.31.255.1" {
		t.Fatalf("unexpected darwin DNS IP %q", macDNS)
	}
	want := []string{"Wi-Fi " + macDNS, "Ethernet " + macDNS, "Wi-Fi 192.0.2.1 2001:db8::53", "Ethernet Empty"}
	if !reflect.DeepEqual(set, want) {
		t.Fatalf("got %v want %v", set, want)
	}
	if err := replacement.restore(); err != nil {
		t.Fatal(err)
	}
	if len(set) != 4 {
		t.Fatal("replayed a completed restoration")
	}
}

func TestMacDNSPartialApplySkipsFailingServicesAndRestoresOnlyApplied(t *testing.T) {
	m := dnsFixture(t)
	macDNS := tunDNSV4ForOS("darwin")
	var set []string
	m.run = func(_ string, args ...string) (string, error) {
		switch args[0] {
		case "-listallnetworkservices":
			return "Header\nWi-Fi\nThunderbolt Bridge\niPhone USB", nil
		case "-getdnsservers":
			if args[1] == "iPhone USB" {
				return "", errors.New("service unavailable")
			}
			return "192.0.2.1", nil
		case "-setdnsservers":
			if args[2] == macDNS && args[1] == "Thunderbolt Bridge" {
				return "", errors.New("apply refused")
			}
			set = append(set, strings.Join(args[1:], " "))
			return "", nil
		}
		return "", errors.New("unexpected command")
	}
	if err := m.applyMac(); err != nil {
		t.Fatalf("applyMac failed despite configurable Wi-Fi service: %v", err)
	}
	st, err := m.load()
	if err != nil || st == nil || len(st.Services) != 1 || st.Services[0].Name != "Wi-Fi" {
		t.Fatalf("saved state should contain only applied Wi-Fi service: %+v %v", st, err)
	}
	if err := m.restore(); err != nil {
		t.Fatalf("restore failed: %v", err)
	}
	want := []string{"Wi-Fi " + macDNS, "Wi-Fi 192.0.2.1"}
	if !reflect.DeepEqual(set, want) {
		t.Fatalf("got %v want %v", set, want)
	}
}

func TestMacDNSAllServicesFailApplyReturnsErrorAndRemovesState(t *testing.T) {
	m := dnsFixture(t)
	m.run = func(_ string, args ...string) (string, error) {
		switch args[0] {
		case "-listallnetworkservices":
			return "Header\nWi-Fi\nEthernet", nil
		case "-getdnsservers":
			return "192.0.2.1", nil
		case "-setdnsservers":
			return "", errors.New("permission denied")
		}
		return "", errors.New("unexpected command")
	}
	if err := m.applyMac(); err == nil {
		t.Fatal("expected error when every service failed -setdnsservers")
	}
	if _, err := os.Stat(m.path()); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("stale dns-state.json left behind after zero applied services: %v", err)
	}
}

func TestMacDNSRestoreDropsRemovedServicesAndKeepsTransientFailuresRetryable(t *testing.T) {
	m := dnsFixture(t)
	if err := m.save(&dnsState{
		Mode: "macos",
		Services: []dnsServiceState{
			{Name: "Wi-Fi", Servers: []string{"192.0.2.1"}},
			{Name: "iPhone USB", Servers: nil},
			{Name: "USB Dongle", Servers: []string{"8.8.8.8"}},
		},
	}); err != nil {
		t.Fatal(err)
	}
	failWiFi := true
	var calls []string
	m.run = func(_ string, args ...string) (string, error) {
		switch args[0] {
		case "-listallnetworkservices":
			// iPhone USB was unplugged and is no longer listed; USB Dongle disappears mid-restore.
			return "Header\nWi-Fi\nUSB Dongle", nil
		case "-setdnsservers":
			calls = append(calls, strings.Join(args[1:], " "))
			if args[1] == "USB Dongle" {
				return "USB Dongle is not a recognized network service.", errors.New("exit status 4")
			}
			if args[1] == "Wi-Fi" && failWiFi {
				return "", errors.New("temporary restore refusal")
			}
			return "", nil
		}
		return "", errors.New("unexpected command")
	}
	if err := m.restore(); err == nil {
		t.Fatal("expected transient Wi-Fi restore error")
	}
	st, err := m.load()
	if err != nil || st == nil || len(st.Services) != 1 || st.Services[0].Name != "Wi-Fi" {
		t.Fatalf("removed services should be dropped while Wi-Fi remains retryable: %+v %v", st, err)
	}
	failWiFi = false
	if err := m.restore(); err != nil {
		t.Fatalf("retry restore failed: %v", err)
	}
	if _, err := os.Stat(m.path()); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("dns-state.json should be removed after recovery: %v", err)
	}
	want := []string{"Wi-Fi 192.0.2.1", "USB Dongle 8.8.8.8", "Wi-Fi 192.0.2.1"}
	if !reflect.DeepEqual(calls, want) {
		t.Fatalf("got %v want %v", calls, want)
	}
}

func TestUnrecognizedMacDNSResponseDoesNotChangeAnyService(t *testing.T) {
	m := dnsFixture(t)
	m.run = func(_ string, args ...string) (string, error) {
		if args[0] == "-listallnetworkservices" {
			return "Header\nWi-Fi", nil
		}
		if args[0] == "-getdnsservers" {
			return "networksetup: permission denied", nil
		}
		t.Fatal("changed a service without knowing its DNS")
		return "", nil
	}
	if err := m.applyMac(); err == nil {
		t.Fatal("accepted an error sentence as DNS addresses")
	}
}

func TestResolvedUsesExclusiveRootRoutingDomainAndRevertsAllSettings(t *testing.T) {
	m := dnsFixture(t)
	var commands []string
	m.run = func(_ string, args ...string) (string, error) {
		commands = append(commands, strings.Join(args, " "))
		return "", nil
	}
	if err := m.applyResolved("Yumi"); err != nil {
		t.Fatal(err)
	}
	if err := m.restore(); err != nil {
		t.Fatal(err)
	}
	want := []string{"dns Yumi " + tunDNSV4, "domain Yumi ~.", "default-route Yumi true", "revert Yumi"}
	if !reflect.DeepEqual(commands, want) {
		t.Fatalf("got %v want %v", commands, want)
	}
}

func TestResolverFileAndLegacyBackupRecoverAfterCrash(t *testing.T) {
	m := dnsFixture(t)
	original, _ := os.ReadFile(m.resolvPath)
	if err := m.applyFile(); err != nil {
		t.Fatal(err)
	}
	if err := m.restore(); err != nil {
		t.Fatal(err)
	}
	got, _ := os.ReadFile(m.resolvPath)
	if !reflect.DeepEqual(got, original) {
		t.Fatal("lost original resolver file")
	}
	if err := os.WriteFile(filepath.Join(m.directory, "resolv.conf.yumi"), original, 0o600); err != nil {
		t.Fatal(err)
	}
	_ = os.WriteFile(m.resolvPath, []byte("broken"), 0o600)
	if err := m.restore(); err != nil {
		t.Fatal(err)
	}
	got, _ = os.ReadFile(m.resolvPath)
	if !reflect.DeepEqual(got, original) {
		t.Fatal("legacy backup was not restored")
	}
}

func TestDNSCannotApplyWithoutADurableBackup(t *testing.T) {
	m := dnsFixture(t)
	original, _ := os.ReadFile(m.resolvPath)
	blocker := filepath.Join(m.directory, "not-a-directory")
	_ = os.WriteFile(blocker, []byte("fixture"), 0o600)
	m.directory = blocker
	if err := m.applyFile(); err == nil {
		t.Fatal("applied without a recovery record")
	}
	got, _ := os.ReadFile(m.resolvPath)
	if !reflect.DeepEqual(got, original) {
		t.Fatal("changed DNS before backup")
	}
}

func TestParseMacDNSServersAcceptsScopedIPv6(t *testing.T) {
	servers, err := parseMacDNSServers("192.0.2.1\nfe80::1%en0\n2001:db8::53")
	if err != nil {
		t.Fatalf("rejected valid scoped IPv6 DNS: %v", err)
	}
	want := []string{"192.0.2.1", "fe80::1%en0", "2001:db8::53"}
	if !reflect.DeepEqual(servers, want) {
		t.Fatalf("got %v want %v", servers, want)
	}
}

func TestParseMacDNSServersLocaleSafeAndRejectsErrors(t *testing.T) {
	for _, localizedEmpty := range []string{
		"",
		"There aren't any DNS Servers set on Wi-Fi.",
		"На Wi-Fi не заданы DNS-серверы.",
		"Auf „WLAN“ sind keine DNS-Server eingestellt.",
		"Wi-Fi には DNS サーバが設定されていません。",
	} {
		servers, err := parseMacDNSServers(localizedEmpty)
		if err != nil || len(servers) != 0 {
			t.Fatalf("parseMacDNSServers(%q) = %v, %v; want nil, nil", localizedEmpty, servers, err)
		}
	}
	for _, errOutput := range []string{
		"networksetup: permission denied",
		"** Error: The parameters were not valid.",
		"1.1.1.1 not-an-ip",
	} {
		if _, err := parseMacDNSServers(errOutput); err == nil {
			t.Fatalf("parseMacDNSServers(%q) unexpectedly succeeded", errOutput)
		}
	}
}

func TestFlushMacDNSCacheInvokesDscacheutilAndMdnsResponder(t *testing.T) {
	var cmds []string
	flushMacDNSCache(func(name string, args ...string) (string, error) {
		cmds = append(cmds, name+" "+strings.Join(args, " "))
		return "", nil
	})
	want := []string{"dscacheutil -flushcache", "killall -HUP mDNSResponder"}
	if !reflect.DeepEqual(cmds, want) {
		t.Fatalf("got %v want %v", cmds, want)
	}
}

func TestApplyFileAndRestorePreserveActiveAndDanglingSymlinks(t *testing.T) {
	dir := t.TempDir()
	target := filepath.Join(dir, "systemd-stub.conf")
	if err := os.WriteFile(target, []byte("nameserver 127.0.0.53\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	resolv := filepath.Join(dir, "resolv.conf")
	if err := os.Symlink(target, resolv); err != nil {
		if runtime.GOOS == "windows" {
			t.Skipf("symlink creation unprivileged on Windows: %v", err)
		}
		t.Fatal(err)
	}
	m := dnsManager{directory: dir, resolvPath: resolv, interfaceExists: func(string) bool { return true }}

	// Active symlink: applyFile replaces the link itself without touching the target,
	// and restore recreates the exact symlink target.
	if err := m.applyFile(); err != nil {
		t.Fatalf("applyFile on active symlink failed: %v", err)
	}
	if targetData, _ := os.ReadFile(target); string(targetData) != "nameserver 127.0.0.53\n" {
		t.Fatalf("symlink target was modified: %q", targetData)
	}
	if info, err := os.Lstat(resolv); err != nil || info.Mode()&os.ModeSymlink != 0 {
		t.Fatalf("expected regular resolv.conf during VPN, got %v %v", info, err)
	}
	if err := m.restore(); err != nil {
		t.Fatalf("restore active symlink failed: %v", err)
	}
	if gotTarget, err := os.Readlink(resolv); err != nil || gotTarget != target {
		t.Fatalf("symlink not restored: %q %v", gotTarget, err)
	}

	// Dangling symlink: applyFile succeeds and restore restores the exact dangling link.
	_ = os.Remove(target)
	if err := m.applyFile(); err != nil {
		t.Fatalf("applyFile on dangling symlink failed: %v", err)
	}
	if err := m.restore(); err != nil {
		t.Fatalf("restore dangling symlink failed: %v", err)
	}
	if gotTarget, err := os.Readlink(resolv); err != nil || gotTarget != target {
		t.Fatalf("dangling symlink not restored: %q %v", gotTarget, err)
	}
}
