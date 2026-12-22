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
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	xrouter "github.com/xtls/xray-core/app/router"
	"github.com/xtls/xray-core/common/geodata"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/core"
	xoutbound "github.com/xtls/xray-core/features/outbound"
	frouting "github.com/xtls/xray-core/features/routing"
	"github.com/xtls/xray-core/infra/conf/serial"
	"google.golang.org/protobuf/proto"
)

func TestFragmentValidationAndInjection(t *testing.T) {
	for _, bad := range []FragmentSpec{
		{Packets: "invalid", Length: "10-20", Interval: "2-5"},
		{Packets: "tlshello", Length: "30-10", Interval: "2-5"},
		{Packets: "tlshello", Length: "10-20", Interval: "0-5"},
		{Packets: "1-3", Length: "10-20", Interval: "2-5", MaxSplit: "0"},
	} {
		if err := validateFragmentSpec(bad); err == nil {
			t.Fatalf("expected error for bad fragment spec %+v", bad)
		}
	}

	req := fixture()
	req.Outbound["streamSettings"] = obj{"network": "tcp", "security": "tls", "tlsSettings": obj{"serverName": "edge.example.com"}}
	req.Fragment = &FragmentSpec{Packets: "tlshello", Length: "20-50", Interval: "2-5", MaxSplit: "8"}
	raw, _ := json.Marshal(req)
	decoded, err := decodeRequest(raw)
	if err != nil {
		t.Fatalf("decode valid fragment request: %v", err)
	}

	// Client-supplied sockopt must still be refused across privilege boundary.
	clientSockopt := cloneJSONMap(req.Outbound)
	clientSockopt["streamSettings"].(obj)["sockopt"] = obj{"dialerProxy": "frag"}
	reqBad := fixture()
	reqBad.Outbound = clientSockopt
	rawBad, _ := json.Marshal(reqBad)
	if _, err := decodeRequest(rawBad); err == nil {
		t.Fatal("decodeRequest accepted client sockopt")
	}

	cats := geoCategories{}
	doc := buildConfigWithGeo(decoded, 19090, "u", "p", false, false, cats, "")
	parse(t, doc)

	outbounds := doc["outbounds"].([]obj)
	expectedTag := fragmentTag(*req.Fragment)
	foundProxyDialer := false
	foundFragOutbound := false
	for _, ob := range outbounds {
		if ob["tag"] == "proxy-node" {
			if ss, ok := ob["streamSettings"].(obj); ok {
				if so, ok := ss["sockopt"].(obj); ok && so["dialerProxy"] == expectedTag {
					foundProxyDialer = true
				}
			}
		}
		if ob["tag"] == expectedTag && ob["protocol"] == "freedom" {
			if settings, ok := ob["settings"].(obj); ok && settings["fragment"] != nil {
				foundFragOutbound = true
			}
		}
	}
	if !foundProxyDialer || !foundFragOutbound {
		t.Fatalf("fragment outbound or dialerProxy not injected (dialer=%v frag=%v)", foundProxyDialer, foundFragOutbound)
	}
}

func TestLiveFragmentHotSwap(t *testing.T) {
	member1 := obj{
		"tag":      "proxy-m1",
		"protocol": "socks",
		"settings": obj{"servers": []obj{{"address": "127.0.0.1", "port": 1080}}},
	}
	member2 := obj{
		"tag":            "proxy-m2",
		"protocol":       "vless",
		"settings":       obj{"vnext": []obj{{"address": "198.51.100.2", "port": 443, "users": []obj{{"id": "11111111-2222-3333-4444-555555555555", "encryption": "none"}}}}},
		"streamSettings": obj{"network": "tcp", "security": "tls", "tlsSettings": obj{"serverName": "cdn.example.com"}},
	}
	data, _ := json.Marshal(obj{
		"log":       obj{"loglevel": "none"},
		"outbounds": []obj{cloneJSONMap(member1)},
	})
	cfg, err := serial.LoadJSONConfig(bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	cfg.Outbound[0].Tag = "proxy-node"
	instance, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}
	firstHandler := instance.GetFeature(xoutbound.ManagerType()).(xoutbound.Manager).GetHandler("proxy-node")
	spec := &OutboundGroup{
		Members:  []map[string]any{member1, member2},
		Strategy: "cost",
		MemberFragments: map[string]FragmentSpec{
			"proxy-m2": {Packets: "1-3", Length: "10-20", Interval: "2-5"},
		},
	}
	grouped, err := prepareGroupOutbound(instance, spec, firstHandler)
	if err != nil {
		t.Fatalf("prepareGroupOutbound failed with fragment: %v", err)
	}
	_ = grouped.Close()
	fragTag := fragmentTag(spec.MemberFragments["proxy-m2"])
	if h := instance.GetFeature(xoutbound.ManagerType()).(xoutbound.Manager).GetHandler(fragTag); h == nil {
		t.Fatalf("expected live fragment outbound %s to be registered", fragTag)
	}
}

func TestDoHValidationAndPreserveServerName(t *testing.T) {
	if err := validateDoHURL("https://1.1.1.1/dns-query"); err != nil {
		t.Fatalf("valid DoH URL rejected: %v", err)
	}
	for _, bad := range []string{"", "http://1.1.1.1/dns-query", "https://localhost/dns-query", "https://127.0.0.1/dns-query", "https://[::1]/dns-query", "https://fakedns/dns-query"} {
		if err := validateDoHURL(bad); err == nil {
			t.Fatalf("bad DoH URL accepted: %q", bad)
		}
	}

	wsOut := obj{"streamSettings": obj{"network": "ws", "security": "tls"}}
	preserveServerName(wsOut, "origin.example.com")
	wsSS := wsOut["streamSettings"].(obj)
	if wsSS["tlsSettings"].(obj)["serverName"] != "origin.example.com" {
		t.Fatal("WS TLS SNI not preserved")
	}
	if wsSS["wsSettings"].(obj)["headers"].(obj)["Host"] != "origin.example.com" {
		t.Fatal("WS Host header not preserved")
	}

	grpcOut := obj{"streamSettings": obj{"network": "grpc", "security": "reality", "grpcSettings": obj{"serviceName": "svc"}}}
	preserveServerName(grpcOut, "grpc.example.com")
	gSS := grpcOut["streamSettings"].(obj)
	if gSS["realitySettings"].(obj)["serverName"] != "grpc.example.com" {
		t.Fatal("gRPC REALITY SNI not preserved")
	}
}

func TestCustomAndProviderRoutingWithQuicAdsAndHijackDNS(t *testing.T) {
	geoDir := t.TempDir()
	sites, err := proto.Marshal(&geodata.GeoSiteList{Entry: []*geodata.GeoSite{
		{Code: "CATEGORY-RU", Domain: []*geodata.Domain{{Type: geodata.Domain_Domain, Value: "ru"}}},
		{Code: "CATEGORY-ADS-ALL", Domain: []*geodata.Domain{{Type: geodata.Domain_Domain, Value: "ads.example"}}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	ips, err := proto.Marshal(&geodata.GeoIPList{Entry: []*geodata.GeoIP{{Code: "RU", Cidr: []*geodata.CIDR{{Ip: []byte{5, 8, 0, 0}, Prefix: 16}}}}})
	if err != nil {
		t.Fatal(err)
	}
	if os.WriteFile(filepath.Join(geoDir, "geosite.dat"), sites, 0o644) != nil || os.WriteFile(filepath.Join(geoDir, "geoip.dat"), ips, 0o644) != nil {
		t.Fatal("write")
	}
	t.Setenv("XRAY_LOCATION_ASSET", geoDir)
	cats := loadGeoCategories(geoDir)

	req := fixture()
	hijackFalse := false
	req.Options.DirectDNS = "9.9.9.9"
	req.Options.HijackDNS = &hijackFalse
	req.Options.BlockQuic = true
	req.Options.BlockAds = true
	req.Options.CustomRules = &CustomRulesSpec{
		Proxy:  []string{"domain:proxy.example"},
		Direct: []string{"192.0.2.0/24"},
		Block:  []string{"domain:blocked.example"},
	}
	req.Options.ProviderProfile = &ProviderProfileSpec{
		Rules: []ProviderRuleSpec{
			{Match: map[string]any{"domain": []any{"geosite:category-ru", "geosite:unknown-category"}}, Target: "direct"},
			{Match: map[string]any{"domain": []any{"geosite:unknown-only"}}, Target: "block"},
		},
		DNS: &ProviderDnsSpec{
			Servers:       []any{"8.8.8.8", "https://1.1.1.1/dns-query"},
			QueryStrategy: "UseIPv4",
		},
	}

	doc := buildConfigWithGeo(req, 19090, "u", "p", true, true, cats, "")
	parse(t, doc)

	encodedBytes, _ := json.Marshal(doc)
	encoded := string(encodedBytes)
	if strings.Contains(encoded, "geosite:unknown-category") || strings.Contains(encoded, "geosite:unknown-only") {
		t.Fatal("unknown geosite category leaked into xray config")
	}
	if !strings.Contains(encoded, "domain:proxy.example") || !strings.Contains(encoded, "domain:blocked.example") {
		t.Fatal("custom rules missing from config")
	}
	if !strings.Contains(encoded, "geosite:category-ads-all") {
		t.Fatal("blockAds rule missing from config when category exists")
	}
	if !strings.Contains(encoded, `"enableParallelQuery":true`) {
		t.Fatal("provider DNS missing enableParallelQuery")
	}
	inbounds := doc["inbounds"].([]obj)
	for _, inb := range inbounds {
		if inb["tag"] == "dns-in" {
			t.Fatal("dns-in port 53 hijack should be omitted when HijackDNS=false")
		}
	}

	noAdsDir := fakeGeo(t)
	t.Setenv("XRAY_LOCATION_ASSET", noAdsDir)
	noAdsDoc := buildConfigWithGeo(req, 19090, "u", "p", true, true, loadGeoCategories(noAdsDir), "")
	parse(t, noAdsDoc)
	noAdsBytes, _ := json.Marshal(noAdsDoc)
	if strings.Contains(string(noAdsBytes), "geosite:category-ads-all") {
		t.Fatal("blockAds rule emitted when category-ads-all is missing from geosite.dat")
	}
}

func TestProbeValidationAndRunProbes(t *testing.T) {
	if err := validateProbeSpec(nil); err == nil {
		t.Fatal("nil ProbeSpec accepted")
	}
	if err := validateProbeSpec(&ProbeSpec{Targets: []ProbeTargetSpec{{ID: "t1", Outbound: obj{"protocol": "vless", "streamSettings": obj{"sockopt": obj{"mark": 1}}}}}, ProbeUrl: "https://cp.cloudflare.com/generate_204"}); err == nil {
		t.Fatal("ProbeSpec with client sockopt accepted")
	}

	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer endpoint.Close()

	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "CONNECT" {
			w.WriteHeader(405)
			return
		}
		remote, err := net.DialTimeout("tcp", r.Host, time.Second)
		if err != nil {
			w.WriteHeader(502)
			return
		}
		client, buf, err := w.(http.Hijacker).Hijack()
		if err != nil {
			remote.Close()
			return
		}
		defer client.Close()
		defer remote.Close()
		_, _ = buf.WriteString("HTTP/1.1 200 Connection established\r\n\r\n")
		_ = buf.Flush()
		go func() { _, _ = io.Copy(remote, buf); _ = remote.Close() }()
		_, _ = io.Copy(client, remote)
	}))
	defer proxy.Close()

	_, portStr, _ := net.SplitHostPort(proxy.Listener.Addr().String())
	port, _ := strconv.Atoi(portStr)
	spec := ProbeSpec{
		Targets: []ProbeTargetSpec{
			{
				ID: "ok-node",
				Outbound: obj{
					"protocol": "http",
					"settings": obj{"servers": []any{obj{"address": "127.0.0.1", "port": float64(port)}}},
				},
			},
		},
		ProbeUrl:             endpoint.URL,
		TimeoutMillis:        3000,
		Concurrency:          2,
		ResolveServerAddress: false,
	}

	results, err := runProbes(context.Background(), spec, "")
	if err != nil {
		t.Fatalf("runProbes failed: %v", err)
	}
	if len(results) != 1 || results[0].ID != "ok-node" || results[0].Millis <= 0 {
		t.Fatalf("unexpected probe results: %+v", results)
	}
}

func TestReadTailFromFileAndSupervisorLogsIPC(t *testing.T) {
	f, err := os.CreateTemp(t.TempDir(), "journal-*.log")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	_, _ = f.WriteString("line-one-dropped\nline-two-kept\nline-three-kept\n")
	tail := readTailFromFile(f, int64(len("ed\nline-two-kept\nline-three-kept\n")))
	if tail != "line-two-kept\nline-three-kept\n" {
		t.Fatalf("unexpected truncated tail: %q", tail)
	}

	s := &supervisor{status: Status{Version: 1, State: "disconnected"}}
	reply := s.handle(Request{Version: 1, Command: "logs"})
	if reply.Error != "" || reply.State != "disconnected" {
		t.Fatalf("unexpected logs IPC reply: %+v", reply)
	}
}

type routeProbeCtx struct {
	testRoutingContext
	domain   string
	ips      []xnet.IP
	protocol string
}

func (c *routeProbeCtx) GetTargetDomain() string { return c.domain }
func (c *routeProbeCtx) GetTargetIPs() []xnet.IP { return c.ips }
func (c *routeProbeCtx) GetProtocol() string     { return c.protocol }

func TestProviderRoutingDoesNotBreakSplitTunneling(t *testing.T) {
	geoDir := t.TempDir()
	sites, err := proto.Marshal(&geodata.GeoSiteList{Entry: []*geodata.GeoSite{
		{Code: "CATEGORY-RU", Domain: []*geodata.Domain{
			{Type: geodata.Domain_Domain, Value: "ru"},
			{Type: geodata.Domain_Domain, Value: "2ip.ru"},
		}},
		{Code: "CATEGORY-ADS-ALL", Domain: []*geodata.Domain{{Type: geodata.Domain_Domain, Value: "ads.example"}}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	ips, err := proto.Marshal(&geodata.GeoIPList{Entry: []*geodata.GeoIP{
		{Code: "RU", Cidr: []*geodata.CIDR{{Ip: []byte{5, 8, 0, 0}, Prefix: 16}}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	if os.WriteFile(filepath.Join(geoDir, "geosite.dat"), sites, 0o644) != nil || os.WriteFile(filepath.Join(geoDir, "geoip.dat"), ips, 0o644) != nil {
		t.Fatal("write geo")
	}
	t.Setenv("XRAY_LOCATION_ASSET", geoDir)
	cats := loadGeoCategories(geoDir)

	provider := &ProviderProfileSpec{
		Rules: []ProviderRuleSpec{
			{Match: map[string]any{"domain": []any{"domain:2ip.ru"}}, Target: "proxy"},
			{Match: map[string]any{"ip": []any{"10.0.0.0/8"}}, Target: "direct"},
			{Match: map[string]any{"protocol": []any{"quic"}}, Target: "block"},
			{Match: map[string]any{"protocol": []any{"bittorrent"}}, Target: "direct"},
			{Match: map[string]any{"domain": []any{"max.ru", "geosite:category-ru"}}, Target: "direct"},
			{Match: map[string]any{"network": "tcp,udp"}, Target: "proxy"},
			{Match: map[string]any{"port": "0-65535"}, Target: "proxy"},
			{Match: map[string]any{"ip": []any{"0.0.0.0/0", "::/0"}}, Target: "proxy"},
		},
	}

	buildRouter := func(doc obj) *xrouter.Router {
		t.Helper()
		stripped := cloneJSONMap(doc)
		stripped["inbounds"] = []obj{}
		raw, err := json.Marshal(stripped)
		if err != nil {
			t.Fatal(err)
		}
		cfg, err := serial.LoadJSONConfig(bytes.NewReader(raw))
		if err != nil {
			t.Fatalf("LoadJSONConfig failed: %v", err)
		}
		rCfg, _, err := extractRouterAndDNSConfigs(cfg)
		if err != nil || rCfg == nil {
			t.Fatalf("extractRouterAndDNSConfigs failed: %v", err)
		}
		rt := new(xrouter.Router)
		if err := rt.Init(context.Background(), rCfg, nil, nil, nil); err != nil {
			t.Fatalf("router Init failed: %v", err)
		}
		return rt
	}
	pick := func(rt *xrouter.Router, ctx frouting.Context) string {
		t.Helper()
		route, err := rt.PickRoute(ctx)
		if err != nil {
			t.Fatalf("PickRoute failed: %v", err)
		}
		return route.GetOutboundTag()
	}

	// 1. OnlySelected with selected apps: provider catch-all is dropped, provider proxy/block rules
	// are scoped to selected apps only, and unselected processes fall through to direct.
	reqOnly := fixture()
	reqOnly.Options.SplitMode = "OnlySelected"
	reqOnly.Options.Applications = []string{"chrome.exe", "Masaki.exe"}
	reqOnly.Options.BlockAds = true
	reqOnly.Options.ProviderProfile = provider
	docOnly := buildConfigWithGeoForOS("windows", reqOnly, 19090, "u", "p", true, true, cats, "")
	parse(t, docOnly)
	rulesOnly := docOnly["routing"].(obj)["rules"].([]obj)

	catchAllCount := 0
	found2ipScoped := false
	foundQuicScoped := false
	for _, r := range rulesOnly {
		if r["network"] == "tcp,udp" && r["domain"] == nil && r["ip"] == nil && r["process"] == nil && r["protocol"] == nil && r["port"] == nil {
			catchAllCount++
		}
		if d, ok := r["domain"].([]string); ok && slices.Contains(d, "domain:2ip.ru") {
			procs, _ := r["process"].([]string)
			if outbound(r) == "proxy-node" && slices.Contains(procs, "chrome") && slices.Contains(procs, "Masaki") {
				found2ipScoped = true
			}
		}
		if p, ok := r["protocol"].([]any); ok && len(p) == 1 && p[0] == "quic" {
			procs, _ := r["process"].([]string)
			if outbound(r) == "block" && slices.Contains(procs, "chrome") {
				foundQuicScoped = true
			}
		}
	}
	if catchAllCount != 1 || outbound(rulesOnly[len(rulesOnly)-1]) != "direct" {
		t.Fatalf("OnlySelected: expected single terminal direct catch-all, got count=%d last=%v", catchAllCount, rulesOnly[len(rulesOnly)-1])
	}
	if !found2ipScoped {
		t.Fatal("OnlySelected: provider domain:2ip.ru proxy rule must be scoped to selected apps")
	}
	if !foundQuicScoped {
		t.Fatal("OnlySelected: provider quic block rule must be scoped to selected apps")
	}
	rtOnly := buildRouter(docOnly)
	if got := pick(rtOnly, &routeProbeCtx{testRoutingContext: testRoutingContext{port: 443}, domain: "api.ipify.org"}); got != "direct" {
		t.Fatalf("OnlySelected unselected process to api.ipify.org routed to %q, want direct", got)
	}
	if got := pick(rtOnly, &routeProbeCtx{testRoutingContext: testRoutingContext{port: 443}, domain: "2ip.ru"}); got != "direct" {
		t.Fatalf("OnlySelected unselected process to 2ip.ru routed to %q, want direct", got)
	}

	// 2. OnlySelected with domains only (no apps): provider proxy/block rules must not leak into routing.
	reqSitesOnly := fixture()
	reqSitesOnly.Options.SplitMode = "OnlySelected"
	reqSitesOnly.Options.Domains = []string{"selected.example"}
	reqSitesOnly.Options.ProviderProfile = provider
	docSitesOnly := buildConfigWithGeoForOS("windows", reqSitesOnly, 19090, "u", "p", true, true, cats, "")
	parse(t, docSitesOnly)
	rtSitesOnly := buildRouter(docSitesOnly)
	if got := pick(rtSitesOnly, &routeProbeCtx{testRoutingContext: testRoutingContext{port: 443}, domain: "selected.example"}); got != "proxy-node" {
		t.Fatalf("OnlySelected chosen domain routed to %q, want proxy-node", got)
	}
	if got := pick(rtSitesOnly, &routeProbeCtx{testRoutingContext: testRoutingContext{port: 443}, domain: "2ip.ru"}); got != "direct" {
		t.Fatalf("OnlySelected domains-only 2ip.ru routed to %q, want direct", got)
	}
	if got := pick(rtSitesOnly, &routeProbeCtx{testRoutingContext: testRoutingContext{port: 443}, domain: "api.ipify.org"}); got != "direct" {
		t.Fatalf("OnlySelected domains-only api.ipify.org routed to %q, want direct", got)
	}

	// 3. ExceptSelected: excluded apps precede provider proxy/block rules, and provider catch-all
	// never shadows BlockAds or bypassRU (geoip:ru).
	reqExcept := fixture()
	reqExcept.Options.SplitMode = "ExceptSelected"
	reqExcept.Options.Applications = []string{"msedge.exe"}
	reqExcept.Options.BlockAds = true
	reqExcept.Options.ProviderProfile = provider
	docExcept := buildConfigWithGeoForOS("windows", reqExcept, 19090, "u", "p", true, true, cats, "")
	parse(t, docExcept)
	rulesExcept := docExcept["routing"].(obj)["rules"].([]obj)
	idxApps, idx2ip, idxAds, idxGeoIP := -1, -1, -1, -1
	for i, r := range rulesExcept {
		if procs, ok := r["process"].([]string); ok && slices.Contains(procs, "msedge") && r["domain"] == nil {
			idxApps = i
		}
		if d, ok := r["domain"].([]string); ok && slices.Contains(d, "domain:2ip.ru") {
			idx2ip = i
		}
		if d, ok := r["domain"].([]string); ok && slices.Contains(d, "geosite:category-ads-all") {
			idxAds = i
		}
		if ip, ok := r["ip"].([]string); ok && slices.Contains(ip, "geoip:ru") {
			idxGeoIP = i
		}
	}
	if !(idxApps >= 0 && idx2ip > idxApps && idxAds > idx2ip && idxGeoIP > idxAds) {
		t.Fatalf("ExceptSelected rule ordering broken: apps=%d 2ip=%d ads=%d geoip=%d", idxApps, idx2ip, idxAds, idxGeoIP)
	}
	rtExcept := buildRouter(docExcept)
	if got := pick(rtExcept, &routeProbeCtx{testRoutingContext: testRoutingContext{port: 443}, domain: "ads.example"}); got != "block" {
		t.Fatalf("ExceptSelected ads.example routed to %q, want block", got)
	}
	if got := pick(rtExcept, &routeProbeCtx{testRoutingContext: testRoutingContext{port: 443}, ips: []xnet.IP{xnet.ParseAddress("5.8.0.1").IP()}}); got != "direct" {
		t.Fatalf("ExceptSelected geoip:ru IP routed to %q, want direct", got)
	}
	if got := pick(rtExcept, &routeProbeCtx{testRoutingContext: testRoutingContext{port: 443}, domain: "2ip.ru"}); got != "proxy-node" {
		t.Fatalf("ExceptSelected 2ip.ru routed to %q, want proxy-node", got)
	}
}

func TestProviderRoutingLargeDomainAndIPListsPassValidationAndXray(t *testing.T) {
	domains := make([]any, 0, 1002)
	for i := 0; i < 1000; i++ {
		domains = append(domains, "domain:site"+strconv.Itoa(i)+".example.ru")
	}
	domains = append(domains, "ext:custom.dat:ru", "   ")

	cidrs := make([]any, 0, 200)
	for i := 0; i < 200; i++ {
		cidrs = append(cidrs, "198.18."+strconv.Itoa(i)+".0/24")
	}

	req := fixture()
	req.Options.SplitMode = "OnlySelected"
	req.Options.Applications = []string{"chrome.exe"}
	req.Options.ProviderProfile = &ProviderProfileSpec{
		Rules: []ProviderRuleSpec{
			{Match: map[string]any{"domain": []any{"domain:2ip.ru"}}, Target: "proxy"},
			{Match: map[string]any{"port": 443}, Target: "proxy"},
			{Match: map[string]any{"attrs": map[string]any{":method": "GET"}}, Target: "direct"},
			{Match: map[string]any{"domain": domains}, Target: "direct"},
			{Match: map[string]any{"ip": cidrs}, Target: "direct"},
			{Match: map[string]any{"ip": []any{"ext:only-ext.dat:ru"}}, Target: "direct"},
		},
		DNS: &ProviderDnsSpec{
			Servers:       []any{"8.8.8.8", "1.1.1.1"},
			QueryStrategy: "UseIP",
		},
	}

	raw, err := json.Marshal(req)
	if err != nil {
		t.Fatalf("marshal request: %v", err)
	}
	decoded, err := decodeRequest(raw)
	if err != nil {
		t.Fatalf("decodeRequest rejected large real-world provider profile: %v", err)
	}
	doc := buildConfigWithGeoForOS("windows", decoded, 19090, "u", "p", false, false, geoCategories{}, "")
	parse(t, doc)

	// Verify Xray's router compiles all 1000 domains + 200 CIDRs and ext: entries were dropped cleanly.
	stripped := cloneJSONMap(doc)
	stripped["inbounds"] = []obj{}
	cfgBytes, err := json.Marshal(stripped)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(cfgBytes), "ext:") {
		t.Fatal("ext: reference leaked into built Xray config")
	}
	cfg, err := serial.LoadJSONConfig(bytes.NewReader(cfgBytes))
	if err != nil {
		t.Fatalf("LoadJSONConfig failed on 1000-domain provider profile: %v", err)
	}
	rCfg, _, err := extractRouterAndDNSConfigs(cfg)
	if err != nil || rCfg == nil {
		t.Fatalf("extractRouterAndDNSConfigs failed: %v", err)
	}
	rt := new(xrouter.Router)
	if err := rt.Init(context.Background(), rCfg, nil, nil, nil); err != nil {
		t.Fatalf("router Init failed: %v", err)
	}
	route, err := rt.PickRoute(&routeProbeCtx{testRoutingContext: testRoutingContext{port: 443}, domain: "site863.example.ru"})
	if err != nil || route.GetOutboundTag() != "direct" {
		t.Fatalf("expected 864th provider domain to route direct, got tag=%v err=%v", route, err)
	}
}

func TestRejectedConnectPersistsFailureAndJournalsWithoutClobberingConnected(t *testing.T) {
	t.Setenv("ProgramData", t.TempDir())
	origState := stateDirOverride
	stateDirOverride = t.TempDir()
	t.Cleanup(func() { stateDirOverride = origState })

	oversized := make([]any, maxProviderListEntries+1)
	for i := range oversized {
		oversized[i] = "domain:a" + strconv.Itoa(i) + ".example"
	}
	req := fixture()
	req.Options.ProviderProfile = &ProviderProfileSpec{
		Rules: []ProviderRuleSpec{
			{Match: map[string]any{"domain": oversized}, Target: "direct"},
		},
	}
	raw, err := json.Marshal(req)
	if err != nil {
		t.Fatal(err)
	}

	// 1. Disconnected -> rejected connect must persist State:"failed" with Detail so status polls
	// do not wipe the error banner back to "disconnected", and must write to worker.log.
	s := newSupervisor()
	reply := s.handleDecodedOrRejected(raw)
	if reply.State != "failed" || reply.Error != "invalid_provider_rule" || !strings.Contains(reply.Detail, "entries") {
		t.Fatalf("unexpected rejected reply: %+v", reply)
	}
	snap := s.snapshot()
	if snap.State != "failed" || snap.Error != "invalid_provider_rule" || snap.Detail == "" {
		t.Fatalf("expected persisted failed status for status poll, got %+v", snap)
	}
	tail := readWorkerJournalTail(64 * 1024)
	if !strings.Contains(tail, "request rejected (connect): invalid_provider_rule") {
		t.Fatalf("worker.log missing rejected connect entry:\n%s", tail)
	}

	// 2. Already connected -> rejected hot-swap must preserve State:"connected" (with Error+Detail
	// in the reply) and log it, without clobbering the live connected tunnel state in s.snapshot().
	s.mu.Lock()
	s.status = Status{Version: 1, State: "connected", NodeID: "live-node"}
	s.mu.Unlock()
	reply2 := s.handleDecodedOrRejected(raw)
	if reply2.State != "connected" || reply2.NodeID != "live-node" || reply2.Error != "invalid_provider_rule" || reply2.Detail == "" {
		t.Fatalf("unexpected hot-swap rejected reply: %+v", reply2)
	}
	snap2 := s.snapshot()
	if snap2.State != "connected" || snap2.NodeID != "live-node" {
		t.Fatalf("rejected hot-swap clobbered connected status: %+v", snap2)
	}
}
