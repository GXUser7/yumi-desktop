package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"github.com/xtls/xray-core/common/geodata"
	"github.com/xtls/xray-core/infra/conf/serial"
	"google.golang.org/protobuf/proto"
)

func TestJVMRequestsAgainstPinnedCore(t *testing.T) {
	files, err := filepath.Glob("../logic/build/service-requests/*.json")
	if err != nil {
		t.Fatal(err)
	}
	if len(files) < 100 {
		t.Fatal("Run :logic:test first to generate the JVM request matrix")
	}
	for _, file := range files {
		t.Run(filepath.Base(file), func(t *testing.T) {
			data, err := os.ReadFile(file)
			if err != nil {
				t.Fatal(err)
			}
			r, err := decodeRequest(data)
			if err != nil {
				t.Fatal(err)
			}
			encoded, _ := json.Marshal(buildConfig(r, 19090, "test-user", "test-password", false))
			if _, err := serial.LoadJSONConfig(strings.NewReader(string(encoded))); err != nil {
				t.Fatal(err)
			}
			if r.Group != nil {
				for _, member := range r.Group.Members {
					r.Outbound = member
					data, _ := json.Marshal(buildConfig(r, 19090, "test-user", "test-password", false))
					if _, err := serial.LoadJSONConfig(bytes.NewReader(data)); err != nil {
						t.Fatal(err)
					}
				}
			}
		})
	}
}

func fixture() Request {
	return Request{Version: 1, Command: "connect", NodeID: "fixture", Outbound: obj{"protocol": "socks", "settings": obj{"servers": []any{obj{"address": "192.0.2.1", "port": float64(1080)}}}}, Options: &Options{MTU: 1500, DNS: "https://1.1.1.1/dns-query", BypassLAN: true, SplitMode: "ExceptSelected"}}
}

func TestOptionsAcceptAChosenAdapterButNeverItsOwnTunnel(t *testing.T) {
	base := *fixture().Options
	for _, name := range []string{"", "Wi-Fi", "Ethernet 4", "Беспроводная сеть"} {
		base.OutboundAdapter = name
		if err := validateOptions(base); err != nil {
			t.Fatalf("%q refused: %v", name, err)
		}
	}
	for _, name := range []string{"Yumi", "yumi", "Yumi-1234", "bad\nname", strings.Repeat("x", 257)} {
		base.OutboundAdapter = name
		if err := validateOptions(base); err == nil {
			t.Fatalf("%q accepted", name)
		}
	}
}

/*
Databases of the right shape, holding one entry each — enough for the core to resolve every geo
reference the document makes, which it does while parsing. Written with the core's own types, so a
change of format in the core is a failure here rather than on somebody's machine.
*/
func fakeGeo(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	sites, err := proto.Marshal(&geodata.GeoSiteList{Entry: []*geodata.GeoSite{{Code: "CATEGORY-RU", Domain: []*geodata.Domain{{Type: geodata.Domain_Domain, Value: "ru"}}}}})
	if err != nil {
		t.Fatal(err)
	}
	ips, err := proto.Marshal(&geodata.GeoIPList{Entry: []*geodata.GeoIP{{Code: "RU", Cidr: []*geodata.CIDR{{Ip: []byte{5, 8, 0, 0}, Prefix: 16}}}}})
	if err != nil {
		t.Fatal(err)
	}
	if os.WriteFile(filepath.Join(dir, "geosite.dat"), sites, 0o644) != nil || os.WriteFile(filepath.Join(dir, "geoip.dat"), ips, 0o644) != nil {
		t.Fatal("write")
	}
	return dir
}

func parse(t *testing.T, document obj) {
	t.Helper()
	encoded, _ := json.Marshal(document)
	// Parsing only: core.New/Start would create an adapter and are deliberately never called.
	if _, err := serial.LoadJSONConfig(strings.NewReader(string(encoded))); err != nil {
		t.Fatal(err)
	}
}

func outbound(rule obj) string { tag, _ := rule["outboundTag"].(string); return tag }

func TestConfigParsesWithoutStartingCore(t *testing.T) {
	t.Setenv("XRAY_LOCATION_ASSET", fakeGeo(t))
	for _, mode := range []string{"ExceptSelected", "OnlySelected"} {
		for _, ipv6 := range []bool{false, true} {
			for _, geo := range []bool{false, true} {
				r := fixture()
				r.Options.SplitMode = mode
				r.Options.IPv6 = ipv6
				r.Options.Applications = []string{"C:/Program Files/Browser/browser.exe", "Telegram.exe"}
				r.Options.Domains = []string{"example.com"}
				r.Options.Networks = []string{"198.51.100.0/24"}
				document := buildConfig(r, 19090, "fixture", "not-a-real-secret", geo)
				parse(t, document)
				rules := document["routing"].(obj)["rules"].([]obj)
				fallback := "proxy-node"
				target := "direct"
				if mode == "OnlySelected" {
					fallback, target = target, fallback
				}
				if outbound(rules[len(rules)-1]) != fallback {
					t.Fatal("wrong default route")
				}
				for _, rule := range rules {
					if rule["process"] != nil && rule["domain"] == nil && outbound(rule) != target {
						t.Fatal("wrong application rule")
					}
					if d, ok := rule["domain"].([]string); ok && slices.Contains(d, "domain:example.com") && outbound(rule) != target {
						t.Fatal("wrong domain rule")
					}
				}
				if outbound(rules[0]) != "proxy-node" || outbound(rules[1]) != "dns-out" {
					t.Fatal("DNS and speed probe must precede user rules")
				}
				if outbound(rules[2]) != "block" {
					t.Fatal("the tunnel's own subnet must be dropped before anything can send it round")
				}
				if !ipv6 && outbound(rules[3]) != "block" {
					t.Fatal("IPv6 must not escape")
				}
				inbounds := document["inbounds"].([]obj)
				if inbounds[1]["listen"] != "127.0.0.1" {
					t.Fatal("probe exposed to LAN")
				}
				encoded, _ := json.Marshal(document)
				if geo != strings.Contains(string(encoded), "geosite:") {
					t.Fatal("geo references must follow the flag")
				}
			}
		}
	}
}

// The order the whole feature is about: a browser sent wholly through the tunnel still opens
// Russian sites directly, and the user's own domain list still beats the databases.
func TestRussianSitesBypassApplicationRules(t *testing.T) {
	t.Setenv("XRAY_LOCATION_ASSET", fakeGeo(t))
	index := func(rules []obj, match func(obj) bool) int {
		for i, r := range rules {
			if match(r) {
				return i
			}
		}
		return -1
	}
	isGeo := func(r obj) bool { d, _ := r["domain"].([]string); return slices.Contains(d, "geosite:category-ru") }
	isApps := func(r obj) bool { return r["process"] != nil && r["domain"] == nil }
	isUser := func(r obj) bool { d, _ := r["domain"].([]string); return slices.Contains(d, "domain:example.ru") }
	isYouTube := func(r obj) bool { d, _ := r["domain"].([]string); return slices.Contains(d, "domain:googlevideo.com") }

	r := fixture()
	r.Options.SplitMode = "OnlySelected"
	r.Options.Applications = []string{"chrome.exe"}
	r.Options.Domains = []string{"example.ru"}
	rules := buildConfig(r, 1, "u", "p", true)["routing"].(obj)["rules"].([]obj)
	if !(index(rules, isUser) < index(rules, isGeo) && index(rules, isGeo) < index(rules, isApps)) {
		t.Fatal("only-selected: user domains, then databases, then applications")
	}
	yt := rules[index(rules, isYouTube)]
	if yt["process"] == nil || outbound(yt) != "proxy-node" {
		t.Fatal("only-selected: YouTube exception belongs to the chosen applications alone")
	}

	r = fixture()
	r.Options.SplitMode = "ExceptSelected"
	r.Options.Applications = []string{"chrome.exe"}
	rules = buildConfig(r, 1, "u", "p", true)["routing"].(obj)["rules"].([]obj)
	if !(index(rules, isApps) < index(rules, isYouTube) && index(rules, isYouTube) < index(rules, isGeo)) {
		t.Fatal("except-selected: applications around the tunnel before the YouTube exception and the databases")
	}
	if outbound(rules[index(rules, isGeo)]) != "direct" {
		t.Fatal("databases send Russian sites direct")
	}
}

func TestApplicationNames(t *testing.T) {
	for _, ok := range []string{"chrome.exe", "Telegram.exe", "Discord", "C:/Program Files/App/app.exe", `C:\Program Files\App\app.exe`} {
		if !validApplication(ok) {
			t.Fatalf("refused %q", ok)
		}
	}
	for _, bad := range []string{"", "..", "a/b.exe", "relative/app.exe", " chrome.exe", "chrome.exe\n", "con:", "x?.exe"} {
		if validApplication(bad) {
			t.Fatalf("accepted %q", bad)
		}
	}
	got := applicationVariants([]string{"Telegram.exe", "chrome.exe", `C:\Apps\Tool.exe`})
	for _, want := range []string{"Telegram", "telegram", "chrome", "Chrome", "C:/Apps/Tool.exe"} {
		if !slices.Contains(got, want) {
			t.Fatalf("missing %q in %v", want, got)
		}
	}
	for _, v := range got {
		if strings.HasSuffix(v, ".exe") && !strings.Contains(v, "/") {
			t.Fatalf("the core compares names without .exe: %q", v)
		}
	}
}

func TestPrivilegeBoundary(t *testing.T) {
	for _, field := range []string{"api", "log", "inbounds", "certificates", "keyLog", "dialerProxy", "sockopt"} {
		r := fixture()
		r.Outbound["streamSettings"] = obj{field: "C:/sensitive-file"}
		encoded, _ := json.Marshal(r)
		if _, err := decodeRequest(encoded); err == nil {
			t.Fatalf("accepted %s", field)
		}
	}
	for _, command := range []string{"exec", "install", "uninstall", "run", "reloadFile"} {
		r := fixture()
		r.Command = command
		data, _ := json.Marshal(r)
		if _, err := decodeRequest(data); err == nil {
			t.Fatalf("accepted command %s", command)
		}
	}
	if _, err := decodeRequest([]byte(`{"version":2,"command":"status"}`)); err == nil {
		t.Fatal("accepted unknown version")
	}
	if _, err := decodeRequest([]byte(`{"version":1,"command":"status","shell":"cmd.exe"}`)); err == nil {
		t.Fatal("accepted unknown field")
	}
	// The database update names nothing: no URL and no path can ride along with it.
	if _, err := decodeRequest([]byte(`{"version":1,"command":"geo_update"}`)); err != nil {
		t.Fatal("refused the database update")
	}
	if _, err := decodeRequest([]byte(`{"version":1,"command":"geo_update","url":"https://example.com/x.dat"}`)); err == nil {
		t.Fatal("accepted a URL for the database update")
	}
}

func TestInvalidOptions(t *testing.T) {
	for _, dns := range []string{
		"tls://1.1.1.1", "https+local://1.1.1.1/dns-query", "file:///secret", "https://user:password@example.com/dns",
		"localhost", "LOCALHOST", "sub.localhost", "https://localhost/dns-query", "udp://localhost",
		"fakedns", "FakeDNS", "https://fakedns/dns-query",
	} {
		r := fixture()
		r.Options.DNS = dns
		if validateOptions(*r.Options) == nil {
			t.Fatalf("accepted resolver %s", dns)
		}
	}
	for _, badEP := range []string{"bad host:51820", "example.com", "example.com:0", "example.com:99999", "example.com:+80"} {
		r := fixture()
		r.Outbound = obj{
			"protocol": "wireguard",
			"settings": obj{
				"secretKey": "k",
				"peers":     []any{obj{"publicKey": "p", "endpoint": badEP}},
			},
		}
		if validateOutbound(r.Outbound) == nil {
			t.Fatalf("accepted invalid endpoint %q", badEP)
		}
	}
	for _, goodEP := range []string{"wg.example.com:51820", "[2001:db8::1]:51820"} {
		r := fixture()
		r.Outbound = obj{
			"protocol": "wireguard",
			"settings": obj{
				"secretKey": "k",
				"peers":     []any{obj{"publicKey": "p", "endpoint": goodEP}},
			},
		}
		if err := validateOutbound(r.Outbound); err != nil {
			t.Fatalf("refused valid endpoint %q: %v", goodEP, err)
		}
	}
	r := fixture()
	r.Options.MTU = 0
	if validateOptions(*r.Options) == nil {
		t.Fatal("accepted MTU")
	}
	r = fixture()
	r.Options.Networks = []string{"192.0.2.1/99"}
	if validateOptions(*r.Options) == nil {
		t.Fatal("accepted CIDR")
	}
	r = fixture()
	r.Options.Applications = []string{"relative/app.exe"}
	if validateOptions(*r.Options) == nil {
		t.Fatal("accepted relative application path")
	}
}

func TestGeoDownloadVerifiesAndReplacesAtomically(t *testing.T) {
	body := strings.Repeat("x", geoMinimumBytes+10)
	sum := sha256.Sum256([]byte(body))
	corrupt := false
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/db.dat":
			if corrupt {
				_, _ = w.Write([]byte(body[:len(body)-1] + "y"))
			} else {
				_, _ = w.Write([]byte(body))
			}
		case "/db.dat.sha256sum":
			_, _ = w.Write([]byte(hex.EncodeToString(sum[:]) + "  db.dat\n"))
		case "/small.dat":
			_, _ = w.Write([]byte("<html>blocked</html>"))
		case "/nosum.dat":
			_, _ = w.Write([]byte(body))
		default:
			http.NotFound(w, r)
		}
	}))
	defer server.Close()
	dir := t.TempDir()
	asset := []geoAsset{{"geoip.dat", server.URL + "/db.dat"}}
	if err := downloadGeo(context.Background(), server.Client(), dir, asset); err != nil {
		t.Fatal(err)
	}
	if data, _ := os.ReadFile(filepath.Join(dir, "geoip.dat")); string(data) != body {
		t.Fatal("wrong bytes on disk")
	}

	corrupt = true
	if downloadGeo(context.Background(), server.Client(), dir, asset) == nil {
		t.Fatal("accepted a checksum mismatch")
	}
	if data, _ := os.ReadFile(filepath.Join(dir, "geoip.dat")); string(data) != body {
		t.Fatal("a failed download replaced the good database")
	}
	if leftovers, _ := filepath.Glob(filepath.Join(dir, ".geo-*")); len(leftovers) != 0 {
		t.Fatalf("left temporary files behind: %v", leftovers)
	}

	if downloadGeo(context.Background(), server.Client(), dir, []geoAsset{{"geosite.dat", server.URL + "/nosum.dat"}}) == nil {
		t.Fatal("accepted a database without a checksum")
	}
	if leftovers, _ := filepath.Glob(filepath.Join(dir, ".geo-*")); len(leftovers) != 0 {
		t.Fatalf("left temporary files behind after missing checksum: %v", leftovers)
	}

	if downloadGeo(context.Background(), server.Client(), dir, []geoAsset{{"geosite.dat", server.URL + "/small.dat"}}) == nil {
		t.Fatal("accepted an error page as a database")
	}
	if inspectGeo(dir).Ready {
		t.Fatal("ready with one database missing")
	}
}

func TestServerCountryValidation(t *testing.T) {
	for _, code := range []string{"", "DE", "US", "XK"} {
		if !validCountry(code) {
			t.Fatalf("%q refused", code)
		}
	}
	for _, code := range []string{"de", "De", "DEU", "D1", "Д", "DE ", "D"} {
		if validCountry(code) {
			t.Fatalf("%q accepted", code)
		}
	}
	r := fixture()
	r.ServerCountry = "deutsch"
	data, _ := json.Marshal(r)
	if _, err := decodeRequest(data); err == nil {
		t.Fatal("accepted a bad country")
	}
}

func TestBypassLANIncludesRadminAndCGNATInTunAndProxyConfigs(t *testing.T) {
	findLANRule := func(rules []obj) (int, []string) {
		for i, rule := range rules {
			ips, ok := rule["ip"].([]string)
			if ok && outbound(rule) == "direct" && slices.Contains(ips, "192.168.0.0/16") {
				return i, ips
			}
		}
		return -1, nil
	}

	reqOn := fixture()
	reqOn.Options.BypassLAN = true
	tunDoc := buildConfig(reqOn, 19090, "u", "p", false)
	parse(t, tunDoc)
	tunRules := tunDoc["routing"].(obj)["rules"].([]obj)
	tunBlockIdx := -1
	for i, rule := range tunRules {
		if ips, ok := rule["ip"].([]string); ok && outbound(rule) == "block" && slices.Contains(ips, tunSubnetV4) {
			tunBlockIdx = i
			break
		}
	}
	lanIdx, lanIPs := findLANRule(tunRules)
	if tunBlockIdx < 0 || lanIdx <= tunBlockIdx {
		t.Fatalf("expected LAN direct rule after TUN subnet block rule (block=%d lan=%d)", tunBlockIdx, lanIdx)
	}
	for _, want := range []string{"10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "100.64.0.0/10", "26.0.0.0/8", "fc00::/7", "fe80::/10"} {
		if !slices.Contains(lanIPs, want) {
			t.Fatalf("TUN BypassLAN rule missing %q: %v", want, lanIPs)
		}
	}

	proxyDoc := buildProxyConfig(reqOn, 18080, 18081, 18082, "u", "p", false)
	parse(t, proxyDoc)
	proxyIdx, proxyIPs := findLANRule(proxyDoc["routing"].(obj)["rules"].([]obj))
	if proxyIdx < 0 {
		t.Fatal("proxy config missing BypassLAN direct rule")
	}
	for _, want := range []string{"100.64.0.0/10", "26.0.0.0/8"} {
		if !slices.Contains(proxyIPs, want) {
			t.Fatalf("proxy BypassLAN rule missing %q: %v", want, proxyIPs)
		}
	}

	reqOff := fixture()
	reqOff.Options.BypassLAN = false
	for name, doc := range map[string]obj{
		"tun":   buildConfig(reqOff, 19090, "u", "p", false),
		"proxy": buildProxyConfig(reqOff, 18080, 18081, 18082, "u", "p", false),
	} {
		parse(t, doc)
		encoded, _ := json.Marshal(doc)
		text := string(encoded)
		for _, cidr := range []string{"26.0.0.0/8", "100.64.0.0/10"} {
			if strings.Contains(text, cidr) {
				t.Fatalf("%s config leaked %s when BypassLAN=false", name, cidr)
			}
		}
	}
}

func TestOwnAdapterCoversDarwinUtunRange(t *testing.T) {
	for _, ours := range []string{"Yumi", "yumi", "YumiPort", "YumiPortable", "Yumi-123", "utun69", "utun70", "utun75", "utun89", "UTUN89"} {
		if !ownAdapter(ours) {
			t.Fatalf("ownAdapter(%q) = false, want true", ours)
		}
	}
	for _, other := range []string{"", "en0", "Wi-Fi", "utun0", "utun68", "utun90", "utun069", "utun+69", "utun", "utunabc"} {
		if ownAdapter(other) {
			t.Fatalf("ownAdapter(%q) = true, want false", other)
		}
	}
}

func TestDarwinConfigUsesProtectedDefaultRoutesRemoteDNSAndNoProcessScan(t *testing.T) {
	if got := tunDNSV4ForOS("darwin"); got != "172.31.255.1" {
		t.Fatalf("darwin tunDNS = %q, want 172.31.255.1", got)
	}
	for _, goos := range []string{"windows", "linux"} {
		if got := tunDNSV4ForOS(goos); got != "172.31.255.2" {
			t.Fatalf("%s tunDNS = %q, want 172.31.255.2", goos, got)
		}
	}
	if got := tunSystemRoutesForOS("darwin", false); !slices.Equal(got, []string{"0.0.0.0/0"}) {
		t.Fatalf("darwin IPv4 routes = %v, want [0.0.0.0/0]", got)
	}
	if got := tunSystemRoutesForOS("darwin", true); !slices.Equal(got, []string{"0.0.0.0/0", "::/0"}) {
		t.Fatalf("darwin dual-stack routes = %v, want [0.0.0.0/0 ::/0]", got)
	}
	if got := tunSystemRoutesForOS("windows", true); !slices.Equal(got, []string{"0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"}) {
		t.Fatalf("windows routes = %v", got)
	}

	hijackOff := false
	for _, ipv6 := range []bool{false, true} {
		r := fixture()
		r.Options.IPv6 = ipv6
		r.Options.HijackDNS = &hijackOff
		r.Options.Applications = nil
		doc := buildConfigWithGeoForOS("darwin", r, 19090, "u", "p", false, false, geoCategories{}, "en0")
		parse(t, doc)

		tunSettings := doc["inbounds"].([]obj)[0]["settings"].(obj)
		gotDNS := tunSettings["dns"].([]string)
		if !slices.Equal(gotDNS, []string{"172.31.255.1"}) {
			t.Fatalf("darwin tun-in dns = %v, want [172.31.255.1]", gotDNS)
		}
		gotRoutes := tunSettings["autoSystemRoutingTable"].([]string)
		wantRoutes := []string{"0.0.0.0/0"}
		if ipv6 {
			wantRoutes = append(wantRoutes, "::/0")
		}
		if !slices.Equal(gotRoutes, wantRoutes) {
			t.Fatalf("darwin routes (ipv6=%v) = %v, want %v", ipv6, gotRoutes, wantRoutes)
		}

		rules := doc["routing"].(obj)["rules"].([]obj)
		foundDarwinDNSRule := false
		for _, rule := range rules {
			if outbound(rule) == "dns-out" {
				if ips, ok := rule["ip"].([]string); ok && slices.Equal(ips, []string{"172.31.255.1/32"}) {
					foundDarwinDNSRule = true
				}
			}
			if rule["process"] != nil {
				t.Fatalf("unexpected process rule injected on darwin when Applications is empty: %v", rule)
			}
		}
		if !foundDarwinDNSRule {
			t.Fatalf("darwin !hijackDNS rule did not target 172.31.255.1/32: %v", rules)
		}
	}

	// Explicit user application rules still work on darwin.
	rApps := fixture()
	rApps.Options.Applications = []string{"Safari"}
	docApps := buildConfigWithGeoForOS("darwin", rApps, 19090, "u", "p", false, false, geoCategories{}, "en0")
	parse(t, docApps)
	foundSafari := false
	for _, rule := range docApps["routing"].(obj)["rules"].([]obj) {
		if procs, ok := rule["process"].([]string); ok && slices.Contains(procs, "Safari") {
			foundSafari = true
		}
	}
	if !foundSafari {
		t.Fatal("explicit application rule was dropped on darwin")
	}

	// Windows retains self-bypass process rule and 172.31.255.2 DNS rule.
	rWin := fixture()
	rWin.Options.HijackDNS = &hijackOff
	rWin.Options.Applications = nil
	docWin := buildConfigWithGeoForOS("windows", rWin, 19090, "u", "p", false, false, geoCategories{}, "Wi-Fi")
	parse(t, docWin)
	foundWinDNS := false
	foundWinSelf := false
	for _, rule := range docWin["routing"].(obj)["rules"].([]obj) {
		if outbound(rule) == "dns-out" {
			if ips, ok := rule["ip"].([]string); ok && slices.Equal(ips, []string{"172.31.255.2/32"}) {
				foundWinDNS = true
			}
		}
		if procs, ok := rule["process"].([]string); ok && slices.Contains(procs, "yumi-service") {
			foundWinSelf = true
		}
	}
	if !foundWinDNS || !foundWinSelf {
		t.Fatalf("windows config regressed: dns=%v selfBypass=%v", foundWinDNS, foundWinSelf)
	}
}
