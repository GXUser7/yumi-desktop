package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const (
	bootstrapPositiveTTL           = 5 * time.Minute
	bootstrapNegativeTTL           = 20 * time.Second
	bootstrapEndpointFailThreshold = 2
	bootstrapEndpointBackoff       = 45 * time.Second
	bootstrapDoHHedgeDelay         = 250 * time.Millisecond
	bootstrapFallbackHedgeDelay    = 900 * time.Millisecond
	bootstrapDirectHedgeDelay      = 250 * time.Millisecond
	bootstrapMaxParallelHosts      = 16
)

var (
	bootstrapDNSServers = []string{"1.1.1.1:53", "8.8.8.8:53"}
	defaultDoHEndpoints = []string{"https://1.1.1.1/dns-query", "https://8.8.8.8/dns-query"}
	dnsTransactionID    atomic.Uint32
	errDNSTruncated     = errors.New("dns response truncated")
)

type bootstrapCacheKey struct {
	host       string
	preferIPv6 bool
	bypassOS   bool
	iface      string
	dohURL     string
	dnsServers string
}

type bootstrapCacheEntry struct {
	addr      netip.Addr
	ok        bool
	expiresAt time.Time
}

type bootstrapInFlightCall struct {
	done chan struct{}
	addr netip.Addr
	err  error
}

type bootstrapEndpointHealth struct {
	failures     int
	backoffUntil time.Time
}

type bootstrapTransportKey struct {
	iface    string
	dialAddr string
}

var (
	bootstrapCacheMu  sync.Mutex
	bootstrapCache    = map[bootstrapCacheKey]bootstrapCacheEntry{}
	bootstrapInFlight = map[bootstrapCacheKey]*bootstrapInFlightCall{}

	bootstrapHealthMu sync.Mutex
	bootstrapHealth   = map[string]*bootstrapEndpointHealth{}

	bootstrapTransportMu sync.Mutex
	bootstrapTransports  = map[bootstrapTransportKey]*http.Transport{}
)

func resetBootstrapDNSCache() {
	bootstrapCacheMu.Lock()
	clear(bootstrapCache)
	clear(bootstrapInFlight)
	bootstrapCacheMu.Unlock()

	bootstrapHealthMu.Lock()
	clear(bootstrapHealth)
	bootstrapHealthMu.Unlock()

	bootstrapTransportMu.Lock()
	for k, tr := range bootstrapTransports {
		tr.CloseIdleConnections()
		delete(bootstrapTransports, k)
	}
	bootstrapTransportMu.Unlock()
}

func isBootstrapEndpointBackedOff(endpoint string, now time.Time) bool {
	bootstrapHealthMu.Lock()
	defer bootstrapHealthMu.Unlock()
	h := bootstrapHealth[endpoint]
	return h != nil && now.Before(h.backoffUntil)
}

func recordBootstrapEndpointSuccess(endpoint string) {
	bootstrapHealthMu.Lock()
	if h := bootstrapHealth[endpoint]; h != nil {
		h.failures = 0
		h.backoffUntil = time.Time{}
	}
	bootstrapHealthMu.Unlock()
}

func recordBootstrapEndpointFailure(endpoint string, now time.Time) {
	bootstrapHealthMu.Lock()
	h := bootstrapHealth[endpoint]
	if h == nil {
		h = &bootstrapEndpointHealth{}
		bootstrapHealth[endpoint] = h
	}
	h.failures++
	if h.failures >= bootstrapEndpointFailThreshold {
		h.backoffUntil = now.Add(bootstrapEndpointBackoff)
	}
	bootstrapHealthMu.Unlock()
}

func pooledBootstrapTransport(outboundIface, dialHost, port string) *http.Transport {
	dialAddr := net.JoinHostPort(dialHost, port)
	key := bootstrapTransportKey{iface: outboundIface, dialAddr: dialAddr}
	bootstrapTransportMu.Lock()
	defer bootstrapTransportMu.Unlock()
	if tr, ok := bootstrapTransports[key]; ok {
		return tr
	}
	if len(bootstrapTransports) >= 32 {
		for k, tr := range bootstrapTransports {
			tr.CloseIdleConnections()
			delete(bootstrapTransports, k)
			if len(bootstrapTransports) < 16 {
				break
			}
		}
	}
	tr := &http.Transport{
		Proxy:                 nil,
		MaxIdleConns:          16,
		MaxIdleConnsPerHost:   8,
		IdleConnTimeout:       60 * time.Second,
		TLSHandshakeTimeout:   2 * time.Second,
		ResponseHeaderTimeout: 2 * time.Second,
		ForceAttemptHTTP2:     true,
		DialContext: func(dialCtx context.Context, network, _ string) (net.Conn, error) {
			d := bootstrapDialer(outboundIface, dialAddr)
			return d.DialContext(dialCtx, network, dialAddr)
		},
	}
	bootstrapTransports[key] = tr
	return tr
}

func nextDNSID() uint16 {
	return uint16(dnsTransactionID.Add(1))
}

func resolveBootstrapHost(ctx context.Context, host string, preferIPv6, bypassDnscache bool, outboundIfaces ...string) (netip.Addr, error) {
	host = strings.TrimSuffix(strings.TrimSpace(host), ".")
	if host == "" {
		return netip.Addr{}, errors.New("empty host")
	}
	if addr, err := netip.ParseAddr(host); err == nil {
		return addr.Unmap(), nil
	}
	outboundIface := ""
	if len(outboundIfaces) > 0 {
		outboundIface = outboundIfaces[0]
	}
	key := bootstrapCacheKey{
		host:       strings.ToLower(host),
		preferIPv6: preferIPv6,
		bypassOS:   bypassDnscache,
		iface:      outboundIface,
		dohURL:     "__direct__",
		dnsServers: strings.Join(bootstrapDNSServers, ","),
	}
	return resolveBootstrapCached(ctx, key, host, func(callCtx context.Context) (netip.Addr, error) {
		if !bypassDnscache {
			lookupCtx, cancel := context.WithTimeout(callCtx, 2*time.Second)
			network := "ip4"
			if preferIPv6 {
				network = "ip"
			}
			addrs, err := net.DefaultResolver.LookupNetIP(lookupCtx, network, host)
			cancel()
			if err == nil {
				if picked, ok := pickResolvedAddr(addrs, preferIPv6); ok {
					return picked, nil
				}
			}
		}
		return resolveDirectRFC1035(callCtx, host, preferIPv6, outboundIface)
	})
}

func resolveBootstrapCached(
	ctx context.Context,
	key bootstrapCacheKey,
	host string,
	resolveFn func(context.Context) (netip.Addr, error),
) (netip.Addr, error) {
	now := time.Now()
	bootstrapCacheMu.Lock()
	if cached, ok := bootstrapCache[key]; ok && now.Before(cached.expiresAt) {
		bootstrapCacheMu.Unlock()
		if cached.ok {
			return cached.addr, nil
		}
		return netip.Addr{}, fmt.Errorf("cached negative DNS entry for %s", host)
	}
	if inflight, ok := bootstrapInFlight[key]; ok {
		bootstrapCacheMu.Unlock()
		select {
		case <-inflight.done:
			return inflight.addr, inflight.err
		case <-ctx.Done():
			return netip.Addr{}, ctx.Err()
		}
	}
	call := &bootstrapInFlightCall{done: make(chan struct{})}
	bootstrapInFlight[key] = call
	bootstrapCacheMu.Unlock()

	addr, err := resolveFn(ctx)

	// Cache valid answers and clean failures, but never poison the cache on caller cancellation.
	bootstrapCacheMu.Lock()
	if err == nil && addr.IsValid() {
		if len(bootstrapCache) > 512 {
			clear(bootstrapCache)
		}
		bootstrapCache[key] = bootstrapCacheEntry{
			addr:      addr,
			ok:        true,
			expiresAt: time.Now().Add(bootstrapPositiveTTL),
		}
	} else if ctx.Err() == nil {
		bootstrapCache[key] = bootstrapCacheEntry{
			ok:        false,
			expiresAt: time.Now().Add(bootstrapNegativeTTL),
		}
	}
	call.addr = addr
	call.err = err
	delete(bootstrapInFlight, key)
	close(call.done)
	bootstrapCacheMu.Unlock()

	return addr, err
}

func pickResolvedAddr(addrs []netip.Addr, preferIPv6 bool) (netip.Addr, bool) {
	var fallback netip.Addr
	for _, addr := range addrs {
		addr = addr.Unmap()
		if !addr.IsValid() || addr.IsUnspecified() {
			continue
		}
		if addr.Is4() {
			return addr, true
		}
		if preferIPv6 && !fallback.IsValid() {
			fallback = addr
		}
	}
	return fallback, fallback.IsValid()
}

func resolveDirectRFC1035(ctx context.Context, host string, preferIPv6 bool, outboundIface string) (netip.Addr, error) {
	lookupCtx, cancel := context.WithTimeout(ctx, 2500*time.Millisecond)
	defer cancel()

	servers := append([]string(nil), bootstrapDNSServers...)
	if len(servers) == 0 {
		return netip.Addr{}, fmt.Errorf("no DNS servers configured for %s", host)
	}

	if !preferIPv6 {
		return resolveDirectRFC1035QType(lookupCtx, servers, host, dnsmessage.TypeA, outboundIface)
	}

	// Query A and AAAA concurrently when IPv6 is enabled, preferring IPv4 if available.
	type res struct {
		addr netip.Addr
		err  error
	}
	chA := make(chan res, 1)
	chAAAA := make(chan res, 1)
	go func() {
		a, err := resolveDirectRFC1035QType(lookupCtx, servers, host, dnsmessage.TypeA, outboundIface)
		chA <- res{a, err}
	}()
	go func() {
		a, err := resolveDirectRFC1035QType(lookupCtx, servers, host, dnsmessage.TypeAAAA, outboundIface)
		chAAAA <- res{a, err}
	}()

	var resA, resAAAA res
	gotA, gotAAAA := false, false
	for !gotA || !gotAAAA {
		select {
		case resA = <-chA:
			gotA = true
			if resA.err == nil && resA.addr.IsValid() {
				cancel()
				return resA.addr, nil
			}
		case resAAAA = <-chAAAA:
			gotAAAA = true
			if resAAAA.err == nil && resAAAA.addr.IsValid() && gotA {
				return resAAAA.addr, nil
			}
		case <-lookupCtx.Done():
			if gotAAAA && resAAAA.err == nil && resAAAA.addr.IsValid() {
				return resAAAA.addr, nil
			}
			return netip.Addr{}, lookupCtx.Err()
		}
	}
	if resAAAA.err == nil && resAAAA.addr.IsValid() {
		return resAAAA.addr, nil
	}
	if resA.err != nil {
		return netip.Addr{}, resA.err
	}
	if resAAAA.err != nil {
		return netip.Addr{}, resAAAA.err
	}
	return netip.Addr{}, fmt.Errorf("no DNS record for %s", host)
}

func resolveDirectRFC1035QType(ctx context.Context, servers []string, host string, qtype dnsmessage.Type, outboundIface string) (netip.Addr, error) {
	if len(servers) == 1 {
		return queryDNSServer(ctx, servers[0], host, qtype, outboundIface)
	}
	raceCtx, raceCancel := context.WithCancel(ctx)
	defer raceCancel()

	type outcome struct {
		addr netip.Addr
		err  error
	}
	results := make(chan outcome, len(servers))
	launched := 0

	startServer := func(server string) {
		launched++
		go func(srv string) {
			addr, err := queryDNSServer(raceCtx, srv, host, qtype, outboundIface)
			results <- outcome{addr: addr, err: err}
		}(server)
	}

	// Start the primary server immediately and hedge subsequent servers quickly if the primary
	// stalls or fails, avoiding a 1.5s serial stall on a blackholed resolver.
	startServer(servers[0])
	nextIdx := 1
	var lastErr error
	completed := 0

	hedgeTimer := time.NewTimer(bootstrapDirectHedgeDelay)
	defer hedgeTimer.Stop()

	for completed < len(servers) {
		if nextIdx < len(servers) {
			select {
			case out := <-results:
				completed++
				if out.err == nil && out.addr.IsValid() {
					raceCancel()
					return out.addr, nil
				}
				if out.err != nil {
					lastErr = out.err
				}
				if completed == launched && nextIdx < len(servers) {
					startServer(servers[nextIdx])
					nextIdx++
					if !hedgeTimer.Stop() {
						select {
						case <-hedgeTimer.C:
						default:
						}
					}
					if nextIdx < len(servers) {
						hedgeTimer.Reset(bootstrapDirectHedgeDelay)
					}
				}
			case <-hedgeTimer.C:
				startServer(servers[nextIdx])
				nextIdx++
				if nextIdx < len(servers) {
					hedgeTimer.Reset(bootstrapDirectHedgeDelay)
				}
			case <-raceCtx.Done():
				return netip.Addr{}, raceCtx.Err()
			}
		} else {
			select {
			case out := <-results:
				completed++
				if out.err == nil && out.addr.IsValid() {
					raceCancel()
					return out.addr, nil
				}
				if out.err != nil {
					lastErr = out.err
				}
			case <-raceCtx.Done():
				return netip.Addr{}, raceCtx.Err()
			}
		}
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("no DNS record for %s", host)
	}
	return netip.Addr{}, lastErr
}

func buildDNSQuery(host string, qtype dnsmessage.Type) (uint16, []byte, error) {
	fqdn := strings.TrimSuffix(host, ".") + "."
	name, err := dnsmessage.NewName(fqdn)
	if err != nil {
		return 0, nil, err
	}
	id := nextDNSID()
	b := dnsmessage.NewBuilder(make([]byte, 0, 128), dnsmessage.Header{
		ID:               id,
		RecursionDesired: true,
	})
	b.EnableCompression()
	if err := b.StartQuestions(); err != nil {
		return 0, nil, err
	}
	if err := b.Question(dnsmessage.Question{
		Name:  name,
		Type:  qtype,
		Class: dnsmessage.ClassINET,
	}); err != nil {
		return 0, nil, err
	}
	wire, err := b.Finish()
	if err != nil {
		return 0, nil, err
	}
	return id, wire, nil
}

func parseDNSAnswer(resp []byte, expectedID uint16, qtype dnsmessage.Type) (netip.Addr, error) {
	var p dnsmessage.Parser
	header, err := p.Start(resp)
	if err != nil {
		return netip.Addr{}, err
	}
	if header.ID != expectedID || !header.Response {
		return netip.Addr{}, errors.New("unexpected dns header")
	}
	if header.Truncated {
		return netip.Addr{}, errDNSTruncated
	}
	if header.RCode != dnsmessage.RCodeSuccess {
		return netip.Addr{}, fmt.Errorf("dns rcode %v", header.RCode)
	}
	if err := p.SkipAllQuestions(); err != nil {
		return netip.Addr{}, err
	}
	for {
		ah, err := p.AnswerHeader()
		if errors.Is(err, dnsmessage.ErrSectionDone) {
			break
		}
		if err != nil {
			return netip.Addr{}, err
		}
		switch ah.Type {
		case dnsmessage.TypeA:
			rec, err := p.AResource()
			if err != nil {
				return netip.Addr{}, err
			}
			if qtype == dnsmessage.TypeA {
				addr := netip.AddrFrom4(rec.A)
				if addr.IsValid() && !addr.IsUnspecified() {
					return addr, nil
				}
			}
		case dnsmessage.TypeAAAA:
			rec, err := p.AAAAResource()
			if err != nil {
				return netip.Addr{}, err
			}
			if qtype == dnsmessage.TypeAAAA {
				addr := netip.AddrFrom16(rec.AAAA).Unmap()
				if addr.IsValid() && !addr.IsUnspecified() {
					return addr, nil
				}
			}
		default:
			if err := p.SkipAnswer(); err != nil {
				return netip.Addr{}, err
			}
		}
	}
	return netip.Addr{}, fmt.Errorf("no matching answer for type %v", qtype)
}

func bootstrapDialer(outboundIface, server string) net.Dialer {
	d := net.Dialer{Timeout: 1500 * time.Millisecond}
	if outboundIface == "" {
		return d
	}
	if host, _, err := net.SplitHostPort(server); err == nil {
		if ip, err := netip.ParseAddr(host); err == nil && ip.IsLoopback() {
			return d
		}
	}
	iface, err := net.InterfaceByName(outboundIface)
	if err != nil {
		return d
	}
	d.Control = func(network, address string, c syscall.RawConn) error {
		var bindErr error
		if err := c.Control(func(fd uintptr) {
			bindErr = bindBootstrapSocket(fd, network, address, iface)
		}); err != nil {
			return err
		}
		return bindErr
	}
	return d
}

func queryDNSServer(ctx context.Context, server, host string, qtype dnsmessage.Type, outboundIface string) (netip.Addr, error) {
	id, wire, err := buildDNSQuery(host, qtype)
	if err != nil {
		return netip.Addr{}, err
	}
	udpCtx := ctx
	var udpCancel context.CancelFunc
	if deadline, ok := ctx.Deadline(); ok {
		if rem := time.Until(deadline); rem > 100*time.Millisecond {
			udpCtx, udpCancel = context.WithTimeout(ctx, rem*7/10)
		}
	}
	addr, err := queryDNSUDP(udpCtx, server, id, wire, qtype, outboundIface)
	if udpCancel != nil {
		udpCancel()
	}
	if err == nil {
		return addr, nil
	}
	if ctx.Err() != nil {
		return netip.Addr{}, err
	}
	if tcpAddr, tcpErr := queryDNSTCP(ctx, server, id, wire, qtype, outboundIface); tcpErr == nil {
		return tcpAddr, nil
	}
	return netip.Addr{}, err
}

func queryDNSUDP(ctx context.Context, server string, id uint16, wire []byte, qtype dnsmessage.Type, outboundIface string) (netip.Addr, error) {
	dialer := bootstrapDialer(outboundIface, server)
	conn, err := dialer.DialContext(ctx, "udp4", server)
	if err != nil {
		return netip.Addr{}, err
	}
	defer conn.Close()
	if deadline, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(deadline)
	}
	if _, err := conn.Write(wire); err != nil {
		return netip.Addr{}, err
	}
	buf := make([]byte, 4096)
	n, err := conn.Read(buf)
	if err != nil {
		return netip.Addr{}, err
	}
	return parseDNSAnswer(buf[:n], id, qtype)
}

func queryDNSTCP(ctx context.Context, server string, id uint16, wire []byte, qtype dnsmessage.Type, outboundIface string) (netip.Addr, error) {
	dialer := bootstrapDialer(outboundIface, server)
	conn, err := dialer.DialContext(ctx, "tcp4", server)
	if err != nil {
		return netip.Addr{}, err
	}
	defer conn.Close()
	if deadline, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(deadline)
	}
	packet := make([]byte, 2+len(wire))
	binary.BigEndian.PutUint16(packet[:2], uint16(len(wire)))
	copy(packet[2:], wire)
	if _, err := conn.Write(packet); err != nil {
		return netip.Addr{}, err
	}
	var length [2]byte
	if _, err := io.ReadFull(conn, length[:]); err != nil {
		return netip.Addr{}, err
	}
	size := int(binary.BigEndian.Uint16(length[:]))
	if size == 0 {
		return netip.Addr{}, errors.New("empty tcp dns response")
	}
	resp := make([]byte, size)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return netip.Addr{}, err
	}
	return parseDNSAnswer(resp, id, qtype)
}

func queryDNSDoH(ctx context.Context, dohURL, host string, qtype dnsmessage.Type, outboundIface string) (netip.Addr, error) {
	u, err := url.Parse(strings.TrimSpace(dohURL))
	if err != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Hostname() == "" || u.User != nil {
		return netip.Addr{}, errors.New("invalid DoH URL")
	}
	loopbackTest := isLoopbackTestDoH(u)
	if isForbiddenDNSHost(u.Hostname()) && !loopbackTest {
		return netip.Addr{}, errors.New("forbidden DoH host")
	}
	id, wire, err := buildDNSQuery(host, qtype)
	if err != nil {
		return netip.Addr{}, err
	}
	targetHost := u.Hostname()
	port := u.Port()
	if port == "" {
		if u.Scheme == "https" {
			port = "443"
		} else {
			port = "80"
		}
	}
	dialHost := targetHost
	if _, err := netip.ParseAddr(targetHost); err != nil && !loopbackTest {
		if resolvedHost, resErr := resolveDirectRFC1035(ctx, targetHost, false, outboundIface); resErr == nil && resolvedHost.IsValid() {
			dialHost = resolvedHost.String()
		}
	}

	var client *http.Client
	if loopbackTest {
		// Loopback test servers are ephemeral; keep per-call transport so CloseIdleConnections is clean.
		tr := &http.Transport{
			Proxy:               nil,
			DisableKeepAlives:   true,
			TLSHandshakeTimeout: 2 * time.Second,
			DialContext: func(dialCtx context.Context, network, _ string) (net.Conn, error) {
				addr := net.JoinHostPort(dialHost, port)
				d := bootstrapDialer(outboundIface, addr)
				return d.DialContext(dialCtx, network, addr)
			},
		}
		defer tr.CloseIdleConnections()
		client = &http.Client{Transport: tr, Timeout: 2 * time.Second}
	} else {
		client = &http.Client{
			Transport: pooledBootstrapTransport(outboundIface, dialHost, port),
			Timeout:   2 * time.Second,
		}
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, u.String(), bytes.NewReader(wire))
	if err != nil {
		return netip.Addr{}, err
	}
	req.Header.Set("Content-Type", "application/dns-message")
	req.Header.Set("Accept", "application/dns-message")
	resp, err := client.Do(req)
	if err != nil {
		if !loopbackTest && ctx.Err() == nil {
			recordBootstrapEndpointFailure(dohURL, time.Now())
		}
		return netip.Addr{}, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		if !loopbackTest && (resp.StatusCode >= 500 || resp.StatusCode == http.StatusTooManyRequests) {
			recordBootstrapEndpointFailure(dohURL, time.Now())
		}
		return netip.Addr{}, fmt.Errorf("DoH HTTP %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if err != nil {
		return netip.Addr{}, err
	}
	if !loopbackTest {
		recordBootstrapEndpointSuccess(dohURL)
	}
	return parseDNSAnswer(body, id, qtype)
}

func isLoopbackTestDoH(u *url.URL) bool {
	if u == nil || u.Scheme != "http" {
		return false
	}
	ip, err := netip.ParseAddr(u.Hostname())
	return err == nil && ip.IsLoopback()
}

func queryDoHPreferV4(ctx context.Context, endpoint, host string, preferIPv6 bool, outboundIface string) (netip.Addr, error) {
	if !preferIPv6 {
		return queryDNSDoH(ctx, endpoint, host, dnsmessage.TypeA, outboundIface)
	}
	type res struct {
		addr netip.Addr
		err  error
	}
	qCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	chA := make(chan res, 1)
	chAAAA := make(chan res, 1)
	go func() {
		a, err := queryDNSDoH(qCtx, endpoint, host, dnsmessage.TypeA, outboundIface)
		chA <- res{a, err}
	}()
	go func() {
		a, err := queryDNSDoH(qCtx, endpoint, host, dnsmessage.TypeAAAA, outboundIface)
		chAAAA <- res{a, err}
	}()
	var resA, resAAAA res
	gotA, gotAAAA := false, false
	for !gotA || !gotAAAA {
		select {
		case resA = <-chA:
			gotA = true
			if resA.err == nil && resA.addr.IsValid() {
				cancel()
				return resA.addr, nil
			}
		case resAAAA = <-chAAAA:
			gotAAAA = true
			if resAAAA.err == nil && resAAAA.addr.IsValid() && gotA {
				return resAAAA.addr, nil
			}
		case <-qCtx.Done():
			if gotAAAA && resAAAA.err == nil && resAAAA.addr.IsValid() {
				return resAAAA.addr, nil
			}
			return netip.Addr{}, qCtx.Err()
		}
	}
	if resAAAA.err == nil && resAAAA.addr.IsValid() {
		return resAAAA.addr, nil
	}
	if resA.err != nil {
		return netip.Addr{}, resA.err
	}
	return netip.Addr{}, resAAAA.err
}

func resolveHostWithDoH(ctx context.Context, host string, preferIPv6, bypassDnscache bool, outboundIface, dohURL string) (netip.Addr, error) {
	host = strings.TrimSuffix(strings.TrimSpace(host), ".")
	if host == "" {
		return netip.Addr{}, errors.New("empty host")
	}
	if addr, err := netip.ParseAddr(host); err == nil {
		return addr.Unmap(), nil
	}
	cleanDoH := strings.TrimSpace(dohURL)
	key := bootstrapCacheKey{
		host:       strings.ToLower(host),
		preferIPv6: preferIPv6,
		bypassOS:   bypassDnscache,
		iface:      outboundIface,
		dohURL:     cleanDoH,
		dnsServers: strings.Join(bootstrapDNSServers, ","),
	}
	return resolveBootstrapCached(ctx, key, host, func(callCtx context.Context) (netip.Addr, error) {
		return resolveHostWithDoHUncached(callCtx, host, preferIPv6, bypassDnscache, outboundIface, cleanDoH)
	})
}

func resolveHostWithDoHUncached(ctx context.Context, host string, preferIPv6, bypassDnscache bool, outboundIface, cleanDoH string) (netip.Addr, error) {
	var endpoints []string
	now := time.Now()
	if cleanDoH != "" {
		u, _ := url.Parse(cleanDoH)
		if isLoopbackTestDoH(u) || !isBootstrapEndpointBackedOff(cleanDoH, now) {
			endpoints = append(endpoints, cleanDoH)
		}
	} else if len(bootstrapDNSServers) >= 2 && bootstrapDNSServers[0] == "1.1.1.1:53" && bootstrapDNSServers[1] == "8.8.8.8:53" {
		for _, ep := range defaultDoHEndpoints {
			if !isBootstrapEndpointBackedOff(ep, now) {
				endpoints = append(endpoints, ep)
			}
		}
	}

	if len(endpoints) == 0 {
		return resolveBootstrapHost(ctx, host, preferIPv6, bypassDnscache, outboundIface)
	}

	// Single custom DoH endpoint (or only one healthy default endpoint): query with tight timeout,
	// falling back to direct/OS bootstrap DNS if it fails.
	if len(endpoints) == 1 {
		attemptCtx, cancel := context.WithTimeout(ctx, 1800*time.Millisecond)
		addr, err := queryDoHPreferV4(attemptCtx, endpoints[0], host, preferIPv6, outboundIface)
		cancel()
		if err == nil && addr.IsValid() {
			return addr, nil
		}
		if ctx.Err() != nil {
			return netip.Addr{}, ctx.Err()
		}
		return resolveBootstrapHost(ctx, host, preferIPv6, bypassDnscache, outboundIface)
	}

	// Multiple DoH endpoints: hedge across them (250ms delay) and hedge direct bootstrap fallback
	// (900ms) so a DPI-blocked 1.1.1.1 never burns 2.5-4.0s on every connect or server swap.
	raceCtx, raceCancel := context.WithCancel(ctx)
	defer raceCancel()

	type outcome struct {
		addr netip.Addr
		err  error
	}
	totalAttempts := len(endpoints) + 1
	results := make(chan outcome, totalAttempts)
	launched := 0

	startAttempt := func(idx int) {
		launched++
		if idx < len(endpoints) {
			ep := endpoints[idx]
			go func() {
				attemptCtx, cancel := context.WithTimeout(raceCtx, 1800*time.Millisecond)
				addr, err := queryDoHPreferV4(attemptCtx, ep, host, preferIPv6, outboundIface)
				cancel()
				results <- outcome{addr: addr, err: err}
			}()
			return
		}
		go func() {
			addr, err := resolveBootstrapHost(raceCtx, host, preferIPv6, bypassDnscache, outboundIface)
			results <- outcome{addr: addr, err: err}
		}()
	}

	startAttempt(0)
	nextIdx := 1
	completed := 0
	var lastErr error

	nextDelay := func(idx int) time.Duration {
		if idx < len(endpoints) {
			return bootstrapDoHHedgeDelay
		}
		return bootstrapFallbackHedgeDelay - bootstrapDoHHedgeDelay
	}
	timer := time.NewTimer(nextDelay(nextIdx))
	defer timer.Stop()

	for completed < totalAttempts {
		if nextIdx < totalAttempts {
			select {
			case out := <-results:
				completed++
				if out.err == nil && out.addr.IsValid() {
					raceCancel()
					return out.addr, nil
				}
				if out.err != nil {
					lastErr = out.err
				}
				if completed == launched && nextIdx < totalAttempts {
					startAttempt(nextIdx)
					nextIdx++
					if !timer.Stop() {
						select {
						case <-timer.C:
						default:
						}
					}
					if nextIdx < totalAttempts {
						timer.Reset(nextDelay(nextIdx))
					}
				}
			case <-timer.C:
				startAttempt(nextIdx)
				nextIdx++
				if nextIdx < totalAttempts {
					timer.Reset(nextDelay(nextIdx))
				}
			case <-raceCtx.Done():
				return netip.Addr{}, raceCtx.Err()
			}
		} else {
			select {
			case out := <-results:
				completed++
				if out.err == nil && out.addr.IsValid() {
					raceCancel()
					return out.addr, nil
				}
				if out.err != nil {
					lastErr = out.err
				}
			case <-raceCtx.Done():
				return netip.Addr{}, raceCtx.Err()
			}
		}
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("no DNS record for %s", host)
	}
	return netip.Addr{}, lastErr
}

func cloneRequestForConnect(r Request) Request {
	cloned := r
	if r.Options != nil {
		o := *r.Options
		o.Applications = append([]string(nil), r.Options.Applications...)
		o.Domains = append([]string(nil), r.Options.Domains...)
		o.Networks = append([]string(nil), r.Options.Networks...)
		if r.Options.CustomRules != nil {
			cr := *r.Options.CustomRules
			cr.Proxy = append([]string(nil), cr.Proxy...)
			cr.Direct = append([]string(nil), cr.Direct...)
			cr.Block = append([]string(nil), cr.Block...)
			o.CustomRules = &cr
		}
		if r.Options.ProviderProfile != nil {
			pp := *r.Options.ProviderProfile
			pp.Rules = append([]ProviderRuleSpec(nil), pp.Rules...)
			if pp.DNS != nil {
				d := *pp.DNS
				d.Servers = append([]any(nil), d.Servers...)
				pp.DNS = &d
			}
			o.ProviderProfile = &pp
		}
		cloned.Options = &o
	}
	if r.Fragment != nil {
		f := *r.Fragment
		cloned.Fragment = &f
	}
	cloned.Outbound = cloneJSONMap(r.Outbound)
	if r.Group != nil {
		group := *r.Group
		group.Members = make([]map[string]any, len(r.Group.Members))
		for i, member := range r.Group.Members {
			group.Members[i] = cloneJSONMap(member)
		}
		if len(r.Group.MemberFragments) > 0 {
			group.MemberFragments = make(map[string]FragmentSpec, len(r.Group.MemberFragments))
			for k, v := range r.Group.MemberFragments {
				group.MemberFragments[k] = v
			}
		}
		cloned.Group = &group
	}
	return cloned
}

func cloneJSONMap(m map[string]any) map[string]any {
	if m == nil {
		return nil
	}
	out := make(map[string]any, len(m))
	for k, v := range m {
		out[k] = cloneJSONValue(v)
	}
	return out
}

func cloneJSONValue(v any) any {
	switch x := v.(type) {
	case map[string]any:
		return cloneJSONMap(x)
	case []any:
		cp := make([]any, len(x))
		for i, item := range x {
			cp[i] = cloneJSONValue(item)
		}
		return cp
	default:
		return v
	}
}

func preserveServerName(out map[string]any, originalHost string) {
	if out == nil || originalHost == "" {
		return
	}
	stream, ok := out["streamSettings"].(map[string]any)
	if !ok || stream == nil {
		return
	}
	security, _ := stream["security"].(string)
	if security == "tls" || stream["tlsSettings"] != nil {
		tlsSettings, _ := stream["tlsSettings"].(map[string]any)
		if tlsSettings == nil {
			tlsSettings = map[string]any{}
			stream["tlsSettings"] = tlsSettings
		}
		if sni, _ := tlsSettings["serverName"].(string); strings.TrimSpace(sni) == "" {
			tlsSettings["serverName"] = originalHost
		}
	}
	if security == "reality" || stream["realitySettings"] != nil {
		realitySettings, _ := stream["realitySettings"].(map[string]any)
		if realitySettings == nil {
			realitySettings = map[string]any{}
			stream["realitySettings"] = realitySettings
		}
		if sni, _ := realitySettings["serverName"].(string); strings.TrimSpace(sni) == "" {
			realitySettings["serverName"] = originalHost
		}
	}
	network, _ := stream["network"].(string)
	switch network {
	case "ws":
		ws, _ := stream["wsSettings"].(map[string]any)
		if ws == nil {
			ws = map[string]any{}
			stream["wsSettings"] = ws
		}
		hdrs, _ := ws["headers"].(map[string]any)
		hasHeaderHost := hdrs != nil && strings.TrimSpace(stringVal(hdrs["Host"])) != ""
		if strings.TrimSpace(stringVal(ws["host"])) == "" && !hasHeaderHost {
			ws["host"] = originalHost
			if hdrs == nil {
				hdrs = map[string]any{}
				ws["headers"] = hdrs
			}
			hdrs["Host"] = originalHost
		}
	case "httpupgrade":
		up, _ := stream["httpupgradeSettings"].(map[string]any)
		if up == nil {
			up = map[string]any{}
			stream["httpupgradeSettings"] = up
		}
		if strings.TrimSpace(stringVal(up["host"])) == "" {
			up["host"] = originalHost
		}
	case "xhttp":
		xh, _ := stream["xhttpSettings"].(map[string]any)
		if xh == nil {
			xh = map[string]any{}
			stream["xhttpSettings"] = xh
		}
		if strings.TrimSpace(stringVal(xh["host"])) == "" {
			xh["host"] = originalHost
		}
	case "grpc":
		gr, _ := stream["grpcSettings"].(map[string]any)
		if gr != nil && strings.TrimSpace(stringVal(gr["authority"])) == "" {
			hasExplicitSNI := false
			if ts, _ := stream["tlsSettings"].(map[string]any); ts != nil && strings.TrimSpace(stringVal(ts["serverName"])) != "" {
				hasExplicitSNI = true
			}
			if rs, _ := stream["realitySettings"].(map[string]any); rs != nil && strings.TrimSpace(stringVal(rs["serverName"])) != "" {
				hasExplicitSNI = true
			}
			if !hasExplicitSNI {
				gr["authority"] = originalHost
			}
		}
	}
}

func stringVal(v any) string {
	s, _ := v.(string)
	return s
}

func bootstrapRequest(ctx context.Context, r Request, outboundIface string, bypassDnscache bool) Request {
	cloned := cloneRequestForConnect(r)
	preferIPv6 := cloned.Options != nil && cloned.Options.IPv6
	dohURL := ""
	resolveServers := true
	if cloned.Options != nil {
		dohURL = cloned.Options.ResolveDohUrl
		if cloned.Options.ResolveServerAddress != nil && !*cloned.Options.ResolveServerAddress {
			resolveServers = false
		}
	}

	type hostTask struct {
		host   string
		useDoH bool
	}
	taskIndex := map[string]int{}
	var tasks []hostTask
	addHost := func(raw string, useDoH bool) {
		h := strings.TrimSuffix(strings.TrimSpace(raw), ".")
		if h == "" {
			return
		}
		if _, err := netip.ParseAddr(h); err == nil {
			return
		}
		if idx, exists := taskIndex[h]; exists {
			if useDoH {
				tasks[idx].useDoH = true
			}
			return
		}
		taskIndex[h] = len(tasks)
		tasks = append(tasks, hostTask{host: h, useDoH: useDoH})
	}

	collectDNSName := func(raw string) {
		if raw == "" {
			return
		}
		dnsHost := strings.TrimPrefix(raw, "udp://")
		if strings.Contains(dnsHost, "://") {
			if u, err := url.Parse(dnsHost); err == nil {
				dnsHost = u.Hostname()
			}
		} else if h, _, err := net.SplitHostPort(dnsHost); err == nil {
			dnsHost = h
		}
		addHost(dnsHost, false)
	}

	if cloned.Options != nil {
		collectDNSName(cloned.Options.DNS)
		collectDNSName(cloned.Options.DirectDNS)
	}

	var collectSettings func(node any)
	collectSettings = func(node any) {
		switch v := node.(type) {
		case map[string]any:
			for k, val := range v {
				switch k {
				case "address":
					if addr, ok := val.(string); ok {
						addHost(addr, true)
					}
				case "endpoint":
					if ep, ok := val.(string); ok {
						if host, _, err := net.SplitHostPort(ep); err == nil {
							addHost(host, true)
						}
					}
				default:
					collectSettings(val)
				}
			}
		case []any:
			for _, item := range v {
				collectSettings(item)
			}
		}
	}

	if resolveServers {
		if cloned.Outbound != nil {
			if settings, ok := cloned.Outbound["settings"]; ok {
				collectSettings(settings)
			}
		}
		if cloned.Group != nil {
			for _, member := range cloned.Group.Members {
				if member != nil {
					if settings, ok := member["settings"]; ok {
						collectSettings(settings)
					}
				}
			}
		}
	}

	if len(tasks) == 0 {
		return cloned
	}

	resolved := make(map[string]netip.Addr, len(tasks))
	dnsHosts := make(map[string]string, len(tasks))

	if len(tasks) == 1 {
		t := tasks[0]
		var (
			addr netip.Addr
			err  error
		)
		if t.useDoH {
			addr, err = resolveHostWithDoH(ctx, t.host, preferIPv6, bypassDnscache, outboundIface, dohURL)
		} else {
			addr, err = resolveBootstrapHost(ctx, t.host, preferIPv6, bypassDnscache, outboundIface)
		}
		if err == nil && addr.IsValid() {
			resolved[t.host] = addr
			dnsHosts[t.host] = addr.String()
		}
	} else {
		var mu sync.Mutex
		var wg sync.WaitGroup
		workers := min(len(tasks), bootstrapMaxParallelHosts)
		slots := make(chan struct{}, workers)
		for _, task := range tasks {
			wg.Add(1)
			go func(t hostTask) {
				defer wg.Done()
				select {
				case slots <- struct{}{}:
				case <-ctx.Done():
					return
				}
				defer func() { <-slots }()
				var (
					addr netip.Addr
					err  error
				)
				if t.useDoH {
					addr, err = resolveHostWithDoH(ctx, t.host, preferIPv6, bypassDnscache, outboundIface, dohURL)
				} else {
					addr, err = resolveBootstrapHost(ctx, t.host, preferIPv6, bypassDnscache, outboundIface)
				}
				if err == nil && addr.IsValid() {
					mu.Lock()
					resolved[t.host] = addr
					dnsHosts[t.host] = addr.String()
					mu.Unlock()
				}
			}(task)
		}
		wg.Wait()
	}

	if len(resolved) == 0 {
		return cloned
	}

	var walkSettings func(out map[string]any, node any)
	walkSettings = func(out map[string]any, node any) {
		switch v := node.(type) {
		case map[string]any:
			for k, val := range v {
				switch k {
				case "address":
					if addr, ok := val.(string); ok {
						clean := strings.TrimSuffix(strings.TrimSpace(addr), ".")
						if ip, found := resolved[clean]; found {
							preserveServerName(out, addr)
							v["address"] = ip.String()
						}
					}
				case "endpoint":
					if ep, ok := val.(string); ok {
						if host, port, err := net.SplitHostPort(ep); err == nil {
							clean := strings.TrimSuffix(strings.TrimSpace(host), ".")
							if ip, found := resolved[clean]; found {
								v["endpoint"] = net.JoinHostPort(ip.String(), port)
							}
						}
					}
				default:
					walkSettings(out, val)
				}
			}
		case []any:
			for _, item := range v {
				walkSettings(out, item)
			}
		}
	}

	rewriteOutbound := func(out map[string]any) {
		if out == nil {
			return
		}
		if settings, ok := out["settings"]; ok {
			walkSettings(out, settings)
		}
	}

	if resolveServers {
		rewriteOutbound(cloned.Outbound)
		if cloned.Group != nil {
			for _, member := range cloned.Group.Members {
				rewriteOutbound(member)
			}
		}
	}
	if len(dnsHosts) > 0 {
		cloned.dnsHosts = dnsHosts
	}
	return cloned
}
