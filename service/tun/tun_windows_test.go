//go:build windows

package tun

import (
	stdnet "net"
	"testing"

	"golang.org/x/sys/windows"
	"golang.zx2c4.com/wireguard/windows/tunnel/winipcfg"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

func TestWriteWintunPacketDropsBufferOverflowWithoutError(t *testing.T) {
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData([]byte("udp-reply-frame")),
	})
	defer pkt.DecRef()

	// ERROR_BUFFER_OVERFLOW (ring transiently full) must drop silently (return nil) so
	// active UDP sessions are not torn down.
	sendCalled := false
	err := writeWintunPacket(
		func(size int) ([]byte, error) { return nil, windows.ERROR_BUFFER_OVERFLOW },
		func([]byte) { sendCalled = true },
		pkt,
	)
	if err != nil {
		t.Fatalf("expected nil on ERROR_BUFFER_OVERFLOW, got %T (%v)", err, err)
	}
	if sendCalled {
		t.Fatal("send must not be called when AllocateSendPacket fails")
	}

	// ERROR_HANDLE_EOF (session ended) must map to ErrClosedForSend.
	err = writeWintunPacket(
		func(size int) ([]byte, error) { return nil, windows.ERROR_HANDLE_EOF },
		func([]byte) { sendCalled = true },
		pkt,
	)
	if _, ok := err.(*tcpip.ErrClosedForSend); !ok {
		t.Fatalf("expected *tcpip.ErrClosedForSend on ERROR_HANDLE_EOF, got %T (%v)", err, err)
	}

	// Normal write copies bytes and invokes send.
	var sent []byte
	err = writeWintunPacket(
		func(size int) ([]byte, error) { return make([]byte, size), nil },
		func(b []byte) { sent = append([]byte(nil), b...) },
		pkt,
	)
	if err != nil {
		t.Fatalf("normal writeWintunPacket failed: %v", err)
	}
	if string(sent) != "udp-reply-frame" {
		t.Fatalf("sent=%q want %q", sent, "udp-reply-frame")
	}
}

func TestShouldUpdateOnInterfaceChangeFiltersSelfAndUnrelatedParamChanges(t *testing.T) {
	const tunLUID = winipcfg.LUID(100)
	u := &InterfaceUpdater{tunIndex: 9, fixedName: "Ethernet"}
	u.iface.Store(&stdnet.Interface{Index: 12, Name: "Ethernet"})

	if shouldUpdateOnInterfaceChange(tunLUID, u, winipcfg.MibParameterNotification, &winipcfg.MibIPInterfaceRow{InterfaceLUID: tunLUID, InterfaceIndex: 9}) {
		t.Fatal("expected self TUN interface notification to be ignored")
	}
	if shouldUpdateOnInterfaceChange(tunLUID, u, winipcfg.MibParameterNotification, &winipcfg.MibIPInterfaceRow{InterfaceLUID: 200, InterfaceIndex: 4}) {
		t.Fatal("expected unrelated MibParameterNotification to be ignored when fixed interface is already bound")
	}
	if !shouldUpdateOnInterfaceChange(tunLUID, u, winipcfg.MibParameterNotification, &winipcfg.MibIPInterfaceRow{InterfaceLUID: 300, InterfaceIndex: 12}) {
		t.Fatal("expected matching bound interface parameter notification to trigger update")
	}
	if !shouldUpdateOnInterfaceChange(tunLUID, u, winipcfg.MibAddInstance, &winipcfg.MibIPInterfaceRow{InterfaceLUID: 200, InterfaceIndex: 4}) {
		t.Fatal("expected MibAddInstance notification to trigger update")
	}
}
