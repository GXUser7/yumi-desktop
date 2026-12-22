package tun

import (
	"context"
	"net/netip"
	"strings"
	"sync/atomic"
	"syscall"

	"github.com/xtls/xray-core/common"
	"github.com/xtls/xray-core/common/buf"
	c "github.com/xtls/xray-core/common/ctx"
	"github.com/xtls/xray-core/common/errors"
	"github.com/xtls/xray-core/common/log"
	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/protocol"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/policy"
	"github.com/xtls/xray-core/features/routing"
	"github.com/xtls/xray-core/features/stats"
	xtun "github.com/xtls/xray-core/proxy/tun"
	"github.com/xtls/xray-core/transport"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/stat"
)

// Handler ties together the platform TUN adapter, gVisor IP stack, and Xray dispatcher.
type Handler struct {
	ctx             context.Context
	config          *xtun.Config
	stack           Stack
	tun             Tun
	updater         *InterfaceUpdater
	closed          atomic.Bool
	policyManager   policy.Manager
	dispatcher      routing.Dispatcher
	tag             string
	sniffingRequest session.SniffingRequest
	uplinkCounter   stats.Counter
	downlinkCounter stats.Counter
}

// ConnectionHandler receives new TCP/UDP flows from the IP stack.
type ConnectionHandler interface {
	HandleConnection(conn net.Conn, destination net.Destination)
}

var _ ConnectionHandler = (*Handler)(nil)
var _ common.Runnable = (*Handler)(nil)

// NewHandler constructs and initializes a patched TUN inbound handler from upstream's xtun.Config.
func NewHandler(ctx context.Context, config *xtun.Config) (*Handler, error) {
	if config == nil {
		return nil, errors.New("nil tun config")
	}
	t := &Handler{config: config}
	err := core.RequireFeatures(ctx, func(pm policy.Manager, dispatcher routing.Dispatcher) error {
		return t.Init(ctx, pm, dispatcher)
	})
	return t, err
}

// Init captures inbound context metadata, policy manager, dispatcher, and optional stats counters.
func (t *Handler) Init(ctx context.Context, pm policy.Manager, dispatcher routing.Dispatcher) error {
	if inbound := session.InboundFromContext(ctx); inbound != nil {
		t.tag = inbound.Tag
	}
	if content := session.ContentFromContext(ctx); content != nil {
		t.sniffingRequest = content.SniffingRequest
	}

	t.ctx = core.ToBackgroundDetachedContext(ctx)
	t.policyManager = pm
	t.dispatcher = dispatcher

	if len(t.tag) > 0 && pm.ForSystem().Stats.InboundUplink {
		statsManager := core.MustFromContext(ctx).GetFeature(stats.ManagerType()).(stats.Manager)
		name := "inbound>>>" + t.tag + ">>>traffic>>>uplink"
		c, _ := statsManager.GetOrRegisterCounter(name)
		if c != nil {
			t.uplinkCounter = c
		}
	}
	if len(t.tag) > 0 && pm.ForSystem().Stats.InboundDownlink {
		statsManager := core.MustFromContext(ctx).GetFeature(stats.ManagerType()).(stats.Manager)
		name := "inbound>>>" + t.tag + ">>>traffic>>>downlink"
		c, _ := statsManager.GetOrRegisterCounter(name)
		if c != nil {
			t.downlinkCounter = c
		}
	}

	return nil
}

func (t *Handler) Start() error {
	tunName := t.config.Name
	tunInterface, err := NewTun(t.config)
	if err != nil {
		return err
	}

	if t.config.AutoOutboundsInterface != "" {
		tunIndex, err := tunInterface.Index()
		if err != nil {
			_ = tunInterface.Close()
			return err
		}
		fixedName := t.config.AutoOutboundsInterface
		if fixedName == "auto" {
			fixedName = ""
		}
		u := newInterfaceUpdater(tunIndex, fixedName)
		u.Update()
		t.updater = u
		tunInterface.setUpdater(u)
		_ = internet.RegisterDialerController(func(network, address string, c syscall.RawConn) error {
			if t.closed.Load() {
				return nil
			}
			addrPort, _ := netip.ParseAddrPort(address)
			if addrPort.Addr().IsLoopback() || strings.HasPrefix(strings.ToLower(address), "localhost:") {
				return nil
			}
			iface := u.Get()
			if iface == nil {
				errors.LogInfo(context.Background(), "[tun] failed to set interface > iface == nil")
				return nil
			}
			return c.Control(func(fd uintptr) {
				if err := setinterface(network, address, fd, iface); err != nil {
					errors.LogInfoInner(context.Background(), err, "[tun] failed to set interface")
				}
			})
		})
	}

	errors.LogInfo(t.ctx, tunName, " created")

	tunStackOptions := StackOptions{
		Tun:         tunInterface,
		IdleTimeout: t.policyManager.ForLevel(t.config.UserLevel).Timeouts.ConnectionIdle,
	}
	tunStack, err := NewStack(t.ctx, tunStackOptions, t)
	if err != nil {
		_ = tunInterface.Close()
		return err
	}

	if err := tunStack.Start(); err != nil {
		_ = tunStack.Close()
		_ = tunInterface.Close()
		return err
	}

	if err := tunInterface.Start(); err != nil {
		_ = tunStack.Close()
		_ = tunInterface.Close()
		return err
	}

	t.stack = tunStack
	t.tun = tunInterface

	errors.LogInfo(t.ctx, tunName, " up")
	return nil
}

// HandleConnection dispatches a flow from the IP stack into Xray's routing dispatcher.
func (t *Handler) HandleConnection(conn net.Conn, destination net.Destination) {
	defer conn.Close()

	ctx, cancel := context.WithCancel(t.ctx)
	defer cancel()
	ctx = c.ContextWithID(ctx, session.NewID())

	remote := conn.RemoteAddr()
	if remote == nil {
		errors.LogInfo(t.ctx, "dropped quickly closed connection")
		return
	}
	source := net.DestinationFromAddr(remote)
	if t.uplinkCounter != nil || t.downlinkCounter != nil {
		conn = &stat.CounterConnection{
			Connection:   conn,
			ReadCounter:  t.uplinkCounter,
			WriteCounter: t.downlinkCounter,
		}
	}

	inbound := session.Inbound{
		Name:          "tun",
		Tag:           t.tag,
		CanSpliceCopy: 3,
		Source:        source,
		User: &protocol.MemoryUser{
			Level: t.config.UserLevel,
		},
	}

	ctx = session.ContextWithInbound(ctx, &inbound)
	ctx = session.ContextWithContent(ctx, &session.Content{
		SniffingRequest: t.sniffingRequest,
	})
	ctx = session.SubContextFromMuxInbound(ctx)

	ctx = log.ContextWithAccessMessage(ctx, &log.AccessMessage{
		From:   inbound.Source,
		To:     destination,
		Status: log.AccessAccepted,
		Reason: "",
	})
	errors.LogInfo(ctx, "processing from ", source, " to ", destination)

	// DefaultDispatcher.DispatchLink unconditionally wraps link.Reader in a
	// *buf.TimeoutWrapperReader via WrapLink; passing buf.NewReader(conn) directly
	// avoids redundant double TimeoutWrapperReader wrapping on every TUN flow.
	link := &transport.Link{
		Reader: buf.NewReader(conn),
		Writer: buf.NewWriter(conn),
	}
	if err := t.dispatcher.DispatchLink(ctx, destination, link); err != nil {
		errors.LogError(ctx, errors.New("connection closed").Base(err))
	}
}

// Close implements common.Closable.
func (t *Handler) Close() error {
	t.closed.Store(true)
	return errors.Combine(common.CloseIfExists(t.stack), common.CloseIfExists(t.tun))
}

// Network implements proxy.Inbound.
func (t *Handler) Network() []net.Network {
	return []net.Network{}
}

// Process implements proxy.Inbound.
func (t *Handler) Process(ctx context.Context, network net.Network, conn stat.Connection, dispatcher routing.Dispatcher) error {
	return nil
}
