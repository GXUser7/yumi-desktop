//go:build windows

package main

import (
	"encoding/binary"
	"net"
	"strings"
	"syscall"
	"unsafe"
)

const ipUnicastIf = 31

func bindBootstrapSocket(fd uintptr, network, address string, iface *net.Interface) error {
	if iface == nil || iface.Index <= 0 {
		return nil
	}
	// Do not trust `network` alone on Windows: Go's net.ListenPacket("udp", "0.0.0.0:0")
	// opens a dual-stack socket and invokes Control with network="udp6" for an IPv4 address.
	// Setting IPV6_UNICAST_IF on an IPv4 target fails with WSAEINVAL.
	isIPv4 := strings.Contains(address, ".")
	if !isIPv4 && strings.HasSuffix(network, "6") {
		return syscall.SetsockoptInt(syscall.Handle(fd), syscall.IPPROTO_IPV6, ipUnicastIf, iface.Index)
	}
	var raw [4]byte
	binary.BigEndian.PutUint32(raw[:], uint32(iface.Index))
	idx := *(*uint32)(unsafe.Pointer(&raw[0]))
	return syscall.SetsockoptInt(syscall.Handle(fd), syscall.IPPROTO_IP, ipUnicastIf, int(idx))
}
