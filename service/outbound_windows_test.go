//go:build windows

package main

import (
	"testing"

	"golang.zx2c4.com/wireguard/windows/tunnel/winipcfg"
)

func TestChooseOutboundRoute(t *testing.T) {
	tests := []struct {
		name   string
		routes []outboundRoute
		want   string
	}{
		{
			"localized wifi beats Radmin",
			[]outboundRoute{
				{name: "Radmin VPN", description: "Famatech Radmin VPN Ethernet Adapter", ifType: winipcfg.IfTypeEthernetCSMACD, index: 5, routeMetric: 9256, interfaceMetric: 1},
				{name: "Беспроводная сеть", description: "Intel(R) Wi-Fi 6 AX200", ifType: winipcfg.IfTypeIEEE80211, index: 17, routeMetric: 0, interfaceMetric: 50},
			},
			"Беспроводная сеть",
		},
		{
			"interface metric is included",
			[]outboundRoute{
				{name: "Ethernet", description: "Realtek PCIe GbE Family Controller", ifType: winipcfg.IfTypeEthernetCSMACD, index: 10, routeMetric: 5, interfaceMetric: 100},
				{name: "Wi-Fi", description: "Intel Wi-Fi", ifType: winipcfg.IfTypeIEEE80211, index: 17, routeMetric: 20, interfaceMetric: 10},
			},
			"Wi-Fi",
		},
		{
			"ignore own tunnel",
			[]outboundRoute{
				{name: "Yumi", description: "Yumi VPN Tunnel", ifType: winipcfg.IfTypePropVirtual, index: 58, routeMetric: 0, interfaceMetric: 0},
				{name: "Yumi-abcd1234", description: "Wintun Userspace Tunnel", ifType: winipcfg.IfTypePropVirtual, index: 59, routeMetric: 0, interfaceMetric: 0},
				{name: "Беспроводная сеть", description: "Intel Wi-Fi", ifType: winipcfg.IfTypeIEEE80211, index: 17, routeMetric: 0, interfaceMetric: 50},
			},
			"Беспроводная сеть",
		},
		{
			"ignore low-metric virtual VPN and TAP adapters",
			[]outboundRoute{
				{name: "Tailscale", description: "Tailscale Tunnel", ifType: winipcfg.IfTypePropVirtual, index: 2, routeMetric: 0, interfaceMetric: 5},
				{name: "outline-tap0", description: "TAP-Windows Adapter V9", ifType: winipcfg.IfTypeEthernetCSMACD, index: 3, routeMetric: 0, interfaceMetric: 10},
				{name: "Local Area Connection 2", description: "WireGuard Tunnel", ifType: winipcfg.IfTypeTunnel, index: 4, routeMetric: 0, interfaceMetric: 5},
				{name: "ZeroTier One", description: "ZeroTier Virtual Port", ifType: winipcfg.IfTypeEthernetCSMACD, index: 6, routeMetric: 0, interfaceMetric: 15},
				{name: "Ethernet", description: "Realtek PCIe GbE Family Controller", ifType: winipcfg.IfTypeEthernetCSMACD, index: 12, routeMetric: 0, interfaceMetric: 35},
			},
			"Ethernet",
		},
		{
			"allow PPPoE physical ISP dialup",
			[]outboundRoute{
				{name: "Broadband Connection", description: "WAN Miniport (PPPOE)", ifType: winipcfg.IfTypePPP, index: 21, routeMetric: 0, interfaceMetric: 25},
			},
			"Broadband Connection",
		},
		{
			"deterministic tie",
			[]outboundRoute{
				{name: "Wi-Fi", index: 17, routeMetric: 0, interfaceMetric: 50},
				{name: "Ethernet", index: 10, routeMetric: 0, interfaceMetric: 50},
			},
			"Ethernet",
		},
		{
			"metric does not overflow",
			[]outboundRoute{
				{name: "BadRouteMetric", index: 5, routeMetric: ^uint32(0), interfaceMetric: 10},
				{name: "BadIfaceMetric", index: 6, routeMetric: 100, interfaceMetric: ^uint32(0)},
				{name: "Wi-Fi", index: 17, routeMetric: 0, interfaceMetric: 50},
			},
			"Wi-Fi",
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			got, err := chooseOutboundRoute(test.routes)
			if err != nil || got != test.want {
				t.Fatalf("got %q, %v; want %q", got, err, test.want)
			}
		})
	}
	if _, err := chooseOutboundRoute(nil); err == nil {
		t.Fatal("no default route must fail before starting TUN")
	}

	// Boot-race regression: when Ethernet is not up yet and only Radmin VPN / virtual adapters /
	// dummy high-metric routes exist, chooseOutboundRoute must fail rather than binding to them.
	for _, rejected := range []struct {
		name   string
		routes []outboundRoute
	}{
		{
			"radmin only at boot",
			[]outboundRoute{{name: "Radmin VPN", description: "Famatech Radmin VPN Ethernet Adapter", ifType: winipcfg.IfTypeEthernetCSMACD, index: 4, routeMetric: 9256, interfaceMetric: 1}},
		},
		{
			"renamed high-metric dummy route",
			[]outboundRoute{{name: "CustomAdapter", description: "Some Virtual NIC", ifType: winipcfg.IfTypeEthernetCSMACD, index: 4, routeMetric: maxAutoOutboundRouteMetric, interfaceMetric: 1}},
		},
		{
			"tunnel ifType only",
			[]outboundRoute{{name: "wg0", description: "Custom Tunnel", ifType: winipcfg.IfTypeTunnel, index: 8, routeMetric: 0, interfaceMetric: 5}},
		},
		{
			"prop virtual ifType only",
			[]outboundRoute{{name: "CloudflareWARP", description: "Wintun Userspace Tunnel", ifType: winipcfg.IfTypePropVirtual, index: 9, routeMetric: 0, interfaceMetric: 5}},
		},
	} {
		t.Run(rejected.name, func(t *testing.T) {
			if got, err := chooseOutboundRoute(rejected.routes); err == nil {
				t.Fatalf("expected error for virtual/dummy-only routes, got %q", got)
			}
		})
	}
}

func TestConfigUsesResolvedOutboundInterface(t *testing.T) {
	document := buildConfig(fixture(), 19090, "user", "password", false, "Беспроводная сеть")
	settings := document["inbounds"].([]obj)[0]["settings"].(obj)
	if settings["autoOutboundsInterface"] != "Беспроводная сеть" {
		t.Fatal("resolved interface was replaced by auto")
	}
	parse(t, document)
}
