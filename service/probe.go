package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/xtls/xray-core/app/dispatcher"
	applog "github.com/xtls/xray-core/app/log"
	"github.com/xtls/xray-core/app/proxyman"
	"github.com/xtls/xray-core/common"
	xerrors "github.com/xtls/xray-core/common/errors"
	xlog "github.com/xtls/xray-core/common/log"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/net/cnc"
	cserial "github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/dns/localdns"
	xoutbound "github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/proxy"
	"github.com/xtls/xray-core/transport"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/stat"
	"github.com/xtls/xray-core/transport/pipe"
)

const (
	defaultProbeURL          = "https://cp.cloudflare.com/generate_204"
	minProbeTimeout          = 500 * time.Millisecond
	defaultProbeTimeout      = 5 * time.Second
	maxProbeTimeout          = 30 * time.Second
	defaultProbeConcurrency  = 32
	maxProbeConcurrencyLimit = 64
)

// discardLogHandler keeps xray-core's default stdout logger from corrupting --probe JSON output.
type discardLogHandler struct{}

func (discardLogHandler) Handle(xlog.Message) {}

// yumiCompositeObm routes dialerProxy lookups for concurrent probe runs safely without letting
// ephemeral core.New() hosts clobber each other via xray-core's global internet.InitSystemDialer.
type yumiCompositeObm struct {
	mu    sync.RWMutex
	probe map[string]xoutbound.Handler
}

var (
	compositeProbeObm = &yumiCompositeObm{
		probe: make(map[string]xoutbound.Handler),
	}
	probeHostMu  sync.Mutex
	probeHostPtr atomic.Pointer[core.Instance]
	probeRunSeq  atomic.Uint64
)

func (m *yumiCompositeObm) Type() interface{} { return xoutbound.ManagerType() }
func (m *yumiCompositeObm) Start() error      { return nil }
func (m *yumiCompositeObm) Close() error      { return nil }

func (m *yumiCompositeObm) GetHandler(tag string) xoutbound.Handler {
	m.mu.RLock()
	h := m.probe[tag]
	m.mu.RUnlock()
	return h
}

func (m *yumiCompositeObm) GetDefaultHandler() xoutbound.Handler { return nil }

func (m *yumiCompositeObm) AddHandler(_ context.Context, _ xoutbound.Handler) error { return nil }

func (m *yumiCompositeObm) RemoveHandler(_ context.Context, _ string) error { return nil }

func (m *yumiCompositeObm) ListHandlers(_ context.Context) []xoutbound.Handler {
	m.mu.RLock()
	out := make([]xoutbound.Handler, 0, len(m.probe))
	for _, h := range m.probe {
		out = append(out, h)
	}
	m.mu.RUnlock()
	return out
}

func (m *yumiCompositeObm) addProbe(tag string, h xoutbound.Handler) {
	m.mu.Lock()
	m.probe[tag] = h
	m.mu.Unlock()
}

func (m *yumiCompositeObm) removeProbe(tag string) {
	m.mu.Lock()
	delete(m.probe, tag)
	m.mu.Unlock()
}

func ensureProbeHost() (*core.Instance, error) {
	probeHostMu.Lock()
	defer probeHostMu.Unlock()
	if h := probeHostPtr.Load(); h != nil {
		// Re-assert compositeProbeObm in case another core.New() in this process replaced
		// xray-core's global internet.obm since probeHost was initialized.
		internet.InitSystemDialer(localdns.New(), compositeProbeObm)
		return h, nil
	}
	installDesktopSystemDialer()
	cfg := &core.Config{
		App: []*cserial.TypedMessage{
			cserial.ToTypedMessage(&applog.Config{
				ErrorLogType:  applog.LogType_None,
				AccessLogType: applog.LogType_None,
			}),
			cserial.ToTypedMessage(&dispatcher.Config{}),
			cserial.ToTypedMessage(&proxyman.InboundConfig{}),
			cserial.ToTypedMessage(&proxyman.OutboundConfig{}),
		},
	}
	h, err := core.New(cfg)
	if err != nil {
		return nil, err
	}
	if err := h.Start(); err != nil {
		_ = h.Close()
		return nil, err
	}
	internet.InitSystemDialer(localdns.New(), compositeProbeObm)
	probeHostPtr.Store(h)
	return h, nil
}

func probeBatchBudget(spec ProbeSpec) time.Duration {
	timeout := time.Duration(spec.TimeoutMillis) * time.Millisecond
	if timeout <= 0 {
		timeout = defaultProbeTimeout
	} else if timeout < minProbeTimeout {
		timeout = minProbeTimeout
	} else if timeout > maxProbeTimeout {
		timeout = maxProbeTimeout
	}
	concurrency := spec.Concurrency
	if concurrency <= 0 {
		concurrency = defaultProbeConcurrency
	} else if concurrency > maxProbeConcurrencyLimit {
		concurrency = maxProbeConcurrencyLimit
	}
	targets := len(spec.Targets)
	if targets < 1 {
		targets = 1
	}
	waves := (targets + concurrency - 1) / concurrency
	if waves < 1 {
		waves = 1
	}
	budget := time.Duration(waves)*timeout + 15*time.Second
	if floor := timeout*2 + 10*time.Second; budget < floor {
		budget = floor
	}
	if budget > 120*time.Second {
		budget = 120 * time.Second
	}
	return budget
}

func validateProbeSpec(spec *ProbeSpec) error {
	if spec == nil {
		return errors.New("invalid_probe")
	}
	if len(spec.Targets) == 0 || len(spec.Targets) > 512 {
		return errors.New("invalid_probe")
	}
	rawURL := strings.TrimSpace(spec.ProbeUrl)
	if rawURL == "" || len(rawURL) > 2048 || strings.ContainsAny(rawURL, "\x00\r\n") {
		return errors.New("invalid_probe_url")
	}
	u, err := url.Parse(rawURL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Hostname() == "" || u.User != nil {
		return errors.New("invalid_probe_url")
	}
	if len(spec.OutboundAdapter) > 256 || strings.ContainsAny(spec.OutboundAdapter, "\x00\r\n") || ownAdapter(spec.OutboundAdapter) {
		return errors.New("invalid_adapter")
	}
	if spec.ResolveDohUrl != "" {
		if err := validateDoHURL(spec.ResolveDohUrl); err != nil {
			return err
		}
	}
	if spec.TimeoutMillis < 0 || spec.TimeoutMillis > 60000 || spec.Concurrency < 0 || spec.Concurrency > maxProbeConcurrencyLimit {
		return errors.New("invalid_probe")
	}
	for _, target := range spec.Targets {
		if target.ID == "" || len(target.ID) > 128 || strings.ContainsAny(target.ID, "\x00\r\n") {
			return errors.New("invalid_probe_target")
		}
		if err := validateOutbound(target.Outbound); err != nil {
			return err
		}
		if target.Fragment != nil {
			if err := validateFragmentSpec(*target.Fragment); err != nil {
				return err
			}
		}
	}
	return nil
}

func runProbeCLI() error {
	// Silence xray-core's init()-registered stdout logger before creating any core instance so
	// stdout contains strictly the JSON array payload parsed by DesktopModel.
	xlog.RegisterHandler(discardLogHandler{})
	input, err := io.ReadAll(io.LimitReader(os.Stdin, maxFrame*4))
	if err != nil {
		return err
	}
	var spec ProbeSpec
	dec := json.NewDecoder(bytes.NewReader(input))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&spec); err != nil {
		return err
	}
	if err := validateProbeSpec(&spec); err != nil {
		_, _ = os.Stderr.WriteString(err.Error() + "\n")
		return err
	}
	outboundIface := ""
	if resolved, err := outboundInterface(spec.OutboundAdapter); err == nil {
		outboundIface = resolved
	}
	ctx, cancel := context.WithTimeout(context.Background(), probeBatchBudget(spec))
	defer cancel()
	results, err := runProbes(ctx, spec, outboundIface)
	if err != nil {
		return err
	}
	return json.NewEncoder(os.Stdout).Encode(results)
}

func runProbeStreamCLI() error {
	// Silence xray-core's init()-registered stdout logger so stdout carries strictly NDJSON
	// ProbeResultItem lines streamed as each target completes.
	xlog.RegisterHandler(discardLogHandler{})
	input, err := io.ReadAll(io.LimitReader(os.Stdin, maxFrame*4))
	if err != nil {
		return err
	}
	var spec ProbeSpec
	dec := json.NewDecoder(bytes.NewReader(input))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&spec); err != nil {
		return err
	}
	if err := validateProbeSpec(&spec); err != nil {
		_, _ = os.Stderr.WriteString(err.Error() + "\n")
		return err
	}
	outboundIface := ""
	if resolved, err := outboundInterface(spec.OutboundAdapter); err == nil {
		outboundIface = resolved
	}
	ctx, cancel := context.WithTimeout(context.Background(), probeBatchBudget(spec))
	defer cancel()
	var writeErr error
	_, err = runProbesStreaming(ctx, spec, outboundIface, func(item ProbeResultItem) {
		if writeErr != nil {
			return
		}
		line, mErr := json.Marshal(item)
		if mErr != nil {
			return
		}
		line = append(line, '\n')
		if _, wErr := os.Stdout.Write(line); wErr != nil {
			writeErr = wErr
			cancel()
		}
	})
	if writeErr != nil {
		return writeErr
	}
	return err
}

func outboundTargetsLoopback(out map[string]any) bool {
	if out == nil {
		return false
	}
	isLoopbackHost := func(raw string) bool {
		h := strings.TrimSuffix(strings.Trim(strings.TrimSpace(raw), "[]"), ".")
		if strings.EqualFold(h, "localhost") {
			return true
		}
		ip, err := netip.ParseAddr(h)
		return err == nil && ip.Unmap().IsLoopback()
	}
	var check func(node any) bool
	check = func(node any) bool {
		switch v := node.(type) {
		case map[string]any:
			for k, val := range v {
				switch k {
				case "address":
					if s, ok := val.(string); ok && isLoopbackHost(s) {
						return true
					}
				case "endpoint":
					if s, ok := val.(string); ok {
						if h, _, err := net.SplitHostPort(s); err == nil && isLoopbackHost(h) {
							return true
						}
					}
				default:
					if check(val) {
						return true
					}
				}
			}
		case []any:
			for _, item := range v {
				if check(item) {
					return true
				}
			}
		}
		return false
	}
	settings, ok := out["settings"]
	return ok && check(settings)
}

func attachOutboundInterface(out map[string]any, ifaceName string) {
	if out == nil || ifaceName == "" {
		return
	}
	protocol, _ := out["protocol"].(string)
	if protocol == "wireguard" {
		return
	}
	if outboundTargetsLoopback(out) {
		return
	}
	stream, _ := out["streamSettings"].(map[string]any)
	if stream == nil {
		stream = map[string]any{}
		out["streamSettings"] = stream
	}
	sock, _ := stream["sockopt"].(map[string]any)
	if sock == nil {
		sock = map[string]any{}
		stream["sockopt"] = sock
	}
	sock["interface"] = ifaceName
}

func probeResolveTargets(ctx context.Context, spec ProbeSpec, outboundIface string) map[string]netip.Addr {
	out := map[string]netip.Addr{}
	if !spec.ResolveServerAddress {
		return out
	}
	hosts := make([]string, 0, len(spec.Targets))
	seen := map[string]bool{}
	var collect func(node any)
	collect = func(node any) {
		switch v := node.(type) {
		case map[string]any:
			for k, val := range v {
				switch k {
				case "address":
					if s, ok := val.(string); ok {
						h := strings.TrimSuffix(strings.TrimSpace(s), ".")
						if h != "" && !seen[h] {
							if _, err := netip.ParseAddr(h); err != nil {
								seen[h] = true
								hosts = append(hosts, h)
							}
						}
					}
				case "endpoint":
					if s, ok := val.(string); ok {
						if h, _, err := net.SplitHostPort(s); err == nil {
							h = strings.TrimSuffix(strings.TrimSpace(h), ".")
							if h != "" && !seen[h] {
								if _, err := netip.ParseAddr(h); err != nil {
									seen[h] = true
									hosts = append(hosts, h)
								}
							}
						}
					}
				default:
					collect(val)
				}
			}
		case []any:
			for _, item := range v {
				collect(item)
			}
		}
	}
	for _, target := range spec.Targets {
		if settings, ok := target.Outbound["settings"]; ok {
			collect(settings)
		}
	}
	if len(hosts) == 0 {
		return out
	}
	dnsCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	var mu sync.Mutex
	var wg sync.WaitGroup
	slots := make(chan struct{}, min(len(hosts), bootstrapMaxParallelHosts))
	for _, h := range hosts {
		wg.Add(1)
		go func(host string) {
			defer wg.Done()
			select {
			case slots <- struct{}{}:
			case <-dnsCtx.Done():
				return
			}
			defer func() { <-slots }()
			if ip, err := resolveHostWithDoH(dnsCtx, host, false, true, outboundIface, spec.ResolveDohUrl); err == nil && ip.IsValid() {
				mu.Lock()
				out[host] = ip
				mu.Unlock()
			}
		}(h)
	}
	wg.Wait()
	return out
}

func substituteResolvedHosts(out map[string]any, resolved map[string]netip.Addr) {
	if out == nil || len(resolved) == 0 {
		return
	}
	var walk func(node any)
	walk = func(node any) {
		switch v := node.(type) {
		case map[string]any:
			for k, val := range v {
				switch k {
				case "address":
					if s, ok := val.(string); ok {
						h := strings.TrimSuffix(strings.TrimSpace(s), ".")
						if ip, found := resolved[h]; found {
							preserveServerName(out, s)
							v["address"] = ip.String()
						}
					}
				case "endpoint":
					if s, ok := val.(string); ok {
						if h, port, err := net.SplitHostPort(s); err == nil {
							clean := strings.TrimSuffix(strings.TrimSpace(h), ".")
							if ip, found := resolved[clean]; found {
								v["endpoint"] = net.JoinHostPort(ip.String(), port)
							}
						}
					}
				default:
					walk(val)
				}
			}
		case []any:
			for _, item := range v {
				walk(item)
			}
		}
	}
	if settings, ok := out["settings"]; ok {
		walk(settings)
	}
}

type supportProbeHandler struct {
	tag     string
	handler xoutbound.Handler
}

func decodeDetourConfig(ob obj) (*conf.OutboundDetourConfig, error) {
	raw, err := json.Marshal(ob)
	if err != nil {
		return nil, err
	}
	var detour conf.OutboundDetourConfig
	if err := json.Unmarshal(raw, &detour); err != nil {
		return nil, err
	}
	return &detour, nil
}

func isProbeTransportName(p *conf.TransportProtocol, name string) bool {
	return p != nil && strings.EqualFold(string(*p), name)
}

func needsProbeSenderRewrite(raw *conf.OutboundDetourConfig, supportTagMap map[string]string) bool {
	if raw == nil {
		return false
	}
	if strings.EqualFold(raw.Protocol, "hysteria") {
		return true
	}
	if len(supportTagMap) > 0 && raw.ProxySettings != nil && raw.ProxySettings.Tag != "" {
		return true
	}
	ss := raw.StreamSetting
	if ss == nil {
		return false
	}
	if ss.GRPCSettings != nil || ss.HysteriaSettings != nil {
		return true
	}
	if isProbeTransportName(ss.Network, "grpc") || isProbeTransportName(ss.Method, "grpc") ||
		isProbeTransportName(ss.Network, "hysteria") || isProbeTransportName(ss.Method, "hysteria") {
		return true
	}
	if len(supportTagMap) > 0 && ss.SocketSettings != nil && ss.SocketSettings.DialerProxy != "" {
		return true
	}
	return false
}

// prepareProbeOutboundConfig rewrites gRPC, Hysteria2, and dialerProxy references in a single
// SenderSettings protobuf round-trip instead of separate passes.
func prepareProbeOutboundConfig(ob *core.OutboundHandlerConfig, supportTagMap map[string]string) error {
	if ob == nil || ob.SenderSettings == nil {
		return nil
	}
	msg, err := ob.SenderSettings.GetInstance()
	if err != nil {
		return err
	}
	senderCfg, ok := msg.(*proxyman.SenderConfig)
	if !ok || senderCfg == nil || senderCfg.StreamSettings == nil {
		return nil
	}
	changed := false
	switch senderCfg.StreamSettings.ProtocolName {
	case "grpc":
		senderCfg.StreamSettings.ProtocolName = yumiGrpcProtocolName
		changed = true
	case "hysteria":
		senderCfg.StreamSettings.ProtocolName = yumiHysteriaProbeProtocolName
		changed = true
	}
	for _, ts := range senderCfg.StreamSettings.TransportSettings {
		if ts == nil {
			continue
		}
		switch ts.ProtocolName {
		case "grpc":
			ts.ProtocolName = yumiGrpcProtocolName
			changed = true
		case "hysteria":
			ts.ProtocolName = yumiHysteriaProbeProtocolName
			changed = true
		}
	}
	if len(supportTagMap) > 0 && senderCfg.StreamSettings.SocketSettings != nil {
		dp := senderCfg.StreamSettings.SocketSettings.DialerProxy
		if mapped, found := supportTagMap[dp]; found {
			senderCfg.StreamSettings.SocketSettings.DialerProxy = mapped
			changed = true
		}
	}
	if changed {
		ob.SenderSettings = cserial.ToTypedMessage(senderCfg)
	}
	return nil
}

// failFastProbeDialer aborts a probe after the first outbound dial failure instead of letting
// Xray's uncancellable retry.ExponentialBackoff(5, 200) sleep 1-2s per unreachable server.
type failFastProbeDialer struct {
	internet.Dialer
	ps     *probeCallState
	failed atomic.Bool
}

func (d *failFastProbeDialer) Dial(ctx context.Context, dest xnet.Destination) (stat.Connection, error) {
	if d.failed.Load() {
		return nil, context.Canceled
	}
	if err := d.ps.err(); err != nil {
		d.failed.Store(true)
		return nil, err
	}
	conn, err := d.Dialer.Dial(ctx, dest)
	if err != nil {
		if d.failed.CompareAndSwap(false, true) {
			d.ps.failFast()
		}
		return nil, err
	}
	return conn, nil
}

func dispatchProbeHandler(
	ctx context.Context,
	handler xoutbound.Handler,
	link *transport.Link,
	ps *probeCallState,
	muxEnabled bool,
) {
	if !muxEnabled {
		if getter, ok := handler.(proxy.GetOutbound); ok {
			if dialer, ok := handler.(internet.Dialer); ok {
				if out := getter.GetOutbound(); out != nil {
					ff := &failFastProbeDialer{
						Dialer: dialer,
						ps:     ps,
					}
					err := out.Process(ctx, link, ff)
					var errC error
					if err != nil {
						errC = xerrors.Cause(err)
						if errors.Is(errC, io.EOF) || errors.Is(errC, io.ErrClosedPipe) || errors.Is(errC, context.Canceled) {
							err = nil
						}
					}
					if err != nil {
						common.Interrupt(link.Writer)
					} else if errC != nil && errors.Is(errC, io.ErrClosedPipe) {
						common.Interrupt(link.Writer)
					} else {
						common.Close(link.Writer)
					}
					common.Interrupt(link.Reader)
					return
				}
			}
		}
	}
	handler.Dispatch(ctx, link)
}

func closeProbeHandler(h xoutbound.Handler, isWireGuard bool, cancelled bool) {
	if h == nil {
		return
	}
	// WireGuard's Handler.Close acquires h.mu, which h.init holds during an un-cancellable lookup.
	// Close asynchronously on cancellation so canceled sweeps unwind promptly.
	if cancelled && isWireGuard {
		go func() { _ = h.Close() }()
		return
	}
	_ = h.Close()
}

func runProbes(ctx context.Context, spec ProbeSpec, outboundIface string) ([]ProbeResultItem, error) {
	return runProbesStreaming(ctx, spec, outboundIface, nil)
}

func runProbesStreaming(
	ctx context.Context,
	spec ProbeSpec,
	outboundIface string,
	onResult func(ProbeResultItem),
) ([]ProbeResultItem, error) {
	if err := validateProbeSpec(&spec); err != nil {
		return nil, err
	}
	host, err := ensureProbeHost()
	if err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}

	probeURL := strings.TrimSpace(spec.ProbeUrl)
	if probeURL == "" {
		probeURL = defaultProbeURL
	}
	reqTemplate, err := http.NewRequest(http.MethodGet, probeURL, nil)
	if err != nil {
		return nil, err
	}
	reqTemplate.Header.Set("User-Agent", "Yumi")
	reqTemplate.Header.Set("Connection", "close")

	timeout := time.Duration(spec.TimeoutMillis) * time.Millisecond
	if timeout <= 0 {
		timeout = defaultProbeTimeout
	} else if timeout < minProbeTimeout {
		timeout = minProbeTimeout
	} else if timeout > maxProbeTimeout {
		timeout = maxProbeTimeout
	}
	concurrency := spec.Concurrency
	if concurrency <= 0 {
		concurrency = defaultProbeConcurrency
	} else if concurrency > maxProbeConcurrencyLimit {
		concurrency = maxProbeConcurrencyLimit
	}
	if concurrency > len(spec.Targets) {
		concurrency = len(spec.Targets)
	}

	resolvedHosts := probeResolveTargets(ctx, spec, outboundIface)
	if err := ctx.Err(); err != nil {
		return nil, err
	}

	runPrefix := fmt.Sprintf("probe-%d-", probeRunSeq.Add(1))
	preparedTargets := make([]obj, len(spec.Targets))
	fragMap := map[string]obj{}
	for i, target := range spec.Targets {
		ob := cloneJSONMap(target.Outbound)
		if ob == nil {
			ob = obj{}
		}
		ob["tag"] = runPrefix + "t-" + target.ID
		substituteResolvedHosts(ob, resolvedHosts)
		if target.Fragment != nil {
			fragTag := fragmentTag(*target.Fragment)
			attachFragmentDialerProxy(ob, fragTag)
			if _, exists := fragMap[fragTag]; !exists {
				fragOb := buildFragmentOutbound(fragTag, *target.Fragment)
				if outboundIface != "" {
					attachOutboundInterface(fragOb, outboundIface)
				}
				fragMap[fragTag] = fragOb
			}
		} else if outboundIface != "" {
			attachOutboundInterface(ob, outboundIface)
		}
		preparedTargets[i] = ob
	}

	directOb := obj{"tag": "direct", "protocol": "freedom", "settings": obj{"domainStrategy": "AsIs"}}
	if outboundIface != "" {
		attachOutboundInterface(directOb, outboundIface)
	}
	supportDocs := make([]obj, 0, len(fragMap)+1)
	supportDocs = append(supportDocs, directOb)
	for _, fragOb := range fragMap {
		supportDocs = append(supportDocs, fragOb)
	}

	supportTagMap := make(map[string]string, len(supportDocs))
	supportHandlers := make([]supportProbeHandler, 0, len(supportDocs))
	for _, sDoc := range supportDocs {
		origTag, _ := sDoc["tag"].(string)
		detour, err := decodeDetourConfig(sDoc)
		if err != nil {
			continue
		}
		pbOb, err := detour.Build()
		if err != nil {
			continue
		}
		if err := prepareProbeOutboundConfig(pbOb, nil); err != nil {
			continue
		}
		prefixedTag := runPrefix + origTag
		pbOb.Tag = prefixedTag
		rawObj, err := core.CreateObject(host, pbOb)
		if err != nil {
			continue
		}
		h, ok := rawObj.(xoutbound.Handler)
		if !ok {
			continue
		}
		if err := h.Start(); err != nil {
			_ = h.Close()
			continue
		}
		supportTagMap[origTag] = prefixedTag
		compositeProbeObm.addProbe(prefixedTag, h)
		supportHandlers = append(supportHandlers, supportProbeHandler{
			tag:     prefixedTag,
			handler: h,
		})
	}

	probeCtx, probeCancel := context.WithCancel(ctx)
	defer func() {
		probeCancel()
		closeGrpcConnsForGenCtx(probeCtx)
		for _, s := range supportHandlers {
			compositeProbeObm.removeProbe(s.tag)
			_ = s.handler.Close()
		}
	}()

	results := make([]ProbeResultItem, len(spec.Targets))
	for i, target := range spec.Targets {
		results[i] = ProbeResultItem{ID: target.ID, Millis: -1}
	}

	jobs := make(chan int, len(spec.Targets))
	for i := range spec.Targets {
		jobs <- i
	}
	close(jobs)

	var emitMu sync.Mutex
	emit := func(idx int, ms int) {
		results[idx].Millis = ms
		if onResult != nil && probeCtx.Err() == nil {
			emitMu.Lock()
			if probeCtx.Err() == nil {
				onResult(results[idx])
			}
			emitMu.Unlock()
		}
	}

	var wg sync.WaitGroup
	for w := 0; w < concurrency; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for idx := range jobs {
				if probeCtx.Err() != nil {
					return
				}
				// Decode and build each outbound lazily inside its worker so probing begins
				// immediately on large batches and malformed nodes stay isolated.
				rawCfg, err := decodeDetourConfig(preparedTargets[idx])
				if err != nil {
					emit(idx, -1)
					continue
				}
				obCfg, err := rawCfg.Build()
				if err != nil {
					emit(idx, -1)
					continue
				}
				if needsProbeSenderRewrite(rawCfg, supportTagMap) {
					if err := prepareProbeOutboundConfig(obCfg, supportTagMap); err != nil {
						emit(idx, -1)
						continue
					}
				}
				if probeCtx.Err() != nil {
					return
				}
				rawObj, err := core.CreateObject(host, obCfg)
				if err != nil {
					emit(idx, -1)
					continue
				}
				h, ok := rawObj.(xoutbound.Handler)
				if !ok {
					emit(idx, -1)
					continue
				}
				isWireGuard := strings.EqualFold(rawCfg.Protocol, "wireguard")
				if err := h.Start(); err != nil {
					closeProbeHandler(h, isWireGuard, probeCtx.Err() != nil)
					emit(idx, -1)
					continue
				}
				if probeCtx.Err() != nil {
					closeProbeHandler(h, isWireGuard, true)
					return
				}
				muxEnabled := rawCfg.MuxSettings != nil && rawCfg.MuxSettings.Enabled
				ms := measureProbeHandler(probeCtx, h, obCfg.Tag, reqTemplate, timeout, muxEnabled)
				closeProbeHandler(h, isWireGuard, probeCtx.Err() != nil)
				emit(idx, ms)
			}
		}()
	}
	wg.Wait()
	return results, nil
}

func measureProbeHandler(
	probeCtx context.Context,
	handler xoutbound.Handler,
	tag string,
	reqTemplate *http.Request,
	timeout time.Duration,
	muxEnabled bool,
) int {
	if reqTemplate == nil || probeCtx.Err() != nil {
		return -1
	}
	reqCtx, cancel := context.WithTimeout(probeCtx, timeout)
	ps := newProbeCallState(reqCtx, cancel)
	stopClose := context.AfterFunc(reqCtx, ps.closeAll)
	defer func() {
		stopClose()
		ps.closeAll()
	}()

	client := &http.Client{
		Transport: &http.Transport{
			Proxy: func(*http.Request) (*url.URL, error) { return nil, nil },
			DialContext: func(_ context.Context, network, addr string) (net.Conn, error) {
				if err := ps.err(); err != nil {
					return nil, err
				}
				dest, err := xnet.ParseDestination(network + ":" + addr)
				if err != nil {
					return nil, err
				}
				connCtx, connCancel := context.WithCancel(reqCtx)
				dispatchCtx := session.ContextWithContent(connCtx, &session.Content{SkipDNSResolve: true})
				dispatchCtx = withMeasureProbeCtx(dispatchCtx)
				dispatchCtx = withProbeCallState(dispatchCtx, ps)
				dispatchCtx = withGenCtxValue(dispatchCtx, probeCtx)
				dispatchCtx = session.ContextWithOutbounds(dispatchCtx, []*session.Outbound{{
					Target:         dest,
					OriginalTarget: dest,
					Tag:            tag,
				}})
				opts := pipe.OptionsFromContext(dispatchCtx)
				ur, uw := pipe.New(opts...)
				dr, dw := pipe.New(opts...)
				go dispatchProbeHandler(dispatchCtx, handler, &transport.Link{Reader: ur, Writer: dw}, ps, muxEnabled)
				raw := cnc.NewConnection(
					cnc.ConnectionInputMulti(uw),
					cnc.ConnectionOutputMulti(dr),
					cnc.ConnectionOnClose(closeFunc(func() error {
						connCancel()
						common.Interrupt(ur)
						common.Interrupt(uw)
						common.Interrupt(dr)
						common.Interrupt(dw)
						return nil
					})),
				)
				dc := newDeadlineConn(raw, connCancel, timeout, timeout)
				if !ps.trackCloser(dc) {
					_ = dc.Close()
					if err := ps.err(); err != nil {
						return nil, err
					}
					return nil, context.Canceled
				}
				return dc, nil
			},
			TLSHandshakeTimeout:   timeout,
			ResponseHeaderTimeout: timeout,
			DisableKeepAlives:     true,
			DisableCompression:    true,
			MaxIdleConns:          -1,
			ReadBufferSize:        2048,
			WriteBufferSize:       1024,
		},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		Timeout:       timeout,
	}
	defer client.CloseIdleConnections()

	req := reqTemplate.Clone(reqCtx)
	started := time.Now()
	resp, err := client.Do(req)
	if err != nil {
		return -1
	}
	elapsed := int(time.Since(started).Milliseconds())
	if resp.Body != nil {
		if resp.StatusCode != http.StatusNoContent && resp.ContentLength != 0 {
			_, _ = io.CopyN(io.Discard, resp.Body, 8192)
		}
		_ = resp.Body.Close()
	}
	if elapsed <= 0 {
		elapsed = 1
	}
	return elapsed
}
