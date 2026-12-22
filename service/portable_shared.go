package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/stats"
	"github.com/xtls/xray-core/infra/conf/serial"
)

/*
Portable runtime state and unprivileged System Proxy mode.

Portable Mode runs yumi-service as an ephemeral per-session daemon bound to the launching GUI
process (--parent-pid), storing all state (geo databases, worker journal, recovery snapshots)
strictly inside --state-dir rather than host-wide directories (ProgramData, /var/lib, /Library).

When administrator privileges are unavailable or declined, --portable --proxy runs the exact same
Xray core behind loopback HTTP and SOCKS5 inbounds and configures only the current user's proxy
settings, restoring them on disconnect, exit, or crash recovery.
*/

var (
	portableMode        bool
	proxyMode           bool
	stateDirOverride    string
	ipcEndpointOverride string
)

type proxyState struct {
	Active             bool   `json:"active"`
	Mode               string `json:"mode"`
	WinEnablePresent   bool   `json:"winEnablePresent,omitempty"`
	WinEnable          uint32 `json:"winEnable,omitempty"`
	WinServerPresent   bool   `json:"winServerPresent,omitempty"`
	WinServer          string `json:"winServer,omitempty"`
	WinOverridePresent bool   `json:"winOverridePresent,omitempty"`
	WinOverride        string `json:"winOverride,omitempty"`
	GnomeMode          string `json:"gnomeMode,omitempty"`
	GnomeHttpHost      string `json:"gnomeHttpHost,omitempty"`
	GnomeHttpPort      string `json:"gnomeHttpPort,omitempty"`
	GnomeHttpsHost     string `json:"gnomeHttpsHost,omitempty"`
	GnomeHttpsPort     string `json:"gnomeHttpsPort,omitempty"`
	GnomeSocksHost     string `json:"gnomeSocksHost,omitempty"`
	GnomeSocksPort     string `json:"gnomeSocksPort,omitempty"`
	GnomeIgnoreHosts   string `json:"gnomeIgnoreHosts,omitempty"`
}

func proxyStatePath() string {
	root := dataRoot()
	if root == "" {
		return ""
	}
	return filepath.Join(root, "state", "proxy-state.json")
}

func readProxyState() (*proxyState, error) {
	path := proxyStatePath()
	if path == "" {
		return nil, nil
	}
	data, err := os.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	var st proxyState
	if err := json.Unmarshal(data, &st); err != nil {
		return nil, err
	}
	return &st, nil
}

func writeProxyState(st *proxyState) error {
	path := proxyStatePath()
	if path == "" {
		return errors.New("proxy_state_unavailable")
	}
	return writeStateFile(path, st)
}

func clearProxyState() error {
	path := proxyStatePath()
	if path == "" {
		return nil
	}
	err := os.Remove(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}

func restoreAbandonedProxy() {
	st, err := readProxyState()
	if err != nil {
		journalLine("proxy state read: " + detailOf(err))
		return
	}
	if st == nil || !st.Active {
		return
	}
	if err := restoreSystemProxy(); err != nil {
		journalLine("proxy state restore: " + detailOf(err))
	}
}

// runPortableGeoUpdate performs a one-shot, unprivileged geo database download strictly into
// the portable --state-dir/geo folder so users can update routing databases before connecting
// without triggering elevation or locking the session into proxy mode.
func runPortableGeoUpdate(client *http.Client, assets []geoAsset) error {
	if !portableMode || stateDirOverride == "" {
		return errors.New("portable geo update requires --portable and --state-dir")
	}
	root := dataRoot()
	dir := geoDirectory()
	if root == "" || dir == "" {
		return errors.New("geo directory unavailable")
	}
	if err := secureDirectory(root); err != nil {
		return err
	}
	if err := secureDirectory(dir); err != nil {
		return err
	}
	if client == nil {
		client = &http.Client{Timeout: 8 * time.Minute}
	}
	if len(assets) == 0 {
		assets = geoAssets
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
	defer cancel()
	return downloadGeo(ctx, client, dir, assets)
}

func buildProxyConfig(r Request, httpPort, socksPort, probePort int, user, password string, geo bool) obj {
	var cats geoCategories
	if geo {
		cats = loadGeoCategories(os.Getenv("XRAY_LOCATION_ASSET"))
	}
	return buildProxyConfigWithGeo(r, httpPort, socksPort, probePort, user, password, geo, geo, cats)
}

func buildProxyConfigWithGeo(r Request, httpPort, socksPort, probePort int, user, password string, bypassRU, geo bool, cats geoCategories) obj {
	o := *r.Options
	proxy := cloneJSONMap(r.Outbound)
	if proxy == nil {
		proxy = obj{}
	}
	proxy["tag"] = "proxy-node"

	outbounds := []obj{proxy}
	if r.Fragment != nil {
		fragTag := fragmentTag(*r.Fragment)
		attachFragmentDialerProxy(proxy, fragTag)
		outbounds = append(outbounds, buildFragmentOutbound(fragTag, *r.Fragment))
	}

	providerRules, providerDNS, providerQS := carryProvider(o.ProviderProfile, geo, cats)

	var rules []obj
	if len(providerDNS) > 0 {
		rules = append(rules, obj{"type": "field", "inboundTag": []string{"probe-in"}, "outboundTag": "proxy-node"})
		seenBoot := map[string]bool{}
		var bootHosts []string
		for _, srv := range providerDNS {
			var addr string
			switch s := srv.(type) {
			case string:
				addr = s
			case obj:
				addr, _ = s["address"].(string)
			}
			h := extractHostFromResolver(addr)
			if h != "" {
				if _, err := netip.ParseAddr(h); err != nil && !seenBoot[h] {
					seenBoot[h] = true
					bootHosts = append(bootHosts, "full:"+h)
				}
			}
		}
		if len(bootHosts) > 0 {
			rules = append(rules, obj{"type": "field", "inboundTag": []string{"dns-in"}, "domain": bootHosts, "outboundTag": "direct"})
		}
		rules = append(rules, obj{"type": "field", "inboundTag": []string{"dns-in"}, "outboundTag": "proxy-node"})
	} else if o.DirectDNS != "" {
		rules = append(rules, obj{"type": "field", "inboundTag": []string{"probe-in"}, "outboundTag": "proxy-node"})
		if directHost := extractHostFromResolver(o.DirectDNS); directHost != "" {
			if _, err := netip.ParseAddr(directHost); err == nil {
				rules = append(rules, obj{"type": "field", "inboundTag": []string{"dns-in"}, "ip": []string{directHost}, "outboundTag": "direct"})
			} else {
				rules = append(rules, obj{"type": "field", "inboundTag": []string{"dns-in"}, "domain": []string{"full:" + directHost}, "outboundTag": "direct"})
			}
		}
		rules = append(rules, obj{"type": "field", "inboundTag": []string{"dns-in"}, "outboundTag": "proxy-node"})
	} else {
		rules = append(rules, obj{"type": "field", "inboundTag": []string{"dns-in", "probe-in"}, "outboundTag": "proxy-node"})
	}

	if !o.IPv6 {
		rules = append(rules, obj{"type": "field", "ip": []string{"::/0"}, "outboundTag": "block"})
	}
	if o.BlockQuic {
		rules = append(rules, obj{"type": "field", "port": "443", "network": "udp", "outboundTag": "block"})
	}
	if o.BypassLAN {
		rules = append(rules, obj{"type": "field", "ip": privateRanges, "outboundTag": "direct"})
	}
	target, fallback := "direct", "proxy-node"
	if o.SplitMode == "OnlySelected" {
		// System proxy cannot isolate individual processes without TUN. If the user only configured
		// application rules (no domain/network rules), carry proxied traffic through the proxy
		// instead of silently bypassing everything.
		if len(o.Domains) > 0 || len(o.Networks) > 0 {
			target, fallback = fallback, target
		}
	}
	if len(o.Domains) > 0 {
		domains := make([]string, 0, len(o.Domains))
		for _, d := range o.Domains {
			domains = append(domains, "domain:"+d)
		}
		rules = append(rules, obj{"type": "field", "domain": domains, "outboundTag": target})
	}
	if len(o.Networks) > 0 {
		rules = append(rules, obj{"type": "field", "ip": o.Networks, "outboundTag": target})
	}
	if o.CustomRules != nil {
		buckets := []struct {
			entries []string
			tag     string
		}{
			{o.CustomRules.Block, "block"},
			{o.CustomRules.Proxy, "proxy-node"},
			{o.CustomRules.Direct, "direct"},
		}
		for _, b := range buckets {
			var ips, doms []string
			for _, entry := range b.entries {
				trimmed := strings.TrimSpace(entry)
				lower := strings.ToLower(trimmed)
				if strings.HasPrefix(lower, "ext:") {
					continue
				}
				if (strings.HasPrefix(lower, "geosite:") || strings.HasPrefix(lower, "geoip:")) && (!geo || !cats.knows(trimmed)) {
					continue
				}
				if isCustomRuleAddr(trimmed) {
					ips = append(ips, trimmed)
				} else {
					doms = append(doms, trimmed)
				}
			}
			if len(doms) > 0 {
				rules = append(rules, obj{"type": "field", "domain": doms, "outboundTag": b.tag})
			}
			if len(ips) > 0 {
				rules = append(rules, obj{"type": "field", "ip": ips, "outboundTag": b.tag})
			}
		}
	}
	for _, pr := range providerRules {
		// When OnlySelected routes only explicit domains/networks through the proxy, unselected
		// destinations fall through to direct — never let provider proxy/block rules hijack them.
		if fallback == "direct" && pr["outboundTag"] != "direct" {
			continue
		}
		rules = append(rules, pr)
	}
	if geo && o.BlockAds && cats.knows("geosite:category-ads-all") {
		rules = append(rules, obj{"type": "field", "domain": []string{"geosite:category-ads-all"}, "outboundTag": "block"})
	}
	if bypassRU {
		if fallback == "proxy-node" {
			rules = append(rules, obj{"type": "field", "domain": proxiedDespiteRussianAddress, "outboundTag": "proxy-node"})
		}
		rules = append(rules,
			obj{"type": "field", "domain": []string{"geosite:category-ru"}, "outboundTag": "direct"},
			obj{"type": "field", "ip": []string{"geoip:ru"}, "outboundTag": "direct"},
		)
	}
	rules = append(rules, obj{"type": "field", "network": "tcp,udp", "outboundTag": fallback})
	dns := strings.TrimPrefix(o.DNS, "udp://")
	strategy := "UseIPv4"
	if o.IPv6 {
		strategy = "UseIP"
	}
	var dnsConfig obj
	if len(providerDNS) > 0 {
		servers := append([]any(nil), providerDNS...)
		if dns != "" {
			hasRemote := false
			for _, srv := range servers {
				var a string
				switch x := srv.(type) {
				case string:
					a = x
				case obj:
					a, _ = x["address"].(string)
				}
				if strings.EqualFold(a, dns) {
					hasRemote = true
					break
				}
			}
			if !hasRemote {
				servers = append(servers, formatDnsServerEntry(dns))
			}
		}
		pqs := strategy
		if o.IPv6 && providerQS != "" {
			pqs = providerQS
		}
		dnsConfig = obj{"servers": servers, "enableParallelQuery": true, "queryStrategy": pqs, "tag": "dns-in"}
	} else if o.DirectDNS != "" {
		servers := []any{formatDnsServerEntry(dns), formatDnsServerEntry(o.DirectDNS)}
		dnsConfig = obj{"servers": servers, "queryStrategy": strategy, "tag": "dns-in"}
	} else {
		dnsConfig = obj{"servers": []string{dns}, "queryStrategy": strategy, "tag": "dns-in"}
	}
	if len(r.dnsHosts) > 0 {
		dnsConfig["hosts"] = r.dnsHosts
	}
	outbounds = append(outbounds,
		obj{"tag": "direct", "protocol": "freedom", "settings": obj{"domainStrategy": "UseIP"}},
		obj{"tag": "block", "protocol": "blackhole"},
		obj{"tag": "dns-out", "protocol": "dns", "settings": obj{"nonIPQuery": "skip"}},
	)
	return obj{
		"log":   obj{"loglevel": "none"},
		"stats": obj{},
		"policy": obj{
			"levels": obj{"0": obj{"connIdle": connIdleSeconds, "uplinkOnly": halfClosedSeconds, "downlinkOnly": halfClosedSeconds}},
			"system": obj{"statsOutboundUplink": true, "statsOutboundDownlink": true},
		},
		"dns": dnsConfig,
		"inbounds": []obj{
			{
				"tag":      "http-in",
				"protocol": "http",
				"listen":   "127.0.0.1",
				"port":     httpPort,
				"settings": obj{},
				"sniffing": obj{"enabled": true, "destOverride": []string{"http", "tls", "quic"}, "routeOnly": true},
			},
			{
				"tag":      "socks-in",
				"protocol": "socks",
				"listen":   "127.0.0.1",
				"port":     socksPort,
				"settings": obj{"auth": "noauth", "udp": true},
				"sniffing": obj{"enabled": true, "destOverride": []string{"http", "tls", "quic"}, "routeOnly": true},
			},
			{
				"tag":      "probe-in",
				"protocol": "http",
				"listen":   "127.0.0.1",
				"port":     probePort,
				"settings": obj{"accounts": []obj{{"user": user, "pass": password}}},
			},
		},
		"outbounds": outbounds,
		"routing":   obj{"domainStrategy": "IPIfNonMatch", "rules": rules},
	}
}

// runProxyWorker runs Xray in unprivileged local HTTP+SOCKS5 proxy mode without TUN or firewall changes.
func runProxyWorker() {
	input := bufio.NewReaderSize(os.Stdin, maxFrame+1)
	line, err := input.ReadBytes('\n')
	if err != nil || len(line) > maxFrame {
		return
	}
	var initial struct {
		Config json.RawMessage `json:"config"`
		Group  *OutboundGroup  `json:"group"`
		Status Status          `json:"status"`
	}
	if json.Unmarshal(line, &initial) != nil {
		return
	}
	encoder := json.NewEncoder(os.Stdout)
	fail := func(code string, cause error) {
		initial.Status.State = "failed"
		initial.Status.Error = code
		initial.Status.Detail = detailOf(cause)
		_ = encoder.Encode(initial.Status)
	}
	config, err := serial.LoadJSONConfig(bytes.NewReader(initial.Config))
	if err != nil {
		fail("invalid_configuration", err)
		return
	}
	if err = rewriteGrpcOutbounds(config); err != nil {
		fail("core_initialization_failed", err)
		return
	}
	if err = installLiveFeatures(config); err != nil {
		fail("core_initialization_failed", err)
		return
	}
	installDesktopSystemDialer()
	instance, err := core.New(config)
	if err != nil {
		fail("core_initialization_failed", err)
		return
	}
	lr, ld := extractLiveFeatures(instance)
	live, err := installLiveOutbound(instance, initial.Group)
	if err != nil {
		_ = instance.Close()
		fail("core_initialization_failed", err)
		return
	}
	defer closeInstanceBounded(instance, 2*time.Second)
	if err = instance.Start(); err != nil {
		fail("tunnel_start_failed", err)
		return
	}
	initial.Status.State = "connected"
	initial.Status.Mode = "proxy"
	initial.Status.ConnectedAt = time.Now().UnixMilli()
	manager, _ := instance.GetFeature(stats.ManagerType()).(stats.Manager)
	updates := make(chan workerControl)
	go func() {
		defer close(updates)
		scanner := bufio.NewScanner(input)
		scanner.Buffer(make([]byte, 4096), maxFrame)
		for scanner.Scan() {
			var next workerControl
			if json.Unmarshal(scanner.Bytes(), &next) == nil {
				updates <- next
			}
		}
	}()
	var baseUp, baseDown int64
	counter := func(name string) int64 {
		if manager != nil {
			if c := manager.GetCounter("outbound>>>proxy-node>>>traffic>>>" + name); c != nil {
				return c.Value()
			}
		}
		return 0
	}
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		if initial.Status.State == "connected" {
			initial.Status.Upload = counter("uplink") - baseUp
			initial.Status.Download = counter("downlink") - baseDown
		}
		initial.Status = live.groupStatus(initial.Status)
		if encoder.Encode(initial.Status) != nil {
			return
		}
		if initial.Status.State == "connected" && initial.Status.Error != "" {
			initial.Status.Error = ""
			initial.Status.Detail = ""
		}
		select {
		case next, ok := <-updates:
			if !ok {
				return
			}
			err := applyWorkerControl(instance, live, lr, ld, next)
			if err != nil {
				initial.Status.Error = "hot_swap_failed"
				initial.Status.Detail = detailOf(err)
				initial.Status.AckSeq = next.Seq
				continue
			}
			if next.Disconnect {
				initial.Status = Status{
					Version:       1,
					State:         "disconnected",
					Mode:          "proxy",
					ProbePort:     initial.Status.ProbePort,
					ProbeUser:     initial.Status.ProbeUser,
					ProbePassword: initial.Status.ProbePassword,
					AckSeq:        next.Seq,
				}
			} else {
				wasConnected := initial.Status.State == "connected"
				initial.Status = liveConnectedStatus(initial.Status, next.Status, time.Now().UnixMilli())
				initial.Status.Mode = "proxy"
				initial.Status.AckSeq = next.Seq
				if !wasConnected {
					baseUp = counter("uplink")
					baseDown = counter("downlink")
				}
			}
		case <-ticker.C:
		}
	}
}
