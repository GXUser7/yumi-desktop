//go:build windows

package main

import "golang.org/x/sys/windows"

func platformTransientUDPWriteErrors() []error {
	return []error{
		windows.WSAENOBUFS,
		windows.WSAEHOSTUNREACH,
		windows.WSAENETUNREACH,
		windows.WSAEACCES,
		windows.WSAEMSGSIZE,
		windows.WSAEWOULDBLOCK,
	}
}

func platformFatalUDPWriteError() error {
	return windows.WSAENOTSOCK
}
