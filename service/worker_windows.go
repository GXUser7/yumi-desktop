//go:build windows

package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"os"
	"time"

	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/stats"
	"github.com/xtls/xray-core/infra/conf/serial"
	_ "github.com/xtls/xray-core/main/distro/all"

	// Two handlers the distro bundle does not register, and the reason the tunnel could never
	// start.
	//
	// `infra/conf` knows how to *parse* a tun inbound and a Hysteria outbound — it imports both
	// packages for their config types — but `main/distro/all` imports neither for its side
	// effects, so neither handler is in the registry. The failure that makes is thoroughly
	// misleading: the config loads without complaint, `core.New` succeeds, and it is only
	// `Start()` that fails, because the inbound manager builds its handlers there rather than at
	// construction. Every connection attempt came back as `tunnel_start_failed` with no adapter
	// ever created and nothing anywhere saying why.
	_ "github.com/xtls/xray-core/proxy/hysteria"
	_ "github.com/xtls/xray-core/proxy/tun"
	"golang.org/x/sys/windows"
	"golang.zx2c4.com/wintun"
	"golang.zx2c4.com/wireguard/windows/tunnel/winipcfg"
)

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
	// Activate probeCallState socket tracking and fail-fast cancellation inside workers too so
	// groupOutbound health probes abort promptly on hot-swap and disconnect even across
	// context.WithoutCancel boundaries (fragment/XHTTP/gRPC).
	installDesktopSystemDialer()
	// The worker owns only Yumi's adapter. It never rewrites physical-adapter DNS or default routes.
	defer cleanAdapter()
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
	dns := newTunnelDNSProtection(initial.BlockIPv6, initial.BypassLAN)
	// Lift WFP DNS/IPv6 protection and flush TUN routes BEFORE closing the Xray instance so a
	// slow outbound or Wintun teardown never leaves physical DNS blocked during disconnect.
	defer func() {
		dns.close()
		cleanAdapter()
		closeInstanceBounded(instance, 2*time.Second)
	}()
	if err = dns.enable(); err != nil {
		fail("dns_configuration_failed", err)
		return
	}
	if err = instance.Start(); err != nil {
		fail("tunnel_start_failed", err)
		return
	}
	initial.Status.State = "connected"
	initial.Status.ConnectedAt = time.Now().UnixMilli()
	// The adapter the core just made, for the supervisor's kill switch to let through. Opened
	// rather than created, so closing the handle leaves the adapter where it is.
	if adapter, err := wintun.OpenAdapter(tunAdapterName()); err == nil {
		initial.Status.TunLUID = adapter.LUID()
		_ = adapter.Close()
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
	for {
		if initial.Status.State == "connected" {
			initial.Status.Upload = counter("uplink") - baseUp
			initial.Status.Download = counter("downlink") - baseDown
		}
		initial.Status = live.groupStatus(initial.Status)
		if encoder.Encode(initial.Status) != nil {
			return
		}
		// Clear one-shot hot-swap error once delivered so subsequent 1Hz frames stay clean.
		if initial.Status.State == "connected" && initial.Status.Error != "" {
			initial.Status.Error = ""
			initial.Status.Detail = ""
		}
		select {
		case next, ok := <-updates:
			if !ok {
				return
			}
			wasProtected := initial.Status.State == "connected"
			if !next.Disconnect {
				dns.configure(next.BlockIPv6, next.BypassLAN)
				if err := dns.enable(); err != nil {
					initial.Status.Error = "dns_configuration_failed"
					initial.Status.Detail = detailOf(err)
					initial.Status.AckSeq = next.Seq
					continue
				}
			}
			err := applyWorkerControl(instance, live, lr, ld, next)
			if err != nil {
				if !wasProtected {
					dns.close()
				}
				initial.Status.Error = "hot_swap_failed"
				initial.Status.Detail = detailOf(err)
				initial.Status.AckSeq = next.Seq
				continue
			}
			if next.Disconnect {
				dns.close()
				initial.Status = Status{Version: 1, State: "disconnected", ProbePort: initial.Status.ProbePort, ProbeUser: initial.Status.ProbeUser, ProbePassword: initial.Status.ProbePassword, TunLUID: initial.Status.TunLUID, AckSeq: next.Seq}
			} else {
				if next.FlushDNS || next.UpdateDNS {
					dns.flushCache()
				}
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

func cleanAdapter() {
	adapter, err := wintun.OpenAdapter(tunAdapterName())
	if err != nil {
		return
	}
	defer adapter.Close()
	luid := winipcfg.LUID(adapter.LUID())
	_ = luid.FlushRoutes(windows.AF_INET)
	_ = luid.FlushRoutes(windows.AF_INET6)
	_ = luid.FlushDNS(windows.AF_INET)
	_ = luid.FlushDNS(windows.AF_INET6)
	_ = luid.FlushIPAddresses(windows.AF_INET)
	_ = luid.FlushIPAddresses(windows.AF_INET6)
}
