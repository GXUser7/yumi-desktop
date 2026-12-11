package main

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"strings"
	"testing"
	"time"
)

func TestBuildLaunchdPlistIncludesStandardErrorPathAndEscapesXML(t *testing.T) {
	plist, err := buildLaunchdPlist(
		"app.yumi.desktop.tunnel",
		"/Library/PrivilegedHelperTools/app.yumi.desktop.tunnel",
		"501",
		"/Library/Application Support/Yumi Desktop/daemon-stderr.log",
	)
	if err != nil {
		t.Fatalf("buildLaunchdPlist failed: %v", err)
	}
	for _, want := range []string{
		"<key>Label</key><string>app.yumi.desktop.tunnel</string>",
		"<string>/Library/PrivilegedHelperTools/app.yumi.desktop.tunnel</string>",
		"<string>--service</string>",
		"<string>--owner</string>",
		"<string>501</string>",
		"<key>KeepAlive</key><true/>",
		"<key>RunAtLoad</key><true/>",
		"<key>StandardErrorPath</key><string>/Library/Application Support/Yumi Desktop/daemon-stderr.log</string>",
	} {
		if !strings.Contains(plist, want) {
			t.Fatalf("plist missing %q:\n%s", want, plist)
		}
	}

	escaped, err := buildLaunchdPlist("app.yumi", "/tmp/a&b<c>", "501", "/tmp/err's\"log")
	if err != nil {
		t.Fatalf("buildLaunchdPlist escape failed: %v", err)
	}
	if !strings.Contains(escaped, "/tmp/a&amp;b&lt;c&gt;") || !strings.Contains(escaped, "/tmp/err&apos;s&quot;log") {
		t.Fatalf("XML special chars not escaped:\n%s", escaped)
	}

	if _, err := buildLaunchdPlist("app.yumi", "/tmp/bad\npath", "501", "/tmp/err.log"); err == nil {
		t.Fatal("expected error for newline in executable path")
	}
	if _, err := buildLaunchdPlist("", "/tmp/exe", "501", "/tmp/err.log"); err == nil {
		t.Fatal("expected error for empty label")
	}
}

func TestRunLaunchdInstallSequencePollsBootoutThenEnablesAndBootstraps(t *testing.T) {
	var events []string
	var writtenPath string
	var writtenBody string
	printCalls := 0
	sockCalls := 0
	now := time.Date(2026, 4, 21, 22, 0, 0, 0, time.UTC)

	ops := launchdInstallOps{
		ensureStateDir: func(dir string) error {
			events = append(events, "ensureStateDir:"+dir)
			return nil
		},
		writePlist: func(path string, body []byte) error {
			writtenPath = path
			writtenBody = string(body)
			events = append(events, "writePlist:"+path)
			return nil
		},
		run: func(name string, args ...string) (string, error) {
			cmd := name + " " + strings.Join(args, " ")
			events = append(events, cmd)
			if name == "launchctl" && len(args) >= 1 && args[0] == "print" {
				printCalls++
				if printCalls <= 2 {
					return "state = running", nil
				}
				return "Could not find service", errors.New("exit status 113")
			}
			return "", nil
		},
		socketActive: func(path string) bool {
			sockCalls++
			// Stay active one extra poll after launchctl print reports unloaded.
			return sockCalls <= 3
		},
		sleep: func(d time.Duration) {
			now = now.Add(d)
			events = append(events, fmt.Sprintf("sleep:%s", d))
		},
		now:            func() time.Time { return now },
		bootoutTimeout: 5 * time.Second,
		pollInterval:   100 * time.Millisecond,
		retryDelays:    []time.Duration{50 * time.Millisecond, 100 * time.Millisecond},
	}

	err := runLaunchdInstall(
		ops,
		"app.yumi.desktop.tunnel",
		"/Library/LaunchDaemons/app.yumi.desktop.tunnel.plist",
		"/Library/PrivilegedHelperTools/app.yumi.desktop.tunnel",
		"501",
		"/Library/Application Support/Yumi Desktop",
		"/var/run/yumi/tunnel.sock",
	)
	if err != nil {
		t.Fatalf("runLaunchdInstall failed: %v", err)
	}
	if writtenPath != "/Library/LaunchDaemons/app.yumi.desktop.tunnel.plist" {
		t.Fatalf("unexpected plist path: %q", writtenPath)
	}
	if !strings.Contains(writtenBody, "<key>StandardErrorPath</key><string>/Library/Application Support/Yumi Desktop/daemon-stderr.log</string>") {
		t.Fatalf("written plist missing StandardErrorPath:\n%s", writtenBody)
	}

	wantOrder := []string{
		"ensureStateDir:/Library/Application Support/Yumi Desktop",
		"writePlist:/Library/LaunchDaemons/app.yumi.desktop.tunnel.plist",
		"launchctl bootout system/app.yumi.desktop.tunnel",
		"launchctl print system/app.yumi.desktop.tunnel",
		"sleep:100ms",
		"launchctl print system/app.yumi.desktop.tunnel",
		"sleep:100ms",
		"launchctl print system/app.yumi.desktop.tunnel",
		"sleep:100ms",
		"launchctl print system/app.yumi.desktop.tunnel",
		"launchctl enable system/app.yumi.desktop.tunnel",
		"launchctl bootstrap system /Library/LaunchDaemons/app.yumi.desktop.tunnel.plist",
	}
	if strings.Join(events, "\n") != strings.Join(wantOrder, "\n") {
		t.Fatalf("unexpected launchd sequence:\ngot:\n%s\n\nwant:\n%s", strings.Join(events, "\n"), strings.Join(wantOrder, "\n"))
	}
}

func TestRunLaunchdInstallRetriesTransientBootstrapAndFallsBackToKickstart(t *testing.T) {
	t.Run("transient EIO and errno 37 succeed on retry", func(t *testing.T) {
		bootstrapAttempts := 0
		var sleeps []time.Duration
		ops := launchdInstallOps{
			writePlist:   func(string, []byte) error { return nil },
			socketActive: func(string) bool { return false },
			sleep:        func(d time.Duration) { sleeps = append(sleeps, d) },
			retryDelays:  []time.Duration{10 * time.Millisecond, 20 * time.Millisecond, 30 * time.Millisecond},
			run: func(name string, args ...string) (string, error) {
				if name == "launchctl" && len(args) > 0 {
					switch args[0] {
					case "print":
						return "", errors.New("not found")
					case "bootstrap":
						bootstrapAttempts++
						if bootstrapAttempts == 1 {
							return "Bootstrap failed: 5: Input/output error", errors.New("launchctl: Bootstrap failed: 5: Input/output error: exit status 5")
						}
						if bootstrapAttempts == 2 {
							return "Bootstrap failed: 37: Operation already in progress", errors.New("launchctl: Bootstrap failed: 37: Operation already in progress: exit status 37")
						}
						return "", nil
					}
				}
				return "", nil
			},
		}
		if err := runLaunchdInstall(ops, "app.yumi.desktop.tunnel", "/tmp/p.plist", "/tmp/exe", "501", "/tmp/state", "/tmp/t.sock"); err != nil {
			t.Fatalf("expected retry to succeed, got: %v", err)
		}
		if bootstrapAttempts != 3 || len(sleeps) != 2 {
			t.Fatalf("bootstrapAttempts=%d sleeps=%v, want 3 attempts and 2 sleeps", bootstrapAttempts, sleeps)
		}
	})

	t.Run("already loaded re-bootouts then kickstarts if still loaded", func(t *testing.T) {
		bootouts := 0
		kickstarts := 0
		ops := launchdInstallOps{
			writePlist:   func(string, []byte) error { return nil },
			socketActive: func(string) bool { return false },
			sleep:        func(time.Duration) {},
			retryDelays:  []time.Duration{10 * time.Millisecond},
			run: func(name string, args ...string) (string, error) {
				if name == "launchctl" && len(args) > 0 {
					switch args[0] {
					case "bootout":
						bootouts++
						return "", nil
					case "print":
						return "", errors.New("not loaded")
					case "bootstrap":
						return "Bootstrap failed: 17: Service already loaded", errors.New("exit status 17")
					case "kickstart":
						kickstarts++
						return "", nil
					}
				}
				return "", nil
			},
		}
		if err := runLaunchdInstall(ops, "app.yumi.desktop.tunnel", "/tmp/p.plist", "/tmp/exe", "501", "/tmp/state", "/tmp/t.sock"); err != nil {
			t.Fatalf("expected kickstart fallback to succeed, got: %v", err)
		}
		if bootouts != 2 || kickstarts != 1 {
			t.Fatalf("bootouts=%d kickstarts=%d, want 2 and 1", bootouts, kickstarts)
		}
	})

	t.Run("permanent bootstrap error fails without exhausting retries", func(t *testing.T) {
		bootstrapAttempts := 0
		ops := launchdInstallOps{
			writePlist:   func(string, []byte) error { return nil },
			socketActive: func(string) bool { return false },
			sleep:        func(time.Duration) { t.Fatal("should not sleep on permanent error") },
			retryDelays:  []time.Duration{10 * time.Millisecond, 20 * time.Millisecond},
			run: func(name string, args ...string) (string, error) {
				if name == "launchctl" && len(args) > 0 {
					switch args[0] {
					case "print":
						return "", errors.New("not found")
					case "bootstrap":
						bootstrapAttempts++
						return "Invalid property list", errors.New("exit status 22")
					}
				}
				return "", nil
			},
		}
		err := runLaunchdInstall(ops, "app.yumi.desktop.tunnel", "/tmp/p.plist", "/tmp/exe", "501", "/tmp/state", "/tmp/t.sock")
		if err == nil || !strings.Contains(err.Error(), "Invalid property list") {
			t.Fatalf("expected permanent bootstrap error with details, got: %v", err)
		}
		if bootstrapAttempts != 1 {
			t.Fatalf("bootstrapAttempts=%d, want 1", bootstrapAttempts)
		}
	})
}

func TestChooseFreeDarwinTunAvoidsCollisions(t *testing.T) {
	if got := chooseFreeDarwinTun(false, nil); got != "utun69" {
		t.Fatalf("installed empty=%q, want utun69", got)
	}
	if got := chooseFreeDarwinTun(true, nil); got != "utun70" {
		t.Fatalf("portable empty=%q, want utun70", got)
	}
	if got := chooseFreeDarwinTun(false, []string{"en0", "utun0", "UTUN69", "utun70"}); got != "utun71" {
		t.Fatalf("installed collision=%q, want utun71", got)
	}
	if got := chooseFreeDarwinTun(true, []string{"utun69"}); got != "utun70" {
		t.Fatalf("portable with installed utun69=%q, want utun70", got)
	}
	if got := chooseFreeDarwinTun(true, []string{"utun69", "utun70", "utun71"}); got != "utun72" {
		t.Fatalf("portable collision=%q, want utun72", got)
	}

	// If utun70..utun89 are all occupied but utun69 is free, portable wraps to utun69.
	busy70To89 := make([]string, 0, 20)
	for u := 70; u <= 89; u++ {
		busy70To89 = append(busy70To89, fmt.Sprintf("utun%d", u))
	}
	if got := chooseFreeDarwinTun(true, busy70To89); got != "utun69" {
		t.Fatalf("portable wrap=%q, want utun69", got)
	}

	// When every unit in 69..89 is occupied, fall back cleanly.
	allBusy := append([]string{"utun69"}, busy70To89...)
	if got := chooseFreeDarwinTun(false, allBusy); got != "utun69" {
		t.Fatalf("installed full fallback=%q, want utun69", got)
	}
	if got := chooseFreeDarwinTun(true, allBusy); got != "utun70" {
		t.Fatalf("portable full fallback=%q, want utun70", got)
	}
}

func TestValidateUnixServiceDirModeMatrix(t *testing.T) {
	cases := []struct {
		name    string
		dirUID  uint32
		euid    uint32
		mode    os.FileMode
		wantErr bool
	}{
		{"root 0755", 0, 0, os.ModeDir | 0o755, false},
		{"root sticky 1775", 0, 0, os.ModeDir | os.ModeSticky | 0o775, false},
		{"root non-sticky 0775", 0, 0, os.ModeDir | 0o775, true},
		{"root sticky world-writable 1777", 0, 0, os.ModeDir | os.ModeSticky | 0o777, true},
		{"root world-writable 0777", 0, 0, os.ModeDir | 0o777, true},
		{"non-root 0755", 501, 501, os.ModeDir | 0o755, false},
		{"non-root sticky 1775", 501, 501, os.ModeDir | os.ModeSticky | 0o775, true},
		{"wrong owner 0755", 501, 0, os.ModeDir | 0o755, true},
		{"symlink 0755", 0, 0, os.ModeSymlink | 0o755, true},
		{"regular file 0755", 0, 0, 0o755, true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			err := validateUnixServiceDirMode(tc.dirUID, tc.euid, tc.mode)
			if (err != nil) != tc.wantErr {
				t.Fatalf("validateUnixServiceDirMode(%d, %d, %v) err=%v, wantErr=%v", tc.dirUID, tc.euid, tc.mode, err, tc.wantErr)
			}
		})
	}
}

func TestSupervisorJournalsWorkerFailuresAndUnexpectedExit(t *testing.T) {
	origState := stateDirOverride
	stateDirOverride = t.TempDir()
	t.Cleanup(func() { stateDirOverride = origState })

	s := newSupervisor()
	s.generation = 1

	// 1. Pre-spawn connect failure via setConnectFailed.
	s.setConnectFailed(errorWithDetail{code: "adapter_unavailable", cause: errors.New("adapter is down")})
	tail := readWorkerJournalTail(64 * 1024)
	if !strings.Contains(tail, "connect failed: adapter_unavailable (adapter is down)") {
		t.Fatalf("worker.log missing setConnectFailed entry:\n%s", tail)
	}

	// 2. Worker emits State:"failed" on stdout (twice -> logged once, no duplicate worker_stopped).
	s.generation = 2
	s.status = Status{Version: 1, State: "connecting"}
	failFrame, _ := json.Marshal(Status{Version: 1, State: "failed", Error: "dns_configuration_failed", Detail: "networksetup failed"})
	stream := strings.NewReader(string(failFrame) + "\n" + string(failFrame) + "\n")
	s.consumeWorkerOutput(2, stream, false, "", "", nil)
	s.finishWorkerExit(2, false)

	tail = readWorkerJournalTail(64 * 1024)
	wantFail := "worker failed: dns_configuration_failed (networksetup failed)"
	if count := strings.Count(tail, wantFail); count != 1 {
		t.Fatalf("expected 1 occurrence of %q, got %d:\n%s", wantFail, count, tail)
	}
	if strings.Contains(tail, "worker exited unexpectedly") {
		t.Fatalf("should not log worker_stopped when worker already reported State=failed:\n%s", tail)
	}

	// 3. Worker emits State:"connected" with hot-swap error, then exits unexpectedly (EOF).
	s.generation = 3
	s.status = Status{Version: 1, State: "connecting"}
	hotSwapErrFrame, _ := json.Marshal(Status{Version: 1, State: "connected", Error: "hot_swap_failed", Detail: "tls mismatch"})
	s.consumeWorkerOutput(3, strings.NewReader(string(hotSwapErrFrame)+"\n"), false, "", "", nil)
	s.finishWorkerExit(3, false)

	tail = readWorkerJournalTail(64 * 1024)
	if !strings.Contains(tail, "worker error: hot_swap_failed (tls mismatch)") {
		t.Fatalf("worker.log missing hot-swap worker error:\n%s", tail)
	}
	if !strings.Contains(tail, "worker exited unexpectedly (worker_stopped)") {
		t.Fatalf("worker.log missing unexpected exit entry:\n%s", tail)
	}

	// 4. Deliberate stop increments generation before exit -> must NOT log unexpected exit.
	before := readWorkerJournalTail(64 * 1024)
	s.generation = 4
	s.status = Status{Version: 1, State: "connected"}
	s.generation = 5 // simulates s.stop()
	if s.finishWorkerExit(4, false) {
		t.Fatal("stale generation should return false")
	}
	after := readWorkerJournalTail(64 * 1024)
	if after != before {
		t.Fatalf("deliberate stop should not append unexpected exit to worker.log:\nbefore=%q\nafter=%q", before, after)
	}
}

func TestServeProbeStreamLogsResolveOutboundError(t *testing.T) {
	origState := stateDirOverride
	stateDirOverride = t.TempDir()
	t.Cleanup(func() { stateDirOverride = origState })

	s := newSupervisor()
	s.resolveDefaultOutbound = func(selected string) (string, error) {
		return "", errors.New("no active IPv4 default route")
	}

	clientConn, serverConn := net.Pipe()
	defer clientConn.Close()
	defer serverConn.Close()

	done := make(chan struct{})
	go func() {
		defer close(done)
		req := Request{
			Version: 1,
			Command: "probe_stream",
			Probe: &ProbeSpec{
				ProbeUrl:        "https://cp.cloudflare.com/generate_204",
				OutboundAdapter: "en9",
				TimeoutMillis:   500,
				Concurrency:     1,
				Targets: []ProbeTargetSpec{
					{
						ID:       "bad-target",
						Outbound: obj{"protocol": "vless", "settings": obj{}},
					},
				},
			},
		}
		serveProbeStream(serverConn, s, req)
	}()

	// Drain streamed IPC frames until terminal frame.
	_ = clientConn.SetReadDeadline(time.Now().Add(5 * time.Second))
	for {
		var size uint32
		if err := binary.Read(clientConn, binary.BigEndian, &size); err != nil {
			t.Fatalf("reading frame header: %v", err)
		}
		payload := make([]byte, size)
		if _, err := io.ReadFull(clientConn, payload); err != nil {
			t.Fatalf("reading frame body: %v", err)
		}
		var frame ProbeStreamFrame
		if err := json.Unmarshal(payload, &frame); err != nil {
			t.Fatalf("unmarshaling frame: %v", err)
		}
		if frame.Done || frame.Error != "" {
			break
		}
	}
	<-done

	tail := readWorkerJournalTail(64 * 1024)
	want := `probe_stream: resolveOutbound("en9") failed: no active IPv4 default route`
	if !strings.Contains(tail, want) {
		t.Fatalf("worker.log missing resolveOutbound error %q:\n%s", want, tail)
	}
}

func TestSupervisorLocalProxyModeContract(t *testing.T) {
	origState := stateDirOverride
	stateDirOverride = t.TempDir()
	t.Cleanup(func() { stateDirOverride = origState })

	s := newSupervisor()
	s.portable = true
	s.proxyMode = true
	s.proxyAddr = "127.0.0.1:18080"
	s.socksAddr = "127.0.0.1:18081"
	s.applyProxy = func(httpAddr, socksAddr string, bypassLAN bool) (string, error) {
		return "local_proxy_only", nil
	}

	s.applyProxyMode(s.proxyAddr, s.socksAddr, true)
	// Calling again should not duplicate the journal line.
	s.applyProxyMode(s.proxyAddr, s.socksAddr, true)

	snap := s.snapshot()
	if snap.Mode != "local_proxy" {
		t.Fatalf("snapshot.Mode=%q, want local_proxy", snap.Mode)
	}
	if snap.ProxyAddress != "127.0.0.1:18080" || snap.SocksAddress != "127.0.0.1:18081" {
		t.Fatalf("unexpected proxy endpoints: http=%q socks=%q", snap.ProxyAddress, snap.SocksAddress)
	}
	if snap.SysNote != "" {
		t.Fatalf("SysNote must stay untouched for location mode, got %q", snap.SysNote)
	}

	tail := readWorkerJournalTail(64 * 1024)
	if count := strings.Count(tail, "system proxy: local_proxy_only"); count != 1 {
		t.Fatalf("expected 1 local_proxy_only journal line, got %d:\n%s", count, tail)
	}

	// Worker frames in proxy mode should keep Mode="local_proxy".
	s.generation = 1
	frame, _ := json.Marshal(Status{Version: 1, State: "connected", Mode: "proxy"})
	s.consumeWorkerOutput(1, strings.NewReader(string(frame)+"\n"), true, s.proxyAddr, s.socksAddr, nil)
	if got := s.snapshot().Mode; got != "local_proxy" {
		t.Fatalf("after worker connected frame, Mode=%q, want local_proxy", got)
	}

	// When system proxy succeeds normally (note == ""), mode returns to "proxy".
	s.applyProxy = func(httpAddr, socksAddr string, bypassLAN bool) (string, error) {
		return "", nil
	}
	s.applyProxyMode(s.proxyAddr, s.socksAddr, true)
	if got := s.snapshot().Mode; got != "proxy" {
		t.Fatalf("when system proxy applied, Mode=%q, want proxy", got)
	}
}
