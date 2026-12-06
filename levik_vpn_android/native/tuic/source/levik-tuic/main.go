// Command levik-tuic is the Levik VPN TUIC v5 sidecar for Android.
//
// It is built inside the digest-locked sing-box source tree against that
// release's go.mod/go.sum, but links only the TUIC client (sing-quic) and the
// SOCKS5 server from sing instead of the whole sing-box runtime. It accepts the
// subset of the sing-box configuration format the Android app writes: one
// authenticated loopback SOCKS5 inbound and one TUIC outbound with a pinned CA
// and a protect_path through which every outbound socket is protected.
//
// Usage: levik-tuic run -c stdin|PATH [--disable-color]
package main

import (
	std_bufio "bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/gofrs/uuid/v5"
	qtls "github.com/sagernet/sing-quic"
	"github.com/sagernet/sing-quic/tuic"
	"github.com/sagernet/sing/common/auth"
	"github.com/sagernet/sing/common/bufio"
	"github.com/sagernet/sing/common/control"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	aTLS "github.com/sagernet/sing/common/tls"
	"github.com/sagernet/sing/protocol/socks"
	"golang.org/x/sys/unix"
)

const (
	maxConfigBytes         = 256 << 10
	udpTimeout             = 5 * time.Minute
	dialTimeout            = 15 * time.Second
	defaultIdleClose       = 25 * time.Second
	defaultIdleTimeout     = 2 * time.Minute
	minSuspendForWakeReset = 10 * time.Second
	staleDialTimeout       = 18 * time.Second
	sessionWatchInterval   = 10 * time.Second
	dialRxGraceDuration    = 3 * time.Second
	rxStampThrottleNs      = int64(500 * time.Millisecond)
)

var monoEpoch = time.Now()

type config struct {
	Log struct {
		Level string `json:"level"`
	} `json:"log"`
	Inbounds []struct {
		Type       string `json:"type"`
		Listen     string `json:"listen"`
		ListenPort uint16 `json:"listen_port"`
		Users      []struct {
			Username string `json:"username"`
			Password string `json:"password"`
		} `json:"users"`
	} `json:"inbounds"`
	Outbounds []struct {
		Type              string `json:"type"`
		Server            string `json:"server"`
		ServerPort        uint16 `json:"server_port"`
		UUID              string `json:"uuid"`
		Password          string `json:"password"`
		CongestionControl string `json:"congestion_control"`
		UDPRelayMode      string `json:"udp_relay_mode"`
		Heartbeat         string `json:"heartbeat"`
		IdleTimeout       string `json:"idle_timeout"`
		IdleClose         string `json:"idle_close"`
		ProtectPath       string `json:"protect_path"`
		WakePath          string `json:"wake_path"`
		TLS               struct {
			Enabled     bool     `json:"enabled"`
			ServerName  string   `json:"server_name"`
			ALPN        []string `json:"alpn"`
			Certificate []string `json:"certificate"`
		} `json:"tls"`
	} `json:"outbounds"`
}

func main() {
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, "FATAL", err)
		os.Exit(1)
	}
}

func run(args []string) error {
	path, err := configPath(args)
	if err != nil {
		return err
	}
	var source io.Reader = os.Stdin
	if path != "stdin" {
		file, err := os.Open(path)
		if err != nil {
			return err
		}
		defer file.Close()
		source = file
	}
	raw, err := io.ReadAll(io.LimitReader(source, maxConfigBytes+1))
	if err != nil {
		return err
	}
	if len(raw) > maxConfigBytes {
		return errors.New("configuration is too large")
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	service, err := newService(ctx, raw)
	clear(raw)
	if err != nil {
		return err
	}
	return service.serve(ctx)
}

func configPath(args []string) (string, error) {
	if len(args) < 3 || args[0] != "run" || args[1] != "-c" || args[2] == "" {
		return "", errors.New("usage: levik-tuic run -c stdin|PATH [--disable-color]")
	}
	for _, extra := range args[3:] {
		if extra != "--disable-color" {
			return "", fmt.Errorf("unknown argument %q", extra)
		}
	}
	return args[2], nil
}

type stalePolicy struct {
	awakeRx        time.Duration
	watchBootRx    time.Duration
	wakeBootRx     time.Duration
	shortSuspendRx time.Duration
	wakeGrace      time.Duration
	dialGrace      time.Duration
}

func newStalePolicy(heartbeat, idleTimeout time.Duration) stalePolicy {
	awakeRx := max(2*heartbeat+5*time.Second, 20*time.Second)
	watchBootRx := max(idleTimeout-5*time.Second, awakeRx)
	wakeBootRx := min(watchBootRx, max(idleTimeout/2+5*time.Second, awakeRx))
	return stalePolicy{
		awakeRx:        awakeRx,
		watchBootRx:    watchBootRx,
		wakeBootRx:     wakeBootRx,
		shortSuspendRx: awakeRx,
		wakeGrace:      heartbeat + 3*time.Second,
		dialGrace:      dialRxGraceDuration,
	}
}

type staleState int

const (
	sessionFresh staleState = iota
	sessionSuspect
	sessionStale
)

type clientSession struct {
	ctx       context.Context
	cancel    context.CancelFunc
	client    *tuic.Client
	closeOnce sync.Once
	watchOnce sync.Once

	activeConns   int         // guarded by service.mu
	graceTimer    *time.Timer // guarded by service.mu
	graceDeadline time.Time   // guarded by service.mu
	graceBaseline int64       // guarded by service.mu
	graceGen      uint64      // guarded by service.mu

	// Lock-free vDSO fast-path throttle to avoid SYS_CLOCK_GETTIME on every UDP batch.
	lastSampleWallNs atomic.Int64
	lastSampleMonoNs atomic.Int64

	rxMu         sync.Mutex
	dialedBootNs int64
	lastRxBootNs int64
	lastRxMonoNs int64
}

func (c *clientSession) markDialed(startWatch func(*clientSession)) {
	nowBoot, _ := readClocks()
	c.lastSampleWallNs.Store(0)
	c.lastSampleMonoNs.Store(0)
	c.rxMu.Lock()
	c.dialedBootNs = nowBoot
	c.lastRxBootNs = 0
	c.lastRxMonoNs = 0
	c.rxMu.Unlock()
	c.watchOnce.Do(func() {
		if startWatch != nil {
			go startWatch(c)
		}
	})
}

func (c *clientSession) markRx(_ int64) {
	now := time.Now()
	wallNs := now.UnixNano()
	monoNs := now.Sub(monoEpoch).Nanoseconds()
	prevMono := c.lastSampleMonoNs.Load()
	prevWall := c.lastSampleWallNs.Load()
	if prevMono != 0 {
		monoDelta := monoNs - prevMono
		wallDelta := wallNs - prevWall
		if monoDelta >= 0 && monoDelta < rxStampThrottleNs &&
			wallDelta >= -rxStampThrottleNs && wallDelta < rxStampThrottleNs {
			return
		}
	}
	nowBoot, exactMono := readClocks()
	c.rxMu.Lock()
	c.lastRxBootNs = nowBoot
	c.lastRxMonoNs = exactMono
	c.rxMu.Unlock()
	c.lastSampleWallNs.Store(wallNs)
	c.lastSampleMonoNs.Store(monoNs)
}

func (c *clientSession) lastRxBoot() int64 {
	c.rxMu.Lock()
	last := c.lastRxBootNs
	c.rxMu.Unlock()
	return last
}

func (c *clientSession) checkStale(nowBoot, nowMono int64, p stalePolicy, checkWake bool) (staleState, int64) {
	if c.ctx.Err() != nil {
		return sessionStale, 0
	}
	c.rxMu.Lock()
	dialedBoot := c.dialedBootNs
	lastRxBoot := c.lastRxBootNs
	lastRxMono := c.lastRxMonoNs
	c.rxMu.Unlock()

	if lastRxBoot > 0 {
		bootSilence := time.Duration(nowBoot - lastRxBoot)
		monoSilence := time.Duration(nowMono - lastRxMono)
		if bootSilence < 0 {
			bootSilence = 0
		}
		if monoSilence < 0 {
			monoSilence = 0
		}
		if monoSilence >= p.awakeRx {
			return sessionStale, lastRxBoot
		}
		if checkWake {
			if bootSilence >= p.wakeBootRx {
				return sessionStale, lastRxBoot
			}
			suspendGap := bootSilence - monoSilence
			if bootSilence >= p.shortSuspendRx && suspendGap >= minSuspendForWakeReset {
				return sessionSuspect, lastRxBoot
			}
		} else if bootSilence >= p.watchBootRx {
			return sessionStale, lastRxBoot
		}
		return sessionFresh, lastRxBoot
	}
	if dialedBoot > 0 && time.Duration(nowBoot-dialedBoot) >= staleDialTimeout {
		return sessionStale, 0
	}
	return sessionFresh, 0
}

func (c *clientSession) close(err error) {
	c.closeOnce.Do(func() {
		c.cancel()
		if c.client != nil {
			_ = c.client.CloseWithError(err)
		}
	})
}

func stopGraceLocked(session *clientSession) {
	if session != nil {
		session.graceGen++
		session.graceBaseline = 0
		if session.graceTimer != nil {
			session.graceTimer.Stop()
			session.graceTimer = nil
			session.graceDeadline = time.Time{}
		}
	}
}

func readClocks() (bootNs int64, monoNs int64) {
	var bootTs, monoTs unix.Timespec
	if err := unix.ClockGettime(unix.CLOCK_BOOTTIME, &bootTs); err == nil {
		bootNs = bootTs.Nano()
	}
	if err := unix.ClockGettime(unix.CLOCK_MONOTONIC, &monoTs); err == nil {
		monoNs = monoTs.Nano()
	}
	if bootNs == 0 {
		bootNs = time.Now().UnixNano()
	}
	if monoNs == 0 {
		monoNs = bootNs
	}
	return bootNs, monoNs
}

type service struct {
	ctx            context.Context
	listener       net.Listener
	authenticator  *auth.Authenticator
	clientOpts     tuic.ClientOptions
	tlsTemplate    aTLS.Config
	protectControl control.Func
	protectEnabled bool
	wakePath       string
	idleClose      time.Duration
	policy         stalePolicy
	verbose        bool

	mu        sync.Mutex
	session   *clientSession
	idleTimer *time.Timer
	idleGen   uint64
}

func newService(ctx context.Context, raw []byte) (*service, error) {
	var options config
	if err := json.Unmarshal(raw, &options); err != nil {
		return nil, fmt.Errorf("parse configuration: %w", err)
	}
	if len(options.Inbounds) != 1 || len(options.Outbounds) != 1 {
		return nil, errors.New("exactly one inbound and one outbound are required")
	}
	inbound, outbound := options.Inbounds[0], options.Outbounds[0]
	listen, err := netip.ParseAddr(inbound.Listen)
	if inbound.Type != "socks" || err != nil || !listen.IsLoopback() || inbound.ListenPort == 0 || len(inbound.Users) != 1 ||
		inbound.Users[0].Username == "" || inbound.Users[0].Password == "" {
		return nil, errors.New("inbound must be one authenticated loopback socks listener")
	}
	server, err := netip.ParseAddr(outbound.Server)
	if outbound.Type != "tuic" || err != nil || outbound.ServerPort == 0 || outbound.Password == "" {
		return nil, errors.New("outbound must be a tuic server with an IP address")
	}
	userUUID, err := uuid.FromString(outbound.UUID)
	if err != nil {
		return nil, errors.New("invalid tuic uuid")
	}
	var udpStream bool
	switch outbound.UDPRelayMode {
	case "", "native":
	case "quic":
		udpStream = true
	default:
		return nil, errors.New("invalid udp_relay_mode")
	}
	heartbeat := 10 * time.Second
	if outbound.Heartbeat != "" {
		if heartbeat, err = time.ParseDuration(outbound.Heartbeat); err != nil || heartbeat <= 0 {
			return nil, errors.New("invalid heartbeat")
		}
	}
	idleTimeout := defaultIdleTimeout
	if outbound.IdleTimeout != "" {
		if idleTimeout, err = time.ParseDuration(outbound.IdleTimeout); err != nil || idleTimeout <= 0 {
			return nil, errors.New("invalid idle_timeout")
		}
	}
	idleClose := defaultIdleClose
	if outbound.IdleClose != "" {
		if idleClose, err = time.ParseDuration(outbound.IdleClose); err != nil || idleClose < 0 {
			return nil, errors.New("invalid idle_close")
		}
	}
	tlsConfig, err := newTLSConfig(outbound.TLS.Enabled, outbound.TLS.ServerName, outbound.TLS.ALPN, outbound.TLS.Certificate)
	if err != nil {
		return nil, err
	}
	level := strings.ToLower(options.Log.Level)
	svc := &service{
		ctx:           ctx,
		authenticator: auth.NewAuthenticator([]auth.User{{Username: inbound.Users[0].Username, Password: inbound.Users[0].Password}}),
		clientOpts: tuic.ClientOptions{
			ServerAddress:     M.SocksaddrFrom(server.Unmap(), outbound.ServerPort),
			UUID:              userUUID,
			Password:          outbound.Password,
			CongestionControl: outbound.CongestionControl,
			UDPStream:         udpStream,
			Heartbeat:         heartbeat,
			QUICOptions: qtls.QUICOptions{
				IdleTimeout: idleTimeout,
			},
		},
		tlsTemplate:    tlsConfig,
		protectControl: control.ProtectPath(outbound.ProtectPath),
		protectEnabled: outbound.ProtectPath != "",
		wakePath:       outbound.WakePath,
		idleClose:      idleClose,
		policy:         newStalePolicy(heartbeat, idleTimeout),
		verbose:        level == "debug" || level == "info" || level == "trace",
	}
	session, err := svc.newSessionLocked()
	if err != nil {
		return nil, err
	}
	svc.session = session
	listener, err := net.ListenTCP("tcp", net.TCPAddrFromAddrPort(netip.AddrPortFrom(listen, inbound.ListenPort)))
	if err != nil {
		svc.closeClient(os.ErrClosed)
		return nil, err
	}
	svc.listener = listener
	return svc, nil
}

func (s *service) newSessionLocked() (*clientSession, error) {
	clientCtx, clientCancel := context.WithCancel(s.ctx)
	session := &clientSession{
		ctx:    clientCtx,
		cancel: clientCancel,
	}
	opts := s.clientOpts
	opts.Context = clientCtx
	opts.TLSConfig = s.tlsTemplate.Clone()
	opts.Dialer = protectedDialer{
		control: s.protectControl,
		protect: s.protectEnabled,
		onDial:  func() { session.markDialed(s.watchSession) },
		onRx:    session.markRx,
	}
	client, err := tuic.NewClient(opts)
	if err != nil {
		clientCancel()
		return nil, err
	}
	session.client = client
	return session, nil
}

func (s *service) armGraceLocked(session *clientSession, baselineRxBoot int64, delay time.Duration) {
	if s.session != session || session.ctx.Err() != nil {
		return
	}
	deadline := time.Now().Add(delay)
	// Keep an already-tighter deadline only when its baseline is still current (new RX since the
	// previous wake invalidates an older grace timer across back-to-back lock/unlock cycles).
	if session.graceTimer != nil && !session.graceDeadline.IsZero() &&
		session.graceBaseline >= baselineRxBoot && !deadline.Before(session.graceDeadline) {
		return
	}
	if session.graceTimer != nil {
		session.graceTimer.Stop()
	}
	session.graceGen++
	gen := session.graceGen
	session.graceDeadline = deadline
	session.graceBaseline = baselineRxBoot
	session.graceTimer = time.AfterFunc(delay, func() {
		s.verifyGraceRx(session, gen, baselineRxBoot)
	})
}

func (s *service) verifyGraceRx(session *clientSession, gen uint64, baselineRxBoot int64) {
	s.mu.Lock()
	if session.graceGen != gen {
		s.mu.Unlock()
		return
	}
	session.graceTimer = nil
	session.graceDeadline = time.Time{}
	session.graceBaseline = 0
	if s.session != session || session.ctx.Err() != nil {
		s.mu.Unlock()
		return
	}
	if session.lastRxBoot() > baselineRxBoot {
		s.mu.Unlock()
		return
	}
	if s.idleTimer != nil {
		s.idleTimer.Stop()
		s.idleTimer = nil
	}
	s.idleGen++
	s.session = nil
	s.mu.Unlock()
	session.close(errors.New("stale session after wake"))
}

func (s *service) watchSession(session *clientSession) {
	ticker := time.NewTicker(sessionWatchInterval)
	defer ticker.Stop()
	for {
		select {
		case <-session.ctx.Done():
			return
		case <-ticker.C:
			nowBoot, nowMono := readClocks()
			state, _ := session.checkStale(nowBoot, nowMono, s.policy, false)
			if state != sessionStale {
				continue
			}
			s.mu.Lock()
			stopGraceLocked(session)
			if s.session == session {
				if s.idleTimer != nil {
					s.idleTimer.Stop()
					s.idleTimer = nil
				}
				s.idleGen++
				s.session = nil
			}
			s.mu.Unlock()
			session.close(errors.New("stale session"))
			return
		}
	}
}

func (s *service) evictIfStale() {
	nowBoot, nowMono := readClocks()
	s.mu.Lock()
	session := s.session
	if session == nil {
		s.mu.Unlock()
		return
	}
	state, lastRxBoot := session.checkStale(nowBoot, nowMono, s.policy, true)
	if state == sessionFresh {
		s.mu.Unlock()
		return
	}
	if state == sessionSuspect && session.activeConns > 0 {
		// Between server heartbeats with live streams: let the next heartbeat or dial prove liveness
		// instead of dropping a healthy Wi-Fi session.
		s.armGraceLocked(session, lastRxBoot, s.policy.wakeGrace)
		s.mu.Unlock()
		return
	}
	stopGraceLocked(session)
	if s.idleTimer != nil {
		s.idleTimer.Stop()
		s.idleTimer = nil
	}
	s.idleGen++
	s.session = nil
	s.mu.Unlock()
	session.close(errors.New("stale session"))
}

func (s *service) acquireClient() (*clientSession, error) {
	nowBoot, nowMono := readClocks()
	var stale *clientSession
	s.mu.Lock()
	if s.ctx.Err() != nil {
		s.mu.Unlock()
		return nil, s.ctx.Err()
	}
	if s.idleTimer != nil {
		s.idleTimer.Stop()
		s.idleTimer = nil
	}
	s.idleGen++
	if s.session != nil {
		state, lastRxBoot := s.session.checkStale(nowBoot, nowMono, s.policy, true)
		if state == sessionStale || (state == sessionSuspect && s.session.activeConns == 0) {
			stopGraceLocked(s.session)
			stale = s.session
			s.session = nil
		} else if state == sessionSuspect {
			// A live stream may still be healthy on Wi-Fi, while this caller is sending a QUIC
			// frame immediately; evict in dialGrace (3s) only if no server packet arrives.
			s.armGraceLocked(s.session, lastRxBoot, s.policy.dialGrace)
		}
	}
	if s.session == nil {
		session, err := s.newSessionLocked()
		if err != nil {
			s.mu.Unlock()
			if stale != nil {
				go stale.close(errors.New("stale session"))
			}
			return nil, err
		}
		s.session = session
	}
	session := s.session
	session.activeConns++
	s.mu.Unlock()
	if stale != nil {
		go stale.close(errors.New("stale session"))
	}
	return session, nil
}

func (s *service) releaseClient(session *clientSession) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if session.activeConns > 0 {
		session.activeConns--
	}
	if s.session == session && session.activeConns == 0 && s.idleClose > 0 && s.ctx.Err() == nil {
		s.idleGen++
		gen := s.idleGen
		if s.idleTimer != nil {
			s.idleTimer.Stop()
		}
		s.idleTimer = time.AfterFunc(s.idleClose, func() {
			s.closeIfIdle(gen, session)
		})
	}
}

func (s *service) closeIfIdle(gen uint64, target *clientSession) {
	s.mu.Lock()
	if s.idleGen != gen || s.session != target || target.activeConns != 0 {
		s.mu.Unlock()
		return
	}
	stopGraceLocked(target)
	s.session = nil
	s.idleTimer = nil
	s.mu.Unlock()
	target.close(errors.New("idle"))
}

func (s *service) closeClient(err error) {
	s.mu.Lock()
	if s.idleTimer != nil {
		s.idleTimer.Stop()
		s.idleTimer = nil
	}
	s.idleGen++
	session := s.session
	s.session = nil
	stopGraceLocked(session)
	s.mu.Unlock()
	if session != nil {
		session.close(err)
	}
}

func (s *service) listenWake(ctx context.Context, path string) {
	const maxConsecutiveFailures = 5
	backoff := 250 * time.Millisecond
	for failures := 0; failures < maxConsecutiveFailures && ctx.Err() == nil; {
		conn, err := (&net.Dialer{Timeout: 2 * time.Second}).DialContext(ctx, "unix", path)
		if err != nil {
			s.logError("connect wake path", err)
			failures++
			select {
			case <-ctx.Done():
				return
			case <-time.After(backoff):
				backoff *= 2
				continue
			}
		}
		stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
		received := false
		var buf [16]byte
		for {
			n, readErr := conn.Read(buf[:])
			if n > 0 {
				received = true
				failures = 0
				backoff = 250 * time.Millisecond
				s.evictIfStale()
			}
			if readErr != nil {
				break
			}
		}
		stop()
		_ = conn.Close()
		if ctx.Err() != nil {
			return
		}
		if !received {
			failures++
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(backoff):
			backoff = min(backoff*2, 4*time.Second)
		}
	}
}

func (s *service) serve(ctx context.Context) error {
	defer s.closeClient(os.ErrClosed)
	if s.wakePath != "" {
		go s.listenWake(ctx, s.wakePath)
	}
	go func() {
		<-ctx.Done()
		_ = s.listener.Close()
		s.closeClient(os.ErrClosed)
	}()
	for {
		conn, err := s.listener.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			var netErr net.Error
			if errors.As(err, &netErr) && netErr.Timeout() {
				continue
			}
			return err
		}
		go s.handle(ctx, conn)
	}
}

func (s *service) handle(ctx context.Context, conn net.Conn) {
	onClose := func(error) {}
	err := socks.HandleConnectionEx(ctx, conn, std_bufio.NewReader(conn), s.authenticator, s, s, udpTimeout, M.SocksaddrFromNet(conn.RemoteAddr()), onClose)
	N.CloseOnHandshakeFailure(conn, onClose, err)
	if err != nil && s.verbose {
		fmt.Fprintln(os.Stderr, "ERROR socks:", err)
	}
}

// ListenPacket opens the SOCKS5 UDP relay socket. It stays on loopback and is never protected.
func (s *service) ListenPacket(listenConfig net.ListenConfig, ctx context.Context, network string, address string) (net.PacketConn, error) {
	return listenConfig.ListenPacket(ctx, network, address)
}

func (s *service) NewConnectionEx(ctx context.Context, conn net.Conn, _ M.Socksaddr, destination M.Socksaddr, onClose N.CloseHandlerFunc) {
	session, err := s.acquireClient()
	if err != nil {
		N.CloseOnHandshakeFailure(conn, onClose, err)
		s.logError("open connection", err)
		return
	}
	defer s.releaseClient(session)
	remote, err := session.client.DialConn(ctx, destination)
	if err == nil {
		// TUIC sends its CONNECT header lazily with the first payload. Send it now
		// so server-first protocols (SMTP, SSH banners) do not wait for the client.
		_, err = remote.Write(nil)
		if err != nil {
			remote.Close()
		}
	}
	if err != nil {
		N.CloseOnHandshakeFailure(conn, onClose, err)
		s.logError("open connection", err)
		return
	}
	if err = N.ReportConnHandshakeSuccess(conn, remote); err != nil {
		conn.Close()
		remote.Close()
		return
	}
	err = bufio.CopyConn(ctx, conn, remote)
	onClose(err)
}

func (s *service) NewPacketConnectionEx(ctx context.Context, conn N.PacketConn, _ M.Socksaddr, _ M.Socksaddr, onClose N.CloseHandlerFunc) {
	session, err := s.acquireClient()
	if err != nil {
		N.CloseOnHandshakeFailure(conn, onClose, err)
		s.logError("open packet connection", err)
		return
	}
	defer s.releaseClient(session)
	remote, err := session.client.ListenPacket(ctx)
	if err != nil {
		N.CloseOnHandshakeFailure(conn, onClose, err)
		s.logError("open packet connection", err)
		return
	}
	if err = N.ReportPacketConnHandshakeSuccess(conn, remote); err != nil {
		conn.Close()
		remote.Close()
		return
	}
	err = bufio.CopyPacketConn(ctx, conn, bufio.NewPacketConn(remote))
	onClose(err)
}

func (s *service) logError(operation string, err error) {
	if s.verbose {
		fmt.Fprintln(os.Stderr, "ERROR", operation+":", err)
	}
}

var _ N.ReadCounter = (*rxActivityConn)(nil)

type rxActivityConn struct {
	net.Conn
	onRead N.CountFunc
}

func (c *rxActivityConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if n > 0 && c.onRead != nil {
		c.onRead(int64(n))
	}
	return n, err
}

func (c *rxActivityConn) UnwrapReader() (io.Reader, []N.CountFunc) {
	if c.onRead == nil {
		return c.Conn, nil
	}
	return c.Conn, []N.CountFunc{c.onRead}
}

// protectedDialer opens the QUIC socket to the TUIC server. Every socket is
// handed to the app over protect_path before use, so it bypasses the VPN.
type protectedDialer struct {
	control control.Func
	protect bool
	onDial  func()
	onRx    N.CountFunc
}

func (d protectedDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if N.NetworkName(network) != N.NetworkUDP || !destination.IsIP() {
		return nil, errors.New("only UDP to an IP address is supported")
	}
	if d.onDial != nil {
		d.onDial()
	}
	dialer := net.Dialer{Timeout: dialTimeout}
	if d.protect {
		dialer.Control = d.control
	}
	conn, err := dialer.DialContext(ctx, "udp", destination.String())
	if err != nil {
		return nil, err
	}
	if d.onRx != nil {
		return &rxActivityConn{Conn: conn, onRead: d.onRx}, nil
	}
	return conn, nil
}

func (d protectedDialer) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, errors.New("unsupported")
}

// pinnedTLS trusts only the CA pinned by the Levik profile. QUIC reads the
// standard configuration through STDConfig; TCP TLS is never used.
type pinnedTLS struct {
	config  *tls.Config
	timeout time.Duration
}

func newTLSConfig(enabled bool, serverName string, alpn []string, certificates []string) (aTLS.Config, error) {
	if !enabled || serverName == "" || len(alpn) == 0 || len(certificates) != 1 {
		return nil, errors.New("tls with server_name, alpn and one pinned certificate is required")
	}
	roots := x509.NewCertPool()
	if !roots.AppendCertsFromPEM([]byte(certificates[0])) {
		return nil, errors.New("invalid pinned certificate")
	}
	return &pinnedTLS{
		config:  &tls.Config{ServerName: serverName, NextProtos: alpn, RootCAs: roots, MinVersion: tls.VersionTLS13},
		timeout: dialTimeout,
	}, nil
}

func (c *pinnedTLS) ServerName() string                        { return c.config.ServerName }
func (c *pinnedTLS) SetServerName(serverName string)           { c.config.ServerName = serverName }
func (c *pinnedTLS) NextProtos() []string                      { return c.config.NextProtos }
func (c *pinnedTLS) SetNextProtos(nextProto []string)          { c.config.NextProtos = nextProto }
func (c *pinnedTLS) HandshakeTimeout() time.Duration           { return c.timeout }
func (c *pinnedTLS) SetHandshakeTimeout(timeout time.Duration) { c.timeout = timeout }
func (c *pinnedTLS) STDConfig() (*aTLS.STDConfig, error)       { return c.config, nil }
func (c *pinnedTLS) Clone() aTLS.Config {
	return &pinnedTLS{config: c.config.Clone(), timeout: c.timeout}
}

func (c *pinnedTLS) Client(net.Conn) (aTLS.Conn, error) {
	return nil, errors.New("TLS over TCP is not supported")
}
