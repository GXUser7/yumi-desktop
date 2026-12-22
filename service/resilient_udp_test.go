package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net"
	"os"
	"syscall"
	"testing"
	"time"

	yumitun "github.com/GXUser7/yumi-desktop/service/tun"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/core"
	finbound "github.com/xtls/xray-core/features/inbound"
	"github.com/xtls/xray-core/infra/conf/serial"
	"github.com/xtls/xray-core/proxy"
	"github.com/xtls/xray-core/transport/internet"
)

type mockPacketConn struct {
	writeErr  error
	writes    int
	rcvBufSet int
	sndBufSet int
}

func (m *mockPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	return 0, nil, net.ErrClosed
}

func (m *mockPacketConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	m.writes++
	if m.writeErr != nil {
		return 0, m.writeErr
	}
	return len(p), nil
}

func (m *mockPacketConn) Close() error                       { return nil }
func (m *mockPacketConn) LocalAddr() net.Addr                { return &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 12345} }
func (m *mockPacketConn) SetDeadline(t time.Time) error      { return nil }
func (m *mockPacketConn) SetReadDeadline(t time.Time) error  { return nil }
func (m *mockPacketConn) SetWriteDeadline(t time.Time) error { return nil }
func (m *mockPacketConn) SetReadBuffer(bytes int) error      { m.rcvBufSet = bytes; return nil }
func (m *mockPacketConn) SetWriteBuffer(bytes int) error     { m.sndBufSet = bytes; return nil }

func TestResilientPacketConnAbsorbsTransientWriteToErrorsAndPropagatesClosed(t *testing.T) {
	mock := &mockPacketConn{}
	wrapped := wrapResilientPacketConn(mock)
	if mock.rcvBufSet != udpSocketBufferBytes || mock.sndBufSet != udpSocketBufferBytes {
		t.Fatalf("expected UDP socket buffers tuned to %d, got rcv=%d snd=%d",
			udpSocketBufferBytes, mock.rcvBufSet, mock.sndBufSet)
	}

	dst := &net.UDPAddr{IP: net.IPv4(198, 51, 100, 1), Port: 27015}
	payload := []byte("valve-sdr-frame")

	for _, te := range platformTransientUDPWriteErrors() {
		mock.writeErr = &net.OpError{
			Op:   "write",
			Net:  "udp",
			Addr: dst,
			Err:  &os.SyscallError{Syscall: "sendto", Err: te},
		}
		n, err := wrapped.WriteTo(payload, dst)
		if err != nil || n != len(payload) {
			t.Fatalf("expected transient error %v to be absorbed, got n=%d err=%v", te, n, err)
		}
	}

	// Non-transient teardown/deadline errors MUST propagate cleanly.
	fatalErrs := []error{
		net.ErrClosed,
		os.ErrClosed,
		os.ErrDeadlineExceeded,
		&net.OpError{Op: "write", Net: "udp", Err: net.ErrClosed},
		&net.OpError{Op: "write", Net: "udp", Err: &os.SyscallError{Syscall: "sendto", Err: platformFatalUDPWriteError()}},
	}
	for _, fe := range fatalErrs {
		mock.writeErr = fe
		if _, err := wrapped.WriteTo(payload, dst); err == nil {
			t.Fatalf("expected fatal error %v to propagate, got nil", fe)
		} else if errors.Is(fe, net.ErrClosed) && !errors.Is(err, net.ErrClosed) {
			t.Fatalf("expected wrapped net.ErrClosed, got %v", err)
		}
	}

	// Subsequent healthy write still succeeds.
	mock.writeErr = nil
	if n, err := wrapped.WriteTo(payload, dst); err != nil || n != len(payload) {
		t.Fatalf("healthy WriteTo failed: n=%d err=%v", n, err)
	}
}

func TestSystemDialerWrapsNonProbeUDPWithResilientUDPConn(t *testing.T) {
	dialer := &yumiDesktopSystemDialer{base: &internet.DefaultSystemDialer{}}
	conn, err := dialer.Dial(
		context.Background(),
		nil,
		xnet.UDPDestination(xnet.ParseAddress("127.0.0.1"), xnet.Port(9)),
		nil,
	)
	if err != nil {
		t.Fatalf("non-probe UDP Dial failed: %v", err)
	}
	defer conn.Close()

	pcw, ok := conn.(*internet.PacketConnWrapper)
	if !ok {
		t.Fatalf("expected *internet.PacketConnWrapper, got %T", conn)
	}
	ruc, ok := pcw.PacketConn.(*resilientUDPConn)
	if !ok {
		t.Fatalf("expected *resilientUDPConn inside PacketConnWrapper, got %T", pcw.PacketConn)
	}

	// Verify OOB / quic-go capabilities remain intact.
	type oobCapable interface {
		net.PacketConn
		SyscallConn() (syscall.RawConn, error)
		SetReadBuffer(int) error
		SetWriteBuffer(int) error
		ReadMsgUDP(b, oob []byte) (int, int, int, *net.UDPAddr, error)
		WriteMsgUDP(b, oob []byte, addr *net.UDPAddr) (int, int, error)
	}
	var _ oobCapable = ruc
	if _, err := ruc.SyscallConn(); err != nil {
		t.Fatalf("SyscallConn() failed on resilientUDPConn: %v", err)
	}
}

func TestInstallLiveFeaturesRewritesTunInboundToPatchedHandler(t *testing.T) {
	doc := obj{
		"log": obj{"loglevel": "none"},
		"inbounds": []obj{
			{
				"tag":      "tun-in",
				"protocol": "tun",
				"settings": obj{
					"name": "yumi-test-tun",
					"desc": "Yumi Test",
					"mtu":  1500,
				},
			},
		},
		"outbounds": []obj{
			{"tag": "direct", "protocol": "freedom"},
		},
	}
	raw, err := json.Marshal(doc)
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := serial.LoadJSONConfig(bytes.NewReader(raw))
	if err != nil {
		t.Fatal(err)
	}
	if err := installLiveFeatures(cfg); err != nil {
		t.Fatalf("installLiveFeatures failed: %v", err)
	}
	instance, err := core.New(cfg)
	if err != nil {
		t.Fatalf("core.New with patched TUN inbound failed: %v", err)
	}
	defer instance.Close()

	im := instance.GetFeature(finbound.ManagerType()).(finbound.Manager)
	h, err := im.GetHandler(context.Background(), "tun-in")
	if err != nil {
		t.Fatalf("GetHandler(tun-in) failed: %v", err)
	}
	getter, ok := h.(proxy.GetInbound)
	if !ok {
		t.Fatalf("expected proxy.GetInbound, got %T", h)
	}
	if _, ok := getter.GetInbound().(*yumitun.Handler); !ok {
		t.Fatalf("expected patched *yumitun.Handler, got %T", getter.GetInbound())
	}
}
