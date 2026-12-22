package tun

import (
	go_errors "errors"
	"io"
	stdnet "net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/xtls/xray-core/common/buf"
	"github.com/xtls/xray-core/common/net"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

func TestUDPFullConeSurvivesTransientWriteError(t *testing.T) {
	var writes atomic.Int32
	var delivered [][]byte
	var mu sync.Mutex
	var failNext atomic.Bool
	var closedMode atomic.Bool

	started := make(chan net.Conn, 1)
	h := newUdpConnectionHandler(
		func(conn net.Conn, dest net.Destination) {
			started <- conn
		},
		func(data []byte, src net.Destination, dst net.Destination) error {
			writes.Add(1)
			if closedMode.Load() {
				return errTunClosed
			}
			if failNext.Swap(false) {
				return go_errors.New("transient ring overflow")
			}
			mu.Lock()
			delivered = append(delivered, append([]byte(nil), data...))
			mu.Unlock()
			return nil
		},
	)

	src := net.UDPDestination(net.ParseAddress("172.31.255.1"), 54321)
	dst := net.UDPDestination(net.ParseAddress("198.51.100.10"), 27015)

	h.HandlePacket(src, dst, []byte("hello"))
	var raw net.Conn
	select {
	case raw = <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for UDP handler")
	}
	defer raw.Close()

	uconn := raw.(*udpConn)

	// First packet hits a transient error; second packet in the same MultiBuffer must still
	// be delivered and WriteMultiBuffer must return nil so the session stays alive.
	failNext.Store(true)
	b1 := buf.New()
	_, _ = b1.Write([]byte("pkt-1-drop"))
	b2 := buf.New()
	_, _ = b2.Write([]byte("pkt-2-keep"))
	if err := uconn.WriteMultiBuffer(buf.MultiBuffer{b1, b2}); err != nil {
		t.Fatalf("expected transient write error to be absorbed, got: %v", err)
	}
	if uconn.closed.Load() {
		t.Fatal("udpConn was unexpectedly closed after transient write error")
	}
	mu.Lock()
	if len(delivered) != 1 || string(delivered[0]) != "pkt-2-keep" {
		mu.Unlock()
		t.Fatalf("unexpected delivered payloads: %q", delivered)
	}
	mu.Unlock()

	// Write() also absorbs transient errors without closing.
	failNext.Store(true)
	if n, err := uconn.Write([]byte("pkt-3-drop")); err != nil || n != len("pkt-3-drop") {
		t.Fatalf("expected Write to absorb transient error, got n=%d err=%v", n, err)
	}

	// Permanent TUN close must propagate so teardown exits promptly.
	closedMode.Store(true)
	b3 := buf.New()
	_, _ = b3.Write([]byte("pkt-4-closed"))
	if err := uconn.WriteMultiBuffer(buf.MultiBuffer{b3}); !go_errors.Is(err, errTunClosed) {
		t.Fatalf("expected errTunClosed to propagate from WriteMultiBuffer, got: %v", err)
	}
	if _, err := uconn.Write([]byte("pkt-5-closed")); !go_errors.Is(err, errTunClosed) {
		t.Fatalf("expected errTunClosed to propagate from Write, got: %v", err)
	}
}

func TestDNSPort53IsolatedFromFullConeUDP(t *testing.T) {
	type dispatchedFlow struct {
		conn *udpConn
		dest net.Destination
	}
	flows := make(chan dispatchedFlow, 4)

	h := newUdpConnectionHandler(
		func(conn net.Conn, dest net.Destination) {
			flows <- dispatchedFlow{conn: conn.(*udpConn), dest: dest}
		},
		func(data []byte, src net.Destination, dst net.Destination) error {
			return nil
		},
	)

	sharedSrc := net.UDPDestination(net.ParseAddress("172.31.255.1"), 55123)
	dnsDst := net.UDPDestination(net.ParseAddress("172.31.255.2"), 53)
	gameDst1 := net.UDPDestination(net.ParseAddress("198.51.100.20"), 27015)
	gameDst2 := net.UDPDestination(net.ParseAddress("198.51.100.21"), 27016)

	// 1. Send two DNS queries on sharedSrc -> dnsDst; both must reuse the single DNS flow.
	h.HandlePacket(sharedSrc, dnsDst, []byte("dns-q1"))
	h.HandlePacket(sharedSrc, dnsDst, []byte("dns-q2"))

	var dnsFlow dispatchedFlow
	select {
	case dnsFlow = <-flows:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for DNS flow")
	}
	if dnsFlow.dest.Port != 53 {
		t.Fatalf("expected DNS flow dst port 53, got %v", dnsFlow.dest)
	}

	// 2. While the DNS flow is STILL OPEN (simulating stale dns-out), a game UDP packet
	// reuses the exact same ephemeral source port 55123 -> must create a separate FullCone flow.
	h.HandlePacket(sharedSrc, gameDst1, []byte("sdr-pkt-1"))
	h.HandlePacket(sharedSrc, gameDst2, []byte("sdr-pkt-2"))

	var gameFlow dispatchedFlow
	select {
	case gameFlow = <-flows:
	case <-time.After(2 * time.Second):
		t.Fatal("game UDP packet was hijacked by open DNS flow instead of spawning its own FullCone flow")
	}
	if gameFlow.conn == dnsFlow.conn {
		t.Fatal("game flow reused DNS udpConn")
	}
	if gameFlow.dest != gameDst1 {
		t.Fatalf("expected game flow dest %v, got %v", gameDst1, gameFlow.dest)
	}

	// Verify no third flow was created (gameDst2 reused gameFlow via FullCone NAT).
	select {
	case extra := <-flows:
		t.Fatalf("unexpected extra flow created for %v", extra.dest)
	case <-time.After(50 * time.Millisecond):
	}

	// Verify packets landed in their respective flows intact.
	mbDNS1, err := dnsFlow.conn.ReadMultiBuffer()
	if err != nil || string(mbDNS1[0].Bytes()) != "dns-q1" {
		t.Fatalf("unexpected DNS pkt 1: err=%v", err)
	}
	buf.ReleaseMulti(mbDNS1)
	mbDNS2, err := dnsFlow.conn.ReadMultiBuffer()
	if err != nil || string(mbDNS2[0].Bytes()) != "dns-q2" {
		t.Fatalf("unexpected DNS pkt 2: err=%v", err)
	}
	buf.ReleaseMulti(mbDNS2)

	mbGame1, err := gameFlow.conn.ReadMultiBuffer()
	if err != nil || string(mbGame1[0].Bytes()) != "sdr-pkt-1" || *mbGame1[0].UDP != gameDst1 {
		t.Fatalf("unexpected game pkt 1: err=%v", err)
	}
	buf.ReleaseMulti(mbGame1)
	mbGame2, err := gameFlow.conn.ReadMultiBuffer()
	if err != nil || string(mbGame2[0].Bytes()) != "sdr-pkt-2" || *mbGame2[0].UDP != gameDst2 {
		t.Fatalf("unexpected game pkt 2: err=%v", err)
	}
	buf.ReleaseMulti(mbGame2)

	// Closing the DNS flow must NOT close or remove the live game flow.
	_ = dnsFlow.conn.Close()
	h.HandlePacket(sharedSrc, gameDst1, []byte("sdr-pkt-3"))
	mbGame3, err := gameFlow.conn.ReadMultiBuffer()
	if err != nil || string(mbGame3[0].Bytes()) != "sdr-pkt-3" {
		t.Fatalf("closing DNS flow broke live game flow: err=%v", err)
	}
	buf.ReleaseMulti(mbGame3)

	_ = gameFlow.conn.Close()
	if _, err := gameFlow.conn.ReadMultiBuffer(); err != io.EOF {
		t.Fatalf("expected EOF after closing game flow, got %v", err)
	}
}

func TestInterfaceUpdaterPreservesValidInterfaceAcrossTransientMisses(t *testing.T) {
	var step atomic.Int32
	eth := &stdnet.Interface{Index: 12, Name: "Ethernet"}
	wifi := &stdnet.Interface{Index: 15, Name: "Wi-Fi"}

	u := &InterfaceUpdater{
		tunIndex:  9,
		fixedName: "Ethernet",
		finder: func(tunIndex int, fixedName string) (*stdnet.Interface, error) {
			switch step.Load() {
			case 0:
				return eth, nil
			case 1:
				return nil, go_errors.New("transient interface enumeration error")
			case 2:
				return nil, nil
			default:
				return wifi, nil
			}
		},
	}

	u.Update()
	got := u.Get()
	if got == nil || got.Index != 12 || got.Name != "Ethernet" {
		t.Fatalf("initial Update got %+v, want Ethernet/12", got)
	}

	// Transient error must NOT clear the cached interface.
	step.Store(1)
	u.Update()
	got = u.Get()
	if got == nil || got.Index != 12 || got.Name != "Ethernet" {
		t.Fatalf("transient error cleared cached interface: got %+v", got)
	}

	// Transient nil miss must NOT clear the cached interface.
	step.Store(2)
	u.Update()
	got = u.Get()
	if got == nil || got.Index != 12 || got.Name != "Ethernet" {
		t.Fatalf("transient nil miss cleared cached interface: got %+v", got)
	}

	// Valid replacement updates atomically and safely under concurrent reads.
	var wg sync.WaitGroup
	stop := make(chan struct{})
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				select {
				case <-stop:
					return
				default:
					if cur := u.Get(); cur == nil {
						t.Errorf("concurrent Get() observed nil interface")
						return
					}
				}
			}
		}()
	}
	step.Store(3)
	u.Update()
	close(stop)
	wg.Wait()

	got = u.Get()
	if got == nil || got.Index != 15 || got.Name != "Wi-Fi" {
		t.Fatalf("expected updated interface Wi-Fi/15, got %+v", got)
	}
}

type fakeDevice struct {
	writeErr tcpip.Error
}

func (f *fakeDevice) WritePacket(_ *stack.PacketBuffer) tcpip.Error {
	return f.writeErr
}

func (f *fakeDevice) ReadPacket() (byte, *stack.PacketBuffer, error) {
	return 0, nil, ErrQueueEmpty
}

func (f *fakeDevice) Wait() {}

func TestLinkEndpointWritePacketsPreservesErrClosedForSend(t *testing.T) {
	ep := &LinkEndpoint{
		deviceMTU: 1500,
		device:    &fakeDevice{writeErr: &tcpip.ErrClosedForSend{}},
	}
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData([]byte{0x45, 0x00, 0x00, 0x14}),
	})
	defer pkt.DecRef()

	var list stack.PacketBufferList
	list.PushBack(pkt)
	_, err := ep.WritePackets(list)
	if _, ok := err.(*tcpip.ErrClosedForSend); !ok {
		t.Fatalf("expected *tcpip.ErrClosedForSend, got %T (%v)", err, err)
	}
}

func TestPacketBufferPayloadExtractionReleasesWithoutLeak(t *testing.T) {
	released := false
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData([]byte("game-udp-payload")),
		OnRelease: func() {
			released = true
		},
	})
	data := pkt.Data().AsRange().ToSlice()
	if string(data) != "game-udp-payload" {
		t.Fatalf("got payload %q, want %q", data, "game-udp-payload")
	}
	pkt.DecRef()
	if !released {
		t.Fatal("PacketBuffer OnRelease did not fire after single DecRef")
	}
}
