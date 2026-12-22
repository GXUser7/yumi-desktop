package main

import (
	"errors"
	"net"
	"os"
	"syscall"

	"github.com/xtls/xray-core/transport/internet"
)

const udpSocketBufferBytes = 2 * 1024 * 1024

func tuneUDPSocketBuffers(pc net.PacketConn) {
	if pc == nil {
		return
	}
	if rb, ok := pc.(interface{ SetReadBuffer(int) error }); ok {
		_ = rb.SetReadBuffer(udpSocketBufferBytes)
	}
	if wb, ok := pc.(interface{ SetWriteBuffer(int) error }); ok {
		_ = wb.SetWriteBuffer(udpSocketBufferBytes)
	}
}

// resilientPacketConn wraps an unconnected outbound UDP PacketConn so transient or
// per-destination WriteTo errors drop only that single datagram instead of causing
// xray-core/proxy/freedom's PacketWriter to tear down the shared FullCone UDP socket
// and reset its external NAT source port mid-session.
type resilientPacketConn struct {
	net.PacketConn
}

func (c *resilientPacketConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	n, err := c.PacketConn.WriteTo(p, addr)
	if err != nil && isTransientUDPWriteError(err) {
		return len(p), nil
	}
	return n, err
}

// resilientUDPConn preserves *net.UDPConn's OOB / syscall / buffer-tuning methods
// (used by quic-go / Hysteria2 for DF, ECN, and receive/send buffer sizing) while
// applying resilientPacketConn.WriteTo for freedom FullCone UDP sockets.
type resilientUDPConn struct {
	*resilientPacketConn
	udp *net.UDPConn
}

func (c *resilientUDPConn) SyscallConn() (syscall.RawConn, error) {
	return c.udp.SyscallConn()
}

func (c *resilientUDPConn) SetReadBuffer(bytes int) error {
	return c.udp.SetReadBuffer(bytes)
}

func (c *resilientUDPConn) SetWriteBuffer(bytes int) error {
	return c.udp.SetWriteBuffer(bytes)
}

func (c *resilientUDPConn) ReadMsgUDP(b, oob []byte) (int, int, int, *net.UDPAddr, error) {
	return c.udp.ReadMsgUDP(b, oob)
}

func (c *resilientUDPConn) WriteMsgUDP(b, oob []byte, addr *net.UDPAddr) (int, int, error) {
	return c.udp.WriteMsgUDP(b, oob, addr)
}

func wrapResilientPacketConn(pc net.PacketConn) net.PacketConn {
	if pc == nil {
		return nil
	}
	switch pc.(type) {
	case *resilientPacketConn, *resilientUDPConn:
		return pc
	}
	tuneUDPSocketBuffers(pc)
	if uc, ok := pc.(*net.UDPConn); ok {
		return &resilientUDPConn{
			resilientPacketConn: &resilientPacketConn{PacketConn: uc},
			udp:                 uc,
		}
	}
	return &resilientPacketConn{PacketConn: pc}
}

func wrapResilientUDPDialConn(conn net.Conn) net.Conn {
	if pcw, ok := conn.(*internet.PacketConnWrapper); ok && pcw.PacketConn != nil {
		pcw.PacketConn = wrapResilientPacketConn(pcw.PacketConn)
	}
	return conn
}

func isTransientUDPWriteError(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, net.ErrClosed) || errors.Is(err, os.ErrClosed) || errors.Is(err, os.ErrDeadlineExceeded) {
		return false
	}
	return isPlatformTransientUDPWriteError(err)
}
