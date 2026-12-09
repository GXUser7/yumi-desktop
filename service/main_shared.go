package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"sync"
	"sync/atomic"
	"time"

	"github.com/GXUser7/yumi-desktop/service/firewall"
)

var journalMu sync.Mutex

/*
The supervisor: everything the tunnel service does once it is listening, on every platform.

The platform seam runs underneath this file through a handful of functions, each defined once per
operating system beside it: how connections arrive (listenIPC), who is allowed to make them
(authenticated), where state lives on disk (geoDirectory, workerJournal, secureDirectory), which
adapter the tunnel made (the worker's status frame), how the kill switch is written into the
network stack (firewall.Enable), and how the machine's timezone and location are moved
(applyServerLocation and its restore). Nothing here knows which side it is on.

Everything else — the request handling, the worker lifecycle, the hot switch, the geo databases,
the connection state the app polls once a second — is the same program on every OS, and that is
the point: the parts that could disagree about what a VPN is live in one place.
*/

type supervisor struct {
	mu                     sync.Mutex
	commands               sync.Mutex
	status                 Status
	child                  *exec.Cmd
	stdin                  io.WriteCloser
	done                   chan struct{}
	generation             uint64
	options                *Options
	lastRequest            *Request
	dnsHosts               map[string]string
	geoEnabled             bool
	geoUpdatedAt           int64
	outboundName           string
	swapSeq                uint64
	ackSeq                 uint64
	ackNotify              chan struct{}
	swapAckTimeout         time.Duration
	routeMonitorInterval   time.Duration
	resolveDefaultOutbound func(string) (string, error)
	onRouteRoam            func(Request) error
	// The live worker's adapter identity outlives a firewall session while VPN is switched off.
	// Guarded by mu; unlike the shield's copy it is cleared only with the worker. Windows speaks
	// LUID, unix speaks interface name; each side fills its own half and reads its own half.
	adapterLUID uint64
	adapterName string

	// The kill switch. Its own lock, taken before mu whenever both are needed and never while mu
	// is held, because installing filters is a round trip to the filtering engine and the status
	// poll must not wait behind it. shieldUp mirrors shield != nil for the status, which reads it
	// under mu and so cannot take shieldMu.
	shieldMu   sync.Mutex
	shield     firewall.Firewall
	shieldLUID uint64
	shieldName string
	shieldLAN  bool
	shieldUp   atomic.Bool

	// The location mode as applied to the machine, plus the country the current connect carries
	// for it. Guarded by mu; applyLocationMode deduplicates on sysActive+sysCountry so the
	// worker's once-a-second connected frame costs a comparison and nothing more.
	sysActive   bool
	sysCountry  string
	sysTimezone string
	sysNote     string
	systemMu    sync.Mutex
	sysRetryAt  time.Time

	// Where the routing databases live, and the download in flight; see geo.go. Guarded by mu.
	geoDir      string
	geoUpdating bool
	geoError    string

	// Portable mode runtime state.
	portable       bool
	proxyMode      bool
	shutdownCh     chan struct{}
	shutdownOnce   sync.Once
	proxyMu        sync.Mutex
	proxyActive    bool
	proxyBypassLAN bool
	proxyAddr      string
	socksAddr      string
	httpPort       int
	socksPort      int
}

func newSupervisor() *supervisor {
	return &supervisor{
		status:     Status{Version: 1, State: "disconnected"},
		geoDir:     geoDirectory(),
		portable:   portableMode,
		proxyMode:  proxyMode,
		shutdownCh: make(chan struct{}),
		ackNotify:  make(chan struct{}),
	}
}

func (s *supervisor) broadcastAckLocked() {
	if s.ackNotify != nil {
		close(s.ackNotify)
	}
	s.ackNotify = make(chan struct{})
}

func cloneStringMap(m map[string]string) map[string]string {
	if len(m) == 0 {
		return nil
	}
	out := make(map[string]string, len(m))
	for k, v := range m {
		out[k] = v
	}
	return out
}

func stringMapsEqual(a, b map[string]string) bool {
	if len(a) != len(b) {
		return false
	}
	for k, v := range a {
		if bv, ok := b[k]; !ok || bv != v {
			return false
		}
	}
	return true
}

func (s *supervisor) effectiveSwapAckTimeout() time.Duration {
	if s.swapAckTimeout > 0 {
		return s.swapAckTimeout
	}
	return 2500 * time.Millisecond
}

func (s *supervisor) nextSwapSeq() uint64 {
	s.mu.Lock()
	s.swapSeq++
	seq := s.swapSeq
	s.mu.Unlock()
	return seq
}

func (s *supervisor) waitForSwapAck(generation, seq uint64, done <-chan struct{}, timeout time.Duration) (Status, bool) {
	if seq == 0 {
		return s.snapshot(), true
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	for {
		s.mu.Lock()
		if s.generation != generation {
			st := s.status
			s.mu.Unlock()
			return st, false
		}
		if s.ackSeq >= seq {
			st := s.status
			s.mu.Unlock()
			return st, true
		}
		if s.ackNotify == nil {
			s.ackNotify = make(chan struct{})
		}
		ch := s.ackNotify
		s.mu.Unlock()

		select {
		case <-ch:
		case <-done:
			s.mu.Lock()
			st := s.status
			acked := s.generation == generation && s.ackSeq >= seq
			s.mu.Unlock()
			return st, acked
		case <-timer.C:
			s.mu.Lock()
			st := s.status
			acked := s.generation == generation && s.ackSeq >= seq
			s.mu.Unlock()
			return st, acked
		}
	}
}

func (s *supervisor) requestShutdown() {
	s.shutdownOnce.Do(func() {
		if s.shutdownCh != nil {
			close(s.shutdownCh)
		}
	})
}

func (s *supervisor) resolveOutbound(selected string) (string, error) {
	if s.resolveDefaultOutbound != nil {
		return s.resolveDefaultOutbound(selected)
	}
	return outboundInterface(selected)
}

func (s *supervisor) snapshot() Status {
	s.mu.Lock()
	status := s.status
	status.GeoUpdating = s.geoUpdating
	status.GeoError = s.geoError
	dir := s.geoDir
	status.SysTimezone = s.sysTimezone
	status.SysNote = s.sysNote
	if s.proxyMode {
		status.Mode = "proxy"
		if status.ProxyAddress == "" {
			status.ProxyAddress = s.proxyAddr
		}
		if status.SocksAddress == "" {
			status.SocksAddress = s.socksAddr
		}
	} else if s.portable {
		status.Mode = "tun"
	}
	s.mu.Unlock()
	geo := inspectGeo(dir)
	status.GeoReady = geo.Ready
	status.GeoBytes = geo.Bytes
	status.GeoUpdatedAt = geo.UpdatedAt
	status.KillSwitch = s.shieldUp.Load()
	status.TunLUID = 0
	status.TunName = ""
	status.AckSeq = 0
	status.Adapters = nil
	return status
}

// Keep the adapter identity even when the shield is down; a resumed worker already owns its
// routes and must be permitted immediately, without waiting for another periodic status frame.
func (s *supervisor) recordWorkerStatus(generation uint64, status Status) firewall.TunRef {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.generation != generation {
		return firewall.TunRef{}
	}
	ref := firewall.TunRef{LUID: status.TunLUID, Name: status.TunName}
	ack := status.AckSeq
	status.TunLUID = 0
	status.TunName = ""
	status.AckSeq = 0
	s.status = status
	if ack > s.ackSeq {
		s.ackSeq = ack
	}
	if ref.LUID != 0 {
		s.adapterLUID = ref.LUID
	}
	if ref.Name != "" {
		s.adapterName = ref.Name
	}
	s.broadcastAckLocked()
	return ref
}

/*
Raises the kill switch, or moves it onto a new adapter.

The new filters go in before the old ones come out, so there is no instant without a kill switch;
while both are installed the old one still blocks an adapter it does not know, which costs a few
milliseconds of nothing rather than a few milliseconds of leak.
*/
func (s *supervisor) raiseShield(ref firewall.TunRef, lan bool) error {
	s.shieldMu.Lock()
	defer s.shieldMu.Unlock()
	return s.raiseShieldLocked(ref, lan)
}

func (s *supervisor) raiseShieldLocked(ref firewall.TunRef, lan bool) error {
	if s.shield != nil && s.shieldLUID == ref.LUID && s.shieldName == ref.Name && s.shieldLAN == lan {
		return nil
	}
	next, err := firewall.Enable(ref, lan)
	if err != nil {
		return err
	}
	if s.shield != nil {
		s.shield.Close()
	}
	s.shield, s.shieldLUID, s.shieldName, s.shieldLAN = next, ref.LUID, ref.Name, lan
	s.shieldUp.Store(true)
	return nil
}

func (s *supervisor) releaseShield() {
	s.shieldMu.Lock()
	hadShield := s.shield != nil
	if s.shield != nil {
		s.shield.Close()
	}
	s.shield = nil
	s.shieldLUID = 0
	s.shieldName = ""
	wasUp := s.shieldUp.Swap(false)
	s.shieldMu.Unlock()
	if hadShield || wasUp {
		s.mu.Lock()
		noChild := s.child == nil
		s.mu.Unlock()
		if noChild {
			restoreWorkerNetwork()
		}
	}
}

/*
The worker's adapter, as soon as the worker reports it: the kill switch is moved onto it if it is
up and this is still the current tunnel. On Windows the wintun adapter keeps its GUID-derived
identity across runs, so this is normally the same interface as last time and nothing changes; on
unix the core names the device itself and the report is how the shield learns it.
*/
func (s *supervisor) adoptAdapter(generation uint64, ref firewall.TunRef) {
	s.shieldMu.Lock()
	s.mu.Lock()
	current := s.generation == generation
	s.mu.Unlock()
	// Keep the check and replacement under the same shield lock. An explicit disconnect may
	// otherwise lower the shield after this check, only for this status frame to raise it again.
	if s.shield == nil || (s.shieldLUID == ref.LUID && s.shieldName == ref.Name) || !current {
		s.shieldMu.Unlock()
		return
	}
	// A failure leaves the old filters in place, which block this adapter as well: the tunnel then
	// carries nothing rather than something leaking around it. It is written down for whoever
	// reads the journal.
	err := s.raiseShieldLocked(ref, s.shieldLAN)
	s.shieldMu.Unlock()
	if err != nil {
		journalLine("kill switch could not follow the adapter: " + detailOf(err))
	}
}

/** Starts a database download unless one is already running; the status reports how it went. */
func (s *supervisor) updateGeo() {
	s.mu.Lock()
	if s.geoUpdating || s.geoDir == "" {
		s.mu.Unlock()
		return
	}
	s.geoUpdating = true
	s.geoError = ""
	dir := s.geoDir
	s.mu.Unlock()
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
		defer cancel()
		var err error
		if root := dataRoot(); root != "" && filepath.Clean(dir) == filepath.Clean(geoDirectory()) {
			err = secureDirectory(root)
		}
		if err == nil {
			err = secureDirectory(dir)
		}
		if err == nil {
			err = downloadGeo(ctx, &http.Client{Timeout: 8 * time.Minute}, dir, geoAssets)
		}
		s.mu.Lock()
		s.geoUpdating = false
		if err != nil {
			s.geoError = detailOf(err)
		}
		s.mu.Unlock()
	}()
}

func (s *supervisor) stop() {
	s.mu.Lock()
	child, input, done := s.child, s.stdin, s.done
	s.generation++
	s.child = nil
	s.stdin = nil
	s.done = nil
	s.options = nil
	s.lastRequest = nil
	s.dnsHosts = nil
	s.geoUpdatedAt = 0
	s.ackSeq = 0
	s.adapterLUID = 0
	s.adapterName = ""
	s.status = Status{Version: 1, State: "disconnecting"}
	s.broadcastAckLocked()
	s.mu.Unlock()
	if input != nil {
		_ = input.Close()
	}
	if child != nil {
		select {
		case <-done:
		case <-time.After(8 * time.Second):
			_ = child.Process.Kill()
			<-done
		}
	}
	if !s.proxyMode && !s.shieldUp.Load() {
		restoreWorkerNetwork()
	}
	if s.proxyMode {
		s.releaseSystemProxy()
	} else {
		s.releaseLocationMode()
	}
	s.mu.Lock()
	s.proxyAddr = ""
	s.socksAddr = ""
	s.httpPort = 0
	s.socksPort = 0
	s.status = Status{Version: 1, State: "disconnected"}
	s.mu.Unlock()
}

func (s *supervisor) setConnectFailed(err error) {
	failed := Status{Version: 1, State: "failed", Error: err.Error(), KillSwitch: s.shieldUp.Load()}
	var detailed errorWithDetail
	if errors.As(err, &detailed) {
		failed.Error = detailed.code
		failed.Detail = detailOf(detailed.cause)
	}
	s.mu.Lock()
	s.status = failed
	s.mu.Unlock()
}

func (s *supervisor) monitorDefaultRoute(generation uint64, done <-chan struct{}, initialOutbound string) {
	interval := s.routeMonitorInterval
	if interval <= 0 {
		interval = 3 * time.Second
	}
	tick := time.NewTicker(interval)
	defer tick.Stop()
	currentOutbound := initialOutbound
	for {
		select {
		case <-done:
			return
		case <-tick.C:
		}
		s.mu.Lock()
		genMatch := s.generation == generation
		connected := s.status.State == "connected"
		autoAdapter := s.options != nil && s.options.OutboundAdapter == ""
		hasReq := s.lastRequest != nil
		s.mu.Unlock()
		if !genMatch {
			return
		}
		if !connected || !autoAdapter || !hasReq {
			continue
		}
		nextOutbound, err := s.resolveOutbound("")
		if err != nil || nextOutbound == "" || nextOutbound == currentOutbound {
			continue
		}
		s.commands.Lock()
		s.mu.Lock()
		stillActive := s.generation == generation && s.status.State == "connected" &&
			s.options != nil && s.options.OutboundAdapter == "" && s.lastRequest != nil
		var req Request
		if stillActive {
			req = cloneRequestForConnect(*s.lastRequest)
		}
		curName := s.outboundName
		s.mu.Unlock()
		if !stillActive || nextOutbound == curName {
			s.commands.Unlock()
			if !stillActive {
				return
			}
			currentOutbound = curName
			continue
		}
		reconnect := s.connect
		if s.onRouteRoam != nil {
			reconnect = s.onRouteRoam
		}
		if err := reconnect(req); err != nil {
			s.setConnectFailed(err)
			s.commands.Unlock()
			return
		}
		s.mu.Lock()
		ended := s.generation != generation
		curName = s.outboundName
		s.mu.Unlock()
		s.commands.Unlock()
		if ended {
			return
		}
		currentOutbound = curName
	}
}

func (s *supervisor) connect(r Request) error {
	if s.proxyMode {
		return s.connectProxy(r)
	}
	s.mu.Lock()
	dir := s.geoDir
	s.mu.Unlock()
	gInfo := inspectGeo(dir)
	geoReady := gInfo.Ready
	geo := r.Options.BypassRussia && geoReady
	outbound, outboundErr := s.resolveOutbound(r.Options.OutboundAdapter)
	if outboundErr != nil {
		if r.Options.OutboundAdapter != "" {
			return errorWithDetail{"adapter_unavailable", outboundErr}
		}
		outbound = ""
	}
	reqCopy := cloneRequestForConnect(r)
	s.mu.Lock()
	hasChild := s.child != nil
	var prevReq *Request
	if s.lastRequest != nil {
		cp := cloneRequestForConnect(*s.lastRequest)
		prevReq = &cp
	}
	prevGeo, prevGeoUpdatedAt, prevOutbound := s.geoEnabled, s.geoUpdatedAt, s.outboundName
	prevDnsHosts := cloneStringMap(s.dnsHosts)
	previous, currentInput, workerDone, workerGen := s.status, s.stdin, s.done, s.generation
	workerRef := firewall.TunRef{LUID: s.adapterLUID, Name: s.adapterName}
	s.mu.Unlock()

	plan := liveReloadPlan{fullRestart: true}
	if hasChild {
		plan = classifyLiveReload(prevReq, r, prevGeo, geo, prevGeoUpdatedAt, gInfo.UpdatedAt, prevOutbound, outbound, previous.State, false)
	}

	if hasChild && plan.supervisorOnly {
		if r.Options.KillSwitch {
			if err := s.raiseShield(workerRef, r.Options.BypassLAN); err != nil {
				return errorWithDetail{"kill_switch_failed", err}
			}
		} else {
			s.releaseShield()
		}
		s.mu.Lock()
		if s.generation == workerGen {
			s.options = reqCopy.Options
			s.lastRequest = &reqCopy
			s.geoEnabled = geo
			s.geoUpdatedAt = gInfo.UpdatedAt
			s.status.ServerCountry = r.ServerCountry
			s.status.Error = ""
			s.status.Detail = ""
		}
		s.mu.Unlock()
		if r.Options.MatchLocation {
			s.applyLocationMode()
		} else {
			s.releaseLocationMode()
		}
		return nil
	}

	if hasChild && !plan.fullRestart {
		if r.Options.KillSwitch {
			if err := s.raiseShield(workerRef, r.Options.BypassLAN); err != nil {
				return errorWithDetail{"kill_switch_failed", err}
			}
		} else {
			s.releaseShield()
		}
		bootstrapped := r
		ranBootstrap := plan.updateOutbound || plan.updateDNS
		if ranBootstrap {
			bootstrapCtx, cancel := context.WithTimeout(context.Background(), 2500*time.Millisecond)
			bootstrapped = bootstrapRequest(bootstrapCtx, r, outbound, s.shieldUp.Load() || hasChild)
			cancel()
			if !stringMapsEqual(prevDnsHosts, bootstrapped.dnsHosts) {
				plan.updateDNS = true
				plan.flushDNS = true
			}
		}
		initial := switchingStatus(previous, r.NodeID)
		initial.ServerCountry = r.ServerCountry
		var config obj
		if plan.updateOutbound && !plan.updateRouter && !plan.updateDNS {
			// Pure server/fragment hot-swap: send only outbounds so the worker skips re-parsing
			// routing rules, DNS, TUN, and geo databases.
			config = buildHotSwapOutboundConfig(bootstrapped)
		} else {
			var geoCats geoCategories
			if geoReady && optionsNeedGeoCategories(r.Options) {
				geoCats = loadGeoCategories(dir)
			}
			config = buildConfigWithGeo(bootstrapped, initial.ProbePort, initial.ProbeUser, initial.ProbePassword, geo, geoReady, geoCats, outbound)
		}
		seq := s.nextSwapSeq()
		s.mu.Lock()
		if previous.State != "connected" && s.generation == workerGen {
			s.status = initial
		}
		s.mu.Unlock()
		if err := json.NewEncoder(currentInput).Encode(obj{
			"seq":            seq,
			"config":         config,
			"status":         initial,
			"group":          bootstrapped.Group,
			"blockIpv6":      !r.Options.IPv6,
			"bypassLan":      r.Options.BypassLAN,
			"updateOutbound": plan.updateOutbound,
			"updateRouter":   plan.updateRouter,
			"updateDns":      plan.updateDNS,
			"flushDns":       plan.flushDNS,
		}); err != nil {
			return errors.New("worker_unavailable")
		}
		ackStatus, acked := s.waitForSwapAck(workerGen, seq, workerDone, s.effectiveSwapAckTimeout())
		if !acked {
			return errors.New("hot_swap_timeout")
		}
		if ackStatus.Error != "" {
			return nil
		}
		s.mu.Lock()
		if s.generation == workerGen {
			s.options = reqCopy.Options
			s.lastRequest = &reqCopy
			s.geoEnabled = geo
			s.geoUpdatedAt = gInfo.UpdatedAt
			if ranBootstrap {
				s.dnsHosts = cloneStringMap(bootstrapped.dnsHosts)
			}
		}
		s.mu.Unlock()
		if r.Options.MatchLocation {
			s.applyLocationMode()
		} else {
			s.releaseLocationMode()
		}
		return nil
	}

	s.stop()
	port, err := freePort()
	if err != nil {
		return errors.New("probe_port_unavailable")
	}
	// The kill switch goes up before the worker starts and stays up through whatever happens to
	// it; only a disconnect lowers it. Turning the setting off takes effect on the next connect.
	if r.Options.KillSwitch {
		s.shieldMu.Lock()
		ref := firewall.TunRef{LUID: s.shieldLUID, Name: s.shieldName}
		s.shieldMu.Unlock()
		if err := s.raiseShield(ref, r.Options.BypassLAN); err != nil {
			return errorWithDetail{"kill_switch_failed", err}
		}
	} else {
		s.releaseShield()
	}
	exe, err := os.Executable()
	if err != nil {
		return errors.New("worker_unavailable")
	}
	// Overlap DoH server-host resolution and geo category loading with spawning the worker
	// subprocess so Go runtime + Xray distro init runs concurrently with network/disk prep.
	bootstrapCtx, cancelBootstrap := context.WithTimeout(context.Background(), 2500*time.Millisecond)
	defer cancelBootstrap()
	bootstrapCh := make(chan Request, 1)
	go func() {
		bootstrapCh <- bootstrapRequest(bootstrapCtx, r, outbound, s.shieldUp.Load())
	}()
	var geoCh chan geoCategories
	if geoReady && optionsNeedGeoCategories(r.Options) {
		geoCh = make(chan geoCategories, 1)
		go func() {
			geoCh <- loadGeoCategories(dir)
		}()
	}
	workerArgs := []string{"--worker"}
	if s.portable {
		workerArgs = append(workerArgs, "--portable")
		if root := dataRoot(); root != "" {
			workerArgs = append(workerArgs, "--state-dir", root)
		}
	}
	child := exec.Command(exe, workerArgs...)
	child.SysProcAttr = childProcAttr()
	// Where the core looks for geoip.dat and geosite.dat; the name is the core's own
	// (common/platform: xray.location.asset, spelt as an environment variable).
	env := os.Environ()
	if dir != "" {
		env = append(env, "XRAY_LOCATION_ASSET="+dir)
	}
	if root := dataRoot(); s.portable && root != "" {
		env = append(env, "YUMI_STATE_DIR="+root)
	}
	child.Env = env
	// Everything the worker says on stderr - a Go panic, a driver refusing to load, the core's
	// own complaints - used to go to io.Discard. That is the one thing a tunnel that will not
	// start must not do: the app can only report "could not start", and the sentence that says
	// why existed for a moment and was thrown away. Failing to open the journal is not worth
	// failing a connection over, so a broken log falls back to discarding as before.
	journal := workerJournal()
	if journal != nil {
		child.Stderr = journal
	} else {
		child.Stderr = io.Discard
	}
	closeJournal := func() {
		if journal != nil {
			_ = journal.Close()
			journal = nil
		}
	}
	input, err := child.StdinPipe()
	if err != nil {
		closeJournal()
		return errors.New("worker_unavailable")
	}
	output, err := child.StdoutPipe()
	if err != nil {
		closeJournal()
		input.Close()
		return errors.New("worker_unavailable")
	}
	if err = child.Start(); err != nil {
		closeJournal()
		input.Close()
		output.Close()
		return errors.New("worker_unavailable")
	}
	closeJournal()
	bootstrapped := <-bootstrapCh
	cancelBootstrap()
	var geoCats geoCategories
	if geoCh != nil {
		geoCats = <-geoCh
	}
	initial := Status{Version: 1, State: "connecting", NodeID: r.NodeID, ServerCountry: r.ServerCountry, ProbePort: port, ProbeUser: randomSecret(), ProbePassword: randomSecret()}
	config := buildConfigWithGeo(bootstrapped, port, initial.ProbeUser, initial.ProbePassword, geo, geoReady, geoCats, outbound)
	done := make(chan struct{})
	s.mu.Lock()
	s.child = child
	s.stdin = input
	s.done = done
	s.status = initial
	s.options = reqCopy.Options
	s.lastRequest = &reqCopy
	s.dnsHosts = cloneStringMap(bootstrapped.dnsHosts)
	s.geoEnabled = geo
	s.geoUpdatedAt = gInfo.UpdatedAt
	s.outboundName = outbound
	s.ackSeq = 0
	generation := s.generation
	s.mu.Unlock()
	go func() {
		scanner := bufio.NewScanner(output)
		scanner.Buffer(make([]byte, 4096), maxFrame)
		for scanner.Scan() {
			var status Status
			if json.Unmarshal(scanner.Bytes(), &status) == nil && status.Version == 1 {
				if ref := s.recordWorkerStatus(generation, status); ref.LUID != 0 || ref.Name != "" {
					s.adoptAdapter(generation, ref)
				}
				// The first frame that says the tunnel carries traffic is when the machine may
				// start looking like it sits where the server does. The mode's own
				// deduplication turns every later frame into a comparison.
				if status.State == "connected" {
					go func() {
						s.commands.Lock()
						defer s.commands.Unlock()
						s.mu.Lock()
						currentGen := s.generation == generation
						s.mu.Unlock()
						if currentGen {
							s.applyLocationMode()
						}
					}()
				}
			}
		}
		_ = child.Wait()
		s.mu.Lock()
		current := s.generation == generation
		if current {
			s.child = nil
			s.stdin = nil
			s.done = nil
			s.options = nil
			s.lastRequest = nil
			s.dnsHosts = nil
			s.adapterLUID = 0
			s.adapterName = ""
			if s.status.State != "failed" {
				s.status = Status{Version: 1, State: "failed", Error: "worker_stopped"}
			}
		}
		s.mu.Unlock()
		if current {
			if !s.shieldUp.Load() {
				restoreWorkerNetwork()
			}
			// A worker that died on its own leaves the machine moved; put it back. A deliberate
			// stop has already restored by the time the generation moves.
			s.releaseLocationMode()
		}
		close(done)
	}()
	err = json.NewEncoder(input).Encode(obj{
		"config":    config,
		"status":    initial,
		"group":     bootstrapped.Group,
		"blockIpv6": !r.Options.IPv6,
		"bypassLan": r.Options.BypassLAN,
	})
	if err != nil {
		s.stop()
		return errors.New("worker_unavailable")
	}
	if r.Options.OutboundAdapter == "" {
		go s.monitorDefaultRoute(generation, done, outbound)
	}
	return nil
}

func (s *supervisor) connectProxy(r Request) error {
	s.mu.Lock()
	dir := s.geoDir
	s.mu.Unlock()
	gInfo := inspectGeo(dir)
	geoReady := gInfo.Ready
	geo := r.Options.BypassRussia && geoReady
	reqCopy := cloneRequestForConnect(r)
	s.mu.Lock()
	hasChild := s.child != nil && s.httpPort > 0 && s.socksPort > 0
	var prevReq *Request
	if s.lastRequest != nil {
		cp := cloneRequestForConnect(*s.lastRequest)
		prevReq = &cp
	}
	prevGeo, prevGeoUpdatedAt := s.geoEnabled, s.geoUpdatedAt
	prevDnsHosts := cloneStringMap(s.dnsHosts)
	previous, currentInput, workerDone, workerGen := s.status, s.stdin, s.done, s.generation
	httpPort, socksPort := s.httpPort, s.socksPort
	proxyAddr, socksAddr := s.proxyAddr, s.socksAddr
	s.mu.Unlock()

	plan := liveReloadPlan{fullRestart: true}
	if hasChild {
		plan = classifyLiveReload(prevReq, r, prevGeo, geo, prevGeoUpdatedAt, gInfo.UpdatedAt, "", "", previous.State, true)
	}

	if hasChild && plan.supervisorOnly {
		s.mu.Lock()
		if s.generation == workerGen {
			s.options = reqCopy.Options
			s.lastRequest = &reqCopy
			s.geoEnabled = geo
			s.geoUpdatedAt = gInfo.UpdatedAt
			s.status.ServerCountry = r.ServerCountry
			s.status.Error = ""
			s.status.Detail = ""
		}
		s.mu.Unlock()
		s.applyProxyMode(proxyAddr, socksAddr, r.Options.BypassLAN)
		return nil
	}

	if hasChild && !plan.fullRestart {
		bootstrapped := r
		ranBootstrap := plan.updateOutbound || plan.updateDNS
		if ranBootstrap {
			bootstrapCtx, cancel := context.WithTimeout(context.Background(), 2500*time.Millisecond)
			bootstrapped = bootstrapRequest(bootstrapCtx, r, "", false)
			cancel()
			if !stringMapsEqual(prevDnsHosts, bootstrapped.dnsHosts) {
				plan.updateDNS = true
				plan.flushDNS = true
			}
		}
		initial := switchingStatus(previous, r.NodeID)
		initial.ServerCountry = r.ServerCountry
		initial.Mode = "proxy"
		initial.ProxyAddress = proxyAddr
		initial.SocksAddress = socksAddr
		var config obj
		if plan.updateOutbound && !plan.updateRouter && !plan.updateDNS {
			config = buildHotSwapOutboundConfig(bootstrapped)
		} else {
			var geoCats geoCategories
			if geoReady && optionsNeedGeoCategories(r.Options) {
				geoCats = loadGeoCategories(dir)
			}
			config = buildProxyConfigWithGeo(bootstrapped, httpPort, socksPort, initial.ProbePort, initial.ProbeUser, initial.ProbePassword, geo, geoReady, geoCats)
		}
		seq := s.nextSwapSeq()
		s.mu.Lock()
		if previous.State != "connected" && s.generation == workerGen {
			s.status = initial
		}
		s.mu.Unlock()
		if err := json.NewEncoder(currentInput).Encode(obj{
			"seq":            seq,
			"config":         config,
			"status":         initial,
			"group":          bootstrapped.Group,
			"updateOutbound": plan.updateOutbound,
			"updateRouter":   plan.updateRouter,
			"updateDns":      plan.updateDNS,
			"flushDns":       plan.flushDNS,
		}); err != nil {
			return errors.New("worker_unavailable")
		}
		ackStatus, acked := s.waitForSwapAck(workerGen, seq, workerDone, s.effectiveSwapAckTimeout())
		if !acked {
			return errors.New("hot_swap_timeout")
		}
		if ackStatus.Error != "" {
			return nil
		}
		s.mu.Lock()
		if s.generation == workerGen {
			s.options = reqCopy.Options
			s.lastRequest = &reqCopy
			s.geoEnabled = geo
			s.geoUpdatedAt = gInfo.UpdatedAt
			if ranBootstrap {
				s.dnsHosts = cloneStringMap(bootstrapped.dnsHosts)
			}
		}
		s.mu.Unlock()
		s.applyProxyMode(proxyAddr, socksAddr, r.Options.BypassLAN)
		return nil
	}

	s.stop()
	probePort, err := freePort()
	if err != nil {
		return errors.New("probe_port_unavailable")
	}
	httpPort, err = freePort()
	if err != nil {
		return errors.New("probe_port_unavailable")
	}
	socksPort, err = freePort()
	if err != nil {
		return errors.New("probe_port_unavailable")
	}
	exe, err := os.Executable()
	if err != nil {
		return errors.New("worker_unavailable")
	}
	bootstrapCtx, cancelBootstrap := context.WithTimeout(context.Background(), 2500*time.Millisecond)
	defer cancelBootstrap()
	bootstrapCh := make(chan Request, 1)
	go func() {
		bootstrapCh <- bootstrapRequest(bootstrapCtx, r, "", false)
	}()
	var geoCh chan geoCategories
	if geoReady && optionsNeedGeoCategories(r.Options) {
		geoCh = make(chan geoCategories, 1)
		go func() {
			geoCh <- loadGeoCategories(dir)
		}()
	}
	workerArgs := []string{"--worker", "--proxy"}
	if s.portable {
		workerArgs = append(workerArgs, "--portable")
		if root := dataRoot(); root != "" {
			workerArgs = append(workerArgs, "--state-dir", root)
		}
	}
	child := exec.Command(exe, workerArgs...)
	child.SysProcAttr = childProcAttr()
	env := os.Environ()
	if dir != "" {
		env = append(env, "XRAY_LOCATION_ASSET="+dir)
	}
	if root := dataRoot(); root != "" {
		env = append(env, "YUMI_STATE_DIR="+root)
	}
	child.Env = env
	journal := workerJournal()
	if journal != nil {
		child.Stderr = journal
	} else {
		child.Stderr = io.Discard
	}
	closeJournal := func() {
		if journal != nil {
			_ = journal.Close()
			journal = nil
		}
	}
	input, err := child.StdinPipe()
	if err != nil {
		closeJournal()
		return errors.New("worker_unavailable")
	}
	output, err := child.StdoutPipe()
	if err != nil {
		closeJournal()
		input.Close()
		return errors.New("worker_unavailable")
	}
	if err = child.Start(); err != nil {
		closeJournal()
		input.Close()
		output.Close()
		return errors.New("worker_unavailable")
	}
	closeJournal()
	bootstrapped := <-bootstrapCh
	cancelBootstrap()
	var geoCats geoCategories
	if geoCh != nil {
		geoCats = <-geoCh
	}
	proxyAddr = fmt.Sprintf("127.0.0.1:%d", httpPort)
	socksAddr = fmt.Sprintf("127.0.0.1:%d", socksPort)
	initial := Status{
		Version:       1,
		State:         "connecting",
		Mode:          "proxy",
		ProxyAddress:  proxyAddr,
		SocksAddress:  socksAddr,
		NodeID:        r.NodeID,
		ServerCountry: r.ServerCountry,
		ProbePort:     probePort,
		ProbeUser:     randomSecret(),
		ProbePassword: randomSecret(),
	}
	config := buildProxyConfigWithGeo(bootstrapped, httpPort, socksPort, probePort, initial.ProbeUser, initial.ProbePassword, geo, geoReady, geoCats)
	done := make(chan struct{})
	s.mu.Lock()
	s.child = child
	s.stdin = input
	s.done = done
	s.status = initial
	s.options = reqCopy.Options
	s.lastRequest = &reqCopy
	s.dnsHosts = cloneStringMap(bootstrapped.dnsHosts)
	s.geoEnabled = geo
	s.geoUpdatedAt = gInfo.UpdatedAt
	s.outboundName = ""
	s.httpPort = httpPort
	s.socksPort = socksPort
	s.proxyAddr = proxyAddr
	s.socksAddr = socksAddr
	s.ackSeq = 0
	generation := s.generation
	s.mu.Unlock()
	go func() {
		scanner := bufio.NewScanner(output)
		scanner.Buffer(make([]byte, 4096), maxFrame)
		for scanner.Scan() {
			var status Status
			if json.Unmarshal(scanner.Bytes(), &status) == nil && status.Version == 1 {
				status.Mode = "proxy"
				if status.ProxyAddress == "" {
					status.ProxyAddress = proxyAddr
				}
				if status.SocksAddress == "" {
					status.SocksAddress = socksAddr
				}
				s.recordWorkerStatus(generation, status)
				if status.State == "connected" {
					go func() {
						s.commands.Lock()
						defer s.commands.Unlock()
						s.mu.Lock()
						currentGen := s.generation == generation
						bypassLAN := s.options != nil && s.options.BypassLAN
						s.mu.Unlock()
						if currentGen {
							s.applyProxyMode(proxyAddr, socksAddr, bypassLAN)
						}
					}()
				}
			}
		}
		_ = child.Wait()
		s.mu.Lock()
		current := s.generation == generation
		if current {
			s.child = nil
			s.stdin = nil
			s.done = nil
			s.options = nil
			s.lastRequest = nil
			s.dnsHosts = nil
			s.httpPort = 0
			s.socksPort = 0
			s.proxyAddr = ""
			s.socksAddr = ""
			if s.status.State != "failed" {
				s.status = Status{Version: 1, State: "failed", Mode: "proxy", Error: "worker_stopped"}
			}
		}
		s.mu.Unlock()
		if current {
			s.releaseSystemProxy()
		}
		close(done)
	}()
	err = json.NewEncoder(input).Encode(obj{
		"config": config,
		"status": initial,
		"group":  bootstrapped.Group,
	})
	if err != nil {
		s.stop()
		return errors.New("worker_unavailable")
	}
	return nil
}

func (s *supervisor) applyProxyMode(httpAddr, socksAddr string, bypassLAN bool) {
	s.proxyMu.Lock()
	defer s.proxyMu.Unlock()
	if s.proxyActive && s.proxyBypassLAN == bypassLAN {
		return
	}
	note, err := applySystemProxy(httpAddr, socksAddr, bypassLAN)
	if err != nil {
		journalLine("system proxy apply: " + detailOf(err))
		return
	}
	if note == "" {
		s.proxyActive = true
		s.proxyBypassLAN = bypassLAN
	}
}

func (s *supervisor) releaseSystemProxy() {
	s.proxyMu.Lock()
	defer s.proxyMu.Unlock()
	if err := restoreSystemProxy(); err != nil {
		journalLine("system proxy restore: " + detailOf(err))
	}
	s.proxyActive = false
	s.proxyBypassLAN = false
}

func readTailFromFile(f *os.File, maxBytes int64) string {
	if f == nil || maxBytes <= 0 {
		return ""
	}
	info, err := f.Stat()
	if err != nil {
		return ""
	}
	size := info.Size()
	if size <= 0 {
		return ""
	}
	offset := int64(0)
	truncated := false
	if size > maxBytes {
		offset = size - maxBytes
		truncated = true
	}
	if offset > 0 {
		if _, err := f.Seek(offset, io.SeekStart); err != nil {
			return ""
		}
	}
	buf, err := io.ReadAll(io.LimitReader(f, maxBytes))
	if err != nil {
		return ""
	}
	if truncated {
		if idx := bytes.IndexByte(buf, '\n'); idx >= 0 && idx+1 < len(buf) {
			buf = buf[idx+1:]
		}
	}
	return string(buf)
}

func readWorkerJournalTail(maxBytes int64) string {
	journalMu.Lock()
	defer journalMu.Unlock()
	f, err := openWorkerJournalRead()
	if err != nil || f == nil {
		return ""
	}
	defer f.Close()
	return readTailFromFile(f, maxBytes)
}

func (s *supervisor) handle(r Request) Status {
	if r.Command == "status" {
		return s.snapshot()
	}
	if r.Command == "adapters" {
		s.mu.Lock()
		status := s.status
		s.mu.Unlock()
		status.Adapters = adapterList()
		status.TunLUID = 0
		status.TunName = ""
		status.KillSwitch = s.shieldUp.Load()
		return status
	}
	if r.Command == "shutdown" && !s.portable {
		return Status{Version: 1, State: "failed", Error: "unknown_command", KillSwitch: s.shieldUp.Load()}
	}
	if r.Command == "logs" {
		snap := s.snapshot()
		snap.Logs = readWorkerJournalTail(64 * 1024)
		return snap
	}
	if r.Command == "probe" {
		snap := s.snapshot()
		started := time.Now()
		outbound, _ := s.resolveOutbound(r.Probe.OutboundAdapter)
		ctx, cancel := context.WithTimeout(context.Background(), probeBatchBudget(*r.Probe))
		results, err := runProbes(ctx, *r.Probe, outbound)
		cancel()
		elapsed := time.Since(started).Milliseconds()
		if err != nil {
			journalLine(fmt.Sprintf("probe: targets=%d failed=%s elapsed=%dms", len(r.Probe.Targets), detailOf(err), elapsed))
			snap.Error = "probe_failed"
			snap.Detail = detailOf(err)
			return snap
		}
		okCount := 0
		for _, item := range results {
			if item.Millis > 0 {
				okCount++
			}
		}
		journalLine(fmt.Sprintf("probe: targets=%d ok=%d fail=%d elapsed=%dms", len(r.Probe.Targets), okCount, len(results)-okCount, elapsed))
		snap.ProbeResults = results
		return snap
	}
	s.commands.Lock()
	defer s.commands.Unlock()
	switch r.Command {
	case "disconnect":
		s.stop()
		s.releaseShield()
		s.releaseLocationMode()
		s.releaseSystemProxy()
	case "shutdown":
		s.stop()
		s.releaseShield()
		s.releaseLocationMode()
		s.releaseSystemProxy()
		s.requestShutdown()
	case "geo_update":
		s.updateGeo()
	case "connect":
		if err := s.connect(r); err != nil {
			s.setConnectFailed(err)
			return s.snapshot()
		}
	}
	return s.snapshot()
}

/*
Puts the machine where the current server is, if the location mode is on and has not got there
yet. Serialized by s.commands like every other change to the system, which is why the scanner
goroutine hands this to one: a disconnect arriving mid-apply must win, not queue behind it.
*/
func (s *supervisor) applyLocationMode() {
	s.systemMu.Lock()
	defer s.systemMu.Unlock()
	s.mu.Lock()
	wanted := s.status.State == "connected" && s.options != nil && s.options.MatchLocation
	country := s.status.ServerCountry
	s.mu.Unlock()
	if !wanted {
		return
	}
	s.mu.Lock()
	done := s.sysActive && s.sysCountry == country && (s.sysNote == "" || time.Now().Before(s.sysRetryAt))
	s.mu.Unlock()
	if done {
		return
	}
	applied, err := applyServerLocation(country)
	s.mu.Lock()
	s.sysActive = true
	s.sysCountry = country
	s.sysRetryAt = time.Now().Add(15 * time.Second)
	if err != nil {
		s.sysNote = detailOf(err)
	} else {
		s.sysNote = ""
		s.sysTimezone = applied
	}
	s.mu.Unlock()
	if err != nil {
		journalLine("server location: " + detailOf(err))
	}
}

// Gives the machine back to itself. Idempotent and cheap when the mode was never applied, which
// is what makes it safe to call from every teardown path there is.
func (s *supervisor) releaseLocationMode() {
	s.systemMu.Lock()
	defer s.systemMu.Unlock()
	s.mu.Lock()
	active := s.sysActive
	s.mu.Unlock()
	if !active {
		return
	}
	err := restoreServerLocation()
	s.mu.Lock()
	if err == nil {
		s.sysActive = false
		s.sysCountry = ""
		s.sysTimezone = ""
		s.sysNote = ""
	} else {
		s.sysNote = detailOf(err)
	}
	s.mu.Unlock()
	if err != nil {
		journalLine("server location restore: " + detailOf(err))
	}
}

/** Where the worker's stderr goes, capped and rotated each time. See the platform journals. */
func journalLine(line string) {
	if f := workerJournal(); f != nil {
		_, _ = f.WriteString(line + "\n")
		_ = f.Close()
	}
}

/** A failure code for the app, carrying the sentence the library wrote for the detail line. */
type errorWithDetail struct {
	code  string
	cause error
}

func (e errorWithDetail) Error() string { return e.code }

func writeIPCFrame(conn net.Conn, payload []byte) error {
	_ = conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	frame := make([]byte, 4+len(payload))
	binary.BigEndian.PutUint32(frame[:4], uint32(len(payload)))
	copy(frame[4:], payload)
	_, err := conn.Write(frame)
	return err
}

func serveProbeStream(conn net.Conn, s *supervisor, r Request) {
	started := time.Now()
	outbound, _ := s.resolveOutbound(r.Probe.OutboundAdapter)
	ctx, cancel := context.WithTimeout(context.Background(), probeBatchBudget(*r.Probe))
	defer cancel()

	// Detect client disconnect / cancel immediately so aborted sweeps do not keep running
	// orphaned Xray probes inside the service after the desktop app times out or cancels.
	_ = conn.SetReadDeadline(time.Time{})
	readDone := make(chan struct{})
	go func() {
		defer close(readDone)
		var buf [1]byte
		_, _ = conn.Read(buf[:])
		cancel()
	}()
	defer func() {
		_ = conn.SetReadDeadline(time.Unix(1, 0))
		<-readDone
	}()

	var writeErr error
	var streamed, okCount int
	_, err := runProbesStreaming(ctx, *r.Probe, outbound, func(item ProbeResultItem) {
		if writeErr != nil {
			return
		}
		itemCopy := item
		payload, mErr := json.Marshal(ProbeStreamFrame{Version: 1, Item: &itemCopy})
		if mErr != nil {
			return
		}
		if wErr := writeIPCFrame(conn, payload); wErr != nil {
			writeErr = wErr
			cancel()
			return
		}
		streamed++
		if item.Millis > 0 {
			okCount++
		}
	})
	elapsed := time.Since(started).Milliseconds()
	if writeErr != nil {
		journalLine(fmt.Sprintf("probe_stream: targets=%d streamed=%d ok=%d writeErr=%s elapsed=%dms", len(r.Probe.Targets), streamed, okCount, detailOf(writeErr), elapsed))
		return
	}
	finalFrame := ProbeStreamFrame{Version: 1, Done: true}
	if err != nil {
		finalFrame.Error = "probe_failed"
		finalFrame.Detail = detailOf(err)
		journalLine(fmt.Sprintf("probe_stream: targets=%d streamed=%d ok=%d failed=%s elapsed=%dms", len(r.Probe.Targets), streamed, okCount, detailOf(err), elapsed))
	} else {
		journalLine(fmt.Sprintf("probe_stream: targets=%d streamed=%d ok=%d fail=%d canceled=%t elapsed=%dms", len(r.Probe.Targets), streamed, okCount, streamed-okCount, ctx.Err() != nil, elapsed))
	}
	if payload, mErr := json.Marshal(finalFrame); mErr == nil {
		_ = writeIPCFrame(conn, payload)
	}
}

/*
One client connection: authenticated, one request frame in, one status frame out (or a sequence
of ProbeStreamFrame frames for `probe_stream`). Separate read and write deadlines keep slow
commands from starving the status reply.
*/
func serveClient(conn net.Conn, owner string, s *supervisor) {
	defer conn.Close()
	_ = conn.SetReadDeadline(time.Now().Add(15 * time.Second))
	if !authenticated(conn, owner) {
		return
	}
	var size uint32
	if binary.Read(conn, binary.BigEndian, &size) != nil || size == 0 || size > maxFrame {
		return
	}
	data := make([]byte, size)
	if _, err := io.ReadFull(conn, data); err != nil {
		return
	}
	request, err := decodeRequest(data)
	if err == nil && request.Command == "probe_stream" {
		serveProbeStream(conn, s, request)
		return
	}
	var status Status
	if err != nil {
		status = Status{Version: 1, State: "failed", Error: err.Error(), KillSwitch: s.shieldUp.Load()}
	} else {
		status = s.handle(request)
	}
	reply, _ := json.Marshal(status)
	_ = writeIPCFrame(conn, reply)
}

// The accept loop every platform runs once its listener is up.
func serveUntilClosed(listener net.Listener, owner string, s *supervisor) {
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go serveClient(conn, owner, s)
		}
	}()
}

// The teardown every platform runs when the service ends: stop the tunnel, drop the shield, give
// the machine back. Serialized, because a shutdown racing a connect must win.
func shutdownSupervisor(s *supervisor) {
	s.commands.Lock()
	defer s.commands.Unlock()
	s.stop()
	s.releaseShield()
	s.releaseSystemProxy()
}

// childProcAttr is per-OS: Windows keeps a console off the worker's desktop session, unix needs
// nothing and answers nil.
