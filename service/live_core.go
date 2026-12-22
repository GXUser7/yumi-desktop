package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"strings"
	"time"

	"github.com/xtls/xray-core/core"
	xoutbound "github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/infra/conf/serial"
)

const fragmentTagPrefix = "frag-"

func ensureFragmentOutbounds(instance *core.Instance, config *core.Config) error {
	if instance == nil || config == nil {
		return nil
	}
	manager, ok := instance.GetFeature(xoutbound.ManagerType()).(xoutbound.Manager)
	if !ok {
		return errors.New("outbound manager unavailable")
	}
	for _, ob := range config.Outbound {
		if ob == nil || !strings.HasPrefix(ob.Tag, fragmentTagPrefix) {
			continue
		}
		if manager.GetHandler(ob.Tag) != nil {
			continue
		}
		raw, err := core.CreateObject(instance, ob)
		if err != nil {
			return err
		}
		h, ok := raw.(xoutbound.Handler)
		if !ok {
			return errors.New("invalid fragment outbound handler")
		}
		if err := manager.AddHandler(context.Background(), h); err != nil {
			_ = h.Close()
			return err
		}
	}
	return nil
}

func installLiveOutbound(instance *core.Instance, groups ...*OutboundGroup) (*liveOutbound, error) {
	manager, ok := instance.GetFeature(xoutbound.ManagerType()).(xoutbound.Manager)
	if !ok {
		return nil, errors.New("outbound manager unavailable")
	}
	handler := manager.GetHandler("proxy-node")
	if handler == nil {
		return nil, errors.New("proxy outbound unavailable")
	}
	if len(groups) > 0 && groups[0] != nil {
		var err error
		handler, err = prepareGroupOutbound(instance, groups[0], handler)
		if err != nil {
			return nil, err
		}
	}
	live := newLiveOutbound(handler)
	if err := manager.RemoveHandler(context.Background(), "proxy-node"); err != nil {
		return nil, err
	}
	if err := manager.AddHandler(context.Background(), live); err != nil {
		_ = handler.Close()
		return nil, err
	}
	return live, nil
}

func prepareLiveOutbound(instance *core.Instance, config *core.Config) (xoutbound.Handler, error) {
	if len(config.Outbound) == 0 || (config.Outbound[0].Tag != "proxy-node" && config.Outbound[0].Tag != "direct-forward") {
		return nil, errors.New("proxy outbound unavailable")
	}
	raw, err := core.CreateObject(instance, config.Outbound[0])
	if err != nil {
		return nil, err
	}
	handler, ok := raw.(xoutbound.Handler)
	if !ok {
		return nil, errors.New("invalid outbound handler")
	}
	return handler, nil
}

func switchingStatus(previous Status, nodeID string) Status {
	next := previous
	if previous.State != "connected" {
		next.State = "connecting"
	}
	next.NodeID = nodeID
	next.Error, next.Detail = "", ""
	return next
}

func liveConnectedStatus(previous, requested Status, now int64) Status {
	next := requested
	next.State = "connected"
	next.TunLUID = previous.TunLUID
	next.TunName = previous.TunName
	next.ConnectedAt = now
	if previous.State == "connected" {
		next.ConnectedAt = previous.ConnectedAt
		next.Upload, next.Download = previous.Upload, previous.Download
	}
	return next
}

type workerControl struct {
	Seq            uint64          `json:"seq,omitempty"`
	Config         json.RawMessage `json:"config"`
	Group          *OutboundGroup  `json:"group"`
	Status         Status          `json:"status"`
	Disconnect     bool            `json:"disconnect"`
	BlockIPv6      bool            `json:"blockIpv6"`
	BypassLAN      bool            `json:"bypassLan"`
	UpdateOutbound bool            `json:"updateOutbound,omitempty"`
	UpdateRouter   bool            `json:"updateRouter,omitempty"`
	UpdateDNS      bool            `json:"updateDns,omitempty"`
	FlushDNS       bool            `json:"flushDns,omitempty"`
}

func applyWorkerControl(
	instance *core.Instance,
	live *liveOutbound,
	lr *liveRouter,
	ld *liveDNS,
	next workerControl,
) error {
	doOutbound := next.UpdateOutbound || next.Disconnect || (!next.UpdateRouter && !next.UpdateDNS)
	doRouter := !next.Disconnect && next.UpdateRouter
	doDNS := !next.Disconnect && next.UpdateDNS

	document := next.Config
	if next.Disconnect {
		// Keep the forwarding stack and its direct flows intact while VPN is off.
		// DNS still uses the same resolver, now reached directly through this handler.
		document = json.RawMessage(`{"outbounds":[{"tag":"direct-forward","protocol":"freedom","settings":{"domainStrategy":"UseIP"}}]}`)
	}

	parsed, err := serial.LoadJSONConfig(bytes.NewReader(document))
	if err != nil {
		return err
	}
	if doOutbound && !next.Disconnect {
		if err := rewriteGrpcOutbounds(parsed); err != nil {
			return err
		}
		if err := ensureFragmentOutbounds(instance, parsed); err != nil {
			return err
		}
	}

	// Two-phase transactional reload: construct and start every requested component before
	// publishing any of them so a failure in router, DNS, or outbound rolls back cleanly with
	// zero partial mutation of the running worker.
	var (
		commitDNS, abortDNS           func()
		commitRouter, abortRouter     func()
		commitOutbound, abortOutbound func()
		committed                     bool
	)
	defer func() {
		if committed {
			return
		}
		if abortOutbound != nil {
			abortOutbound()
		}
		if abortRouter != nil {
			abortRouter()
		}
		if abortDNS != nil {
			abortDNS()
		}
	}()

	if doOutbound {
		handler, err := prepareLiveOutbound(instance, parsed)
		if err != nil {
			return err
		}
		if next.Group != nil {
			handler, err = prepareGroupOutbound(instance, next.Group, handler)
			if err != nil {
				return err
			}
		}
		commitOutbound, abortOutbound, err = live.prepareReplace(handler, next.Disconnect)
		if err != nil {
			return err
		}
	}

	routerCfg, dnsCfg, err := extractRouterAndDNSConfigs(parsed)
	if err != nil {
		return err
	}
	if doDNS {
		if ld == nil || dnsCfg == nil {
			return errors.New("live dns reload unavailable")
		}
		commitDNS, abortDNS, err = ld.Prepare(dnsCfg)
		if err != nil {
			return err
		}
	}
	if doRouter {
		if lr == nil || routerCfg == nil {
			return errors.New("live router reload unavailable")
		}
		commitRouter, abortRouter, err = lr.Prepare(routerCfg)
		if err != nil {
			return err
		}
	}

	// All requested components prepared & started cleanly; publish atomically.
	committed = true
	if commitDNS != nil {
		commitDNS()
	}
	if commitRouter != nil {
		commitRouter()
	}
	if commitOutbound != nil {
		commitOutbound()
	} else if doRouter {
		live.resetProxySessions()
	}
	return nil
}

// closeInstanceBounded prevents a stalled outbound or Wintun/utun driver teardown from hanging
// worker exit past the supervisor's stop timeout; on timeout the process exits and the OS reclaims
// any remaining handles immediately.
func closeInstanceBounded(instance interface{ Close() error }, timeout time.Duration) bool {
	if instance == nil {
		return true
	}
	if timeout <= 0 {
		_ = instance.Close()
		return true
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		_ = instance.Close()
	}()
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case <-done:
		return true
	case <-timer.C:
		return false
	}
}
