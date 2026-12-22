package tun

import "time"

// Stack bridges raw L3 TUN packets with transport streams/datagrams.
type Stack interface {
	Start() error
	Close() error
}

// StackOptions configures a Stack implementation.
type StackOptions struct {
	Tun         Tun
	IdleTimeout time.Duration
}
