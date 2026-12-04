//go:build unix

package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"net"
	"os"
	"time"

	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/stats"
	"github.com/xtls/xray-core/infra/conf/serial"
	_ "github.com/xtls/xray-core/main/distro/all"

	// Two handlers the distro bundle does not register, and the reason the tunnel could never
	// start. See the Windows worker for the full post-mortem: the config loads without complaint,
	// core.New succeeds, and only Start() fails.
	_ "github.com/xtls/xray-core/proxy/hysteria"
	_ "github.com/xtls/xray-core/proxy/tun"
)

/*
The unix worker. Everything around the core is the same program as on Windows — the config frame
on stdin, the status frames on stdout, the live outbound for hot switches, the direct-forward
fake for VPN-off. What differs is the adapter: the core creates its own device (a named tun on
Linux, a numbered utun on macOS) and manages its addresses and routes itself, so there is nothing
here to open, flush or report by LUID — only the interface to find, so the kill switch can name
it, and the system's resolver to point into the tunnel, which Windows does through the adapter's
own DNS setting and unix does not have.
*/
func worker() {
	input := bufio.NewReaderSize(os.Stdin, maxFrame+1)
	line, err := input.ReadBytes('\n')
	if err != nil || len(line) > maxFrame {
		return
	}
	var initial struct {
		Config    json.RawMessage `json:"config"`
		Group     *OutboundGroup  `json:"group"`
		Status    Status          `json:"status"`
		BlockIPv6 bool            `json:"blockIpv6"`
		BypassLAN bool            `json:"bypassLan"`
	}
	if json.Unmarshal(line, &initial) != nil {
		return
	}
	encoder := json.NewEncoder(os.Stdout)
	fail := func(code string, cause error) {
		initial.Status.State = "failed"
		initial.Status.Error = code
		initial.Status.Detail = detailOf(cause)
		_ = encoder.Encode(initial.Status)
	}
	config, err := serial.LoadJSONConfig(bytes.NewReader(initial.Config))
	if err != nil {
		fail("invalid_configuration", err)
		return
	}
	if err = rewriteGrpcOutbounds(config); err != nil {
		fail("core_initialization_failed", err)
		return
	}
	if err = installLiveFeatures(config); err != nil {
		fail("core_initialization_failed", err)
		return
	}
	instance, err := core.New(config)
	if err != nil {
		fail("core_initialization_failed", err)
		return
	}
	lr, ld := extractLiveFeatures(instance)
	live, err := installLiveOutbound(instance, initial.Group)
	if err != nil {
		_ = instance.Close()
		fail("core_initialization_failed", err)
		return
	}
	defer instance.Close()
	if err = instance.Start(); err != nil {
		fail("tunnel_start_failed", err)
		return
	}
	initial.Status.State = "connected"
	initial.Status.ConnectedAt = time.Now().UnixMilli()
	// The device the core just made, for the supervisor's kill switch to let through. It exists
	// the moment Start() returns on Linux; on macOS the utun appears with the socket still open,
	// so a short wait costs nothing and covers an answer that has not landed yet.
	if tun, err := findTunInterface(); err == nil {
		initial.Status.TunName = tun
		// The system resolver, into the tunnel: the core's tun stack answers 172.31.255.2 on
		// every platform, but only Windows hears about it through the adapter itself. Best
		// effort — a resolver we cannot point keeps the machine's own, which resolves around
		// the tunnel rather than through it, and everything else still works.
		if err := applySystemDNS(); err != nil {
			fail("dns_configuration_failed", err)
			return
		}
		defer restoreWorkerNetwork()
	} else {
		fail("tunnel_start_failed", errors.New("tunnel interface did not appear"))
		return
	}
	manager, _ := instance.GetFeature(stats.ManagerType()).(stats.Manager)
	updates := make(chan workerControl)
	go func() {
		defer close(updates)
		scanner := bufio.NewScanner(input)
		scanner.Buffer(make([]byte, 4096), maxFrame)
		for scanner.Scan() {
			var next workerControl
			if json.Unmarshal(scanner.Bytes(), &next) == nil {
				updates <- next
			}
		}
	}()
	var baseUp, baseDown int64
	counter := func(name string) int64 {
		if manager != nil {
			if c := manager.GetCounter("outbound>>>proxy-node>>>traffic>>>" + name); c != nil {
				return c.Value()
			}
		}
		return 0
	}
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	dnsProtected := true
	for {
		if initial.Status.State == "connected" {
			initial.Status.Upload = counter("uplink") - baseUp
			initial.Status.Download = counter("downlink") - baseDown
		}
		initial.Status = live.groupStatus(initial.Status)
		if encoder.Encode(initial.Status) != nil {
			return
		}
		if initial.Status.State == "connected" && initial.Status.Error != "" {
			initial.Status.Error = ""
			initial.Status.Detail = ""
		}
		select {
		case next, ok := <-updates:
			if !ok {
				return
			}
			wasProtected := dnsProtected
			if !next.Disconnect && !dnsProtected {
				if err := applySystemDNS(); err != nil {
					initial.Status.Error = "dns_configuration_failed"
					initial.Status.Detail = detailOf(err)
					initial.Status.AckSeq = next.Seq
					continue
				}
				dnsProtected = true
			}
			err := applyWorkerControl(instance, live, lr, ld, next)
			if err != nil {
				if !wasProtected && dnsProtected {
					restoreWorkerNetwork()
					dnsProtected = false
				}
				initial.Status.Error = "hot_swap_failed"
				initial.Status.Detail = detailOf(err)
				initial.Status.AckSeq = next.Seq
				continue
			}
			if next.Disconnect {
				if dnsProtected {
					restoreWorkerNetwork()
					dnsProtected = false
				}
				initial.Status = Status{Version: 1, State: "disconnected", ProbePort: initial.Status.ProbePort, ProbeUser: initial.Status.ProbeUser, ProbePassword: initial.Status.ProbePassword, TunName: initial.Status.TunName, AckSeq: next.Seq}
			} else {
				wasConnected := initial.Status.State == "connected"
				initial.Status = liveConnectedStatus(initial.Status, next.Status, time.Now().UnixMilli())
				initial.Status.AckSeq = next.Seq
				if !wasConnected {
					baseUp = counter("uplink")
					baseDown = counter("downlink")
				}
			}
		case <-ticker.C:
		}
	}
}

// The interface the core's tun inbound was configured to create; see tunAdapterName for why the
// name is spelled differently per platform.
func findTunInterface() (string, error) {
	want := tunAdapterName()
	for attempt := 0; attempt < 20; attempt++ {
		if iface, err := net.InterfaceByName(want); err == nil && iface.Flags&net.FlagUp != 0 {
			return iface.Name, nil
		}
		time.Sleep(100 * time.Millisecond)
	}
	return "", errors.New("tunnel interface did not appear")
}
