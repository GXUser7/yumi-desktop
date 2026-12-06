package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

func startLocalConnectProxy(t *testing.T, hang bool) (int, func()) {
	t.Helper()
	stop := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect {
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		if hang {
			select {
			case <-r.Context().Done():
			case <-stop:
			}
			return
		}
		remote, err := net.DialTimeout("tcp", r.Host, time.Second)
		if err != nil {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		client, buf, err := w.(http.Hijacker).Hijack()
		if err != nil {
			_ = remote.Close()
			return
		}
		defer client.Close()
		defer remote.Close()
		_, _ = buf.WriteString("HTTP/1.1 200 Connection established\r\n\r\n")
		_ = buf.Flush()
		go func() { _, _ = io.Copy(remote, buf); _ = remote.Close() }()
		_, _ = io.Copy(client, remote)
	}))
	_, portStr, _ := net.SplitHostPort(srv.Listener.Addr().String())
	port, _ := strconv.Atoi(portStr)
	return port, func() {
		close(stop)
		srv.CloseClientConnections()
		srv.Close()
	}
}

func httpTarget(id string, port int) ProbeTargetSpec {
	return ProbeTargetSpec{
		ID: id,
		Outbound: obj{
			"protocol": "http",
			"settings": obj{"servers": []any{obj{"address": "127.0.0.1", "port": float64(port)}}},
		},
	}
}

func TestRunProbeCLISuppressesXrayStdoutLogsAndReturnsPureJSON(t *testing.T) {
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer endpoint.Close()

	proxyPort, closeProxy := startLocalConnectProxy(t, false)
	defer closeProxy()

	spec := ProbeSpec{
		Targets:              []ProbeTargetSpec{httpTarget("cli-ok", proxyPort)},
		ProbeUrl:             endpoint.URL,
		TimeoutMillis:        3000,
		Concurrency:          2,
		ResolveServerAddress: false,
	}
	payload, err := json.Marshal(spec)
	if err != nil {
		t.Fatal(err)
	}

	origIn, origOut := os.Stdin, os.Stdout
	inR, inW, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	outR, outW, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	os.Stdin, os.Stdout = inR, outW
	defer func() {
		os.Stdin, os.Stdout = origIn, origOut
	}()

	go func() {
		_, _ = inW.Write(payload)
		_ = inW.Close()
	}()

	var captured bytes.Buffer
	readDone := make(chan struct{})
	go func() {
		_, _ = io.Copy(&captured, outR)
		close(readDone)
	}()

	cliErr := runProbeCLI()
	_ = outW.Close()
	_ = inR.Close()
	<-readDone
	_ = outR.Close()

	if cliErr != nil {
		t.Fatalf("runProbeCLI failed: %v", cliErr)
	}
	rawOut := strings.TrimSpace(captured.String())
	if !strings.HasPrefix(rawOut, "[") || !strings.HasSuffix(rawOut, "]") {
		t.Fatalf("runProbeCLI stdout was contaminated with non-JSON output: %q", rawOut)
	}
	var parsed []ProbeResultItem
	if err := json.Unmarshal([]byte(rawOut), &parsed); err != nil {
		t.Fatalf("runProbeCLI stdout is not valid JSON (%v): %q", err, rawOut)
	}
	if len(parsed) != 1 || parsed[0].ID != "cli-ok" || parsed[0].Millis <= 0 {
		t.Fatalf("unexpected CLI probe results: %+v", parsed)
	}
}

func TestRunProbesIsolatesMalformedTargetFromHealthyPeers(t *testing.T) {
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer endpoint.Close()

	proxyPort, closeProxy := startLocalConnectProxy(t, false)
	defer closeProxy()

	// Invalid VLESS UUID passes allowlist validateOutbound but fails xray-core LoadJSONConfig.
	malformed := ProbeTargetSpec{
		ID: "bad-uuid",
		Outbound: obj{
			"protocol": "vless",
			"settings": obj{
				"vnext": []any{
					obj{
						"address": "127.0.0.1",
						"port":    float64(proxyPort),
						"users":   []any{obj{"id": "not-a-valid-uuid-at-all", "encryption": "none"}},
					},
				},
			},
		},
	}

	spec := ProbeSpec{
		Targets:              []ProbeTargetSpec{httpTarget("good-1", proxyPort), malformed, httpTarget("good-2", proxyPort)},
		ProbeUrl:             endpoint.URL,
		TimeoutMillis:        3000,
		Concurrency:          3,
		ResolveServerAddress: false,
	}
	results, err := runProbes(context.Background(), spec, "")
	if err != nil {
		t.Fatalf("runProbes aborted whole batch on one malformed target: %v", err)
	}
	if len(results) != 3 {
		t.Fatalf("expected 3 results, got %d", len(results))
	}
	if results[0].ID != "good-1" || results[0].Millis <= 0 {
		t.Fatalf("expected good-1 to succeed, got %+v", results[0])
	}
	if results[1].ID != "bad-uuid" || results[1].Millis != -1 {
		t.Fatalf("expected bad-uuid to fail with -1, got %+v", results[1])
	}
	if results[2].ID != "good-2" || results[2].Millis <= 0 {
		t.Fatalf("expected good-2 to succeed, got %+v", results[2])
	}
}

func TestRunProbesUnblocksHangingServerAtTimeoutAndSkipsLoopbackAdapterBind(t *testing.T) {
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer endpoint.Close()

	fastPort, closeFast := startLocalConnectProxy(t, false)
	defer closeFast()
	hangPort, closeHang := startLocalConnectProxy(t, true)
	defer closeHang()

	spec := ProbeSpec{
		Targets:              []ProbeTargetSpec{httpTarget("fast", fastPort), httpTarget("hang", hangPort)},
		ProbeUrl:             endpoint.URL,
		TimeoutMillis:        600,
		Concurrency:          2,
		ResolveServerAddress: false,
	}

	started := time.Now()
	// Deliberately pass a bogus outbound adapter name to verify loopback targets skip interface binding.
	results, err := runProbes(context.Background(), spec, "NonExistentAdapter-999")
	elapsed := time.Since(started)
	if err != nil {
		t.Fatalf("runProbes failed: %v", err)
	}
	if elapsed > 3*time.Second {
		t.Fatalf("runProbes hung past timeout (%v)", elapsed)
	}
	if results[0].ID != "fast" || results[0].Millis <= 0 {
		t.Fatalf("expected fast target to succeed, got %+v", results[0])
	}
	if results[1].ID != "hang" || results[1].Millis != -1 {
		t.Fatalf("expected hanging target to time out with -1, got %+v", results[1])
	}
}

func TestRunProbesConcurrentCallsWithFragmentSerializeSafely(t *testing.T) {
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer endpoint.Close()

	proxyPort, closeProxy := startLocalConnectProxy(t, false)
	defer closeProxy()

	target := httpTarget("frag-ok", proxyPort)
	target.Fragment = &FragmentSpec{Packets: "1-3", Length: "10-20", Interval: "1-2"}
	spec := ProbeSpec{
		Targets:              []ProbeTargetSpec{target},
		ProbeUrl:             endpoint.URL,
		TimeoutMillis:        3000,
		Concurrency:          2,
		ResolveServerAddress: false,
	}

	var wg sync.WaitGroup
	errs := make(chan error, 2)
	for i := 0; i < 2; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			res, err := runProbes(context.Background(), spec, "")
			if err != nil {
				errs <- err
				return
			}
			if len(res) != 1 || res[0].Millis <= 0 {
				errs <- context.DeadlineExceeded
			}
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatalf("concurrent runProbes failed: %v", err)
	}
}

func TestRunProbeCLIWritesValidationErrorCodeToStderr(t *testing.T) {
	cases := []struct {
		name     string
		spec     ProbeSpec
		wantCode string
	}{
		{
			name: "target forbidden field",
			spec: ProbeSpec{
				Targets: []ProbeTargetSpec{{
					ID: "bad",
					Outbound: obj{
						"protocol":      "http",
						"notAllowedKey": true,
					},
				}},
				ProbeUrl: "http://cp.cloudflare.com/generate_204",
			},
			wantCode: "forbidden_field",
		},
		{
			name: "global invalid probe url",
			spec: ProbeSpec{
				Targets:  []ProbeTargetSpec{httpTarget("ok", 8080)},
				ProbeUrl: "ftp://invalid.example/probe",
			},
			wantCode: "invalid_probe_url",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			payload, err := json.Marshal(tc.spec)
			if err != nil {
				t.Fatal(err)
			}
			origIn, origErr := os.Stdin, os.Stderr
			inR, inW, err := os.Pipe()
			if err != nil {
				t.Fatal(err)
			}
			errR, errW, err := os.Pipe()
			if err != nil {
				t.Fatal(err)
			}
			os.Stdin, os.Stderr = inR, errW
			defer func() {
				os.Stdin, os.Stderr = origIn, origErr
			}()

			go func() {
				_, _ = inW.Write(payload)
				_ = inW.Close()
			}()
			var captured bytes.Buffer
			readDone := make(chan struct{})
			go func() {
				_, _ = io.Copy(&captured, errR)
				close(readDone)
			}()

			cliErr := runProbeCLI()
			_ = errW.Close()
			_ = inR.Close()
			<-readDone
			_ = errR.Close()

			if cliErr == nil {
				t.Fatalf("expected error %q, got nil", tc.wantCode)
			}
			firstLine := strings.TrimSpace(strings.Split(strings.TrimSpace(captured.String()), "\n")[0])
			if firstLine != tc.wantCode {
				t.Fatalf("expected stderr first line %q, got %q (raw=%q)", tc.wantCode, firstLine, captured.String())
			}
		})
	}
}

func TestRunProbesStreamingEmitsFastTargetsBeforeHangingPeerTimesOut(t *testing.T) {
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer endpoint.Close()

	fastPort, closeFast := startLocalConnectProxy(t, false)
	defer closeFast()
	hangPort, closeHang := startLocalConnectProxy(t, true)
	defer closeHang()

	spec := ProbeSpec{
		Targets:              []ProbeTargetSpec{httpTarget("hang", hangPort), httpTarget("fast", fastPort)},
		ProbeUrl:             endpoint.URL,
		TimeoutMillis:        1200,
		Concurrency:          2,
		ResolveServerAddress: false,
	}

	started := time.Now()
	fastSeenAt := make(chan time.Duration, 1)
	var seenMu sync.Mutex
	seen := map[string]int{}

	results, err := runProbesStreaming(context.Background(), spec, "", func(item ProbeResultItem) {
		seenMu.Lock()
		seen[item.ID] = item.Millis
		seenMu.Unlock()
		if item.ID == "fast" {
			fastSeenAt <- time.Since(started)
		}
	})
	if err != nil {
		t.Fatalf("runProbesStreaming failed: %v", err)
	}
	select {
	case d := <-fastSeenAt:
		if d >= 900*time.Millisecond {
			t.Fatalf("expected fast target to stream well before 1200ms hang timeout, took %v", d)
		}
	default:
		t.Fatal("fast target was never streamed")
	}
	if len(results) != 2 || seen["fast"] <= 0 || seen["hang"] != -1 {
		t.Fatalf("unexpected streaming results: results=%+v seen=%+v", results, seen)
	}
}

func TestRunProbeStreamCLIStreamsNDJSONIncrementally(t *testing.T) {
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer endpoint.Close()

	fastPort, closeFast := startLocalConnectProxy(t, false)
	defer closeFast()
	hangPort, closeHang := startLocalConnectProxy(t, true)
	defer closeHang()

	spec := ProbeSpec{
		Targets:              []ProbeTargetSpec{httpTarget("hang-cli", hangPort), httpTarget("fast-cli", fastPort)},
		ProbeUrl:             endpoint.URL,
		TimeoutMillis:        900,
		Concurrency:          2,
		ResolveServerAddress: false,
	}
	payload, err := json.Marshal(spec)
	if err != nil {
		t.Fatal(err)
	}

	origIn, origOut := os.Stdin, os.Stdout
	inR, inW, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	outR, outW, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	os.Stdin, os.Stdout = inR, outW
	defer func() {
		os.Stdin, os.Stdout = origIn, origOut
	}()

	go func() {
		_, _ = inW.Write(payload)
		_ = inW.Close()
	}()

	started := time.Now()
	firstAt := make(chan time.Duration, 1)
	var items []ProbeResultItem
	readDone := make(chan struct{})
	go func() {
		defer close(readDone)
		scanner := bufio.NewScanner(outR)
		for scanner.Scan() {
			var item ProbeResultItem
			if err := json.Unmarshal(scanner.Bytes(), &item); err == nil {
				if len(items) == 0 {
					firstAt <- time.Since(started)
				}
				items = append(items, item)
			}
		}
	}()

	cliErr := runProbeStreamCLI()
	_ = outW.Close()
	_ = inR.Close()
	<-readDone
	_ = outR.Close()

	if cliErr != nil {
		t.Fatalf("runProbeStreamCLI failed: %v", cliErr)
	}
	select {
	case d := <-firstAt:
		if d >= 700*time.Millisecond {
			t.Fatalf("expected first NDJSON line before 900ms hang timeout, got %v", d)
		}
	default:
		t.Fatal("no NDJSON lines streamed")
	}
	if len(items) != 2 {
		t.Fatalf("expected 2 streamed items, got %+v", items)
	}
	got := map[string]int{}
	for _, it := range items {
		got[it.ID] = it.Millis
	}
	if got["fast-cli"] <= 0 || got["hang-cli"] != -1 {
		t.Fatalf("unexpected streamed items: %+v", got)
	}
}

func readStreamFrameForTest(t *testing.T, conn net.Conn) ProbeStreamFrame {
	t.Helper()
	var size uint32
	if err := binary.Read(conn, binary.BigEndian, &size); err != nil {
		t.Fatalf("read frame header: %v", err)
	}
	body := make([]byte, size)
	if _, err := io.ReadFull(conn, body); err != nil {
		t.Fatalf("read frame body: %v", err)
	}
	var frame ProbeStreamFrame
	if err := json.Unmarshal(body, &frame); err != nil {
		t.Fatalf("decode frame: %v (%q)", err, string(body))
	}
	return frame
}

func TestServeProbeStreamDeliversFramesAndCancelsOnClientDisconnect(t *testing.T) {
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer endpoint.Close()

	fastPort, closeFast := startLocalConnectProxy(t, false)
	defer closeFast()
	hangPort, closeHang := startLocalConnectProxy(t, true)
	defer closeHang()

	t.Run("normal completion streams fast before hang", func(t *testing.T) {
		s := newSupervisor()
		serverConn, clientConn := net.Pipe()
		defer clientConn.Close()

		req := Request{
			Version: 1,
			Command: "probe_stream",
			Probe: &ProbeSpec{
				Targets:              []ProbeTargetSpec{httpTarget("hang", hangPort), httpTarget("fast", fastPort)},
				ProbeUrl:             endpoint.URL,
				TimeoutMillis:        800,
				Concurrency:          2,
				ResolveServerAddress: false,
			},
		}

		done := make(chan struct{})
		go func() {
			defer close(done)
			defer serverConn.Close()
			serveProbeStream(serverConn, s, req)
		}()

		started := time.Now()
		f1 := readStreamFrameForTest(t, clientConn)
		d1 := time.Since(started)
		if f1.Item == nil || f1.Item.ID != "fast" || f1.Item.Millis <= 0 {
			t.Fatalf("expected fast target first, got %+v", f1)
		}
		if d1 >= 650*time.Millisecond {
			t.Fatalf("fast frame arrived too late (%v)", d1)
		}
		f2 := readStreamFrameForTest(t, clientConn)
		if f2.Item == nil || f2.Item.ID != "hang" || f2.Item.Millis != -1 {
			t.Fatalf("expected hang timeout second, got %+v", f2)
		}
		f3 := readStreamFrameForTest(t, clientConn)
		if !f3.Done || f3.Error != "" {
			t.Fatalf("expected clean Done frame, got %+v", f3)
		}
		<-done
	})

	t.Run("client disconnect cancels hanging probe promptly", func(t *testing.T) {
		s := newSupervisor()
		serverConn, clientConn := net.Pipe()

		req := Request{
			Version: 1,
			Command: "probe_stream",
			Probe: &ProbeSpec{
				Targets:              []ProbeTargetSpec{httpTarget("hang", hangPort), httpTarget("fast", fastPort)},
				ProbeUrl:             endpoint.URL,
				TimeoutMillis:        5000,
				Concurrency:          2,
				ResolveServerAddress: false,
			},
		}

		done := make(chan struct{})
		go func() {
			defer close(done)
			defer serverConn.Close()
			serveProbeStream(serverConn, s, req)
		}()

		f1 := readStreamFrameForTest(t, clientConn)
		if f1.Item == nil || f1.Item.ID != "fast" {
			t.Fatalf("expected fast item before cancel, got %+v", f1)
		}
		closedAt := time.Now()
		_ = clientConn.Close()

		select {
		case <-done:
			if elapsed := time.Since(closedAt); elapsed > 1500*time.Millisecond {
				t.Fatalf("serveProbeStream took too long to unwind after client disconnect: %v", elapsed)
			}
		case <-time.After(2 * time.Second):
			t.Fatal("serveProbeStream leaked/hung after client disconnect")
		}
	})
}

func TestXhttpOutboundValidationAndRealXrayBuild(t *testing.T) {
	makeXhttpOutbound := func(mode string, extra obj) obj {
		xhttp := obj{
			"path": "/x",
			"host": "cdn.example.com",
		}
		if mode != "" {
			xhttp["mode"] = mode
		}
		if extra != nil {
			xhttp["extra"] = extra
		}
		return obj{
			"tag":      "proxy-xhttp",
			"protocol": "vless",
			"settings": obj{
				"vnext": []any{
					obj{
						"address": "198.51.100.10",
						"port":    float64(443),
						"users": []any{
							obj{"id": "11111111-2222-3333-4444-555555555555", "encryption": "none"},
						},
					},
				},
			},
			"streamSettings": obj{
				"network":       "xhttp",
				"xhttpSettings": xhttp,
			},
		}
	}

	// 1. Legitimate packet-up XHTTP with header uplink placement, GET method, padding obfs, and sessionID table.
	packetUp := makeXhttpOutbound("packet-up", obj{
		"xPaddingBytes":        "100-200",
		"xPaddingObfsMode":     true,
		"xPaddingKey":          "pad",
		"xPaddingHeader":       "X-Pad",
		"xPaddingPlacement":    "header",
		"xPaddingMethod":       "tokenish",
		"uplinkHTTPMethod":     "GET",
		"sessionIDPlacement":   "cookie",
		"sessionIDKey":         "sid",
		"sessionIDTable":       "hex",
		"sessionIDLength":      "16",
		"seqPlacement":         "header",
		"seqKey":               "X-Seq",
		"uplinkDataPlacement":  "header",
		"uplinkDataKey":        "X-Data",
		"uplinkChunkSize":      "1024-2048",
		"serverMaxHeaderBytes": float64(8192),
		"xmux":                 obj{"maxConnections": "2-4"},
	})
	if err := validateOutbound(packetUp); err != nil {
		t.Fatalf("validateOutbound rejected valid packet-up XHTTP fields: %v", err)
	}
	detour, err := decodeDetourConfig(packetUp)
	if err != nil {
		t.Fatalf("decodeDetourConfig failed for valid packet-up XHTTP: %v", err)
	}
	if _, err := detour.Build(); err != nil {
		t.Fatalf("real xray-core rejected valid packet-up XHTTP: %v", err)
	}

	// 2. Confirm real xray-core DOES reject raw unsanitized auto-mode uplinkDataPlacement=header (GXUser7/yumi#11).
	unsanitizedAuto := makeXhttpOutbound("", obj{
		"uplinkDataPlacement": "header",
	})
	detourBad, err := decodeDetourConfig(unsanitizedAuto)
	if err != nil {
		t.Fatalf("decodeDetourConfig failed unexpectedly: %v", err)
	}
	if _, err := detourBad.Build(); err == nil || !strings.Contains(err.Error(), "UplinkDataPlacement can be header only in packet-up mode") {
		t.Fatalf("expected xray-core to reject unsanitized auto-mode header placement, got err=%v", err)
	}

	// 3. Sanitized auto-mode XHTTP (incompatible uplinkDataPlacement stripped, valid fields preserved) passes both.
	sanitizedAuto := makeXhttpOutbound("", obj{
		"xPaddingBytes": "100-200",
		"xmux":          obj{"maxConnections": "3"},
	})
	if err := validateOutbound(sanitizedAuto); err != nil {
		t.Fatalf("validateOutbound rejected sanitized auto XHTTP: %v", err)
	}
	detourGood, err := decodeDetourConfig(sanitizedAuto)
	if err != nil {
		t.Fatalf("decodeDetourConfig failed for sanitized auto XHTTP: %v", err)
	}
	if _, err := detourGood.Build(); err != nil {
		t.Fatalf("real xray-core rejected sanitized auto XHTTP: %v", err)
	}
}
