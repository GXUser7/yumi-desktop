//go:build windows

package main

import (
	"errors"

	"golang.org/x/sys/windows"
)

func isPlatformTransientUDPWriteError(err error) bool {
	return errors.Is(err, windows.WSAENOBUFS) ||
		errors.Is(err, windows.WSAEHOSTUNREACH) ||
		errors.Is(err, windows.WSAENETUNREACH) ||
		errors.Is(err, windows.WSAEACCES) ||
		errors.Is(err, windows.WSAEMSGSIZE) ||
		errors.Is(err, windows.WSAEWOULDBLOCK)
}
