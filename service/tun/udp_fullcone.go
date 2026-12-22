package tun

import (
	"context"
	go_errors "errors"
	"io"
	"sync"
	"sync/atomic"
	"time"

	"github.com/xtls/xray-core/common/buf"
	"github.com/xtls/xray-core/common/errors"
	"github.com/xtls/xray-core/common/net"
)

type packet struct {
	data []byte
	dest *net.Destination
}

// udpFlowKey isolates DNS (dst port 53) flows by 5-tuple (src + dst) so short-lived
// DNS queries on randomized Windows ephemeral ports never poison FullCone udpConns[src]
// when the OS quickly reassigns that ephemeral port to another app (e.g. a UDP game).
type udpFlowKey struct {
	src net.Destination
	dst net.Destination
}

type udpConnectionHandler struct {
	sync.RWMutex

	udpConns map[net.Destination]*udpConn
	dnsConns map[udpFlowKey]*udpConn

	handleConnection func(conn net.Conn, dest net.Destination)
	writePacket      func(data []byte, src net.Destination, dst net.Destination) error
}

func newUdpConnectionHandler(
	handleConnection func(conn net.Conn, dest net.Destination),
	writePacket func(data []byte, src net.Destination, dst net.Destination) error,
) *udpConnectionHandler {
	return &udpConnectionHandler{
		udpConns:         make(map[net.Destination]*udpConn),
		dnsConns:         make(map[udpFlowKey]*udpConn),
		handleConnection: handleConnection,
		writePacket:      writePacket,
	}
}

func isDNSFlow(dst net.Destination) bool {
	return dst.Port == 53
}

// HandlePacket forwards incoming TUN UDP packets to the dispatcher.
// Non-DNS flows preserve FullCone NAT keyed by source addr:port; DNS port-53 flows are
// isolated by (src, dst) so stale dns-out handlers cannot hijack reused ephemeral ports.
func (u *udpConnectionHandler) HandlePacket(src net.Destination, dst net.Destination, data []byte) {
	dnsFlow := isDNSFlow(dst)
	dnsKey := udpFlowKey{src: src, dst: dst}

	u.RLock()
	var conn *udpConn
	var found bool
	if dnsFlow {
		conn, found = u.dnsConns[dnsKey]
	} else {
		conn, found = u.udpConns[src]
	}
	if found {
		select {
		case conn.egress <- &packet{
			data: data,
			dest: &dst,
		}:
		default:
			errors.LogDebug(context.Background(), "drop udp with size ", len(data), " to ", dst.NetAddr(), " original ", conn.dst.NetAddr(), " > queue full")
		}
		u.RUnlock()
		return
	}
	u.RUnlock()

	u.Lock()
	defer u.Unlock()

	if dnsFlow {
		conn, found = u.dnsConns[dnsKey]
	} else {
		conn, found = u.udpConns[src]
	}
	if !found {
		egress := make(chan *packet, 1024)
		conn = &udpConn{handler: u, egress: egress, src: src, dst: dst, isDNS: dnsFlow}
		if dnsFlow {
			u.dnsConns[dnsKey] = conn
		} else {
			u.udpConns[src] = conn
		}

		go u.handleConnection(conn, dst)
	}

	select {
	case conn.egress <- &packet{
		data: data,
		dest: &dst,
	}:
	default:
		errors.LogDebug(context.Background(), "drop udp with size ", len(data), " to ", dst.NetAddr(), " original ", conn.dst.NetAddr(), " > queue full 2")
	}
}

func (u *udpConnectionHandler) connectionFinished(conn *udpConn) {
	conn.closed.Store(true)
	u.Lock()
	defer u.Unlock()
	if conn.isDNS {
		key := udpFlowKey{src: conn.src, dst: conn.dst}
		if cur, found := u.dnsConns[key]; found && cur == conn {
			delete(u.dnsConns, key)
			close(conn.egress)
		}
		return
	}
	if cur, found := u.udpConns[conn.src]; found && cur == conn {
		delete(u.udpConns, conn.src)
		close(conn.egress)
	}
}

type udpConn struct {
	handler *udpConnectionHandler

	egress chan *packet
	src    net.Destination
	dst    net.Destination
	isDNS  bool
	closed atomic.Bool
}

func (c *udpConn) ReadMultiBuffer() (buf.MultiBuffer, error) {
	for {
		e, ok := <-c.egress
		if !ok {
			return nil, io.EOF
		}

		b := buf.New()
		if _, err := b.Write(e.data); err != nil {
			errors.LogErrorInner(context.Background(), err, "drop packet to ", e.dest, " with size ", len(e.data))
			b.Release()
			continue
		}
		b.UDP = e.dest

		return buf.MultiBuffer{b}, nil
	}
}

func (c *udpConn) Read(p []byte) (int, error) {
	e, ok := <-c.egress
	if !ok {
		return 0, io.EOF
	}
	n := copy(p, e.data)
	if n != len(e.data) {
		return 0, io.ErrShortBuffer
	}
	return n, nil
}

func (c *udpConn) WriteMultiBuffer(mb buf.MultiBuffer) error {
	if c.closed.Load() {
		buf.ReleaseMulti(mb)
		return io.ErrClosedPipe
	}
	for i, b := range mb {
		dst := c.dst
		if b.UDP != nil {
			if b.UDP.Address.Family().IsDomain() {
				errors.LogError(context.Background(), "impossible domain packet ", b.UDP, " reply via original target ", dst)
			} else {
				dst = *b.UDP
			}
		}
		err := c.handler.writePacket(b.Bytes(), dst, c.src)
		if err != nil {
			if c.closed.Load() || go_errors.Is(err, errTunClosed) {
				buf.ReleaseMulti(mb[i:])
				return err
			}
			// Drop only the single failing packet on transient stack/ring errors so the
			// outbound UDP socket and NAT port mapping stay alive across bursts.
			errors.LogDebugInner(context.Background(), err, "drop returning udp packet from ", dst, " to ", c.src)
			b.Release()
			continue
		}
		b.Release()
	}
	return nil
}

func (c *udpConn) Write(p []byte) (int, error) {
	if c.closed.Load() {
		return 0, io.ErrClosedPipe
	}
	err := c.handler.writePacket(p, c.dst, c.src)
	if err != nil {
		if c.closed.Load() || go_errors.Is(err, errTunClosed) {
			return 0, err
		}
		return len(p), nil
	}

	return len(p), nil
}

func (c *udpConn) Close() error {
	c.handler.connectionFinished(c)
	return nil
}

func (c *udpConn) LocalAddr() net.Addr {
	return c.dst.RawNetAddr()
}

func (c *udpConn) RemoteAddr() net.Addr {
	return c.src.RawNetAddr()
}

func (c *udpConn) SetDeadline(_ time.Time) error {
	return nil
}

func (c *udpConn) SetReadDeadline(_ time.Time) error {
	return nil
}

func (c *udpConn) SetWriteDeadline(_ time.Time) error {
	return nil
}
