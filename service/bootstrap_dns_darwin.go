//go:build darwin

package main

import (
	"net"
	"strings"

	"golang.org/x/sys/unix"
)

func bindBootstrapSocket(fd uintptr, network, _ string, iface *net.Interface) error {
	if iface == nil || iface.Index <= 0 {
		return nil
	}
	// On Darwin/XNU, IP_BOUND_IF vs IPV6_BOUND_IF must match the socket's address family
	// (AF_INET vs AF_INET6), not the target address string: a dual-stack AF_INET6 socket
	// passed to Control with network="udp6" and address="0.0.0.0:0" rejects IPPROTO_IP
	// with EINVAL and requires IPV6_BOUND_IF.
	if strings.HasSuffix(network, "6") {
		return unix.SetsockoptInt(int(fd), unix.IPPROTO_IPV6, unix.IPV6_BOUND_IF, iface.Index)
	}
	return unix.SetsockoptInt(int(fd), unix.IPPROTO_IP, unix.IP_BOUND_IF, iface.Index)
}
