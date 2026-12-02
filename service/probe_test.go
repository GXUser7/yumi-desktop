package main

import (
	"bytes"
	"context"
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
