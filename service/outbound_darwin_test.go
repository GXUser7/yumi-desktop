//go:build darwin

package main

import (
	"errors"
	"net"
	"testing"

	"golang.org/x/net/route"
	"golang.org/x/sys/unix"
)

func TestChooseDarwinOutboundRoute(t *testing.T) {
	ifaces := map[int]*net.Interface{
		1:  {Index: 1, Name: "lo0", Flags: net.FlagUp | net.FlagLoopback},
		2:  {Index: 2, Name: "utun69", Flags: net.FlagUp},
		3:  {Index: 3, Name: "en0", Flags: net.FlagUp},
		4:  {Index: 4, Name: "en1", Flags: net.FlagUp},
		5:  {Index: 5, Name: "en2", Flags: 0},
		6:  {Index: 6, Name: "utun3", Flags: net.FlagUp},
		7:  {Index: 7, Name: "awdl0", Flags: net.FlagUp},
		8:  {Index: 8, Name: "llw0", Flags: net.FlagUp},
		9:  {Index: 9, Name: "utun75", Flags: net.FlagUp},
		10: {Index: 10, Name: "ipsec0", Flags: net.FlagUp},
	}
	lookup := func(idx int) (*net.Interface, error) {
		iface, ok := ifaces[idx]
		if !ok {
			return nil, errors.New("missing")
		}
		return iface, nil
	}

	messages := []route.Message{
		// Not RTF_UP -> skipped
		&route.RouteMessage{
			Flags: unix.RTF_GATEWAY,
			Index: 3,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{192, 168, 1, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		// Missing RTF_GATEWAY -> skipped
		&route.RouteMessage{
			Flags: unix.RTF_UP,
			Index: 4,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.LinkAddr{Index: 4},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		// Interface-scoped default route (RTF_IFSCOPE) on secondary NIC -> skipped
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY | unix.RTF_IFSCOPE,
			Index: 4,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{192, 168, 2, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		// Blackhole / Reject default route -> skipped
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY | unix.RTF_BLACKHOLE,
			Index: 4,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{192, 168, 2, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY | unix.RTF_REJECT,
			Index: 4,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{192, 168, 2, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		// Non-zero netmask (0.0.0.0/8) -> skipped
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY,
			Index: 4,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{192, 168, 1, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{255, 0, 0, 0}},
			},
		},
		// Own tunnel interface (utun69 and utun75) and foreign utun/virtual interfaces -> skipped
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY,
			Index: 2,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{172, 31, 255, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY,
			Index: 9,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{172, 31, 255, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY,
			Index: 6,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{10, 0, 0, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY,
			Index: 7,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{169, 254, 1, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY,
			Index: 8,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{169, 254, 1, 2}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY,
			Index: 10,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{10, 1, 0, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
		// Valid global default route with Inet4Addr gateway and rm.Index -> selected!
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY,
			Index: 3,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.Inet4Addr{IP: [4]byte{192, 168, 1, 1}},
				unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
			},
		},
	}

	got, err := chooseDarwinOutboundRoute(messages, lookup)
	if err != nil || got != "en0" {
		t.Fatalf("got %q, %v; want en0", got, err)
	}

	// Fallback to LinkAddr.Index when rm.Index == 0 and RTAX_NETMASK omitted.
	linkFallback := []route.Message{
		&route.RouteMessage{
			Flags: unix.RTF_UP | unix.RTF_GATEWAY,
			Index: 0,
			Addrs: []route.Addr{
				unix.RTAX_DST:     &route.Inet4Addr{IP: [4]byte{0, 0, 0, 0}},
				unix.RTAX_GATEWAY: &route.LinkAddr{Index: 4},
			},
		},
	}
	got, err = chooseDarwinOutboundRoute(linkFallback, lookup)
	if err != nil || got != "en1" {
		t.Fatalf("LinkAddr fallback failed: got %q, %v", got, err)
	}

	// Only scoped/non-gateway/virtual routes -> error.
	onlyInvalid := messages[:len(messages)-1]
	if got, err := chooseDarwinOutboundRoute(onlyInvalid, lookup); err == nil {
		t.Fatalf("expected error when only scoped/virtual/non-gateway routes exist, got %q", got)
	}

	if _, err := chooseDarwinOutboundRoute(nil, lookup); err == nil {
		t.Fatal("expected error when no default route exists")
	}
}
