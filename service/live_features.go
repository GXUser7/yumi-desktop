package main

import (
	"context"
	"errors"
	"io"
	"reflect"
	"sync"
	"sync/atomic"

	yumitun "github.com/GXUser7/yumi-desktop/service/tun"
	xdispatcher "github.com/xtls/xray-core/app/dispatcher"
	xdns "github.com/xtls/xray-core/app/dns"
	xrouter "github.com/xtls/xray-core/app/router"
	"github.com/xtls/xray-core/common"
	"github.com/xtls/xray-core/common/buf"
	xnet "github.com/xtls/xray-core/common/net"
	cserial "github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/core"
	fdns "github.com/xtls/xray-core/features/dns"
	xoutbound "github.com/xtls/xray-core/features/outbound"
	frouting "github.com/xtls/xray-core/features/routing"
	xtun "github.com/xtls/xray-core/proxy/tun"
	"github.com/xtls/xray-core/transport"
	"github.com/xtls/xray-core/transport/internet/stat"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protodesc"
	"google.golang.org/protobuf/reflect/protoreflect"
	"google.golang.org/protobuf/reflect/protoregistry"
	"google.golang.org/protobuf/types/descriptorpb"
	"google.golang.org/protobuf/types/dynamicpb"
)

const (
	liveFeatureProtoType  = "yumi.LiveFeatureConfig"
	liveFeatureRouter     = "router"
	liveFeatureDNS        = "dns"
	liveFeatureDispatcher = "dispatcher"
	liveFeatureTun        = "tun"
)

var (
	liveFeatureInitOnce sync.Once
	liveFeatureMsgType  protoreflect.MessageType
	liveFeatureKindFD   protoreflect.FieldDescriptor
	liveFeatureDataFD   protoreflect.FieldDescriptor
	liveFeatureInitErr  error
)

func initLiveFeatureRegistry() error {
	liveFeatureInitOnce.Do(func() {
		fileName := "yumi_live_feature.proto"
		pkgName := "yumi"
		msgName := "LiveFeatureConfig"
		kindName := "kind"
		payloadName := "payload"
		kindNum := int32(1)
		payloadNum := int32(2)
		labelOpt := descriptorpb.FieldDescriptorProto_LABEL_OPTIONAL
		typeStr := descriptorpb.FieldDescriptorProto_TYPE_STRING
		typeBytes := descriptorpb.FieldDescriptorProto_TYPE_BYTES
		syntax := "proto3"

		fdp := &descriptorpb.FileDescriptorProto{
			Name:    &fileName,
			Package: &pkgName,
			Syntax:  &syntax,
			MessageType: []*descriptorpb.DescriptorProto{{
				Name: &msgName,
				Field: []*descriptorpb.FieldDescriptorProto{
					{
						Name:     &kindName,
						Number:   &kindNum,
						Label:    &labelOpt,
						Type:     &typeStr,
						JsonName: &kindName,
					},
					{
						Name:     &payloadName,
						Number:   &payloadNum,
						Label:    &labelOpt,
						Type:     &typeBytes,
						JsonName: &payloadName,
					},
				},
			}},
		}
		fd, err := protodesc.NewFile(fdp, nil)
		if err != nil {
			liveFeatureInitErr = err
			return
		}
		md := fd.Messages().ByName(protoreflect.Name(msgName))
		if md == nil {
			liveFeatureInitErr = errors.New("live feature message descriptor missing")
			return
		}
		mt := dynamicpb.NewMessageType(md)
		if err := protoregistry.GlobalTypes.RegisterMessage(mt); err != nil {
			liveFeatureInitErr = err
			return
		}
		if err := common.RegisterConfig((*dynamicpb.Message)(nil), createLiveFeatureObject); err != nil {
			liveFeatureInitErr = err
			return
		}
		liveFeatureMsgType = mt
		liveFeatureKindFD = md.Fields().ByName(protoreflect.Name(kindName))
		liveFeatureDataFD = md.Fields().ByName(protoreflect.Name(payloadName))
	})
	return liveFeatureInitErr
}

func makeLiveFeatureTypedMessage(kind string, payload []byte) (*cserial.TypedMessage, error) {
	if err := initLiveFeatureRegistry(); err != nil {
		return nil, err
	}
	msg := dynamicpb.NewMessage(liveFeatureMsgType.Descriptor())
	msg.Set(liveFeatureKindFD, protoreflect.ValueOfString(kind))
	msg.Set(liveFeatureDataFD, protoreflect.ValueOfBytes(payload))
	raw, err := proto.Marshal(msg)
	if err != nil {
		return nil, err
	}
	return &cserial.TypedMessage{
		Type:  liveFeatureProtoType,
		Value: raw,
	}, nil
}

func createLiveFeatureObject(ctx context.Context, raw interface{}) (interface{}, error) {
	msg, ok := raw.(*dynamicpb.Message)
	if !ok || msg == nil {
		return nil, errors.New("invalid live feature config")
	}
	kind := msg.Get(liveFeatureKindFD).String()
	payload := msg.Get(liveFeatureDataFD).Bytes()
	switch kind {
	case liveFeatureRouter:
		cfg := new(xrouter.Config)
		if err := proto.Unmarshal(payload, cfg); err != nil {
			return nil, err
		}
		lr := new(liveRouter)
		if err := core.RequireFeatures(ctx, func(d fdns.Client, ohm xoutbound.Manager, disp frouting.Dispatcher) error {
			return lr.init(ctx, cfg, d, ohm, disp)
		}); err != nil {
			return nil, err
		}
		return lr, nil
	case liveFeatureDNS:
		cfg := new(xdns.Config)
		if err := proto.Unmarshal(payload, cfg); err != nil {
			return nil, err
		}
		ld := new(liveDNS)
		if err := ld.init(ctx, cfg); err != nil {
			return nil, err
		}
		return ld, nil
	case liveFeatureDispatcher:
		cfg := new(xdispatcher.Config)
		if err := proto.Unmarshal(payload, cfg); err != nil {
			return nil, err
		}
		rawDisp, err := core.CreateObject(core.MustFromContext(ctx), cfg)
		if err != nil {
			return nil, err
		}
		inner, ok := rawDisp.(frouting.Dispatcher)
		if !ok {
			return nil, errors.New("invalid dispatcher feature")
		}
		return &closeWriteDispatcher{inner: inner}, nil
	case liveFeatureTun:
		cfg := new(xtun.Config)
		if err := proto.Unmarshal(payload, cfg); err != nil {
			return nil, err
		}
		return yumitun.NewHandler(ctx, cfg)
	default:
		return nil, errors.New("unknown live feature kind: " + kind)
	}
}

type tcpCloseWriter interface {
	CloseWrite() error
}

// closeWriteWriter adds idempotent TCP half-close propagation (common.Closable -> CloseWrite)
// around a buf.Writer created for gVisor's *gonet.TCPConn in xray-core/proxy/tun.
//
// Upstream proxy/tun passes buf.NewWriter(conn) (*buf.SequentialWriter), which does not implement
// common.Closable. With uplinkOnly=30s, server-initiated EOF leaves clients that wait for a TCP
// FIN before parsing the response (e.g. Moonlight/Artemis RTSP over TCP 48010 to Apollo/Sunshine)
// stalled until uplinkOnly expires.
type closeWriteWriter struct {
	buf.Writer
	closeWrite func() error
	once       sync.Once
	closeErr   error
}

func (w *closeWriteWriter) Write(p []byte) (int, error) {
	if iw, ok := w.Writer.(io.Writer); ok {
		return iw.Write(p)
	}
	if len(p) == 0 {
		return 0, nil
	}
	written := 0
	for len(p) > 0 {
		b := buf.New()
		n, _ := b.Write(p)
		if err := w.Writer.WriteMultiBuffer(buf.MultiBuffer{b}); err != nil {
			return written, err
		}
		written += n
		p = p[n:]
	}
	return written, nil
}

func (w *closeWriteWriter) Close() error {
	w.once.Do(func() {
		w.closeErr = w.closeWrite()
	})
	return w.closeErr
}

func wrapTCPCloseWriteWriter(w buf.Writer) buf.Writer {
	if w == nil {
		return nil
	}
	if _, alreadyClosable := w.(common.Closable); alreadyClosable {
		return w
	}
	var raw io.Writer
	switch tw := w.(type) {
	case *buf.SequentialWriter:
		raw = tw.Writer
	case *buf.BufferToBytesWriter:
		raw = tw.Writer
	default:
		return w
	}
	for {
		sc, ok := raw.(*stat.CounterConnection)
		if !ok || sc == nil {
			break
		}
		raw = sc.Connection
	}
	cw, ok := raw.(tcpCloseWriter)
	if !ok {
		return w
	}
	return &closeWriteWriter{
		Writer:     w,
		closeWrite: cw.CloseWrite,
	}
}

type closeWriteDispatcher struct {
	inner frouting.Dispatcher
}

var _ frouting.Dispatcher = (*closeWriteDispatcher)(nil)

func (d *closeWriteDispatcher) Type() interface{} { return frouting.DispatcherType() }
func (d *closeWriteDispatcher) Start() error      { return d.inner.Start() }
func (d *closeWriteDispatcher) Close() error      { return d.inner.Close() }

func (d *closeWriteDispatcher) Dispatch(ctx context.Context, dest xnet.Destination) (*transport.Link, error) {
	return d.inner.Dispatch(ctx, dest)
}

func (d *closeWriteDispatcher) DispatchLink(ctx context.Context, dest xnet.Destination, link *transport.Link) error {
	if dest.Network == xnet.Network_TCP && link != nil && link.Writer != nil {
		link.Writer = wrapTCPCloseWriteWriter(link.Writer)
	}
	return d.inner.DispatchLink(ctx, dest, link)
}

// liveRouter wraps Xray's Router behind an atomic pointer so routing rules (split tunneling,
// custom rules, provider routing, BlockQuic, BlockAds, BypassRussia, BypassLAN, HijackDNS)
// can be replaced lock-free in-place without tearing down the TUN adapter or restarting the worker.
type liveRouter struct {
	current    atomic.Pointer[xrouter.Router]
	replaceMu  sync.Mutex
	ctx        context.Context
	dns        fdns.Client
	ohm        xoutbound.Manager
	dispatcher frouting.Dispatcher
}

var _ frouting.Router = (*liveRouter)(nil)

func (r *liveRouter) init(ctx context.Context, cfg *xrouter.Config, d fdns.Client, ohm xoutbound.Manager, disp frouting.Dispatcher) error {
	r.ctx = ctx
	r.dns = d
	r.ohm = ohm
	r.dispatcher = disp
	next := new(xrouter.Router)
	if err := next.Init(ctx, cfg, d, ohm, disp); err != nil {
		return err
	}
	r.current.Store(next)
	return nil
}

func (r *liveRouter) Type() interface{} { return frouting.RouterType() }

func (r *liveRouter) Start() error {
	if cur := r.current.Load(); cur != nil {
		return cur.Start()
	}
	return nil
}

func (r *liveRouter) Close() error {
	r.replaceMu.Lock()
	defer r.replaceMu.Unlock()
	if cur := r.current.Load(); cur != nil {
		return cur.Close()
	}
	return nil
}

func (r *liveRouter) PickRoute(ctx frouting.Context) (frouting.Route, error) {
	cur := r.current.Load()
	if cur == nil {
		return nil, common.ErrNoClue
	}
	return cur.PickRoute(ctx)
}

func (r *liveRouter) AddRule(config *cserial.TypedMessage, shouldAppend bool) error {
	cur := r.current.Load()
	if cur == nil {
		return common.ErrNoClue
	}
	return cur.AddRule(config, shouldAppend)
}

func (r *liveRouter) RemoveRule(tag string) error {
	cur := r.current.Load()
	if cur == nil {
		return common.ErrNoClue
	}
	return cur.RemoveRule(tag)
}

func (r *liveRouter) ListRule() []frouting.Route {
	cur := r.current.Load()
	if cur == nil {
		return nil
	}
	return cur.ListRule()
}

// Prepare compiles and starts a brand-new xrouter.Router off the hot path without publishing it.
// Callers must invoke either commit (to swap atomically and close the old router) or abort (to
// close the staged candidate without disturbing the active router).
func (r *liveRouter) Prepare(cfg *xrouter.Config) (commit func(), abort func(), err error) {
	if cfg == nil {
		return nil, nil, errors.New("nil router config")
	}
	next := new(xrouter.Router)
	if err := next.Init(r.ctx, cfg, r.dns, r.ohm, r.dispatcher); err != nil {
		return nil, nil, err
	}
	if err := next.Start(); err != nil {
		_ = next.Close()
		return nil, nil, err
	}
	var done atomic.Bool
	commit = func() {
		if !done.CompareAndSwap(false, true) {
			return
		}
		r.replaceMu.Lock()
		old := r.current.Swap(next)
		r.replaceMu.Unlock()
		if old != nil {
			_ = old.Close()
		}
	}
	abort = func() {
		if !done.CompareAndSwap(false, true) {
			return
		}
		_ = next.Close()
	}
	return commit, abort, nil
}

// Replace compiles a brand-new xrouter.Router off the hot path and swaps it atomically.
// If compiling the new rule set fails, the previous router remains active untouched.
func (r *liveRouter) Replace(cfg *xrouter.Config) error {
	commit, _, err := r.Prepare(cfg)
	if err != nil {
		return err
	}
	commit()
	return nil
}

// liveDNS wraps Xray's DNS client behind an atomic pointer so remote DNS, direct DNS, provider DNS,
// and static bootstrap hosts can be updated in-place without restarting the worker or TUN interface.
type liveDNS struct {
	current   atomic.Pointer[xdns.DNS]
	replaceMu sync.Mutex
	ctx       context.Context
}

var _ fdns.Client = (*liveDNS)(nil)

func (d *liveDNS) init(ctx context.Context, cfg *xdns.Config) error {
	d.ctx = ctx
	next, err := xdns.New(ctx, cfg)
	if err != nil {
		return err
	}
	d.current.Store(next)
	return nil
}

func (d *liveDNS) Type() interface{} { return fdns.ClientType() }

func (d *liveDNS) Start() error {
	if cur := d.current.Load(); cur != nil {
		return cur.Start()
	}
	return nil
}

func (d *liveDNS) Close() error {
	d.replaceMu.Lock()
	defer d.replaceMu.Unlock()
	if cur := d.current.Load(); cur != nil {
		return cur.Close()
	}
	return nil
}

func (d *liveDNS) LookupIP(domain string, option fdns.IPOption) ([]xnet.IP, uint32, error) {
	cur := d.current.Load()
	if cur == nil {
		return nil, 0, fdns.ErrEmptyResponse
	}
	return cur.LookupIP(domain, option)
}

// IsOwnLink satisfies proxy/dns's unexported ownLinkVerifier interface so DNS-originated traffic
// is never looped back into the DNS outbound handler.
func (d *liveDNS) IsOwnLink(ctx context.Context) bool {
	cur := d.current.Load()
	if cur == nil {
		return false
	}
	return cur.IsOwnLink(ctx)
}

// Prepare constructs and starts a new xdns.DNS instance off the hot path without publishing it.
// Callers must invoke either commit or abort.
func (d *liveDNS) Prepare(cfg *xdns.Config) (commit func(), abort func(), err error) {
	if cfg == nil {
		return nil, nil, errors.New("nil dns config")
	}
	next, err := xdns.New(d.ctx, cfg)
	if err != nil {
		return nil, nil, err
	}
	if err := next.Start(); err != nil {
		_ = next.Close()
		return nil, nil, err
	}
	var done atomic.Bool
	commit = func() {
		if !done.CompareAndSwap(false, true) {
			return
		}
		d.replaceMu.Lock()
		old := d.current.Swap(next)
		d.replaceMu.Unlock()
		if old != nil {
			_ = old.Close()
		}
	}
	abort = func() {
		if !done.CompareAndSwap(false, true) {
			return
		}
		_ = next.Close()
	}
	return commit, abort, nil
}

// Replace constructs a new xdns.DNS instance off the hot path and publishes it atomically.
func (d *liveDNS) Replace(cfg *xdns.Config) error {
	commit, _, err := d.Prepare(cfg)
	if err != nil {
		return err
	}
	commit()
	return nil
}

// installLiveFeatures rewrites router, DNS, dispatcher, and TUN inbound configs inside
// config so core.New(config) instantiates atomic-swappable liveRouter/liveDNS wrappers,
// TCP half-close FIN propagation, and Yumi's resilient patched TUN handler.
func installLiveFeatures(config *core.Config) error {
	if config == nil {
		return nil
	}
	routerTypeName := cserial.GetMessageType((*xrouter.Config)(nil))
	dnsTypeName := cserial.GetMessageType((*xdns.Config)(nil))
	dispatcherTypeName := cserial.GetMessageType((*xdispatcher.Config)(nil))
	tunTypeName := cserial.GetMessageType((*xtun.Config)(nil))
	for i, app := range config.App {
		if app == nil {
			continue
		}
		switch app.Type {
		case routerTypeName:
			wrapped, err := makeLiveFeatureTypedMessage(liveFeatureRouter, app.Value)
			if err != nil {
				return err
			}
			config.App[i] = wrapped
		case dnsTypeName:
			wrapped, err := makeLiveFeatureTypedMessage(liveFeatureDNS, app.Value)
			if err != nil {
				return err
			}
			config.App[i] = wrapped
		case dispatcherTypeName:
			wrapped, err := makeLiveFeatureTypedMessage(liveFeatureDispatcher, app.Value)
			if err != nil {
				return err
			}
			config.App[i] = wrapped
		}
	}
	for _, inb := range config.Inbound {
		if inb == nil || inb.ProxySettings == nil || inb.ProxySettings.Type != tunTypeName {
			continue
		}
		wrapped, err := makeLiveFeatureTypedMessage(liveFeatureTun, inb.ProxySettings.Value)
		if err != nil {
			return err
		}
		inb.ProxySettings = wrapped
	}
	return nil
}

func extractLiveFeatures(instance *core.Instance) (*liveRouter, *liveDNS) {
	if instance == nil {
		return nil, nil
	}
	lr, _ := instance.GetFeature(frouting.RouterType()).(*liveRouter)
	ld, _ := instance.GetFeature(fdns.ClientType()).(*liveDNS)
	return lr, ld
}

func extractRouterAndDNSConfigs(parsed *core.Config) (*xrouter.Config, *xdns.Config, error) {
	if parsed == nil {
		return nil, nil, nil
	}
	var routerCfg *xrouter.Config
	var dnsCfg *xdns.Config
	for _, app := range parsed.App {
		if app == nil {
			continue
		}
		inst, err := app.GetInstance()
		if err != nil {
			return nil, nil, err
		}
		switch c := inst.(type) {
		case *xrouter.Config:
			routerCfg = c
		case *xdns.Config:
			dnsCfg = c
		}
	}
	return routerCfg, dnsCfg, nil
}

// buildHotSwapOutboundConfig builds a minimal outbounds-only Xray JSON document for pure server
// or fragment hot swaps so the worker never re-parses routing rules, DNS, TUN, or geo databases.
func buildHotSwapOutboundConfig(r Request) obj {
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
	return obj{"outbounds": outbounds}
}

type liveReloadPlan struct {
	fullRestart    bool
	supervisorOnly bool
	updateOutbound bool
	updateRouter   bool
	updateDNS      bool
	flushDNS       bool
}

func canLiveReloadOptions(prev, next *Options, proxyMode bool) bool {
	if prev == nil || next == nil {
		return false
	}
	if proxyMode {
		// System proxy mode owns no TUN adapter or OS interface binding; every option can hot-reload.
		return true
	}
	return prev.MTU == next.MTU &&
		prev.IPv6 == next.IPv6 &&
		prev.OutboundAdapter == next.OutboundAdapter
}

func boolOptDefaultTrue(b *bool) bool {
	return b == nil || *b
}

func providerRulesEqual(a, b *ProviderProfileSpec) bool {
	if a == nil && b == nil {
		return true
	}
	var ra, rb []ProviderRuleSpec
	if a != nil {
		ra = a.Rules
	}
	if b != nil {
		rb = b.Rules
	}
	if len(ra) == 0 && len(rb) == 0 {
		return true
	}
	return reflect.DeepEqual(ra, rb)
}

func providerDNSEqual(a, b *ProviderProfileSpec) bool {
	var da, db *ProviderDnsSpec
	if a != nil {
		da = a.DNS
	}
	if b != nil {
		db = b.DNS
	}
	if da == nil && db == nil {
		return true
	}
	if da == nil || db == nil {
		return false
	}
	return reflect.DeepEqual(da, db)
}

func classifyLiveReload(
	prevReq *Request,
	nextReq Request,
	prevGeo bool,
	nextGeo bool,
	prevGeoUpdatedAt int64,
	nextGeoUpdatedAt int64,
	prevOutbound string,
	nextOutbound string,
	prevState string,
	proxyMode bool,
) liveReloadPlan {
	if prevReq == nil || prevReq.Options == nil || nextReq.Options == nil {
		return liveReloadPlan{fullRestart: true}
	}
	if prevState != "connected" && prevState != "disconnected" {
		return liveReloadPlan{fullRestart: true}
	}
	if !proxyMode && prevOutbound != nextOutbound {
		return liveReloadPlan{fullRestart: true}
	}
	prev, next := prevReq.Options, nextReq.Options
	if !canLiveReloadOptions(prev, next, proxyMode) {
		return liveReloadPlan{fullRestart: true}
	}
	// If fresh geoip.dat / geosite.dat files landed on disk, restart the worker once so Xray's
	// process-wide weak geodata matcher caches pick up the new databases instead of stale entries.
	geoChangedOnDisk := nextGeoUpdatedAt != prevGeoUpdatedAt && (nextGeo || optionsNeedGeoCategories(next))
	if geoChangedOnDisk {
		return liveReloadPlan{fullRestart: true}
	}

	dnsSpecChanged := prev.DNS != next.DNS ||
		prev.DirectDNS != next.DirectDNS ||
		!providerDNSEqual(prev.ProviderProfile, next.ProviderProfile) ||
		(proxyMode && prev.IPv6 != next.IPv6)

	// In ExceptSelected TUN mode, KillSwitch toggles whether Yumi's own processes are bypassed.
	selfBypassChanged := !proxyMode &&
		((prev.SplitMode == "ExceptSelected" && !prev.KillSwitch) != (next.SplitMode == "ExceptSelected" && !next.KillSwitch))

	routerChanged := dnsSpecChanged ||
		selfBypassChanged ||
		boolOptDefaultTrue(prev.HijackDNS) != boolOptDefaultTrue(next.HijackDNS) ||
		prev.BypassLAN != next.BypassLAN ||
		prev.SplitMode != next.SplitMode ||
		!reflect.DeepEqual(prev.Applications, next.Applications) ||
		!reflect.DeepEqual(prev.Domains, next.Domains) ||
		!reflect.DeepEqual(prev.Networks, next.Networks) ||
		prevGeo != nextGeo ||
		prev.BlockQuic != next.BlockQuic ||
		prev.BlockAds != next.BlockAds ||
		!reflect.DeepEqual(prev.CustomRules, next.CustomRules) ||
		!providerRulesEqual(prev.ProviderProfile, next.ProviderProfile) ||
		(proxyMode && prev.IPv6 != next.IPv6)

	resolveChanged := boolOptDefaultTrue(prev.ResolveServerAddress) != boolOptDefaultTrue(next.ResolveServerAddress) ||
		prev.ResolveDohUrl != next.ResolveDohUrl

	outboundChanged := prevState != "connected" ||
		prevReq.NodeID != nextReq.NodeID ||
		resolveChanged ||
		!reflect.DeepEqual(prevReq.Fragment, nextReq.Fragment) ||
		!reflect.DeepEqual(prevReq.Group, nextReq.Group) ||
		!reflect.DeepEqual(prevReq.Outbound, nextReq.Outbound)

	// If bootstrap DNS hosts will differ because server resolution or DNS hostnames changed,
	// also refresh liveDNS when dnsHosts changes (evaluated after bootstrapRequest in supervisor).
	plan := liveReloadPlan{
		updateOutbound: outboundChanged,
		updateRouter:   routerChanged,
		updateDNS:      dnsSpecChanged,
		flushDNS:       dnsSpecChanged || routerChanged,
	}
	if !plan.updateOutbound && !plan.updateRouter && !plan.updateDNS {
		plan.supervisorOnly = true
	}
	return plan
}
