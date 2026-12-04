package main

import (
	"context"
	"errors"
	"net"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/xtls/xray-core/app/proxyman"
	"github.com/xtls/xray-core/common"
	xctx "github.com/xtls/xray-core/common/ctx"
	v2net "github.com/xtls/xray-core/common/net"
	cserial "github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/common/utils"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/transport/internet"
	xgrpc "github.com/xtls/xray-core/transport/internet/grpc"
	"github.com/xtls/xray-core/transport/internet/grpc/encoding"
	"github.com/xtls/xray-core/transport/internet/reality"
	"github.com/xtls/xray-core/transport/internet/stat"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
	"google.golang.org/grpc"
	"google.golang.org/grpc/backoff"
	"google.golang.org/grpc/connectivity"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/keepalive"
)

const yumiGrpcProtocolName = "yumi-grpc"

type yumiMeasureCtxKey struct{}

func withMeasureProbeCtx(ctx context.Context) context.Context {
	return context.WithValue(ctx, yumiMeasureCtxKey{}, true)
}

func isMeasureProbeCtx(ctx context.Context) bool {
	v, _ := ctx.Value(yumiMeasureCtxKey{}).(bool)
	return v
}

type yumiGrpcKey struct {
	dest   v2net.Destination
	stream *internet.MemoryStreamConfig
}

type yumiGrpcEntry struct {
	key           yumiGrpcKey
	conn          *grpc.ClientConn
	genCtx        context.Context
	outboundTag   string
	probeOnly     bool
	activeStreams int
	dialing       int
	closed        bool
}

var (
	yumiGrpcMu  sync.Mutex
	yumiGrpcMap = make(map[yumiGrpcKey]*yumiGrpcEntry)
)

func init() {
	common.Must(internet.RegisterProtocolConfigCreator(yumiGrpcProtocolName, func() interface{} {
		return new(xgrpc.Config)
	}))
	common.Must(internet.RegisterTransportDialer(yumiGrpcProtocolName, dialYumiGRPC))
}

// rewriteGrpcOutbounds routes every "grpc" outbound stream through yumi's managed gRPC transport
// dialer so idle/failed ClientConns are closed on failed probes, server switches, and worker stop.
func rewriteGrpcOutbounds(config *core.Config) error {
	if config == nil {
		return nil
	}
	for _, ob := range config.GetOutbound() {
		if ob == nil || ob.SenderSettings == nil {
			continue
		}
		msg, err := ob.SenderSettings.GetInstance()
		if err != nil {
			return err
		}
		senderCfg, ok := msg.(*proxyman.SenderConfig)
		if !ok || senderCfg == nil || senderCfg.StreamSettings == nil {
			continue
		}
		changed := false
		if senderCfg.StreamSettings.ProtocolName == "grpc" {
			senderCfg.StreamSettings.ProtocolName = yumiGrpcProtocolName
			changed = true
		}
		for _, ts := range senderCfg.StreamSettings.TransportSettings {
			if ts != nil && ts.ProtocolName == "grpc" {
				ts.ProtocolName = yumiGrpcProtocolName
				changed = true
			}
		}
		if changed {
			ob.SenderSettings = cserial.ToTypedMessage(senderCfg)
		}
	}
	return nil
}

func yumiGrpcServiceName(c *xgrpc.Config) string {
	if !strings.HasPrefix(c.ServiceName, "/") {
		return url.PathEscape(c.ServiceName)
	}
	lastIndex := strings.LastIndex(c.ServiceName, "/")
	if lastIndex < 1 {
		lastIndex = 1
	}
	rawServiceName := c.ServiceName[1:lastIndex]
	parts := strings.Split(rawServiceName, "/")
	for i := range parts {
		parts[i] = url.PathEscape(parts[i])
	}
	return strings.Join(parts, "/")
}

func yumiGrpcTunStreamName(c *xgrpc.Config) string {
	if !strings.HasPrefix(c.ServiceName, "/") {
		return "Tun"
	}
	endingPath := c.ServiceName[strings.LastIndex(c.ServiceName, "/")+1:]
	return url.PathEscape(strings.Split(endingPath, "|")[0])
}

func yumiGrpcTunMultiStreamName(c *xgrpc.Config) string {
	if !strings.HasPrefix(c.ServiceName, "/") {
		return "TunMulti"
	}
	endingPath := c.ServiceName[strings.LastIndex(c.ServiceName, "/")+1:]
	streamNames := strings.Split(endingPath, "|")
	if len(streamNames) == 1 {
		return url.PathEscape(streamNames[0])
	}
	return url.PathEscape(streamNames[1])
}

func outboundTagFromContext(ctx context.Context) string {
	outbounds := session.OutboundsFromContext(ctx)
	for i := len(outbounds) - 1; i >= 0; i-- {
		if outbounds[i] != nil && outbounds[i].Tag != "" {
			return outbounds[i].Tag
		}
	}
	return session.GetForcedOutboundTagFromContext(ctx)
}

func resolveGrpcUserAgent(ua string) string {
	switch ua {
	case "chrome", "":
		return utils.ChromeUA
	case "firefox":
		return utils.FirefoxUA
	case "edge":
		return utils.MSEdgeUA
	case "golang":
		return ""
	default:
		return ua
	}
}

func acquireYumiGrpcEntry(
	ctx context.Context,
	genCtx context.Context,
	dest v2net.Destination,
	streamSettings *internet.MemoryStreamConfig,
	grpcSettings *xgrpc.Config,
	outboundTag string,
	probeOnly bool,
) (*yumiGrpcEntry, error) {
	key := yumiGrpcKey{dest: dest, stream: streamSettings}
	var staleConn *grpc.ClientConn

	yumiGrpcMu.Lock()
	if entry, found := yumiGrpcMap[key]; found {
		state := entry.conn.GetState()
		reusable := !entry.closed &&
			state != connectivity.Shutdown &&
			entry.genCtx == genCtx &&
			entry.probeOnly == probeOnly &&
			(!probeOnly || state != connectivity.TransientFailure)
		if reusable {
			entry.dialing++
			yumiGrpcMu.Unlock()
			return entry, nil
		}
		if !entry.closed {
			entry.closed = true
			staleConn = entry.conn
		}
		delete(yumiGrpcMap, key)
	}
	yumiGrpcMu.Unlock()

	if staleConn != nil {
		_ = staleConn.Close()
	}

	tlsConfig := xtls.ConfigFromStreamSettings(streamSettings)
	realityConfig := reality.ConfigFromStreamSettings(streamSettings)
	sockopt := streamSettings.SocketSettings
	ps := probeCallFromContext(ctx)

	connectParams := grpc.ConnectParams{
		Backoff: backoff.Config{
			BaseDelay:  500 * time.Millisecond,
			Multiplier: 1.5,
			Jitter:     0.2,
			MaxDelay:   19 * time.Second,
		},
		MinConnectTimeout: 5 * time.Second,
	}
	if probeOnly {
		connectParams = grpc.ConnectParams{
			Backoff: backoff.Config{
				BaseDelay:  100 * time.Millisecond,
				Multiplier: 1.5,
				Jitter:     0.2,
				MaxDelay:   500 * time.Millisecond,
			},
			MinConnectTimeout: 2 * time.Second,
		}
	}

	dialOptions := []grpc.DialOption{
		grpc.WithConnectParams(connectParams),
		grpc.WithContextDialer(func(gctx context.Context, s string) (net.Conn, error) {
			if err := gctx.Err(); err != nil {
				return nil, err
			}
			if ps != nil {
				if err := ps.err(); err != nil {
					return nil, err
				}
				var cancel context.CancelFunc
				gctx, cancel = context.WithCancel(gctx)
				defer cancel()
				stop := context.AfterFunc(ps.ctx, cancel)
				defer stop()
				gctx = withProbeCallState(gctx, ps)
				if genCtx != nil {
					gctx = withGenCtxValue(gctx, genCtx)
				}
			} else if genCtx != nil {
				if err := genCtx.Err(); err != nil {
					return nil, err
				}
				var cancel context.CancelFunc
				gctx, cancel = context.WithCancel(gctx)
				defer cancel()
				stop := context.AfterFunc(genCtx, cancel)
				defer stop()
				gctx = withGenCtxValue(gctx, genCtx)
			}

			rawHost, rawPort, err := net.SplitHostPort(s)
			if err != nil {
				return nil, err
			}
			if len(rawPort) == 0 {
				rawPort = "443"
			}
			port, err := v2net.PortFromString(rawPort)
			if err != nil {
				return nil, err
			}
			addr := v2net.ParseAddress(rawHost)

			var conn stat.Connection
			conn, err = internet.DialSystem(gctx, v2net.TCPDestination(addr, port), sockopt)
			if err != nil {
				return nil, err
			}
			if tlsConfig != nil {
				if fingerprint := xtls.GetFingerprint(tlsConfig.Fingerprint); fingerprint != nil {
					conn = xtls.UClient(conn, tlsConfig.GetTLSConfig(xtls.WithDestination(dest)), fingerprint)
					if err = conn.(*xtls.UConn).HandshakeContext(gctx); err != nil {
						_ = conn.Close()
						return nil, err
					}
				} else {
					conn = xtls.Client(conn, tlsConfig.GetTLSConfig(xtls.WithDestination(dest)))
					if err = conn.(*xtls.Conn).HandshakeContext(gctx); err != nil {
						_ = conn.Close()
						return nil, err
					}
				}
			} else if realityConfig != nil {
				conn, err = reality.UClient(conn, realityConfig, gctx, dest)
				if err != nil {
					return nil, err
				}
			}
			return conn, nil
		}),
		grpc.WithTransportCredentials(insecure.NewCredentials()),
	}

	if grpcSettings.Authority != "" {
		dialOptions = append(dialOptions, grpc.WithAuthority(grpcSettings.Authority))
	}
	if ua := resolveGrpcUserAgent(grpcSettings.UserAgent); ua != "" {
		dialOptions = append(dialOptions, grpc.WithUserAgent(ua))
	}
	if grpcSettings.InitialWindowsSize > 0 {
		dialOptions = append(dialOptions, grpc.WithInitialWindowSize(grpcSettings.InitialWindowsSize))
	}
	if !probeOnly && (grpcSettings.IdleTimeout > 0 || grpcSettings.HealthCheckTimeout > 0 || grpcSettings.PermitWithoutStream) {
		kp := keepalive.ClientParameters{
			PermitWithoutStream: grpcSettings.PermitWithoutStream,
		}
		if grpcSettings.IdleTimeout > 0 {
			kp.Time = time.Duration(grpcSettings.IdleTimeout) * time.Second
		}
		if grpcSettings.HealthCheckTimeout > 0 {
			kp.Timeout = time.Duration(grpcSettings.HealthCheckTimeout) * time.Second
		}
		dialOptions = append(dialOptions, grpc.WithKeepaliveParams(kp))
	}

	target := dest.NetAddr()
	if dest.Address.Family().IsDomain() {
		target = "passthrough:///" + target
	}
	conn, err := grpc.NewClient(target, dialOptions...)
	if err != nil {
		return nil, err
	}

	yumiGrpcMu.Lock()
	if (genCtx != nil && genCtx.Err() != nil) || (ps != nil && ps.err() != nil) {
		yumiGrpcMu.Unlock()
		_ = conn.Close()
		if ps != nil {
			if err := ps.err(); err != nil {
				return nil, err
			}
		}
		return nil, genCtx.Err()
	}
	if raceEntry, found := yumiGrpcMap[key]; found && !raceEntry.closed && raceEntry.genCtx == genCtx && raceEntry.probeOnly == probeOnly && raceEntry.conn.GetState() != connectivity.Shutdown {
		raceEntry.dialing++
		yumiGrpcMu.Unlock()
		_ = conn.Close()
		return raceEntry, nil
	}
	entry := &yumiGrpcEntry{
		key:         key,
		conn:        conn,
		genCtx:      genCtx,
		outboundTag: outboundTag,
		probeOnly:   probeOnly,
		dialing:     1,
	}
	yumiGrpcMap[key] = entry
	yumiGrpcMu.Unlock()
	return entry, nil
}

func releaseFailedGrpcDial(entry *yumiGrpcEntry) {
	var toClose *grpc.ClientConn
	yumiGrpcMu.Lock()
	if entry.dialing > 0 {
		entry.dialing--
	}
	if !entry.closed && entry.activeStreams == 0 && entry.dialing == 0 {
		state := entry.conn.GetState()
		if entry.probeOnly || state == connectivity.TransientFailure || state == connectivity.Shutdown {
			entry.closed = true
			delete(yumiGrpcMap, entry.key)
			toClose = entry.conn
		}
	}
	yumiGrpcMu.Unlock()
	if toClose != nil {
		_ = toClose.Close()
	}
}

func dialYumiGRPC(
	ctx context.Context,
	dest v2net.Destination,
	streamSettings *internet.MemoryStreamConfig,
) (stat.Connection, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	genCtx := genCtxForDial(ctx)
	if genCtx != nil {
		if err := genCtx.Err(); err != nil {
			return nil, err
		}
	}
	grpcSettings, ok := streamSettings.ProtocolSettings.(*xgrpc.Config)
	if !ok || grpcSettings == nil {
		return nil, errors.New("missing gRPC protocol settings")
	}

	outboundTag := outboundTagFromContext(ctx)
	probeOnly := isMeasureProbeCtx(ctx)
	entry, err := acquireYumiGrpcEntry(ctx, genCtx, dest, streamSettings, grpcSettings, outboundTag, probeOnly)
	if err != nil {
		return nil, err
	}

	streamCtx, streamCancel := context.WithCancel(xctx.ContextWithID(ctx, xctx.IDFromContext(ctx)))
	var stopGen func() bool
	if genCtx != nil {
		stopGen = context.AfterFunc(genCtx, streamCancel)
	}

	cleanupFailed := func() {
		if stopGen != nil {
			stopGen()
		}
		streamCancel()
		releaseFailedGrpcDial(entry)
	}

	client := encoding.NewGRPCServiceClient(entry.conn).(encoding.GRPCServiceClientX)
	if grpcSettings.MultiMode {
		grpcService, err := client.TunMultiCustomName(
			streamCtx,
			yumiGrpcServiceName(grpcSettings),
			yumiGrpcTunMultiStreamName(grpcSettings),
		)
		if err != nil {
			cleanupFailed()
			return nil, err
		}
		yumiGrpcMu.Lock()
		if entry.dialing > 0 {
			entry.dialing--
		}
		if entry.closed || (genCtx != nil && genCtx.Err() != nil) {
			yumiGrpcMu.Unlock()
			_ = grpcService.CloseSend()
			if stopGen != nil {
				stopGen()
			}
			streamCancel()
			return nil, errors.New("gRPC tunnel closed during dial")
		}
		entry.activeStreams++
		yumiGrpcMu.Unlock()

		return stat.Connection(encoding.NewMultiHunkConn(grpcService, makeStreamCloseFunc(entry, stopGen, streamCancel), nil)), nil
	}

	grpcService, err := client.TunCustomName(
		streamCtx,
		yumiGrpcServiceName(grpcSettings),
		yumiGrpcTunStreamName(grpcSettings),
	)
	if err != nil {
		cleanupFailed()
		return nil, err
	}
	yumiGrpcMu.Lock()
	if entry.dialing > 0 {
		entry.dialing--
	}
	if entry.closed || (genCtx != nil && genCtx.Err() != nil) {
		yumiGrpcMu.Unlock()
		_ = grpcService.CloseSend()
		if stopGen != nil {
			stopGen()
		}
		streamCancel()
		return nil, errors.New("gRPC tunnel closed during dial")
	}
	entry.activeStreams++
	yumiGrpcMu.Unlock()

	return stat.Connection(encoding.NewHunkConn(grpcService, makeStreamCloseFunc(entry, stopGen, streamCancel), nil)), nil
}

func makeStreamCloseFunc(entry *yumiGrpcEntry, stopGen func() bool, streamCancel context.CancelFunc) context.CancelFunc {
	var once sync.Once
	return func() {
		once.Do(func() {
			if stopGen != nil {
				stopGen()
			}
			streamCancel()
			var toClose *grpc.ClientConn
			yumiGrpcMu.Lock()
			if entry.activeStreams > 0 {
				entry.activeStreams--
			}
			if !entry.closed && entry.activeStreams == 0 && entry.dialing == 0 && entry.probeOnly {
				entry.closed = true
				delete(yumiGrpcMap, entry.key)
				toClose = entry.conn
			}
			yumiGrpcMu.Unlock()
			if toClose != nil {
				_ = toClose.Close()
			}
		})
	}
}

func closeGrpcConnsForGenCtx(target context.Context) {
	if target == nil {
		return
	}
	yumiGrpcMu.Lock()
	var toClose []*grpc.ClientConn
	for key, entry := range yumiGrpcMap {
		if entry.genCtx == target {
			if !entry.closed {
				entry.closed = true
				toClose = append(toClose, entry.conn)
			}
			delete(yumiGrpcMap, key)
		}
	}
	yumiGrpcMu.Unlock()

	for _, conn := range toClose {
		if conn != nil {
			_ = conn.Close()
		}
	}
}

// closeNonProbeYumiGrpcConns closes cached gRPC client connections belonging to retired live
// tunnel outbounds on hot-swap or shutdown without disturbing unrelated in-flight probe runs.
func closeNonProbeYumiGrpcConns() {
	yumiGrpcMu.Lock()
	var toClose []*grpc.ClientConn
	for key, entry := range yumiGrpcMap {
		if entry.probeOnly {
			continue
		}
		if !entry.closed {
			entry.closed = true
			toClose = append(toClose, entry.conn)
		}
		delete(yumiGrpcMap, key)
	}
	yumiGrpcMu.Unlock()

	for _, conn := range toClose {
		if conn != nil {
			_ = conn.Close()
		}
	}
}

func yumiGrpcConnCount() int {
	yumiGrpcMu.Lock()
	defer yumiGrpcMu.Unlock()
	return len(yumiGrpcMap)
}
