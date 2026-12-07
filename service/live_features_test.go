package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/xtls/xray-core/common"
	"github.com/xtls/xray-core/common/buf"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/core"
	fdns "github.com/xtls/xray-core/features/dns"
	frouting "github.com/xtls/xray-core/features/routing"
	"github.com/xtls/xray-core/infra/conf/serial"
	_ "github.com/xtls/xray-core/main/distro/all"
	"github.com/xtls/xray-core/transport"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/stat"
)

func TestLiveRouterAtomicReplaceSwitchesRoutesAndPreservesDirectTraffic(t *testing.T) {
	portA, portB, portDirect := echoPort(t), echoPort(t), echoPort(t)
	buildDoc := func(routePortAToDirect bool, blockPortB bool) []byte {
		rules := []obj{
			{"type": "field", "port": strconv.Itoa(portDirect), "outboundTag": "direct"},
		}
		if routePortAToDirect {
			rules = append(rules, obj{"type": "field", "port": strconv.Itoa(portA), "outboundTag": "direct"})
		}
		if blockPortB {
			rules = append(rules, obj{"type": "field", "port": strconv.Itoa(portB), "outboundTag": "block"})
		}
		rules = append(rules, obj{"type": "field", "network": "tcp,udp", "outboundTag": "proxy-node"})
		doc := obj{
			"log":    obj{"loglevel": "none"},
			"stats":  obj{},
			"policy": obj{"system": obj{"statsOutboundUplink": true, "statsOutboundDownlink": true}},
			"outbounds": []obj{
				{"tag": "proxy-node", "protocol": "freedom"},
				{"tag": "direct", "protocol": "freedom"},
				{"tag": "block", "protocol": "blackhole"},
			},
			"routing": obj{"rules": rules},
		}
		raw, _ := json.Marshal(doc)
		return raw
	}

	cfg, err := serial.LoadJSONConfig(bytes.NewReader(buildDoc(false, false)))
	if err != nil {
		t.Fatal(err)
	}
	if err := installLiveFeatures(cfg); err != nil {
		t.Fatal(err)
	}
	instance, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	lr, _ := extractLiveFeatures(instance)
	if lr == nil {
		t.Fatal("expected liveRouter to be installed")
	}
	live, err := installLiveOutbound(instance)
	if err != nil {
		t.Fatal(err)
	}
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}

	dial := func(port int) (net.Conn, error) {
		return core.Dial(context.Background(), instance, xnet.TCPDestination(xnet.LocalHostIP, xnet.Port(port)))
	}
	exchange := func(c net.Conn, msg string) error {
		_ = c.SetDeadline(time.Now().Add(2 * time.Second))
		if _, err := io.WriteString(c, msg); err != nil {
			return err
		}
		buf := make([]byte, len(msg))
		if _, err := io.ReadFull(c, buf); err != nil {
			return err
		}
		if string(buf) != msg {
			return fmt.Errorf("got %q want %q", string(buf), msg)
		}
		return nil
	}

	// Open a long-lived direct socket and a proxied socket before live router update.
	directConn, err := dial(portDirect)
	if err != nil {
		t.Fatal(err)
	}
	defer directConn.Close()
	if err := exchange(directConn, "direct-before"); err != nil {
		t.Fatal(err)
	}

	proxyConn, err := dial(portA)
	if err != nil {
		t.Fatal(err)
	}
	defer proxyConn.Close()
	if err := exchange(proxyConn, "proxy-before"); err != nil {
		t.Fatal(err)
	}

	// Live-reload ONLY the router (no outbound rebuild, no core restart): route portA direct and block portB.
	if err := applyWorkerControl(instance, live, lr, nil, workerControl{
		Config:       buildDoc(true, true),
		UpdateRouter: true,
	}); err != nil {
		t.Fatalf("applyWorkerControl router reload failed: %v", err)
	}

	// Direct connection must survive uninterrupted.
	if err := exchange(directConn, "direct-after"); err != nil {
		t.Fatalf("direct connection broke during live router reload: %v", err)
	}

	// Existing proxied connection must have been reset so updated routing takes effect immediately.
	_ = proxyConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := proxyConn.Read(make([]byte, 1)); err == nil {
		t.Fatal("old proxied connection survived live router reload")
	}

	// Verify PickRoute reflects the new rules (portA -> direct, portB -> block) atomically.
	routeA, err := lr.PickRoute(&testRoutingContext{port: xnet.Port(portA)})
	if err != nil || routeA.GetOutboundTag() != "direct" {
		t.Fatalf("expected portA routed to direct, got %v (err=%v)", routeA, err)
	}
	routeB, err := lr.PickRoute(&testRoutingContext{port: xnet.Port(portB)})
	if err != nil || routeB.GetOutboundTag() != "block" {
		t.Fatalf("expected portB routed to block, got %v (err=%v)", routeB, err)
	}

	// Failed Replace(nil) must preserve the active router untouched.
	if err := lr.Replace(nil); err == nil {
		t.Fatal("expected nil router replace to fail")
	}
	if routeA2, err := lr.PickRoute(&testRoutingContext{port: xnet.Port(portA)}); err != nil || routeA2.GetOutboundTag() != "direct" {
		t.Fatalf("router corrupted after rejected Replace(nil): %v %v", routeA2, err)
	}

	// Concurrent PickRoute during live Replace must stay lock-free and safe.
	var wg sync.WaitGroup
	stop := make(chan struct{})
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				select {
				case <-stop:
					return
				default:
					_, _ = lr.PickRoute(&testRoutingContext{port: xnet.Port(portA)})
				}
			}
		}()
	}
	for i := 0; i < 5; i++ {
		if err := applyWorkerControl(instance, live, lr, nil, workerControl{
			Config:       buildDoc(i%2 == 0, true),
			UpdateRouter: true,
		}); err != nil {
			close(stop)
			wg.Wait()
			t.Fatalf("concurrent router replace #%d failed: %v", i, err)
		}
	}
	close(stop)
	wg.Wait()
}

type testRoutingContext struct {
	frouting.Context
	port xnet.Port
}

func (c *testRoutingContext) GetTargetPort() xnet.Port    { return c.port }
func (c *testRoutingContext) GetNetwork() xnet.Network    { return xnet.Network_TCP }
func (c *testRoutingContext) GetTargetDomain() string     { return "" }
func (c *testRoutingContext) GetTargetIPs() []xnet.IP     { return nil }
func (c *testRoutingContext) GetSourcePort() xnet.Port    { return 0 }
func (c *testRoutingContext) GetSourceIPs() []xnet.IP     { return nil }
func (c *testRoutingContext) GetInboundTag() string       { return "" }
func (c *testRoutingContext) GetUser() string             { return "" }
func (c *testRoutingContext) GetProtocol() string         { return "" }
func (c *testRoutingContext) GetAttributes() map[string]string { return nil }
func (c *testRoutingContext) GetSkipDNSResolve() bool     { return true }
func (c *testRoutingContext) GetLocalIPs() []xnet.IP      { return nil }
func (c *testRoutingContext) GetLocalPort() xnet.Port     { return 0 }
func (c *testRoutingContext) GetProcessName() string      { return "" }

func TestLiveDNSAtomicReplaceUpdatesHostsWithoutRestart(t *testing.T) {
	buildDoc := func(hostIP string) []byte {
		doc := obj{
			"log": obj{"loglevel": "none"},
			"dns": obj{
				"hosts":   map[string]string{"dynamic.yumi.test": hostIP},
				"servers": []string{"1.1.1.1"},
				"tag":     "dns-in",
			},
			"outbounds": []obj{
				{"tag": "proxy-node", "protocol": "freedom"},
				{"tag": "direct", "protocol": "freedom"},
			},
			"routing": obj{"rules": []obj{{"type": "field", "network": "tcp,udp", "outboundTag": "proxy-node"}}},
		}
		raw, _ := json.Marshal(doc)
		return raw
	}

	cfg, err := serial.LoadJSONConfig(bytes.NewReader(buildDoc("203.0.113.10")))
	if err != nil {
		t.Fatal(err)
	}
	if err := installLiveFeatures(cfg); err != nil {
		t.Fatal(err)
	}
	instance, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	lr, ld := extractLiveFeatures(instance)
	if lr == nil || ld == nil {
		t.Fatalf("expected both liveRouter and liveDNS installed, got lr=%v ld=%v", lr, ld)
	}
	live, err := installLiveOutbound(instance)
	if err != nil {
		t.Fatal(err)
	}
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}

	ips, _, err := ld.LookupIP("dynamic.yumi.test", fdns.IPOption{IPv4Enable: true})
	if err != nil || len(ips) == 0 || ips[0].String() != "203.0.113.10" {
		t.Fatalf("initial LookupIP got %v err=%v", ips, err)
	}
	if ld.IsOwnLink(context.Background()) {
		t.Fatal("fresh background context should not be marked as own DNS link")
	}

	if err := applyWorkerControl(instance, live, lr, ld, workerControl{
		Config:    buildDoc("203.0.113.99"),
		UpdateDNS: true,
	}); err != nil {
		t.Fatalf("applyWorkerControl DNS reload failed: %v", err)
	}

	ips2, _, err := ld.LookupIP("dynamic.yumi.test", fdns.IPOption{IPv4Enable: true})
	if err != nil || len(ips2) == 0 || ips2[0].String() != "203.0.113.99" {
		t.Fatalf("updated LookupIP got %v err=%v", ips2, err)
	}
}

func TestClassifyLiveReloadMatrixAndMinimalHotSwapConfig(t *testing.T) {
	base := fixture()
	base.NodeID = "srv-1"
	base.Options.SplitMode = "ExceptSelected"
	base.Options.BypassRussia = true
	base.Options.BypassLAN = true
	base.Options.MTU = 1500
	base.Options.IPv6 = false

	// 1. MatchLocation toggle only -> supervisorOnly (0 worker IPCs).
	locReq := cloneRequestForConnect(base)
	locReq.Options.MatchLocation = true
	p := classifyLiveReload(&base, locReq, true, true, 100, 100, "Wi-Fi", "Wi-Fi", "connected", false)
	if !p.supervisorOnly || p.fullRestart || p.updateOutbound || p.updateRouter || p.updateDNS {
		t.Fatalf("MatchLocation should be supervisorOnly, got %+v", p)
	}

	// 2. Pure server swap -> outbound only, minimal JSON omits routing/dns/inbounds.
	swapReq := cloneRequestForConnect(base)
	swapReq.NodeID = "srv-2"
	swapReq.Outbound = obj{
		"protocol": "vless",
		"settings": obj{"vnext": []any{obj{"address": "198.51.100.22", "port": float64(443), "users": []any{obj{"id": "11111111-2222-3333-4444-555555555555", "encryption": "none"}}}}},
	}
	p = classifyLiveReload(&base, swapReq, true, true, 100, 100, "Wi-Fi", "Wi-Fi", "connected", false)
	if p.fullRestart || p.supervisorOnly || !p.updateOutbound || p.updateRouter || p.updateDNS {
		t.Fatalf("pure server swap plan mismatch: %+v", p)
	}
	minimal := buildHotSwapOutboundConfig(swapReq)
	if _, hasRouting := minimal["routing"]; hasRouting {
		t.Fatal("buildHotSwapOutboundConfig must not emit routing")
	}
	if _, hasDNS := minimal["dns"]; hasDNS {
		t.Fatal("buildHotSwapOutboundConfig must not emit dns")
	}
	if _, hasInbounds := minimal["inbounds"]; hasInbounds {
		t.Fatal("buildHotSwapOutboundConfig must not emit inbounds")
	}

	// 3. Routing-only changes (BlockAds, BlockQuic, BypassLAN, CustomRules, Domains, SplitMode) -> live router reload!
	for name, mutate := range map[string]func(*Request){
		"BlockAds":    func(r *Request) { r.Options.BlockAds = true },
		"BlockQuic":   func(r *Request) { r.Options.BlockQuic = true },
		"BypassLAN":   func(r *Request) { r.Options.BypassLAN = false },
		"CustomRules": func(r *Request) { r.Options.CustomRules = &CustomRulesSpec{Block: []string{"domain:ads.test"}} },
		"Domains":     func(r *Request) { r.Options.Domains = []string{"example.com"} },
		"SplitMode":   func(r *Request) { r.Options.SplitMode = "OnlySelected" },
		"KillSwitch":  func(r *Request) { r.Options.KillSwitch = true },
	} {
		next := cloneRequestForConnect(base)
		mutate(&next)
		plan := classifyLiveReload(&base, next, true, true, 100, 100, "Wi-Fi", "Wi-Fi", "connected", false)
		if plan.fullRestart || plan.updateOutbound || !plan.updateRouter || plan.updateDNS {
			t.Fatalf("%s should live-reload router only, got %+v", name, plan)
		}
	}

	// 4. DNS change -> live DNS + router reload, no outbound/worker restart.
	dnsReq := cloneRequestForConnect(base)
	dnsReq.Options.DNS = "https://9.9.9.9/dns-query"
	p = classifyLiveReload(&base, dnsReq, true, true, 100, 100, "Wi-Fi", "Wi-Fi", "connected", false)
	if p.fullRestart || p.updateOutbound || !p.updateDNS || !p.updateRouter || !p.flushDNS {
		t.Fatalf("DNS change plan mismatch: %+v", p)
	}

	// 5. TUN topology changes (MTU, IPv6 in TUN, OutboundAdapter, default route roam, updated geo DB on disk) -> fullRestart.
	mtuReq := cloneRequestForConnect(base)
	mtuReq.Options.MTU = 1400
	if !classifyLiveReload(&base, mtuReq, true, true, 100, 100, "Wi-Fi", "Wi-Fi", "connected", false).fullRestart {
		t.Fatal("MTU change in TUN mode must trigger fullRestart")
	}
	v6Req := cloneRequestForConnect(base)
	v6Req.Options.IPv6 = true
	if !classifyLiveReload(&base, v6Req, true, true, 100, 100, "Wi-Fi", "Wi-Fi", "connected", false).fullRestart {
		t.Fatal("IPv6 change in TUN mode must trigger fullRestart")
	}
	if !classifyLiveReload(&base, base, true, true, 100, 100, "Wi-Fi", "Ethernet", "connected", false).fullRestart {
		t.Fatal("resolved outbound adapter change in TUN mode must trigger fullRestart")
	}
	if !classifyLiveReload(&base, base, true, true, 100, 200, "Wi-Fi", "Wi-Fi", "connected", false).fullRestart {
		t.Fatal("updated geo DB timestamp on disk must trigger fullRestart when geo is active")
	}

	// 6. Proxy mode has no TUN adapter, so MTU and IPv6 hot-reload without restarting the worker.
	if classifyLiveReload(&base, v6Req, true, true, 100, 100, "", "", "connected", true).fullRestart {
		t.Fatal("IPv6 change in proxy mode must live-reload instead of fullRestart")
	}
	if classifyLiveReload(&base, mtuReq, true, true, 100, 100, "", "", "connected", true).fullRestart {
		t.Fatal("MTU change in proxy mode must live-reload instead of fullRestart")
	}
}

func TestGeoCategoriesCacheInvalidationAndNeedCheck(t *testing.T) {
	if optionsNeedGeoCategories(nil) {
		t.Fatal("nil options should not need geo categories")
	}
	plain := &Options{BypassRussia: true, BlockAds: false}
	if optionsNeedGeoCategories(plain) {
		t.Fatal("plain BypassRussia without BlockAds/custom geo/provider should not need category scan")
	}
	if !optionsNeedGeoCategories(&Options{BlockAds: true}) {
		t.Fatal("BlockAds must require geo categories")
	}
	if !optionsNeedGeoCategories(&Options{CustomRules: &CustomRulesSpec{Proxy: []string{"geosite:openai"}}}) {
		t.Fatal("custom geosite rule must require geo categories")
	}
	if optionsNeedGeoCategories(&Options{CustomRules: &CustomRulesSpec{Proxy: []string{"domain:example.com"}}}) {
		t.Fatal("plain domain custom rule should not require geo categories")
	}

	dir := fakeGeo(t)
	first := loadGeoCategories(dir)
	if !first.knows("geosite:category-ru") || !first.knows("geoip:ru") {
		t.Fatalf("expected fakeGeo categories to be loaded: %+v", first)
	}
	second := loadGeoCategories(dir)
	if !second.knows("geosite:category-ru") {
		t.Fatal("cached loadGeoCategories missing expected category")
	}
	// Corrupting/replacing geosite.dat changes size/mtime and must invalidate cache.
	if err := os.WriteFile(filepath.Join(dir, "geosite.dat"), []byte{}, 0o600); err != nil {
		t.Fatal(err)
	}
	third := loadGeoCategories(dir)
	if third.knows("geosite:category-ru") {
		t.Fatal("loadGeoCategories returned stale cached categories after geosite.dat changed")
	}
}

func TestBootstrapDNSCacheCoalescingAndHedgedFallback(t *testing.T) {
	resetBootstrapDNSCache()
	t.Cleanup(resetBootstrapDNSCache)

	deadAddr, deadClose := startFakeDNSServer(t, fakeDNSConfig{failAll: true})
	defer deadClose()

	var hits atomic.Int32
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	actual := ln.Addr().String()
	_ = ln.Close()
	// Start counting fake DNS server via standard helper + custom delayed proxy check.
	goodAddr, goodClose := startFakeDNSServer(t, fakeDNSConfig{
		aRecords: map[string][4]byte{
			"cached.example.test.": {203, 0, 113, 55},
			"hedge.example.test.":  {203, 0, 113, 88},
		},
	})
	defer goodClose()
	_ = actual

	orig := bootstrapDNSServers
	bootstrapDNSServers = []string{deadAddr, goodAddr}
	defer func() { bootstrapDNSServers = orig }()

	// Hedged fallback: primary is blackholed (failAll), secondary answers fast right after the 250ms hedge.
	start := time.Now()
	ip, err := resolveBootstrapHost(context.Background(), "hedge.example.test", false, true)
	elapsed := time.Since(start)
	if err != nil || ip != netip.MustParseAddr("203.0.113.88") {
		t.Fatalf("hedged DNS fallback failed: %v %v", ip, err)
	}
	if elapsed > 1200*time.Millisecond {
		t.Fatalf("hedged DNS fallback took too long (%v), expected fast hedge over dead primary", elapsed)
	}

	// Cache hit: replace bootstrapDNSServers with deadAddr only? Wait: cache key includes server list,
	// so keep same list and verify repeated lookup returns instantaneously without touching network.
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			got, e := resolveBootstrapHost(context.Background(), "cached.example.test", false, true)
			if e == nil && got == netip.MustParseAddr("203.0.113.55") {
				hits.Add(1)
			}
		}()
	}
	wg.Wait()
	if hits.Load() != 8 {
		t.Fatalf("expected all 8 coalesced lookups to succeed, got %d", hits.Load())
	}

	t0 := time.Now()
	got2, err := resolveBootstrapHost(context.Background(), "cached.example.test", false, true)
	if err != nil || got2 != netip.MustParseAddr("203.0.113.55") {
		t.Fatalf("cached lookup failed: %v %v", got2, err)
	}
	if d := time.Since(t0); d > 50*time.Millisecond {
		t.Fatalf("cached bootstrap DNS lookup took %v, expected <50ms", d)
	}
}

func TestRunProbesHighConcurrencyFailFastAndGrpcRewrite(t *testing.T) {
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer endpoint.Close()

	proxyPort, closeProxy := startLocalConnectProxy(t, false)
	defer closeProxy()

	// Find a closed local port for fail-fast refusal check.
	closedLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	closedPort := closedLn.Addr().(*net.TCPAddr).Port
	_ = closedLn.Close()

	targets := make([]ProbeTargetSpec, 0, 25)
	for i := 0; i < 24; i++ {
		targets = append(targets, httpTarget(fmt.Sprintf("ok-%d", i), proxyPort))
	}
	targets = append(targets, httpTarget("closed", closedPort))

	started := time.Now()
	results, err := runProbes(context.Background(), ProbeSpec{
		Targets:              targets,
		ProbeUrl:             endpoint.URL,
		TimeoutMillis:        3000,
		Concurrency:          48, // verifies cap raised beyond 16
		ResolveServerAddress: false,
	}, "")
	elapsed := time.Since(started)
	if err != nil {
		t.Fatalf("runProbes failed: %v", err)
	}
	if len(results) != 25 {
		t.Fatalf("expected 25 results, got %d", len(results))
	}
	for i := 0; i < 24; i++ {
		if results[i].Millis <= 0 {
			t.Fatalf("expected ok-%d to succeed, got %+v", i, results[i])
		}
	}
	if results[24].ID != "closed" || results[24].Millis != -1 {
		t.Fatalf("expected closed target to fail fast with -1, got %+v", results[24])
	}
	if elapsed > 2500*time.Millisecond {
		t.Fatalf("batch with fail-fast closed target took %v (should not wait full timeout or 2s backoff)", elapsed)
	}

	// Verify grpc -> yumi-grpc rewrite works cleanly on an Xray config.
	grpcDoc := []byte(`{"outbounds":[{"tag":"proxy-node","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.1","port":443,"users":[{"id":"11111111-2222-3333-4444-555555555555","encryption":"none"}]}]},"streamSettings":{"network":"grpc","grpcSettings":{"serviceName":"svc"}}}]}`)
	parsed, err := serial.LoadJSONConfig(bytes.NewReader(grpcDoc))
	if err != nil {
		t.Fatal(err)
	}
	if err := rewriteGrpcOutbounds(parsed); err != nil {
		t.Fatalf("rewriteGrpcOutbounds failed: %v", err)
	}
	inst, err := core.New(parsed)
	if err != nil {
		t.Fatalf("core.New rejected yumi-grpc outbound: %v", err)
	}
	_ = inst.Close()
}

func TestGroupOutboundStartsQuicklyWhenFirstMemberResponds(t *testing.T) {
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer endpoint.Close()

	fastPort, closeFast := startLocalConnectProxy(t, false)
	defer closeFast()
	hangPort, closeHang := startLocalConnectProxy(t, true)
	defer closeHang()

	firstOutbound := obj{
		"tag":      "proxy-node",
		"protocol": "http",
		"settings": obj{"servers": []any{obj{"address": "127.0.0.1", "port": float64(fastPort)}}},
	}
	doc := obj{
		"log":       obj{"loglevel": "none"},
		"outbounds": []obj{firstOutbound},
	}
	raw, _ := json.Marshal(doc)
	cfg, err := serial.LoadJSONConfig(bytes.NewReader(raw))
	if err != nil {
		t.Fatal(err)
	}
	instance, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}

	firstHandler, err := prepareLiveOutbound(instance, cfg)
	if err != nil {
		t.Fatal(err)
	}
	group := &OutboundGroup{
		Strategy:       "cost",
		MaxDelayMillis: 4000,
		Members: []map[string]any{
			firstOutbound,
			{
				"tag":      "hang",
				"protocol": "http",
				"settings": obj{"servers": []any{obj{"address": "127.0.0.1", "port": float64(hangPort)}}},
			},
		},
	}

	rawHandler, err := prepareGroupOutbound(instance, group, firstHandler)
	if err != nil {
		t.Fatal(err)
	}
	gHandler, ok := rawHandler.(*groupOutbound)
	if !ok {
		t.Fatalf("expected *groupOutbound, got %T", rawHandler)
	}
	gHandler.probeURL = endpoint.URL
	defer gHandler.Close()

	started := time.Now()
	if err := gHandler.Start(); err != nil {
		t.Fatal(err)
	}
	elapsed := time.Since(started)
	if elapsed > 1500*time.Millisecond {
		t.Fatalf("group Start() waited %v for hanging sibling instead of returning quickly after fast member responded", elapsed)
	}
	if sel, lat := gHandler.selected.Load(), gHandler.latency.Load(); sel != 0 || lat <= 0 {
		t.Fatalf("unexpected group selection after fast start: selected=%d latency=%d", sel, lat)
	}
}

func TestApplyWorkerControlTwoPhaseRollbackOnPartialFailure(t *testing.T) {
	portA := echoPort(t)
	buildDoc := func(hostIP string, routeDirect bool, includeRouter bool) []byte {
		doc := obj{
			"log": obj{"loglevel": "none"},
			"dns": obj{
				"hosts":   map[string]string{"rollback.yumi.test": hostIP},
				"servers": []string{"1.1.1.1"},
				"tag":     "dns-in",
			},
			"outbounds": []obj{
				{"tag": "proxy-node", "protocol": "freedom"},
				{"tag": "direct", "protocol": "freedom"},
			},
		}
		if includeRouter {
			target := "proxy-node"
			if routeDirect {
				target = "direct"
			}
			doc["routing"] = obj{"rules": []obj{{"type": "field", "port": strconv.Itoa(portA), "outboundTag": target}}}
		}
		raw, _ := json.Marshal(doc)
		return raw
	}

	cfg, err := serial.LoadJSONConfig(bytes.NewReader(buildDoc("203.0.113.10", false, true)))
	if err != nil {
		t.Fatal(err)
	}
	if err := installLiveFeatures(cfg); err != nil {
		t.Fatal(err)
	}
	instance, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	lr, ld := extractLiveFeatures(instance)
	if lr == nil || ld == nil {
		t.Fatal("expected liveRouter and liveDNS")
	}
	live, err := installLiveOutbound(instance)
	if err != nil {
		t.Fatal(err)
	}
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}

	// Open an active proxied connection to verify it is NOT interrupted on a failed reload.
	conn, err := core.Dial(context.Background(), instance, xnet.TCPDestination(xnet.LocalHostIP, xnet.Port(portA)))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()

	// Request UpdateOutbound + UpdateDNS (new IP 203.0.113.99) + UpdateRouter, but omit routing
	// config so router phase fails AFTER outbound and DNS have both been prepared & started.
	err = applyWorkerControl(instance, live, lr, ld, workerControl{
		Config:         buildDoc("203.0.113.99", true, false),
		UpdateOutbound: true,
		UpdateDNS:      true,
		UpdateRouter:   true,
	})
	if err == nil {
		t.Fatal("expected applyWorkerControl to fail when router config is missing")
	}

	// DNS must NOT have been mutated to 203.0.113.99.
	ips, _, err := ld.LookupIP("rollback.yumi.test", fdns.IPOption{IPv4Enable: true})
	if err != nil || len(ips) == 0 || ips[0].String() != "203.0.113.10" {
		t.Fatalf("DNS was partially mutated on failed reload: got %v err=%v, want 203.0.113.10", ips, err)
	}
	// Router must still route portA to proxy-node.
	route, err := lr.PickRoute(&testRoutingContext{port: xnet.Port(portA)})
	if err != nil || route.GetOutboundTag() != "proxy-node" {
		t.Fatalf("router was partially mutated on failed reload: got %v err=%v", route, err)
	}
	// Existing proxied connection must still be alive (outbound was aborted, not committed).
	_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := io.WriteString(conn, "still-alive"); err != nil {
		t.Fatalf("existing connection broke on rolled-back reload: %v", err)
	}
	buf := make([]byte, len("still-alive"))
	if _, err := io.ReadFull(conn, buf); err != nil || string(buf) != "still-alive" {
		t.Fatalf("existing connection echo failed after rolled-back reload: %q err=%v", string(buf), err)
	}
}

func TestSupervisorLiveReloadPromotesUpdateDNSOnDNSHostsChangeAndRejectsTimeoutCommit(t *testing.T) {
	resetBootstrapDNSCache()
	t.Cleanup(resetBootstrapDNSCache)

	srvAddr, stopDNS := startFakeDNSServer(t, fakeDNSConfig{
		aRecords: map[string][4]byte{
			"new.host.test.": {203, 0, 113, 77},
		},
	})
	defer stopDNS()
	origDNS := bootstrapDNSServers
	bootstrapDNSServers = []string{srvAddr}
	defer func() { bootstrapDNSServers = origDNS }()

	for _, proxyModeCase := range []bool{false, true} {
		modeName := "tun"
		if proxyModeCase {
			modeName = "proxy"
		}
		t.Run(modeName, func(t *testing.T) {
			inR, inW := io.Pipe()
			defer inR.Close()
			defer inW.Close()

			frames := make(chan map[string]any, 8)
			go func() {
				dec := json.NewDecoder(inR)
				for {
					var msg map[string]any
					if err := dec.Decode(&msg); err != nil {
						return
					}
					frames <- msg
				}
			}()

			baseReq := fixture()
			baseReq.NodeID = "srv-ip-1"
			baseReq.Options.BypassRussia = false
			baseReq.Options.DNS = "1.1.1.1"
			baseReq.Options.ResolveServerAddress = boolPtr(true)
			baseReq.Outbound = obj{
				"protocol": "vless",
				"settings": obj{"vnext": []any{obj{"address": "198.51.100.1", "port": float64(443), "users": []any{obj{"id": "11111111-2222-3333-4444-555555555555", "encryption": "none"}}}}},
			}
			baseCopy := cloneRequestForConnect(baseReq)

			s := newSupervisor()
			s.proxyMode = proxyModeCase
			s.resolveDefaultOutbound = func(string) (string, error) { return "Wi-Fi", nil }
			s.swapAckTimeout = 80 * time.Millisecond
			// Construct a non-nil dummy *exec.Cmd to activate the live-reload path without spawning a real child.
			s.child = dummyLiveCmd()
			s.stdin = inW
			s.done = make(chan struct{})
			s.generation = 1
			s.outboundName = "Wi-Fi"
			if proxyModeCase {
				s.httpPort = 18080
				s.socksPort = 18081
				s.proxyAddr = "127.0.0.1:18080"
				s.socksAddr = "127.0.0.1:18081"
				s.proxyActive = true
				s.proxyBypassLAN = baseReq.Options.BypassLAN
			}
			s.options = baseCopy.Options
			s.lastRequest = &baseCopy
			s.status = Status{Version: 1, State: "connected", NodeID: baseReq.NodeID, ConnectedAt: 100, ProbePort: 19090, ProbeUser: "u", ProbePassword: "p"}

			ackFrame := func(frame map[string]any, nodeID string) {
				seq := uint64(frame["seq"].(float64))
				s.recordWorkerStatus(1, Status{Version: 1, State: "connected", NodeID: nodeID, ConnectedAt: 100, ProbePort: 19090, ProbeUser: "u", ProbePassword: "p", AckSeq: seq})
			}

			// 1. Pure IP server swap (dnsHosts unchanged: nil -> nil) stays on fast outbounds-only path.
			ipSwap := cloneRequestForConnect(baseReq)
			ipSwap.NodeID = "srv-ip-2"
			ipSwap.Outbound = obj{
				"protocol": "vless",
				"settings": obj{"vnext": []any{obj{"address": "198.51.100.2", "port": float64(443), "users": []any{obj{"id": "11111111-2222-3333-4444-555555555555", "encryption": "none"}}}}},
			}
			errCh := make(chan error, 1)
			go func() { errCh <- s.connect(ipSwap) }()
			frame1 := <-frames
			if frame1["updateOutbound"] != true || frame1["updateDns"] == true {
				t.Fatalf("pure IP swap unexpectedly triggered DNS update: %+v", frame1)
			}
			cfg1 := frame1["config"].(map[string]any)
			if _, hasDNS := cfg1["dns"]; hasDNS {
				t.Fatal("pure IP swap must keep minimal outbounds-only config without dns")
			}
			ackFrame(frame1, ipSwap.NodeID)
			if err := <-errCh; err != nil {
				t.Fatalf("pure IP swap failed: %v", err)
			}

			// 2. Swap to domain server whose host resolves into dnsHosts promotes updateDns + flushDns.
			domSwap := cloneRequestForConnect(baseReq)
			domSwap.NodeID = "srv-dom-3"
			domSwap.Outbound = obj{
				"protocol": "vless",
				"settings": obj{"vnext": []any{obj{"address": "new.host.test", "port": float64(443), "users": []any{obj{"id": "11111111-2222-3333-4444-555555555555", "encryption": "none"}}}}},
			}
			go func() { errCh <- s.connect(domSwap) }()
			frame2 := <-frames
			if frame2["updateOutbound"] != true || frame2["updateDns"] != true || frame2["flushDns"] != true {
				t.Fatalf("domain swap changing dnsHosts must promote updateDns+flushDns, got %+v", frame2)
			}
			cfg2 := frame2["config"].(map[string]any)
			dnsHosts2 := cfg2["dns"].(map[string]any)["hosts"].(map[string]any)
			if dnsHosts2["new.host.test"] != "203.0.113.77" {
				t.Fatalf("expected updated dns.hosts in live reload config, got %+v", dnsHosts2)
			}
			ackFrame(frame2, domSwap.NodeID)
			if err := <-errCh; err != nil {
				t.Fatalf("domain swap failed: %v", err)
			}
			s.mu.Lock()
			gotHost := s.dnsHosts["new.host.test"]
			s.mu.Unlock()
			if gotHost != "203.0.113.77" {
				t.Fatalf("supervisor did not record acked dnsHosts: %q", gotHost)
			}

			// 3. Toggling ResolveServerAddress true -> false clears dnsHosts and promotes updateDns.
			noResolve := cloneRequestForConnect(domSwap)
			noResolve.Options.ResolveServerAddress = boolPtr(false)
			go func() { errCh <- s.connect(noResolve) }()
			frame3 := <-frames
			if frame3["updateDns"] != true || frame3["flushDns"] != true {
				t.Fatalf("disabling ResolveServerAddress must promote updateDns+flushDns, got %+v", frame3)
			}
			ackFrame(frame3, noResolve.NodeID)
			if err := <-errCh; err != nil {
				t.Fatalf("disabling ResolveServerAddress failed: %v", err)
			}
			s.mu.Lock()
			remainingHosts := len(s.dnsHosts)
			s.mu.Unlock()
			if remainingHosts != 0 {
				t.Fatalf("expected empty supervisor dnsHosts after disabling ResolveServerAddress, got %d", remainingHosts)
			}

			// 4. Unacknowledged timeout must return hot_swap_timeout and NEVER commit s.options/s.lastRequest!
			timeoutReq := cloneRequestForConnect(noResolve)
			timeoutReq.Options.BlockAds = true
			go func() { errCh <- s.connect(timeoutReq) }()
			<-frames // consume frame without acking!
			err := <-errCh
			if err == nil || err.Error() != "hot_swap_timeout" {
				t.Fatalf("expected hot_swap_timeout on unacked swap, got %v", err)
			}
			s.mu.Lock()
			committedBlockAds := s.options.BlockAds
			committedLastBlockAds := s.lastRequest.Options.BlockAds
			s.mu.Unlock()
			if committedBlockAds || committedLastBlockAds {
				t.Fatal("supervisor committed unacknowledged options on waitForSwapAck timeout")
			}
		})
	}
}

func boolPtr(v bool) *bool { return &v }

func dummyLiveCmd() *exec.Cmd { return &exec.Cmd{} }

// tunLikeTCPConn mimics gVisor's *gonet.TCPConn: implements net.Conn and CloseWrite() error,
// does NOT implement syscall.Conn (so xray-core's buf.NewWriter returns *buf.SequentialWriter),
// and tracks half-close write shutdown independently of the read side.
type tunLikeTCPConn struct {
	r               *io.PipeReader
	w               *io.PipeWriter
	closeWriteCount atomic.Int32
}

func newTunLikeTCPPair() (tunSide *tunLikeTCPConn, appSide *tunLikeTCPConn) {
	r1, w1 := io.Pipe()
	r2, w2 := io.Pipe()
	return &tunLikeTCPConn{r: r1, w: w2}, &tunLikeTCPConn{r: r2, w: w1}
}

func (c *tunLikeTCPConn) Read(p []byte) (int, error)         { return c.r.Read(p) }
func (c *tunLikeTCPConn) Write(p []byte) (int, error)        { return c.w.Write(p) }
func (c *tunLikeTCPConn) CloseWrite() error                  { c.closeWriteCount.Add(1); return c.w.Close() }
func (c *tunLikeTCPConn) Close() error                       { _ = c.w.Close(); return c.r.Close() }
func (c *tunLikeTCPConn) LocalAddr() net.Addr                { return &net.TCPAddr{IP: net.IPv4(172, 31, 255, 1), Port: 48010} }
func (c *tunLikeTCPConn) RemoteAddr() net.Addr               { return &net.TCPAddr{IP: net.IPv4(172, 31, 255, 2), Port: 50000} }
func (c *tunLikeTCPConn) SetDeadline(time.Time) error        { return nil }
func (c *tunLikeTCPConn) SetReadDeadline(time.Time) error    { return nil }
func (c *tunLikeTCPConn) SetWriteDeadline(time.Time) error   { return nil }

type recordingDispatcher struct {
	frouting.Dispatcher
	lastLink *transport.Link
}

func (d *recordingDispatcher) DispatchLink(_ context.Context, _ xnet.Destination, link *transport.Link) error {
	d.lastLink = link
	return nil
}

func TestCloseWriteDispatcherPropagatesTCPFINWithoutWaitingForUplinkOnly(t *testing.T) {
	// Unit check: TCP wraps *buf.SequentialWriter (including *stat.CounterConnection) idempotently,
	// while UDP is never wrapped.
	tunSide, appSide := newTunLikeTCPPair()
	defer tunSide.Close()
	defer appSide.Close()
	counted := &stat.CounterConnection{Connection: tunSide}
	seqWriter := buf.NewWriter(counted)
	if _, ok := seqWriter.(*buf.SequentialWriter); !ok {
		t.Fatalf("expected *buf.SequentialWriter for non-syscall.Conn TCP conn, got %T", seqWriter)
	}
	rec := &recordingDispatcher{}
	disp := &closeWriteDispatcher{inner: rec}

	udpLink := &transport.Link{Writer: seqWriter}
	if err := disp.DispatchLink(context.Background(), xnet.UDPDestination(xnet.LocalHostIP, 53), udpLink); err != nil {
		t.Fatal(err)
	}
	if _, closable := rec.lastLink.Writer.(common.Closable); closable {
		t.Fatal("UDP link.Writer must not be wrapped with CloseWrite")
	}

	tcpLink := &transport.Link{Writer: seqWriter}
	if err := disp.DispatchLink(context.Background(), xnet.TCPDestination(xnet.LocalHostIP, 48010), tcpLink); err != nil {
		t.Fatal(err)
	}
	if _, closable := rec.lastLink.Writer.(common.Closable); !closable {
		t.Fatal("TCP link.Writer was not wrapped as common.Closable")
	}
	if err := common.Close(rec.lastLink.Writer); err != nil {
		t.Fatal(err)
	}
	if err := common.Close(rec.lastLink.Writer); err != nil {
		t.Fatal(err)
	}
	if got := tunSide.closeWriteCount.Load(); got != 1 {
		t.Fatalf("expected CloseWrite called once idempotently, got %d", got)
	}

	// E2E check through a real Xray core.Instance with uplinkOnly=5s.
	doc := obj{
		"log": obj{"loglevel": "none"},
		"policy": obj{
			"levels": obj{"0": obj{"connIdle": 60, "uplinkOnly": 5, "downlinkOnly": 5}},
		},
		"outbounds": []obj{
			{"tag": "direct", "protocol": "freedom"},
		},
		"routing": obj{
			"rules": []obj{{"type": "field", "network": "tcp,udp", "outboundTag": "direct"}},
		},
	}
	rawDoc, _ := json.Marshal(doc)
	cfg, err := serial.LoadJSONConfig(bytes.NewReader(rawDoc))
	if err != nil {
		t.Fatal(err)
	}
	if err := installLiveFeatures(cfg); err != nil {
		t.Fatal(err)
	}
	instance, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}
	realDisp := instance.GetFeature(frouting.DispatcherType()).(frouting.Dispatcher)

	t.Run("server close sends immediate FIN without waiting for uplinkOnly", func(t *testing.T) {
		ln, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer ln.Close()
		const wantResp = "RTSP/1.0 200 OK\r\nCSeq: 1\r\n\r\n"
		go func() {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			defer conn.Close()
			tmp := make([]byte, 64)
			_, _ = conn.Read(tmp)
			_, _ = io.WriteString(conn, wantResp)
		}()

		port := ln.Addr().(*net.TCPAddr).Port
		tunConn, clientConn := newTunLikeTCPPair()
		defer clientConn.Close()
		countedConn := &stat.CounterConnection{Connection: tunConn}

		dispatchDone := make(chan error, 1)
		go func() {
			defer tunConn.Close()
			link := &transport.Link{
				Reader: &buf.TimeoutWrapperReader{Reader: buf.NewReader(countedConn)},
				Writer: buf.NewWriter(countedConn),
			}
			dispatchDone <- realDisp.DispatchLink(context.Background(), xnet.TCPDestination(xnet.LocalHostIP, xnet.Port(port)), link)
		}()

		start := time.Now()
		if _, err := io.WriteString(clientConn, "OPTIONS rtsp://127.0.0.1:48010 RTSP/1.0\r\n\r\n"); err != nil {
			t.Fatal(err)
		}
		// Client does NOT close its write side yet (matching Moonlight/Artemis RTSP behavior).
		resp, err := io.ReadAll(clientConn)
		elapsed := time.Since(start)
		if err != nil {
			t.Fatalf("client ReadAll failed: %v", err)
		}
		if string(resp) != wantResp {
			t.Fatalf("got %q, want %q", string(resp), wantResp)
		}
		if elapsed >= 2*time.Second {
			t.Fatalf("FIN stalled waiting for uplinkOnly=5s (elapsed=%v)", elapsed)
		}
		_ = clientConn.Close()
		select {
		case <-dispatchDone:
		case <-time.After(2 * time.Second):
			t.Fatal("DispatchLink did not finish after client closed")
		}
	})

	t.Run("genuine half-close preserves client uplink after server FIN", func(t *testing.T) {
		ln, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer ln.Close()
		serverRead := make(chan string, 1)
		go func() {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			defer conn.Close()
			tcpConn := conn.(*net.TCPConn)
			_, _ = io.WriteString(tcpConn, "hello-half-close")
			_ = tcpConn.CloseWrite()
			rest, _ := io.ReadAll(tcpConn)
			serverRead <- string(rest)
		}()

		port := ln.Addr().(*net.TCPAddr).Port
		tunConn, clientConn := newTunLikeTCPPair()
		defer clientConn.Close()
		dispatchDone := make(chan error, 1)
		go func() {
			defer tunConn.Close()
			link := &transport.Link{
				Reader: &buf.TimeoutWrapperReader{Reader: buf.NewReader(tunConn)},
				Writer: buf.NewWriter(tunConn),
			}
			dispatchDone <- realDisp.DispatchLink(context.Background(), xnet.TCPDestination(xnet.LocalHostIP, xnet.Port(port)), link)
		}()

		start := time.Now()
		got, err := io.ReadAll(clientConn)
		elapsed := time.Since(start)
		if err != nil || string(got) != "hello-half-close" || elapsed >= 2*time.Second {
			t.Fatalf("half-close read failed: got=%q err=%v elapsed=%v", string(got), err, elapsed)
		}
		// Write uplink data AFTER receiving server FIN, then close.
		if _, err := io.WriteString(clientConn, "client-after-fin"); err != nil {
			t.Fatalf("client write after server FIN failed: %v", err)
		}
		_ = clientConn.CloseWrite()
		select {
		case uploaded := <-serverRead:
			if uploaded != "client-after-fin" {
				t.Fatalf("server received %q, want %q", uploaded, "client-after-fin")
			}
		case <-time.After(2 * time.Second):
			t.Fatal("server did not receive uplink bytes after half-close")
		}
		_ = clientConn.Close()
		select {
		case <-dispatchDone:
		case <-time.After(2 * time.Second):
			t.Fatal("DispatchLink did not finish after half-close completion")
		}
	})
}

func TestProbeSystemDialerUDPBindsIPv4Interface(t *testing.T) {
	ifaceName, err := outboundInterface("")
	if err != nil || ifaceName == "" {
		t.Skipf("no active default outbound interface available (%v)", err)
	}
	iface, err := net.InterfaceByName(ifaceName)
	if err != nil {
		t.Skipf("cannot resolve interface %q: %v", ifaceName, err)
	}

	// Regression: on Windows Go's net.ListenPacket("udp", "0.0.0.0:0") creates a dual-stack
	// socket and passes network="udp6" to Control; yumiDesktopSystemDialer must use explicit
	// "udp4" and bindBootstrapSocket must inspect address so IPv4 UDP probes (Hysteria2/TUIC)
	// bound to an outbound interface never fail with WSAEINVAL.
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	ps := newProbeCallState(ctx, cancel)
	defer ps.closeAll()
	pctx := withProbeCallState(ctx, ps)

	dialer := &yumiDesktopSystemDialer{base: &internet.DefaultSystemDialer{}}
	dest := xnet.UDPDestination(xnet.ParseAddress("198.51.100.1"), xnet.Port(443))
	conn, err := dialer.Dial(pctx, nil, dest, &internet.SocketConfig{Interface: ifaceName})
	if err != nil {
		t.Fatalf("UDP probe dial with Interface=%q failed: %v", ifaceName, err)
	}
	defer conn.Close()
	if _, ok := conn.(*internet.PacketConnWrapper); !ok {
		t.Fatalf("expected *internet.PacketConnWrapper, got %T", conn)
	}

	// Also verify bindBootstrapSocket directly when invoked through dual-stack ListenPacket("udp", "0.0.0.0:0").
	lc := net.ListenConfig{
		Control: func(network, address string, c syscall.RawConn) error {
			var bindErr error
			if err := c.Control(func(fd uintptr) {
				bindErr = bindBootstrapSocket(fd, network, address, iface)
			}); err != nil {
				return err
			}
			return bindErr
		},
	}
	pc, err := lc.ListenPacket(ctx, "udp", "0.0.0.0:0")
	if err != nil {
		t.Fatalf("dual-stack ListenPacket with bindBootstrapSocket failed on %q: %v", ifaceName, err)
	}
	_ = pc.Close()
}
