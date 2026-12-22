package tun

import "gvisor.dev/gvisor/pkg/tcpip/stack"

// Tun implements platform TUN device interaction for gVisor.
type Tun interface {
	Start() error
	Close() error
	Name() (string, error)
	Index() (int, error)
	newEndpoint() (stack.LinkEndpoint, error)
	setUpdater(u *InterfaceUpdater)
}
