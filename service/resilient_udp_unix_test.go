//go:build !windows

package main

import "syscall"

func platformTransientUDPWriteErrors() []error {
	return []error{
		syscall.ENOBUFS,
		syscall.EHOSTUNREACH,
		syscall.ENETUNREACH,
		syscall.EACCES,
		syscall.EPERM,
		syscall.EMSGSIZE,
		syscall.EAGAIN,
		syscall.EWOULDBLOCK,
	}
}

func platformFatalUDPWriteError() error {
	return syscall.EBADF
}
