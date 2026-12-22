package main

import (
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	v2net "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
)

const (
	// yumiProbeTCPConnectTimeout caps probe TCP connect dials so dead nodes fail promptly.
	yumiProbeTCPConnectTimeout = 8 * time.Second
)

// yumiProbeCallKey carries per-probe lifecycle state across context.WithoutCancel boundaries
// (dialerProxy/fragment redirect, splithttp/XHTTP requests, and gRPC connector dials) so every
// OS socket opened for an ephemeral probe honors that probe's timeout, fail-fast abort, and Cancel().
type yumiProbeCallKey struct{}

// yumiGenCtxKey preserves an owning generation/probe context across context.WithoutCancel boundaries.
type yumiGenCtxKey struct{}

type probeCallState struct {
	ctx    context.Context
	cancel context.CancelFunc

	closed  atomic.Bool
	mu      sync.Mutex
	closers []io.Closer
}

func newProbeCallState(ctx context.Context, cancel context.CancelFunc) *probeCallState {
	return &probeCallState{
		ctx:    ctx,
		cancel: cancel,
	}
}

func withProbeCallState(ctx context.Context, ps *probeCallState) context.Context {
	if ps == nil {
		return ctx
	}
	return context.WithValue(ctx, yumiProbeCallKey{}, ps)
}

func probeCallFromContext(ctx context.Context) *probeCallState {
	if ctx == nil {
		return nil
	}
	ps, _ := ctx.Value(yumiProbeCallKey{}).(*probeCallState)
	return ps
}

func withGenCtxValue(ctx context.Context, genCtx context.Context) context.Context {
	if genCtx == nil {
		return ctx
	}
	return context.WithValue(ctx, yumiGenCtxKey{}, genCtx)
}

func genCtxForDial(ctx context.Context) context.Context {
	if ctx == nil {
		return nil
	}
	gc, _ := ctx.Value(yumiGenCtxKey{}).(context.Context)
	return gc
}

func (s *probeCallState) err() error {
	if err := s.ctx.Err(); err != nil {
		return err
	}
	if s.closed.Load() {
		return context.Canceled
	}
	return nil
}

func (s *probeCallState) trackCloser(c io.Closer) bool {
	if c == nil {
		return true
	}
	if s.closed.Load() {
		return false
	}
	s.mu.Lock()
	if s.closed.Load() {
		s.mu.Unlock()
		return false
	}
	s.closers = append(s.closers, c)
	s.mu.Unlock()
	return true
}

func (s *probeCallState) failFast() {
	s.closeAll()
}

func (s *probeCallState) closeAll() {
	s.mu.Lock()
	s.closed.Store(true)
	closers := s.closers
	s.closers = nil
	s.mu.Unlock()

	if s.cancel != nil {
		s.cancel()
	}
	for _, c := range closers {
		_ = c.Close()
	}
}

// deadlineConn wraps cnc.Connection (whose Set*Deadline methods are no-ops) to provide genuine
// per-operation idle timeouts and explicit net.Conn deadlines backed by timers + cancellation.
type deadlineConn struct {
	net.Conn
	cancel context.CancelFunc

	mu            sync.Mutex
	readDeadline  time.Time
	writeDeadline time.Time
	readTimer     *time.Timer
	writeTimer    *time.Timer
	idleRead      time.Duration
	idleWrite     time.Duration
	closed        atomic.Bool
	timedOut      atomic.Bool
}

func newDeadlineConn(raw net.Conn, cancel context.CancelFunc, idleRead, idleWrite time.Duration) *deadlineConn {
	return &deadlineConn{
		Conn:      raw,
		cancel:    cancel,
		idleRead:  idleRead,
		idleWrite: idleWrite,
	}
}

func (d *deadlineConn) onTimeout() {
	if d.closed.Load() {
		return
	}
	d.timedOut.Store(true)
	d.cancel()
	_ = d.Conn.Close()
}

func (d *deadlineConn) Read(b []byte) (int, error) {
	if d.timedOut.Load() {
		return 0, os.ErrDeadlineExceeded
	}
	d.mu.Lock()
	var opTimer *time.Timer
	if d.readDeadline.IsZero() && d.idleRead > 0 {
		opTimer = time.AfterFunc(d.idleRead, d.onTimeout)
	}
	d.mu.Unlock()

	n, err := d.Conn.Read(b)
	if opTimer != nil {
		opTimer.Stop()
	}
	if err != nil && d.timedOut.Load() {
		return n, os.ErrDeadlineExceeded
	}
	return n, err
}

func (d *deadlineConn) Write(b []byte) (int, error) {
	if d.timedOut.Load() {
		return 0, os.ErrDeadlineExceeded
	}
	d.mu.Lock()
	var opTimer *time.Timer
	if d.writeDeadline.IsZero() && d.idleWrite > 0 {
		opTimer = time.AfterFunc(d.idleWrite, d.onTimeout)
	}
	d.mu.Unlock()

	n, err := d.Conn.Write(b)
	if opTimer != nil {
		opTimer.Stop()
	}
	if err != nil && d.timedOut.Load() {
		return n, os.ErrDeadlineExceeded
	}
	return n, err
}

func (d *deadlineConn) SetDeadline(t time.Time) error {
	_ = d.SetReadDeadline(t)
	return d.SetWriteDeadline(t)
}

func (d *deadlineConn) SetReadDeadline(t time.Time) error {
	d.mu.Lock()
	if d.readTimer != nil {
		d.readTimer.Stop()
		d.readTimer = nil
	}
	d.readDeadline = t
	if !t.IsZero() && !d.closed.Load() {
		dur := time.Until(t)
		if dur <= 0 {
			d.mu.Unlock()
			d.onTimeout()
			return nil
		}
		d.readTimer = time.AfterFunc(dur, d.onTimeout)
	}
	d.mu.Unlock()
	return nil
}

func (d *deadlineConn) SetWriteDeadline(t time.Time) error {
	d.mu.Lock()
	if d.writeTimer != nil {
		d.writeTimer.Stop()
		d.writeTimer = nil
	}
	d.writeDeadline = t
	if !t.IsZero() && !d.closed.Load() {
		dur := time.Until(t)
		if dur <= 0 {
			d.mu.Unlock()
			d.onTimeout()
			return nil
		}
		d.writeTimer = time.AfterFunc(dur, d.onTimeout)
	}
	d.mu.Unlock()
	return nil
}

func (d *deadlineConn) Close() error {
	d.closed.Store(true)
	d.mu.Lock()
	if d.readTimer != nil {
		d.readTimer.Stop()
		d.readTimer = nil
	}
	if d.writeTimer != nil {
		d.writeTimer.Stop()
		d.writeTimer = nil
	}
	d.mu.Unlock()
	d.cancel()
	return d.Conn.Close()
}

var systemDialerOnce sync.Once

// yumiDesktopSystemDialer wraps Xray's DefaultSystemDialer: normal tunnel traffic delegates
// straight to DefaultSystemDialer (preserving full sockopt and TUN interface-binding controllers),
// while ephemeral probe calls (carrying probeCallState) get fast cancellation across
// context.WithoutCancel, zero-keepalive sockets, fail-fast on dead servers, and socket tracking.
type yumiDesktopSystemDialer struct {
	base *internet.DefaultSystemDialer
}

func installDesktopSystemDialer() {
	systemDialerOnce.Do(func() {
		internet.UseAlternativeSystemDialer(&yumiDesktopSystemDialer{
			base: &internet.DefaultSystemDialer{},
		})
	})
}

func (d *yumiDesktopSystemDialer) DestIpAddress() net.IP {
	return d.base.DestIpAddress()
}

func resolveLocalDialAddr(network v2net.Network, src v2net.Address) net.Addr {
	if src == nil || src == v2net.AnyIP {
		return nil
	}
	if network == v2net.Network_TCP {
		return &net.TCPAddr{IP: src.IP(), Port: 0}
	}
	return &net.UDPAddr{IP: src.IP(), Port: 0}
}

func resolveUDPAddrContext(ctx context.Context, dest v2net.Destination) (*net.UDPAddr, error) {
	if dest.Address.Family().IsIP() {
		return &net.UDPAddr{
			IP:   dest.Address.IP(),
			Port: int(dest.Port),
		}, nil
	}
	ips, err := net.DefaultResolver.LookupIPAddr(ctx, dest.Address.Domain())
	if err != nil {
		return nil, err
	}
	if len(ips) == 0 {
		return nil, errors.New("no IP addresses resolved for " + dest.Address.Domain())
	}
	chosen := ips[0]
	for _, ipAddr := range ips {
		if v4 := ipAddr.IP.To4(); v4 != nil {
			chosen = net.IPAddr{IP: v4, Zone: ipAddr.Zone}
			break
		}
	}
	return &net.UDPAddr{
		IP:   chosen.IP,
		Port: int(dest.Port),
		Zone: chosen.Zone,
	}, nil
}

func isLoopbackDialTarget(address string) bool {
	host := address
	if h, _, err := net.SplitHostPort(address); err == nil {
		host = h
	}
	host = strings.Trim(strings.TrimSpace(host), "[]")
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip, err := netip.ParseAddr(host)
	return err == nil && ip.Unmap().IsLoopback()
}

func makeProbeControl(sockopt *internet.SocketConfig) func(network, address string, c syscall.RawConn) error {
	var iface *net.Interface
	if sockopt != nil && sockopt.Interface != "" {
		if found, err := net.InterfaceByName(sockopt.Interface); err == nil {
			iface = found
		}
	}
	return func(network, address string, c syscall.RawConn) error {
		internet.ControllersLock.Lock()
		var controllers []func(network, address string, c syscall.RawConn) error
		if len(internet.Controllers) > 0 {
			controllers = append([]func(network, address string, c syscall.RawConn) error(nil), internet.Controllers...)
		}
		internet.ControllersLock.Unlock()
		for _, ctl := range controllers {
			if err := ctl(network, address, c); err != nil {
				return err
			}
		}
		if iface != nil && !isLoopbackDialTarget(address) {
			var bindErr error
			if err := c.Control(func(fd uintptr) {
				bindErr = bindBootstrapSocket(fd, network, address, iface)
			}); err != nil {
				return err
			}
			if bindErr != nil {
				return bindErr
			}
		}
		return nil
	}
}

func (d *yumiDesktopSystemDialer) Dial(
	ctx context.Context,
	src v2net.Address,
	dest v2net.Destination,
	sockopt *internet.SocketConfig,
) (net.Conn, error) {
	ps := probeCallFromContext(ctx)
	if ps == nil {
		conn, err := d.base.Dial(ctx, src, dest, sockopt)
		if err != nil {
			return nil, err
		}
		if dest.Network == v2net.Network_UDP {
			return wrapResilientUDPDialConn(conn), nil
		}
		return conn, nil
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if err := ps.err(); err != nil {
		return nil, err
	}

	// ps.ctx carries the probe deadline and fail-fast cancellation across context.WithoutCancel
	// boundaries inside fragment dialerProxy redirect() and XHTTP splithttp.
	dialCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	stop := context.AfterFunc(ps.ctx, cancel)
	defer stop()

	ctl := makeProbeControl(sockopt)

	if dest.Network == v2net.Network_UDP {
		destAddr, err := resolveUDPAddrContext(dialCtx, dest)
		if err != nil {
			return nil, err
		}
		srcAddr := resolveLocalDialAddr(v2net.Network_UDP, src)
		if srcAddr == nil {
			if destAddr.IP != nil && destAddr.IP.To4() == nil {
				srcAddr = &net.UDPAddr{IP: net.IPv6zero, Port: 0}
			} else {
				srcAddr = &net.UDPAddr{IP: net.IPv4zero, Port: 0}
			}
		}
		listenNetwork := "udp4"
		if uaddr, ok := srcAddr.(*net.UDPAddr); ok && uaddr.IP != nil && uaddr.IP.To4() == nil {
			listenNetwork = "udp6"
		}
		lc := net.ListenConfig{Control: ctl}
		packetConn, err := lc.ListenPacket(dialCtx, listenNetwork, srcAddr.String())
		if err != nil {
			return nil, err
		}
		if !ps.trackCloser(packetConn) {
			_ = packetConn.Close()
			if err := ps.err(); err != nil {
				return nil, err
			}
			return nil, context.Canceled
		}
		return &internet.PacketConnWrapper{
			PacketConn: packetConn,
			Dest:       destAddr,
		}, nil
	}

	// Ephemeral single-request probe sockets never live long enough for TCP keepalives;
	// disabling them skips redundant setsockopt syscalls per probed server.
	dialer := &net.Dialer{
		Timeout:         yumiProbeTCPConnectTimeout,
		LocalAddr:       resolveLocalDialAddr(dest.Network, src),
		KeepAlive:       -1,
		KeepAliveConfig: net.KeepAliveConfig{Enable: false},
		Control:         ctl,
	}
	if sockopt != nil && sockopt.TcpMptcp {
		dialer.SetMultipathTCP(true)
	}
	conn, err := dialer.DialContext(dialCtx, dest.Network.SystemString(), dest.NetAddr())
	if err != nil {
		// Fail-fast on non-raced probe TCP dial errors (e.g. ECONNREFUSED/timeout inside a
		// dialerProxy/fragment freedom handler) so Xray's uncancellable retry.ExponentialBackoff
		// does not stall the worker for 1-2s per unreachable server.
		if sockopt == nil || sockopt.HappyEyeballs == nil || sockopt.HappyEyeballs.TryDelayMs == 0 {
			ps.failFast()
		}
		return nil, err
	}
	if !ps.trackCloser(conn) {
		_ = conn.Close()
		if err := ps.err(); err != nil {
			return nil, err
		}
		return nil, context.Canceled
	}
	return conn, nil
}
