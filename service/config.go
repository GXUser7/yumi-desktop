package main

import (
    "bytes"
    "crypto/rand"
    "encoding/base64"
    "encoding/json"
    "errors"
    "net"
    "net/netip"
    "net/url"
    "regexp"
    "slices"
    "strconv"
    "strings"
)

type Options struct {
    MTU int `json:"mtu"`
    IPv6 bool `json:"ipv6"`
    BypassLAN bool `json:"bypassLan"`
    DNS string `json:"dns"`
    SplitMode string `json:"splitMode"`
    // Process names ("chrome.exe") or, from older settings, absolute paths. See applicationVariants.
    Applications []string `json:"applications"`
    Domains []string `json:"domains"`
    Networks []string `json:"networks"`
    // Block everything outside the tunnel from the moment of connecting until an explicit
    // disconnect, including after the worker dies. Enforced by the service; see firewall/.
    KillSwitch bool `json:"killSwitch"`
    // While connected, the service moves the system timezone onto the server's and silences the
    // system's location sources, restoring both on disconnect. Windows: system_windows.go; the
    // unix builds carry the same contract over timedatectl/systemsetup.
    MatchLocation bool `json:"matchLocation"`
    // Russian sites and addresses go around the tunnel, by the geo databases, whatever the
    // application rules say. Inert until the databases have been downloaded.
    BypassRussia bool `json:"bypassRussia"`
    // The physical adapter the core sends proxy traffic out of. Empty means the adapter Windows
    // itself uses for its default route; anything else is a name from the service's own adapter
    // list, as Xray compares it against Go's interface name.
    OutboundAdapter string `json:"outboundAdapter"`
}

// One physical adapter the core could use to reach the internet, for the settings screen.
type Adapter struct {
    Name string `json:"name"`
    Address string `json:"address,omitempty"`
    Default bool `json:"default,omitempty"`
}
type Request struct {
    Version int `json:"version"`
    Command string `json:"command"`
    NodeID string `json:"nodeId"`
    Outbound map[string]any `json:"outbound"`
    Group *OutboundGroup `json:"group,omitempty"`
    Options *Options `json:"options"`
    // The active server's country, as the app reads it off the flag in its name. Top level
    // rather than inside Options so a hot switch to a server in another country keeps the
    // worker: only this field changes, and the timezone follows it live. See validCountry.
    ServerCountry string `json:"serverCountry"`
    dnsHosts      map[string]string
}
type Status struct {
    Version int `json:"version"`
    State string `json:"state"`
    Error string `json:"error,omitempty"`
    // What the core actually said. The code above is a category the UI can translate; this is the
    // sentence that names the port, the adapter or the field, and without it a tunnel that will
    // not start is unattributable by anyone — the user, the journal, or whoever is reading this.
    Detail string `json:"detail,omitempty"`
    NodeID string `json:"nodeId,omitempty"`
    // Travels with the worker's acknowledged server, including through a rejected hot switch.
    ServerCountry string `json:"serverCountry,omitempty"`
    GroupMember int `json:"groupMember,omitempty"`
    GroupMembers int `json:"groupMembers,omitempty"`
    GroupLatency int `json:"groupLatency,omitempty"`
    ConnectedAt int64 `json:"connectedAt"`
    Upload int64 `json:"upload"`
    Download int64 `json:"download"`
    ProbePort int `json:"probePort"`
    ProbeUser string `json:"probeUser"`
    ProbePassword string `json:"probePassword"`
    // Whether the kill switch is holding traffic right now. It outlives the tunnel on purpose: a
    // worker that died leaves this true and the state "failed", and only a disconnect clears it.
    KillSwitch bool `json:"killSwitch"`
    // The routing databases on disk, for the settings screen. See geo.go.
    GeoReady bool `json:"geoReady"`
    GeoUpdating bool `json:"geoUpdating"`
    GeoUpdatedAt int64 `json:"geoUpdatedAt"`
    GeoBytes int64 `json:"geoBytes"`
    GeoError string `json:"geoError,omitempty"`
    // The location mode as the machine sees it: the timezone the service has put the system
    // into, or the sentence about why it could not. Empty whenever the mode is off.
    SysTimezone string `json:"sysTimezone,omitempty"`
    SysNote string `json:"sysNote,omitempty"`
    // The worker's adapter, reported to the supervisor and never past it: the kill switch has to
    // let this interface through and the supervisor strips it before answering the app. Windows
    // reports the wintun LUID; unix reports the interface name the core created.
    TunLUID uint64 `json:"tunLuid,omitempty"`
    TunName string `json:"tunName,omitempty"`
    // Only answered for the "adapters" command; the once-a-second status poll does not carry them.
    Adapters []Adapter `json:"adapters,omitempty"`
    // Portable runtime mode ("tun" or "proxy") and local proxy endpoints when running in proxy mode.
    Mode string `json:"mode,omitempty"`
    ProxyAddress string `json:"proxyAddress,omitempty"`
    SocksAddress string `json:"socksAddress,omitempty"`
}

const maxFrame = 1024 * 1024
type obj = map[string]any

func decodeRequest(data []byte) (Request, error) {
    var r Request
    d := json.NewDecoder(bytes.NewReader(data)); d.DisallowUnknownFields()
    if len(data) > maxFrame { return r, errors.New("frame_too_large") }
    if err := d.Decode(&r); err != nil { return r, errors.New("invalid_request") }
    if r.Version != 1 { return r, errors.New("unsupported_version") }
    switch r.Command { case "status", "disconnect", "geo_update", "adapters", "shutdown": return r, nil; case "connect": default: return r, errors.New("unknown_command") }
    if r.Options == nil || r.NodeID == "" || len(r.NodeID) > 128 { return r, errors.New("invalid_options") }
    if err := validateOptions(*r.Options); err != nil { return r, err }
    if err := validateOutbound(r.Outbound); err != nil { return r, err }
    if r.Group != nil {
        if len(r.Group.Members) < 1 || len(r.Group.Members) > 64 ||
            (r.Group.Strategy != "cost" && r.Group.Strategy != "fastest") || r.Group.MaxDelayMillis < 0 || r.Group.MaxDelayMillis > 600000 { return r, errors.New("invalid_group") }
        for _, member := range r.Group.Members { if err := validateOutbound(member); err != nil { return r, err } }
    }
    if !validCountry(r.ServerCountry) { return r, errors.New("invalid_country") }
    return r, nil
}

// A server's country, as the app reads it off the flag in its name: two capital letters, or
// nothing at all — a server without a flag only skips the timezone half of the location mode.
func validCountry(code string) bool {
    if code == "" { return true }
    if len(code) != 2 { return false }
    for _, r := range code { if r < 'A' || r > 'Z' { return false } }
    return true
}

func validateOptions(o Options) error {
    if o.MTU < 1280 || o.MTU > 9000 || (o.SplitMode != "ExceptSelected" && o.SplitMode != "OnlySelected") { return errors.New("invalid_options") }
    if len(o.OutboundAdapter) > 256 || strings.ContainsAny(o.OutboundAdapter, "\x00\r\n") || ownAdapter(o.OutboundAdapter) {
        return errors.New("invalid_adapter")
    }
    if len(o.Applications)+len(o.Domains)+len(o.Networks) > 1024 { return errors.New("too_many_rules") }
    for _, p := range o.Applications {
        if !validApplication(p) { return errors.New("invalid_application") }
    }
    for _, d := range o.Domains {
        if !validHost(d) || strings.Contains(d, ":") { return errors.New("invalid_domain") }
    }
    for _, n := range o.Networks {
        if _, err := netip.ParsePrefix(n); err != nil { if _, err = netip.ParseAddr(n); err != nil { return errors.New("invalid_network") } }
    }
    dnsHost := o.DNS
    if strings.Contains(o.DNS, "://") {
        u, err := url.Parse(o.DNS)
        if err != nil || u.User != nil || !validHost(u.Hostname()) || (u.Scheme != "https" && u.Scheme != "tcp" && u.Scheme != "udp") { return errors.New("invalid_dns") }
        dnsHost = u.Hostname()
    } else if !validHost(o.DNS) { return errors.New("invalid_dns") }
    if isForbiddenDNSHost(dnsHost) { return errors.New("invalid_dns") }
    return nil
}

func isForbiddenDNSHost(h string) bool {
    lower := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(h), "."))
    return lower == "localhost" || strings.HasSuffix(lower, ".localhost") || lower == "fakedns"
}

// Yumi's own adapter is never a way out. The prefix form covers the per-connection names older
// builds used, and the exact current name covers every platform — the name differs per OS, and
// macOS names the tunnel after the utun unit it was given. Both the route picker and request
// validation need this answer.
func ownAdapter(name string) bool {
    if name == "" { return false }
    lower := strings.ToLower(name)
    return lower == "yumi" || lower == "yumiportable" || lower == "yumiport" || lower == "utun70" ||
        strings.EqualFold(name, tunAdapterName()) || strings.HasPrefix(lower, "yumi-")
}

func validHost(h string) bool {
    if _, err := netip.ParseAddr(h); err == nil { return true }
    if len(h) == 0 || len(h) > 253 { return false }
    for _, label := range strings.Split(h, ".") {
        if len(label) == 0 || len(label) > 63 || !regexp.MustCompile(`^[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?$`).MatchString(label) { return false }
    }
    return true
}

func validPort(p string) bool {
    if p == "" { return false }
    for _, r := range p { if r < '0' || r > '9' { return false } }
    n, err := strconv.Atoi(p)
    return err == nil && n >= 1 && n <= 65535
}

// Only fields emitted by the desktop's node converter may cross the privilege boundary.
// Inbounds, files, certificates, socket options, APIs and log destinations are service-owned.
//
// The allowlist has to keep up with what the JVM actually emits. Hysteria2's obfuscator and
// congestion controller live under streamSettings.finalmask in this core — `congestion & up &
// down & udphop move to finalmask/quicParams`, as transport_internet.go puts it — and until
// those five names were listed here every salamander or bandwidth-shaped node was refused
// with forbidden_field and reported to the user as unsupported by the core. Nothing added is
// a path, a certificate or a listener; they are transport knobs whose values this same walk
// keeps validating.
func validateOutbound(out obj) error {
    protocol, _ := out["protocol"].(string)
    if !strings.Contains("|vless|vmess|trojan|shadowsocks|hysteria|wireguard|http|socks|", "|"+protocol+"|") || protocol == "" { return errors.New("unsupported_protocol") }
    for k := range out { if k != "tag" && k != "protocol" && k != "settings" && k != "streamSettings" { return errors.New("forbidden_field") } }
    return validateTree(out, 0)
}

var allowedFields = strings.Fields(`tag protocol settings streamSettings vnext address port users id flow encryption security alterId servers password method version secretKey peers endpoint allowedIPs publicKey preSharedKey reserved mtu user pass network tlsSettings realitySettings serverName alpn fingerprint pinnedPeerCertSha256 verifyPeerCertByName shortId spiderX wsSettings grpcSettings httpupgradeSettings xhttpSettings kcpSettings tcpSettings rawSettings hysteriaSettings sockopt auth congestion up down finalmask udp quicParams brutalUp brutalDown type header seed tti uplinkCapacity downlinkCapacity congestion readBufferSize writeBufferSize path host headers serviceName multiMode idle_timeout health_check_timeout permit_without_stream mode udpHop ports interval obfs salamanderPassword udphop`) 

func validateTree(value any, depth int) error {
    if depth > 12 { return errors.New("invalid_outbound") }
    switch v := value.(type) {
    case map[string]any:
        for k, item := range v {
            allowed := false
            for _, field := range allowedFields { if field == k { allowed = true; break } }
            if !allowed || k == "sockopt" { return errors.New("forbidden_field") }
            if k == "headers" {
                headers, ok := item.(map[string]any); if !ok || len(headers) > 32 { return errors.New("invalid_headers") }
                for name, raw := range headers { val, ok := raw.(string); if !ok || len(name) > 128 || len(val) > 4096 || strings.ContainsAny(name+val,"\x00\r\n") { return errors.New("invalid_headers") } }
                continue
            }
            if k == "address" { if host, ok := item.(string); ok && !validHost(host) { return errors.New("invalid_host") } }
            if k == "endpoint" {
                ep, ok := item.(string)
                if !ok { return errors.New("invalid_host") }
                host, port, err := net.SplitHostPort(ep)
                if err != nil || !validHost(host) || !validPort(port) { return errors.New("invalid_host") }
            }
            if err := validateTree(item,depth+1); err != nil { return err }
        }
    case []any:
        if len(v) > 1024 { return errors.New("invalid_outbound") }
        for _, item := range v { if err := validateTree(item,depth+1); err != nil { return err } }
    case string:
        if len(v) > 16384 || strings.ContainsRune(v,0) { return errors.New("invalid_outbound") }
    case nil, bool, float64:
    default: return errors.New("invalid_outbound")
    }
    return nil
}

// The reason, trimmed to something that can cross the pipe and sit on a label. Written by a
// library, so: control characters folded to spaces, runs of whitespace collapsed, and a hard cap.
func detailOf(err error) string {
    if err == nil { return "" }
    cleaned := strings.Map(func(r rune) rune { if r < 0x20 { return ' ' }; return r }, err.Error())
    cleaned = strings.Join(strings.Fields(cleaned), " ")
    if len(cleaned) > 400 { cleaned = cleaned[:400] }
    return cleaned
}

func randomSecret() string { b := make([]byte,24); if _,err := rand.Read(b); err != nil { panic(err) }; return base64.RawURLEncoding.EncodeToString(b) }

// An application rule is a process name — "chrome.exe", the way Clash and the core both think of
// one — or, from settings written before names were accepted, an absolute path to an .exe.
//
// Names rather than paths because the core compares paths byte for byte against what Windows
// reports for the running process, and a path picked out of a shortcut or typed by hand differs
// from that in case often enough to make the rule match nothing. A name also survives the update
// that moves an application into a versioned folder, which is how Discord and its relatives ship.
var applicationName = regexp.MustCompile(`^[^\\/:*?"<>|\x00-\x1f]{1,255}$`)
var applicationPath = regexp.MustCompile(`(?i)^[a-z]:[/\\].*\.exe$`)

func validApplication(p string) bool {
    if strings.ContainsAny(p, "\x00\r\n") { return false }
    if applicationPath.MatchString(p) { return true }
    trimmed := strings.TrimSpace(p)
    return trimmed == p && applicationName.MatchString(p) && strings.Trim(p, ".") != ""
}

// The spellings of an application the core is given.
//
// The core matches a name exactly, case included, against the executable's file name without
// ".exe" (common/net/find_process_windows.go), while Windows itself does not care: "Telegram.exe"
// launched from a shortcut and "telegram.exe" typed into the box are the same program to everyone
// but the router. A name picked from the list arrives spelt as it is on disk; one typed by hand
// arrives as typed, so it is offered in the three spellings people actually use. Paths pass
// through unchanged — they are compared whole, as before.
func applicationVariants(apps []string) []string {
    seen := map[string]bool{}
    out := []string{}
    add := func(v string) { if v != "" && !seen[v] { seen[v] = true; out = append(out, v) } }
    for _, app := range apps {
        if strings.ContainsAny(app, "/\\") { add(strings.ReplaceAll(app, "\\", "/")); continue }
        name := app
        if strings.HasSuffix(strings.ToLower(name), ".exe") { name = name[:len(name)-4] }
        add(name)
        add(strings.ToLower(name))
        if lower := strings.ToLower(name); lower != "" { add(strings.ToUpper(lower[:1]) + lower[1:]) }
    }
    return out
}

// The tunnel's own addresses. Here and only here, because two of the rules below are built from
// them and the adapter is given them, and a subnet spelt in two places drifts.
const (
    tunGatewayV4 = "172.31.255.1/30"
    tunDNSV4     = "172.31.255.2"
    tunSubnetV4  = "172.31.255.0/30"
    tunGatewayV6 = "fdfe:dcba:9876::1/126"
    tunSubnetV6  = "fdfe:dcba:9876::/126"
)

// The private ranges, spelt out rather than taken from geoip:private, so that reaching the router
// or the printer never depends on a database having been downloaded.
var privateRanges = []string{"10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8", "169.254.0.0/16", "fc00::/7", "fe80::/10", "::1/128"}

// Names that go through the proxy even when the address they resolve to is registered in Russia.
//
// The same list as the phone's (XrayConfigFactory.PROXIED_DESPITE_RU_ADDRESS), for the same reason:
// YouTube's video is served from Google Global Cache nodes inside Russian providers, geoip files
// those addresses under RU, and a rule sending them direct sends the player to a node that hangs.
var proxiedDespiteRussianAddress = []string{
    "domain:googlevideo.com", "domain:youtube.com", "domain:youtu.be", "domain:ytimg.com",
    "domain:ggpht.com", "domain:youtube-nocookie.com", "domain:youtubei.googleapis.com",
}

// How long a flow may stay silent, and how long a half-closed one lives, in seconds.
//
// The second is the one that bites. The core's default for both directions is one second
// (features/policy/policy.go), and it is not an idle timeout: it replaces the idle timeout the
// moment either direction finishes, so a connection whose upload is done has one second to receive
// something or be shot. The phone's journal showed push connections rebuilt every few minutes for
// exactly this; a desktop's long-polls and chat sockets have the same shape.
const (
    connIdleSeconds   = 1800
    halfClosedSeconds = 30
)

func buildConfig(r Request, port int, user, password string, geo bool, outbound ...string) obj {
    o := *r.Options
    // "auto" lets the core guess the physical adapter by name, and it can guess VirtualBox
    // Host-Only over a localized Wi-Fi; the supervisor passes the real default-route interface.
    outboundInterface := "auto"
    if len(outbound) > 0 && outbound[0] != "" { outboundInterface = outbound[0] }
    proxy := obj{}; for k,v := range r.Outbound { proxy[k] = v }; proxy["tag"] = "proxy-node"
    rules := []obj{
        {"type":"field", "inboundTag":[]string{"dns-in","probe-in"}, "outboundTag":"proxy-node"},
        {"type":"field", "port":"53", "outboundTag":"dns-out"},
        // Everything else addressed to the tunnel's own subnet is dropped, because sending it
        // anywhere sends it round. Its broadcast address belongs to the adapter, so a datagram for
        // it that the LAN rule sent direct came straight back into the tunnel as a new flow — the
        // phone's journal caught that loop eating every UDP port it had.
        {"type":"field", "ip":[]string{tunSubnetV4, tunSubnetV6}, "outboundTag":"block"},
    }
    if !o.IPv6 { rules = append(rules, obj{"type":"field","ip":[]string{"::/0"},"outboundTag":"block"}) }
    if o.BypassLAN { rules = append(rules, obj{"type":"field","ip":privateRanges,"outboundTag":"direct"}) }
    target, fallback := "direct", "proxy-node"
    if o.SplitMode == "OnlySelected" { target, fallback = fallback, target }
    // Separate rules implement OR across applications, domains and networks.
    //
    // What the user typed by name or address comes first: it is the most specific thing anybody
    // said. The geo databases come next and then the applications, which is the point of having
    // them — a browser sent wholly through the tunnel still opens Russian sites directly.
    if len(o.Domains)>0 { domains:=[]string{}; for _,d := range o.Domains { domains=append(domains,"domain:"+d) }; rules=append(rules,obj{"type":"field","domain":domains,"outboundTag":target}) }
    if len(o.Networks)>0 { rules=append(rules,obj{"type":"field","ip":o.Networks,"outboundTag":target}) }
    apps := applicationVariants(o.Applications)
    if o.SplitMode == "ExceptSelected" && !o.KillSwitch {
        for _, self := range applicationVariants([]string{"Yumi.exe", "yumi-service.exe"}) {
            if !slices.Contains(apps, self) { apps = append(apps, self) }
        }
    }
    appRule := func() { if len(apps)>0 { rules=append(rules,obj{"type":"field","process":apps,"outboundTag":target}) } }
    if o.SplitMode == "ExceptSelected" {
        // Applications sent around the tunnel go around it for everything, YouTube included, so
        // they are named before the exception below can catch them.
        appRule()
        if geo { rules=append(rules,obj{"type":"field","domain":proxiedDespiteRussianAddress,"outboundTag":"proxy-node"}) }
    } else if geo && len(apps)>0 {
        // Only the chosen applications ride the tunnel here, so the YouTube exception is theirs
        // alone: everything else is direct anyway and must stay so.
        rules=append(rules,obj{"type":"field","domain":proxiedDespiteRussianAddress,"process":apps,"outboundTag":"proxy-node"})
    }
    if geo {
        rules=append(rules,
            obj{"type":"field","domain":[]string{"geosite:category-ru"},"outboundTag":"direct"},
            obj{"type":"field","ip":[]string{"geoip:ru"},"outboundTag":"direct"},
        )
    }
    if o.SplitMode == "OnlySelected" { appRule() }
    rules=append(rules,obj{"type":"field","network":"tcp,udp","outboundTag":fallback})
    dns:=strings.TrimPrefix(o.DNS,"udp://")
    strategy:="UseIPv4"; if o.IPv6 { strategy="UseIP" }
    // The adapter is only given the families the user asked for, and this is not tidiness.
    //
    // The core sets the routes before it assigns the addresses, in one call for both families,
    // and Windows answers a route it cannot place with ERROR_NOT_FOUND — "Element not found" —
    // which fails the whole batch. So on a machine with IPv6 switched off, asking for `::/1`
    // alongside the v4 halves did not merely skip the v6 route: it took the tunnel down with it,
    // and the only thing the user ever saw was that it would not start.
    //
    // Asking for a v6 address and v6 routes while the app's own setting says IPv6 is off was
    // wrong on its own terms too. Now the switch means what it says.
    gateway:=[]string{tunGatewayV4}
    routes:=[]string{"0.0.0.0/1","128.0.0.0/1"}
    if o.IPv6 {
        gateway=append(gateway,tunGatewayV6)
        routes=append(routes,"::/1","8000::/1")
    }
    dnsConfig := obj{"servers":[]string{dns},"queryStrategy":strategy,"tag":"dns-in"}
    if len(r.dnsHosts) > 0 { dnsConfig["hosts"] = r.dnsHosts }
    return obj{
        "log":obj{"loglevel":"none"},
        "stats":obj{},
        "policy":obj{
            "levels":obj{"0":obj{"connIdle":connIdleSeconds,"uplinkOnly":halfClosedSeconds,"downlinkOnly":halfClosedSeconds}},
            "system":obj{"statsOutboundUplink":true,"statsOutboundDownlink":true},
        },
        "dns":dnsConfig,
        "inbounds":[]obj{
            {"tag":"tun-in","protocol":"tun","settings":obj{"name":tunAdapterName(),"desc":"Yumi VPN","mtu":o.MTU,
                "gateway":gateway, "dns":[]string{tunDNSV4},
                "autoSystemRoutingTable":routes,"autoOutboundsInterface":outboundInterface},
                "sniffing":obj{"enabled":true,"destOverride":[]string{"http","tls","quic"},"routeOnly":true}},
            {"tag":"probe-in","protocol":"http","listen":"127.0.0.1","port":port,"settings":obj{"accounts":[]obj{{"user":user,"pass":password}}}},
        },
        "outbounds":[]obj{proxy,{"tag":"direct","protocol":"freedom","settings":obj{"domainStrategy":"UseIP"}},{"tag":"block","protocol":"blackhole"},{"tag":"dns-out","protocol":"dns","settings":obj{"nonIPQuery":"skip"}}},
        "routing":obj{"domainStrategy":"IPIfNonMatch","rules":rules},
    }
}

func freePort() (int,error) { l,err:=net.Listen("tcp4","127.0.0.1:0"); if err!=nil{return 0,err}; defer l.Close();return l.Addr().(*net.TCPAddr).Port,nil }
