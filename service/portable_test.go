package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/xtls/xray-core/infra/conf/serial"
)

func TestBuildProxyConfigParsesWithoutTUNAndStaysLoopback(t *testing.T) {
	t.Setenv("XRAY_LOCATION_ASSET", fakeGeo(t))
	for _, mode := range []string{"ExceptSelected", "OnlySelected"} {
		for _, ipv6 := range []bool{false, true} {
			for _, geo := range []bool{false, true} {
				r := fixture()
				r.Options.SplitMode = mode
				r.Options.IPv6 = ipv6
				r.Options.Domains = []string{"example.com"}
				r.Options.Networks = []string{"198.51.100.0/24"}
				doc := buildProxyConfig(r, 18080, 18081, 18082, "user", "pass", geo)
				encoded, err := json.Marshal(doc)
				if err != nil {
					t.Fatal(err)
				}
				if _, err := serial.LoadJSONConfig(strings.NewReader(string(encoded))); err != nil {
					t.Fatalf("mode=%s ipv6=%v geo=%v failed to parse proxy config: %v", mode, ipv6, geo, err)
				}
				if strings.Contains(string(encoded), `"protocol":"tun"`) {
					t.Fatal("proxy config must never include a TUN inbound")
				}
				inbounds := doc["inbounds"].([]obj)
				if len(inbounds) != 3 {
					t.Fatalf("expected 3 loopback inbounds (http, socks, probe), got %d", len(inbounds))
				}
				for _, inb := range inbounds {
					if inb["listen"] != "127.0.0.1" {
						t.Fatalf("inbound %v exposed beyond loopback: %v", inb["tag"], inb["listen"])
					}
				}
			}
		}
	}
}

func TestBuildProxyConfigOnlySelectedWithAppsOnlyFallsBackToProxy(t *testing.T) {
	r := fixture()
	r.Options.SplitMode = "OnlySelected"
	r.Options.Applications = []string{"chrome.exe"}
	r.Options.Domains = nil
	r.Options.Networks = nil
	doc := buildProxyConfig(r, 18080, 18081, 18082, "u", "p", false)
	rules := doc["routing"].(obj)["rules"].([]obj)
	if outbound(rules[len(rules)-1]) != "proxy-node" {
		t.Fatalf("expected proxy fallback when OnlySelected has only app rules, got %q", outbound(rules[len(rules)-1]))
	}
}

func TestOwnAdapterRejectsPortableTunnelNames(t *testing.T) {
	for _, name := range []string{"Yumi", "YumiPortable", "yumiportable", "YumiPort", "utun70"} {
		if !ownAdapter(name) {
			t.Fatalf("ownAdapter accepted %q", name)
		}
	}
	if ownAdapter("Wi-Fi") {
		t.Fatal("ownAdapter rejected physical Wi-Fi adapter")
	}
}

func TestShutdownCommandOnlyAllowedInPortableMode(t *testing.T) {
	installed := &supervisor{status: Status{Version: 1, State: "disconnected"}, portable: false, shutdownCh: make(chan struct{})}
	reply := installed.handle(Request{Version: 1, Command: "shutdown"})
	if reply.State != "failed" || reply.Error != "unknown_command" {
		t.Fatalf("installed service must reject shutdown, got %+v", reply)
	}
	select {
	case <-installed.shutdownCh:
		t.Fatal("installed shutdownCh closed")
	default:
	}

	portable := &supervisor{status: Status{Version: 1, State: "disconnected"}, portable: true, proxyMode: true, shutdownCh: make(chan struct{})}
	reply = portable.handle(Request{Version: 1, Command: "shutdown"})
	if reply.State != "disconnected" || reply.Mode != "proxy" {
		t.Fatalf("portable shutdown returned unexpected status: %+v", reply)
	}
	select {
	case <-portable.shutdownCh:
	default:
		t.Fatal("portable shutdownCh was not closed")
	}
}

func TestRunPortableGeoUpdateRequiresPortableStateDirAndDownloadsVerifiedAssets(t *testing.T) {
	origPortable, origState := portableMode, stateDirOverride
	t.Cleanup(func() { portableMode, stateDirOverride = origPortable, origState })

	portableMode = false
	stateDirOverride = ""
	if err := runPortableGeoUpdate(nil, nil); err == nil {
		t.Fatal("expected error when portable mode is disabled")
	}

	portableMode = true
	stateDirOverride = ""
	if err := runPortableGeoUpdate(nil, nil); err == nil {
		t.Fatal("expected error when --state-dir is empty")
	}

	payload := bytes.Repeat([]byte("A"), geoMinimumBytes+128)
	sum := sha256.Sum256(payload)
	hexSum := hex.EncodeToString(sum[:])

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/geoip.dat", "/dlc.dat":
			_, _ = w.Write(payload)
		case "/geoip.dat.sha256sum", "/dlc.dat.sha256sum":
			_, _ = w.Write([]byte(hexSum + "  asset.dat\n"))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	stateDir := filepath.Join(t.TempDir(), "portable-state")
	stateDirOverride = stateDir
	assets := []geoAsset{
		{File: "geoip.dat", URL: srv.URL + "/geoip.dat"},
		{File: "geosite.dat", URL: srv.URL + "/dlc.dat"},
	}
	if err := runPortableGeoUpdate(srv.Client(), assets); err != nil {
		t.Fatalf("runPortableGeoUpdate failed: %v", err)
	}
	info := inspectGeo(filepath.Join(stateDir, "geo"))
	if !info.Ready || info.Bytes != int64(2*len(payload)) {
		t.Fatalf("unexpected geo info after portable geo update: %+v", info)
	}
	if _, err := os.Stat(filepath.Join(stateDir, "geo", "geoip.dat")); err != nil {
		t.Fatalf("missing downloaded geoip.dat: %v", err)
	}
}

func TestBuildProxyConfigSupportsV110Features(t *testing.T) {
	r := fixture()
	r.Fragment = &FragmentSpec{Packets: "tlshello", Length: "20-50", Interval: "2-5"}
	r.Options.BlockQuic = true
	r.Options.BlockAds = true
	r.Options.DirectDNS = "8.8.8.8"
	r.Options.CustomRules = &CustomRulesSpec{
		Block:  []string{"domain:ads.example"},
		Proxy:  []string{"domain:proxy.example"},
		Direct: []string{"198.51.100.0/24"},
	}
	r.Options.ProviderProfile = &ProviderProfileSpec{
		Rules: []ProviderRuleSpec{
			{Match: map[string]any{"domain": []any{"domain:provider.example"}}, Target: "direct"},
		},
	}
	cats := geoCategories{
		geoip:   map[string]struct{}{"RU": {}},
		geosite: map[string]struct{}{"CATEGORY-RU": {}, "CATEGORY-ADS-ALL": {}},
	}
	doc := buildProxyConfigWithGeo(r, 18080, 18081, 18082, "u", "p", false, true, cats)
	encoded, err := json.Marshal(doc)
	if err != nil {
		t.Fatal(err)
	}
	text := string(encoded)
	for _, needle := range []string{
		`"frag-`,
		`"dialerProxy"`,
		`"domain:ads.example"`,
		`"domain:proxy.example"`,
		`"198.51.100.0/24"`,
		`"domain:provider.example"`,
		`"geosite:category-ads-all"`,
		`"8.8.8.8"`,
	} {
		if !strings.Contains(text, needle) {
			t.Fatalf("expected proxy config to include %s, got %s", needle, text)
		}
	}
	// Validate command decoding preserves v1.1.0 probe/logs alongside portable shutdown.
	for _, cmd := range []string{"status", "disconnect", "geo_update", "adapters", "shutdown", "logs"} {
		raw := []byte(`{"version":1,"command":"` + cmd + `"}`)
		if _, err := decodeRequest(raw); err != nil {
			t.Fatalf("decodeRequest rejected %q: %v", cmd, err)
		}
	}
}

func TestBuildProxyConfigOnlySelectedDropsProviderCatchAllAndProxyRules(t *testing.T) {
	r := fixture()
	r.Options.SplitMode = "OnlySelected"
	r.Options.Domains = []string{"selected.example"}
	r.Options.ProviderProfile = &ProviderProfileSpec{
		Rules: []ProviderRuleSpec{
			{Match: map[string]any{"domain": []any{"domain:2ip.ru"}}, Target: "proxy"},
			{Match: map[string]any{"protocol": []any{"quic"}}, Target: "block"},
			{Match: map[string]any{"domain": []any{"max.ru"}}, Target: "direct"},
			{Match: map[string]any{"network": "tcp,udp"}, Target: "proxy"},
		},
	}
	doc := buildProxyConfigWithGeo(r, 18080, 18081, 18082, "u", "p", false, false, geoCategories{})
	parse(t, doc)
	rules := doc["routing"].(obj)["rules"].([]obj)
	if outbound(rules[len(rules)-1]) != "direct" {
		t.Fatalf("expected direct fallback in OnlySelected domain mode, got %q", outbound(rules[len(rules)-1]))
	}
	for i, rule := range rules {
		if d, ok := rule["domain"].([]string); ok && len(d) == 1 && d[0] == "domain:2ip.ru" {
			t.Fatal("provider proxy rule domain:2ip.ru must not hijack OnlySelected proxy mode")
		}
		if rule["network"] == "tcp,udp" && i != len(rules)-1 {
			t.Fatalf("provider catch-all leaked ahead of fallback at index %d", i)
		}
	}
}
