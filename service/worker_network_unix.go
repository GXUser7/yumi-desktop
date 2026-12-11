//go:build unix

package main

import (
	"net"
	"runtime"
)

func systemDNSManager() dnsManager {
	m := dnsManager{
		directory:       systemStateDirectory(),
		resolvPath:      "/etc/resolv.conf",
		run:             runSystemCommand,
		interfaceExists: func(name string) bool { _, err := net.InterfaceByName(name); return err == nil },
	}
	if runtime.GOOS == "darwin" {
		m.flush = func() { flushMacDNSCache(runSystemCommand) }
	}
	return m
}

func flushSystemDNSCache() {
	if runtime.GOOS == "darwin" {
		flushMacDNSCache(runSystemCommand)
	}
}

func restoreWorkerNetwork() {
	if err := systemDNSManager().restore(); err != nil {
		journalLine("system DNS restore: " + detailOf(err))
	}
}
