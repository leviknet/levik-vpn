package core

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/AFK-in-RL/tsubasa/crypto"
	"github.com/AFK-in-RL/tsubasa/relay"

	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
	"github.com/leviknet/levik-core-tsubasa/internal/socks5"
)

// EventFunc receives optional sanitized JSON notifications for asynchronous terminal failures.
type EventFunc func(handle uint64, eventJSON string)

type sessionState string

const (
	statePrepared sessionState = "prepared"
	stateStarting sessionState = "starting"
	stateRunning  sessionState = "running"
	stateStopped  sessionState = "stopped"

	powerKnownMask = hostapi.PowerScreenOff | hostapi.PowerDozeOrSaver | hostapi.PowerPrimaryCell
)

var (
	// idleKeepaliveRestAfter is how long a zero-stream, zero-UDP session stays
	// quiet before keepalives suspend (matching Tsubasa's 24h server CapBack rest).
	idleKeepaliveRestAfter = 30 * time.Second
	// relaxedIdleKeepalive is the relaxed keepalive floor while screen is off or
	// Doze/Battery Saver is active and at least one stream/UDP flow remains open.
	relaxedIdleKeepalive = 40 * time.Second
)

// levikPowerClient is optionally implemented by relay.Client when built with
// scripts/relay-overlay.py. Uninstrumented builds gracefully skip these hooks.
type levikPowerClient interface {
	SetLevikPower(idleCheck func() bool, relaxedBeat func() time.Duration)
	LevikWakeKeepalive()
	LevikKeepalivePaused() bool
}

// Manager owns the single live Tsubasa session permitted per CoreHostService process.
type Manager struct {
	mu             sync.Mutex
	nextHandle     uint64
	active         *session
	stoppedHandles []uint64
}

// NewManager creates an empty Host API v1 session manager.
func NewManager() *Manager {
	return &Manager{}
}

type rebindAttempt struct {
	done chan struct{}
	err  error
}

type session struct {
	handle    uint64
	cfg       *hostapi.ValidatedConfig
	preset    hostapi.PresetSpec
	relayCfg  relay.Config
	protectFn ClassifiedProtectFunc
	alternate ClassifiedProtectFunc
	turbo     turboState
	eventFn   EventFunc

	socksUser []byte
	socksPass []byte
	socksSrv  *socks5.Server
	pktIO     *streamsOnlyPacketIO

	mu        sync.Mutex
	state     sessionState
	startedAt time.Time
	cancel    context.CancelFunc
	client    *relay.Client
	startDone chan struct{}
	socksDone chan struct{}
	ownedPSKs [][]byte // cloned PSK slices handed to relay.Client; wiped after Wait + rebindWg

	// Single-flight tracker for NetworkChanged / Wake re-handshakes so timeouts
	// never stack unbounded client.Take goroutines and Stop waits cleanly.
	rebindMu       sync.Mutex
	rebindInFlight *rebindAttempt
	rebindWg       sync.WaitGroup
	rebindSpawns   atomic.Uint64

	protectFailures    atomic.Uint64
	protectFailCh      chan struct{}
	lastDialedEndpoint atomic.Value // string
	lastErrorCode      atomic.Value // string
	stopping           atomic.Bool

	powerMode    atomic.Uint32
	lastActivity atomic.Int64 // UnixNano
	powerClient  atomic.Pointer[levikPowerClient]
}

func (s *session) noteActivity() {
	s.lastActivity.Store(time.Now().UnixNano())
	if s.turbo.sleeping.Load() {
		s.turbo.wakeMonitor()
	}
	if pc := s.powerClient.Load(); pc != nil && (*pc).LevikKeepalivePaused() {
		(*pc).LevikWakeKeepalive()
	}
}

func (s *session) attachPowerHooks(client *relay.Client) {
	pc, ok := any(client).(levikPowerClient)
	if !ok {
		return
	}
	pc.SetLevikPower(
		func() bool {
			if s.stopping.Load() {
				return false
			}
			// Only suspend keepalives while screen is off or Doze/Battery Saver is active
			// so interactive CGNAT bindings stay warm during active foreground/screen-on use.
			if s.powerMode.Load()&(hostapi.PowerScreenOff|hostapi.PowerDozeOrSaver) == 0 {
				return false
			}
			if s.socksSrv.ActiveStreams() > 0 || s.socksSrv.ActiveUDPAssociations() > 0 {
				return false
			}
			last := s.lastActivity.Load()
			return last > 0 && time.Since(time.Unix(0, last)) >= idleKeepaliveRestAfter
		},
		func() time.Duration {
			if s.powerMode.Load()&(hostapi.PowerScreenOff|hostapi.PowerDozeOrSaver) != 0 {
				return max(s.cfg.Keepalive, relaxedIdleKeepalive)
			}
			return 0
		},
	)
	s.powerClient.Store(&pc)
}

// sessionTakePSK returns a single session-owned PSK copy reused across client.Take
// calls so ownedPSKs remains O(1) while still being wiped cleanly on Stop.
func (s *session) sessionTakePSK() []byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.ownedPSKs) == 0 {
		s.ownedPSKs = append(s.ownedPSKs, slices.Clone(s.relayCfg.PSK))
	}
	return s.ownedPSKs[0]
}

func (s *session) setLastErrorCode(code string) {
	s.lastErrorCode.Store(code)
}

func (s *session) getLastErrorCode() string {
	v, _ := s.lastErrorCode.Load().(string)
	return v
}

func (s *session) emitTerminalEvent(code string) {
	if s.stopping.Load() {
		return
	}
	s.setLastErrorCode(code)
	if s.eventFn == nil {
		return
	}
	payload, err := json.Marshal(map[string]string{
		"type": "terminal_error",
		"code": code,
	})
	if err == nil {
		s.eventFn(s.handle, string(payload))
	}
}

// Describe returns pure module metadata without touching sockets or credentials.
func (m *Manager) Describe() hostapi.DescribeResponse {
	return hostapi.BuildDescribe()
}

// SelfTest executes offline module verification (crypto, presets/FEC, config validation,
// and authenticated loopback SOCKS5) with zero credentials and zero WAN sockets.
func (m *Manager) SelfTest(paramsJSON []byte) (hostapi.SelfTestResponse, error) {
	timeout, err := hostapi.ParseSelfTestParams(paramsJSON)
	if err != nil {
		return hostapi.SelfTestResponse{}, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()

	start := time.Now()
	checks := make([]string, 0, 4)

	if err := selfTestCrypto(); err != nil {
		return hostapi.SelfTestResponse{}, hostapi.NewError(hostapi.CodeSelfTestFailed, "crypto self-test failed: "+err.Error())
	}
	checks = append(checks, "crypto")

	if err := selfTestPresets(); err != nil {
		return hostapi.SelfTestResponse{}, hostapi.NewError(hostapi.CodeSelfTestFailed, "fec/preset self-test failed: "+err.Error())
	}
	checks = append(checks, "fec")

	if err := selfTestConfigValidation(); err != nil {
		return hostapi.SelfTestResponse{}, hostapi.NewError(hostapi.CodeSelfTestFailed, "config validation self-test failed: "+err.Error())
	}
	checks = append(checks, "config_validation")

	if err := selfTestLoopbackSocksAuth(ctx); err != nil {
		return hostapi.SelfTestResponse{}, hostapi.NewError(hostapi.CodeSelfTestFailed, "loopback socks5 self-test failed: "+err.Error())
	}
	checks = append(checks, "loopback_socks5_auth")

	return hostapi.SelfTestResponse{
		OK:                true,
		ModuleID:          hostapi.ModuleID,
		LevikBuild:        hostapi.LevikBuild,
		BuildMarker:       hostapi.BuildMarker,
		SelfTestSignature: hostapi.SelfTestSignature(),
		Checks:            checks,
		ElapsedMs:         time.Since(start).Milliseconds(),
	}, nil
}

// Prepare validates the minimal config, allocates fresh per-session loopback SOCKS5
// credentials, binds 127.0.0.1:0, and registers the single live session handle.
func (m *Manager) Prepare(configJSON []byte, protectFn ProtectFunc, eventFn EventFunc) (uint64, hostapi.PrepareResponse, error) {
	return m.PrepareWithPaths(configJSON, protectFn, nil, eventFn)
}

// PrepareWithPaths optionally routes authenticated transit sockets through a
// second physical network. The original host ABI uses the primary protector.
func (m *Manager) PrepareWithPaths(configJSON []byte, protectFn, alternate ProtectFunc, eventFn EventFunc) (uint64, hostapi.PrepareResponse, error) {
	return m.PrepareClassified(configJSON, unclassified(protectFn), unclassified(alternate), eventFn)
}

func (m *Manager) PrepareClassified(configJSON []byte, protectFn, alternate ClassifiedProtectFunc, eventFn EventFunc) (uint64, hostapi.PrepareResponse, error) {
	if protectFn == nil {
		return 0, hostapi.PrepareResponse{}, hostapi.NewError(hostapi.CodeInvalidArg, "protect callback is required")
	}
	cfg, err := hostapi.ParseConfig(configJSON)
	if err != nil {
		return 0, hostapi.PrepareResponse{}, err
	}

	relayCfg, preset, err := hostapi.BuildRelayConfig(cfg)
	if err != nil {
		cfg.Wipe()
		return 0, hostapi.PrepareResponse{}, err
	}

	socksUser, err := randomBase64URLBytes(18)
	if err != nil {
		hostapi.WipeBytes(relayCfg.PSK)
		cfg.Wipe()
		return 0, hostapi.PrepareResponse{}, hostapi.NewError(hostapi.CodeInternal, "failed to generate session username")
	}
	socksPass, err := randomBase64URLBytes(36)
	if err != nil {
		hostapi.WipeBytes(socksUser)
		hostapi.WipeBytes(relayCfg.PSK)
		cfg.Wipe()
		return 0, hostapi.PrepareResponse{}, hostapi.NewError(hostapi.CodeInternal, "failed to generate session password")
	}

	m.mu.Lock()
	if m.active != nil {
		m.mu.Unlock()
		hostapi.WipeBytes(socksUser)
		hostapi.WipeBytes(socksPass)
		hostapi.WipeBytes(relayCfg.PSK)
		cfg.Wipe()
		return 0, hostapi.PrepareResponse{}, hostapi.NewError(hostapi.CodeBusy, "a session is already active in this process")
	}

	sess := &session{
		cfg:           cfg,
		preset:        preset,
		relayCfg:      relayCfg,
		protectFn:     protectFn,
		alternate:     alternate,
		eventFn:       eventFn,
		socksUser:     socksUser,
		socksPass:     socksPass,
		pktIO:         newStreamsOnlyPacketIO(),
		state:         statePrepared,
		protectFailCh: make(chan struct{}, 1),
		turbo: turboState{
			wakeCh:  make(chan struct{}, 1),
			powerCh: make(chan struct{}, 1),
		},
	}
	sess.lastActivity.Store(time.Now().UnixNano())
	sess.relayCfg.Control = makeSocketControl(&sess.turbo.wire, false,
		protectFn,
		&sess.protectFailures,
		&sess.stopping,
		func(addr string) {
			sess.lastDialedEndpoint.Store(addr)
		},
		func() {
			select {
			case sess.protectFailCh <- struct{}{}:
			default:
			}
		},
	)
	// Never attach a logger that could print destinations or upstream internals.
	sess.relayCfg.Logger = nil

	srv, err := socks5.ListenLoopback(socksUser, socksPass, &tsubasaDialer{sess: sess})
	if err != nil {
		m.mu.Unlock()
		sess.wipeSecrets()
		return 0, hostapi.PrepareResponse{}, hostapi.NewError(hostapi.CodeBindFailed, "failed to bind loopback SOCKS5 listener")
	}
	sess.socksSrv = srv

	m.nextHandle++
	sess.handle = m.nextHandle
	m.active = sess
	m.mu.Unlock()

	resp := hostapi.PrepareResponse{
		SessionID:     cfg.SessionID,
		ListenHost:    "127.0.0.1",
		ListenPort:    srv.ListenPort(),
		SocksUsername: string(socksUser),
		SocksPassword: string(socksPass),
	}
	return sess.handle, resp, nil
}

// Start connects to the configured Tsubasa server over protected UDP sockets using ONLY
// the explicitly assigned ports, verifies required capabilities, and starts accepting
// authenticated loopback SOCKS5 connections.
func (m *Manager) Start(handle uint64, timeoutMs int) (hostapi.StartResponse, error) {
	sess, err := m.lookupActive(handle)
	if err != nil {
		return hostapi.StartResponse{}, err
	}
	timeout := hostapi.ClampTimeout(timeoutMs, hostapi.DefaultStartTimeoutMs, hostapi.MinStartTimeoutMs, hostapi.MaxStartTimeoutMs)

	sessionCtx, sessionCancel := context.WithCancel(context.Background())
	startDone := make(chan struct{})

	sess.mu.Lock()
	if sess.state != statePrepared || sess.stopping.Load() {
		sess.mu.Unlock()
		sessionCancel()
		close(startDone)
		return hostapi.StartResponse{}, hostapi.NewError(hostapi.CodeWrongState, "session is not in prepared state")
	}
	sess.state = stateStarting
	sess.cancel = sessionCancel
	sess.startDone = startDone

	primaryAddr := net.UDPAddrFromAddrPort(netip.AddrPortFrom(sess.cfg.Host, sess.cfg.Ports[0]))
	// Hand relay.NewPacketClient its own isolated PSK copy (NOT tracked in ownedPSKs)
	// because tsubasa-main's firstSession detaches dialServer on cancelled Start().
	// Our own sess.cfg.PSK and sess.relayCfg.PSK are still wiped on Stop().
	clientCfg := sess.relayCfg
	clientCfg.PSK = slices.Clone(sess.relayCfg.PSK)
	client := relay.NewPacketClient(sess.pktIO, []*net.UDPAddr{primaryAddr}, clientCfg, sess.cfg.Keepalive)
	sess.client = client
	sess.mu.Unlock()

	defer close(startDone)

	protectBefore := sess.protectFailures.Load()
	startErrCh := make(chan error, 1)
	go func() {
		startErrCh <- client.Start(sessionCtx)
	}()

	var startErr error
	timer := time.NewTimer(timeout)
	defer timer.Stop()

	select {
	case startErr = <-startErrCh:
	case <-sess.protectFailCh:
		sessionCancel()
		_ = sess.pktIO.Close()
		<-startErrCh
		client.Wait()
		sess.markFailedStart(hostapi.CodeProtectFailed.Slug())
		return hostapi.StartResponse{}, hostapi.NewError(hostapi.CodeProtectFailed, "outbound socket protection failed before handshake completed")
	case <-timer.C:
		sessionCancel()
		_ = sess.pktIO.Close()
		<-startErrCh
		client.Wait()
		sess.markFailedStart(hostapi.CodeTimeout.Slug())
		if sess.protectFailures.Load() > protectBefore {
			sess.setLastErrorCode(hostapi.CodeProtectFailed.Slug())
			return hostapi.StartResponse{}, hostapi.NewError(hostapi.CodeProtectFailed, "outbound socket protection failed before handshake completed")
		}
		return hostapi.StartResponse{}, hostapi.NewError(hostapi.CodeTimeout, "tsubasa handshake timed out")
	}

	if startErr != nil {
		sessionCancel()
		_ = sess.pktIO.Close()
		client.Wait()
		if sess.protectFailures.Load() > protectBefore {
			sess.markFailedStart(hostapi.CodeProtectFailed.Slug())
			return hostapi.StartResponse{}, hostapi.NewError(hostapi.CodeProtectFailed, "outbound socket protection failed")
		}
		if sess.stopping.Load() {
			sess.markFailedStart(hostapi.CodeWrongState.Slug())
			return hostapi.StartResponse{}, hostapi.NewError(hostapi.CodeWrongState, "session stopped during start")
		}
		sess.markFailedStart(hostapi.CodeHandshakeFailed.Slug())
		return hostapi.StartResponse{}, hostapi.NewError(hostapi.CodeHandshakeFailed, "tsubasa handshake failed")
	}

	// Verify negotiated wire capabilities strictly before accepting any client traffic.
	negotiated, missingCap := verifyCapabilities(client, sess.cfg.RequiredCapabilities)
	if missingCap != "" {
		sessionCancel()
		_ = sess.pktIO.Close()
		client.Wait()
		sess.markFailedStart(hostapi.CodeCapabilityMissing.Slug())
		return hostapi.StartResponse{}, hostapi.NewError(
			hostapi.CodeCapabilityMissing,
			fmt.Sprintf("required server capability %q is unavailable", missingCap),
		)
	}

	// If Stop() raced right after handshake succeeded, abort before launching SOCKS5.
	sess.mu.Lock()
	if sess.stopping.Load() || sessionCtx.Err() != nil {
		sess.state = stateStopped
		sess.mu.Unlock()
		sessionCancel()
		_ = sess.pktIO.Close()
		client.Wait()
		return hostapi.StartResponse{}, hostapi.NewError(hostapi.CodeWrongState, "session stopped during start")
	}

	socksDone := make(chan struct{})
	sess.socksDone = socksDone
	sess.state = stateRunning
	sess.startedAt = time.Now()
	sess.lastActivity.Store(sess.startedAt.UnixNano())
	sess.attachPowerHooks(client)
	sess.startTurbo(sessionCtx, client)
	sess.mu.Unlock()

	go func() {
		defer close(socksDone)
		if serveErr := sess.socksSrv.Serve(sessionCtx); serveErr != nil && sessionCtx.Err() == nil && !sess.stopping.Load() {
			sess.emitTerminalEvent("socks_listener_failed")
		}
	}()

	st := client.Stats()
	rttMs := clampInt64(st.LastRTT.Milliseconds(), 0, 30000)
	if rttMs == 0 {
		rttMs = clampInt64(st.MinRTT.Milliseconds(), 0, 30000)
	}

	activeEndpoint := primaryAddr.String()
	if dialed, _ := sess.lastDialedEndpoint.Load().(string); dialed != "" {
		activeEndpoint = dialed
	}

	return hostapi.StartResponse{
		Connected:              true,
		ListenHost:             "127.0.0.1",
		ListenPort:             sess.socksSrv.ListenPort(),
		ActiveEndpoint:         activeEndpoint,
		WireProtocol:           crypto.Version,
		NegotiatedCapabilities: negotiated,
		RTTMs:                  rttMs,
	}, nil
}

func (s *session) markFailedStart(errCode string) {
	s.setLastErrorCode(errCode)
	s.mu.Lock()
	if s.state == stateStarting {
		s.state = stateStopped
	}
	s.mu.Unlock()
}

// Stats returns a non-blocking, sanitized snapshot of the active session.
func (m *Manager) Stats(handle uint64) (hostapi.StatsResponse, error) {
	sess, err := m.lookupActive(handle)
	if err != nil {
		return hostapi.StatsResponse{}, err
	}

	sess.mu.Lock()
	state := sess.state
	startedAt := sess.startedAt
	client := sess.client
	sess.mu.Unlock()

	resp := hostapi.StatsResponse{
		State:                 string(state),
		Connected:             state == stateRunning,
		ActiveStreams:         sess.socksSrv.ActiveStreams(),
		ActiveUDPAssociations: sess.socksSrv.ActiveUDPAssociations(),
		DroppedRawPackets:     sess.pktIO.DroppedRawPackets(),
		AuthFailures:          sess.socksSrv.AuthFailures(),
		ProtectFailures:       sess.protectFailures.Load(),
		LastErrorCode:         sess.getLastErrorCode(),
	}
	sess.turbo.fillStats(&resp)
	if !startedAt.IsZero() && state == stateRunning {
		resp.UptimeMs = max(time.Since(startedAt).Milliseconds(), 0)
	}
	if client != nil && state == stateRunning {
		st := client.Stats()
		resp.RxBytes = st.BytesDown
		resp.TxBytes = st.BytesUp
		if open := client.StreamsOpen(); open > resp.ActiveStreams {
			resp.ActiveStreams = open
		}
		resp.MinRTTMs = clampInt64(st.MinRTT.Milliseconds(), 0, 30000)
		resp.LastRTTMs = clampInt64(st.LastRTT.Milliseconds(), 0, 30000)
		resp.LossPct = math.Round(clampFloat(st.Loss*100.0, 0, 100)*100) / 100
		resp.DeliveredPackets = st.Delivered
		resp.RecoveredPackets = st.Recovered
		resp.SecuredPQ = st.Secured
		resp.FECOverheadPct = estimateFECOverheadPct(sess.preset, st)
	}
	return resp, nil
}

// NetworkChanged notifies Tsubasa of an OS physical network transition (Wi-Fi <-> LTE)
// and triggers a bounded make-before-break re-handshake over a fresh protected socket.
func (m *Manager) NetworkChanged(handle uint64, timeoutMs int) error {
	return m.rebindSession(handle, timeoutMs, "network_changed")
}

// Wake notifies Tsubasa that the device resumed from Doze/suspend and refreshes the
// wire session via make-before-break re-handshake if needed.
func (m *Manager) Wake(handle uint64, timeoutMs int) error {
	return m.rebindSession(handle, timeoutMs, "wake")
}

// SetPowerMode updates the session's host power/radio hint bitmask without blocking.
func (m *Manager) SetPowerMode(handle uint64, modeFlags uint32) error {
	sess, err := m.lookupActive(handle)
	if err != nil {
		return err
	}
	masked := modeFlags & powerKnownMask
	prev := sess.powerMode.Swap(masked)
	if masked&hostapi.PowerDozeOrSaver != 0 {
		sess.turbo.cancelForPower()
	}
	if prev != masked {
		sess.turbo.wakePower()
		if pc := sess.powerClient.Load(); pc != nil {
			// If keepalive is already idle-paused and we are only entering/remaining
			// in low-power mode, keep it paused without an extra timer wakeup.
			stayPaused := (*pc).LevikKeepalivePaused() &&
				masked&(hostapi.PowerScreenOff|hostapi.PowerDozeOrSaver) != 0
			if !stayPaused {
				(*pc).LevikWakeKeepalive()
			}
		}
	}
	return nil
}

func (m *Manager) rebindSession(handle uint64, timeoutMs int, reason string) error {
	sess, err := m.lookupActive(handle)
	if err != nil {
		return err
	}
	timeout := hostapi.ClampTimeout(timeoutMs, hostapi.DefaultControlTimeoutMs, hostapi.MinControlTimeoutMs, hostapi.MaxControlTimeoutMs)

	sess.rebindMu.Lock()
	if sess.stopping.Load() {
		sess.rebindMu.Unlock()
		return hostapi.NewError(hostapi.CodeWrongState, "session is stopping")
	}
	sess.noteActivity()
	if pc := sess.powerClient.Load(); pc != nil {
		(*pc).LevikWakeKeepalive()
	}
	sess.turbo.invalidate()

	// Single-flight coalescing: if a rebind is already in flight, wait bounded on it
	// rather than stacking unbounded client.Take goroutines.
	attempt := sess.rebindInFlight
	if attempt == nil {
		sess.mu.Lock()
		if sess.state != stateRunning || sess.client == nil || sess.stopping.Load() {
			sess.mu.Unlock()
			sess.rebindMu.Unlock()
			return hostapi.NewError(hostapi.CodeWrongState, "session is not running")
		}
		client := sess.client
		relayCfg := sess.relayCfg
		keepalive := sess.cfg.Keepalive
		sess.mu.Unlock()
		relayCfg.PSK = sess.sessionTakePSK()

		attempt = &rebindAttempt{done: make(chan struct{})}
		sess.rebindInFlight = attempt
		sess.rebindWg.Add(1)
		sess.rebindSpawns.Add(1)
		sess.rebindMu.Unlock()

		// Wake platform route watcher (netcfg.Changed on Android).
		notifyPlatformNetworkChanged()

		go func() {
			defer sess.rebindWg.Done()
			defer func() {
				sess.rebindMu.Lock()
				if sess.rebindInFlight == attempt {
					sess.rebindInFlight = nil
				}
				sess.rebindMu.Unlock()
				close(attempt.done)
			}()

			protectBefore := sess.protectFailures.Load()
			sess.turbo.takeMu.Lock()
			takeErr := client.Take(relayCfg, keepalive)
			sess.turbo.takeMu.Unlock()
			if takeErr != nil {
				if sess.stopping.Load() {
					attempt.err = hostapi.NewError(hostapi.CodeWrongState, reason+": session stopped")
					return
				}
				if sess.protectFailures.Load() > protectBefore {
					sess.setLastErrorCode(hostapi.CodeProtectFailed.Slug())
					attempt.err = hostapi.NewError(hostapi.CodeProtectFailed, reason+": socket protection failed")
					return
				}
				sess.setLastErrorCode(hostapi.CodeHandshakeFailed.Slug())
				attempt.err = hostapi.NewError(hostapi.CodeHandshakeFailed, reason+": re-handshake failed")
				return
			}
			if _, missing := verifyCapabilities(client, sess.cfg.RequiredCapabilities); missing != "" {
				sess.setLastErrorCode(hostapi.CodeCapabilityMissing.Slug())
				attempt.err = hostapi.NewError(hostapi.CodeCapabilityMissing, reason+": required capability missing after reconnect")
				return
			}
			attempt.err = nil
		}()
	} else {
		sess.rebindMu.Unlock()
	}

	timer := time.NewTimer(timeout)
	defer timer.Stop()

	select {
	case <-attempt.done:
		return attempt.err
	case <-timer.C:
		sess.setLastErrorCode(hostapi.CodeTimeout.Slug())
		return hostapi.NewError(hostapi.CodeTimeout, reason+": timed out")
	}
}

// Stop performs an idempotent, bounded teardown of listeners, relays, PacketIO, and Tsubasa wire,
// zeroes in-memory secrets, and releases the handle slot so a subsequent session may be prepared.
func (m *Manager) Stop(handle uint64, timeoutMs int) error {
	if handle == 0 {
		return hostapi.NewError(hostapi.CodeInvalidHandle, "invalid session handle")
	}
	timeout := hostapi.ClampTimeout(timeoutMs, hostapi.DefaultStopTimeoutMs, hostapi.MinStopTimeoutMs, hostapi.MaxStopTimeoutMs)

	m.mu.Lock()
	if m.active == nil || m.active.handle != handle {
		alreadyStopped := slices.Contains(m.stoppedHandles, handle)
		m.mu.Unlock()
		if alreadyStopped {
			return nil
		}
		return hostapi.NewError(hostapi.CodeInvalidHandle, "unknown session handle")
	}
	sess := m.active
	m.active = nil
	m.recordStoppedLocked(handle)
	m.mu.Unlock()

	// Block any new rebind goroutine from starting once Stop begins.
	sess.rebindMu.Lock()
	sess.stopping.Store(true)
	sess.rebindMu.Unlock()

	sess.socksSrv.WipeCredentials()
	_ = sess.socksSrv.Close()

	sess.mu.Lock()
	cancel := sess.cancel
	client := sess.client
	startDone := sess.startDone
	socksDone := sess.socksDone
	sess.state = stateStopped
	sess.mu.Unlock()

	if cancel != nil {
		cancel()
	}
	_ = sess.pktIO.Close()

	done := make(chan struct{})
	go func() {
		defer close(done)
		if startDone != nil {
			<-startDone
			// Re-read socksDone in case Start initialized it right before exiting.
			sess.mu.Lock()
			socksDone = sess.socksDone
			sess.mu.Unlock()
		}
		if socksDone != nil {
			<-socksDone
		}
		if client != nil {
			if wc := client.WireClosed(); wc != nil {
				<-wc
			}
			client.Wait()
		}
		// Wait for any single-flight NetworkChanged/Wake goroutine to exit before wiping secrets.
		sess.rebindWg.Wait()
		if sess.turbo.done != nil {
			<-sess.turbo.done
		}
		sess.wipeSecrets()
	}()

	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case <-done:
		return nil
	case <-timer.C:
		return hostapi.NewError(hostapi.CodeTimeout, "session teardown exceeded timeout")
	}
}

func (m *Manager) lookupActive(handle uint64) (*session, error) {
	if handle == 0 {
		return nil, hostapi.NewError(hostapi.CodeInvalidHandle, "invalid session handle")
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.active == nil || m.active.handle != handle {
		return nil, hostapi.NewError(hostapi.CodeInvalidHandle, "session handle not active")
	}
	return m.active, nil
}

func (m *Manager) recordStoppedLocked(handle uint64) {
	m.stoppedHandles = append(m.stoppedHandles, handle)
	if len(m.stoppedHandles) > 16 {
		m.stoppedHandles = m.stoppedHandles[len(m.stoppedHandles)-16:]
	}
}

func (s *session) wipeSecrets() {
	s.socksSrv.WipeCredentials()
	hostapi.WipeBytes(s.socksUser)
	hostapi.WipeBytes(s.socksPass)
	hostapi.WipeBytes(s.relayCfg.PSK)
	s.mu.Lock()
	owned := s.ownedPSKs
	s.ownedPSKs = nil
	s.mu.Unlock()
	for _, psk := range owned {
		hostapi.WipeBytes(psk)
	}
	s.cfg.Wipe()
}

// tsubasaDialer bridges SOCKS5 TCP CONNECT and UDP ASSOCIATE onto relay.Client
// streams and datagrams-on-streams with zero raw IP fallback.
type tsubasaDialer struct {
	sess *session
}

func (d *tsubasaDialer) OpenTCP(_ context.Context, target string) (net.Conn, error) {
	if reservedService(target) {
		return nil, relay.ErrNoStreams
	}
	d.sess.mu.Lock()
	client := d.sess.client
	running := d.sess.state == stateRunning
	d.sess.mu.Unlock()
	if !running || client == nil || !client.StreamsAvailable() {
		return nil, relay.ErrNoStreams
	}
	d.sess.noteActivity()
	stream, err := client.OpenStream(target)
	if err != nil {
		return nil, err
	}
	return &meteredConn{Conn: stream, traffic: &d.sess.turbo.bytes, onActivity: d.sess.noteActivity}, nil
}

func (d *tsubasaDialer) OpenUDP(_ context.Context, target string) (relay.DatagramFlow, error) {
	if reservedService(target) {
		return nil, relay.ErrNoStreams
	}
	d.sess.mu.Lock()
	client := d.sess.client
	running := d.sess.state == stateRunning
	d.sess.mu.Unlock()
	if !running || client == nil || !client.DatagramsAvailable() {
		return nil, relay.ErrNoStreams
	}
	d.sess.noteActivity()
	flow, err := client.OpenUDP(target)
	if err != nil {
		return nil, err
	}
	return &meteredDatagrams{DatagramFlow: flow, traffic: &d.sess.turbo.bytes, onActivity: d.sess.noteActivity}, nil
}

func verifyCapabilities(client *relay.Client, required []string) (negotiated []string, missing string) {
	hasStreams := client.StreamsAvailable()
	hasDatagrams := client.DatagramsAvailable()
	hasPQ := client.Stats().Secured

	if hasStreams {
		negotiated = append(negotiated, "streams")
	}
	if hasDatagrams {
		negotiated = append(negotiated, "datagrams")
	}
	if hasPQ {
		negotiated = append(negotiated, "pq")
	}

	for _, req := range required {
		switch req {
		case "streams":
			if !hasStreams {
				return negotiated, "streams"
			}
		case "datagrams":
			if !hasDatagrams {
				return negotiated, "datagrams"
			}
		case "pq":
			if !hasPQ {
				return negotiated, "pq"
			}
		default:
			return negotiated, req
		}
	}
	return negotiated, ""
}

func estimateFECOverheadPct(preset hostapi.PresetSpec, st relay.Stats) int {
	if !preset.FECEnabled {
		return 0
	}
	var pct float64
	if st.Delivered > 0 && st.Recovered > 0 {
		pct = (float64(st.Recovered) / float64(st.Delivered)) * 100.0
	}
	if st.Loss > 0 {
		lossPct := st.Loss * 100.0
		if lossPct > pct {
			pct = lossPct
		}
	}
	if pct < 0 {
		return 0
	}
	if pct > 500 {
		return 500
	}
	return int(math.Round(pct))
}

func randomBase64URLBytes(numBytes int) ([]byte, error) {
	raw := make([]byte, numBytes)
	if _, err := rand.Read(raw); err != nil {
		return nil, err
	}
	defer hostapi.WipeBytes(raw)
	encoded := make([]byte, base64.RawURLEncoding.EncodedLen(len(raw)))
	base64.RawURLEncoding.Encode(encoded, raw)
	return encoded, nil
}

func clampInt64(v, lo, hi int64) int64 {
	if v < lo {
		return lo
	}
	if v > hi {
		return hi
	}
	return v
}

func clampFloat(v, lo, hi float64) float64 {
	if math.IsNaN(v) || v < lo {
		return lo
	}
	if v > hi {
		return hi
	}
	return v
}

// --- Offline Self-Test checks ---

func selfTestCrypto() error {
	psk := make([]byte, crypto.PSKSize)
	if _, err := rand.Read(psk); err != nil {
		return err
	}
	defer hostapi.WipeBytes(psk)

	init, err := crypto.NewInitiator(psk)
	if err != nil {
		return err
	}
	resp := crypto.NewResponder(psk)

	initPkt, err := init.Hello()
	if err != nil {
		return err
	}
	respPkt, rSess, err := resp.Accept(initPkt)
	if err != nil {
		return err
	}
	iSess, err := init.Finish(respPkt)
	if err != nil {
		return err
	}
	if iSess.Version() != crypto.Version || rSess.Version() != crypto.Version {
		return errors.New("unexpected wire protocol version")
	}
	if !iSess.Has(crypto.CapStream) || !iSess.Has(crypto.CapDatagram) {
		return errors.New("expected stream and datagram capabilities")
	}
	msg := []byte("levik-tsubasa-selftest-frame")
	sealed := iSess.Seal(msg)
	opened, err := rSess.Open(sealed)
	if err != nil || !bytes.Equal(opened, msg) {
		return errors.New("session AEAD seal/open round-trip failed")
	}
	return nil
}

func selfTestPresets() error {
	psk := make([]byte, crypto.PSKSize)
	if _, err := rand.Read(psk); err != nil {
		return err
	}
	defer hostapi.WipeBytes(psk)
	encodedPSK := base64.RawURLEncoding.EncodeToString(psk)

	for _, presetID := range hostapi.SupportedPresetIDs() {
		raw, err := json.Marshal(hostapi.ConfigJSON{
			Schema:               hostapi.ConfigSchemaV1,
			SessionID:            "selftest",
			Generation:           hostapi.GenerationGen2,
			Host:                 "127.0.0.1",
			Ports:                []int{44301},
			PSK:                  encodedPSK,
			PresetID:             presetID,
			RequiredCapabilities: []string{"streams", "datagrams"},
		})
		if err != nil {
			return err
		}
		cfg, err := hostapi.ParseConfig(raw)
		if err != nil {
			return fmt.Errorf("preset %s config parse: %w", presetID, err)
		}
		rc, _, err := hostapi.BuildRelayConfig(cfg)
		cfg.Wipe()
		if err != nil {
			return fmt.Errorf("preset %s relay build: %w", presetID, err)
		}
		hostapi.WipeBytes(rc.PSK)
	}
	return nil
}

func selfTestConfigValidation() error {
	badInputs := [][]byte{
		[]byte(`{}`),
		[]byte(`{"schema":1,"sessionId":"s","generation":"gen2","host":"example.com","ports":[443],"psk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","requiredCapabilities":["streams","datagrams"]}`),
		[]byte(`{"schema":1,"sessionId":"s","generation":"gen2","host":"127.0.0.1","ports":[443],"psk":"AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE","requiredCapabilities":["streams","datagrams"],"unknownField":true}`),
		[]byte(`{"schema":1,"sessionId":"s","generation":"gen2","host":"127.0.0.1","ports":[443],"psk":"AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE","presetId":"untrusted","requiredCapabilities":["streams","datagrams"]}`),
	}
	for i, raw := range badInputs {
		if cfg, err := hostapi.ParseConfig(raw); err == nil {
			cfg.Wipe()
			return fmt.Errorf("bad config #%d unexpectedly accepted", i)
		}
	}
	return nil
}

type selfTestDialer struct{}

func (selfTestDialer) OpenTCP(ctx context.Context, target string) (net.Conn, error) {
	return (&net.Dialer{Timeout: 2 * time.Second}).DialContext(ctx, "tcp4", target)
}

func (selfTestDialer) OpenUDP(_ context.Context, _ string) (relay.DatagramFlow, error) {
	return nil, errors.New("not used in self-test")
}

func selfTestLoopbackSocksAuth(ctx context.Context) error {
	echoLn, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		return err
	}
	defer echoLn.Close()
	go func() {
		for {
			c, acceptErr := echoLn.Accept()
			if acceptErr != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	user, err := randomBase64URLBytes(12)
	if err != nil {
		return err
	}
	defer hostapi.WipeBytes(user)
	pass, err := randomBase64URLBytes(24)
	if err != nil {
		return err
	}
	defer hostapi.WipeBytes(pass)

	srv, err := socks5.ListenLoopback(user, pass, selfTestDialer{})
	if err != nil {
		return err
	}
	srvCtx, srvCancel := context.WithCancel(ctx)
	done := make(chan error, 1)
	go func() { done <- srv.Serve(srvCtx) }()
	defer func() {
		srv.WipeCredentials()
		srvCancel()
		<-done
	}()

	// 1. Verify NO AUTH (0x00) is rejected even on 127.0.0.1.
	c1, err := (&net.Dialer{Timeout: 2 * time.Second}).DialContext(ctx, "tcp4", srv.ListenAddr())
	if err != nil {
		return err
	}
	_ = c1.SetDeadline(time.Now().Add(2 * time.Second))
	_, _ = c1.Write([]byte{0x05, 0x01, 0x00})
	var r1 [2]byte
	_, err = io.ReadFull(c1, r1[:])
	_ = c1.Close()
	if err != nil || r1 != [2]byte{0x05, 0xFF} {
		return errors.New("loopback no-auth was not rejected")
	}

	// 2. Verify valid credentials authenticate and relay TCP CONNECT.
	c2, err := (&net.Dialer{Timeout: 2 * time.Second}).DialContext(ctx, "tcp4", srv.ListenAddr())
	if err != nil {
		return err
	}
	defer c2.Close()
	_ = c2.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := c2.Write([]byte{0x05, 0x01, 0x02}); err != nil {
		return err
	}
	var m [2]byte
	if _, err := io.ReadFull(c2, m[:]); err != nil || m != [2]byte{0x05, 0x02} {
		return errors.New("expected username/password method selection")
	}
	auth := make([]byte, 0, 3+len(user)+len(pass))
	auth = append(auth, 0x01, byte(len(user)))
	auth = append(auth, user...)
	auth = append(auth, byte(len(pass)))
	auth = append(auth, pass...)
	if _, err := c2.Write(auth); err != nil {
		return err
	}
	var ar [2]byte
	if _, err := io.ReadFull(c2, ar[:]); err != nil || ar != [2]byte{0x01, 0x00} {
		return errors.New("valid loopback credentials rejected")
	}
	echoPort := echoLn.Addr().(*net.TCPAddr).Port
	connectReq := []byte{0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, byte(echoPort >> 8), byte(echoPort)}
	if _, err := c2.Write(connectReq); err != nil {
		return err
	}
	var rep [10]byte
	if _, err := io.ReadFull(c2, rep[:]); err != nil || rep[1] != 0x00 {
		return errors.New("loopback CONNECT failed: " + strconv.Itoa(int(rep[1])))
	}
	ping := []byte("ok")
	if _, err := c2.Write(ping); err != nil {
		return err
	}
	var pong [2]byte
	if _, err := io.ReadFull(c2, pong[:]); err != nil || !bytes.Equal(pong[:], ping) {
		return errors.New("loopback echo mismatch")
	}
	return nil
}
