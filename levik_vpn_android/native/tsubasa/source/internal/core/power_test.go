package core

import (
	"bytes"
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"

	"github.com/AFK-in-RL/tsubasa/relay"
	"github.com/AFK-in-RL/tsubasa/sizing"

	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
)

func TestTurboBackoffAndEpochReset(t *testing.T) {
	var b turboBackoff

	// path_failed: 10s -> 30s -> 60s -> 5m (capped)
	wantPath := []time.Duration{10 * time.Second, 30 * time.Second, time.Minute, 5 * time.Minute, 5 * time.Minute}
	for i, want := range wantPath {
		if got := b.cooldown("path_failed", false); got != want {
			t.Fatalf("path_failed step %d: got %v want %v", i, got, want)
		}
	}

	// no_gain / bind_failed / offer_denied / transit_failed: 60s -> 2m -> 5m -> 10m (capped)
	wantFail := []time.Duration{time.Minute, 2 * time.Minute, 5 * time.Minute, 10 * time.Minute, 10 * time.Minute}
	reasons := []string{"no_gain", "bind_failed", "offer_denied", "transit_failed", "no_gain"}
	for i, want := range wantFail {
		if got := b.cooldown(reasons[i], false); got != want {
			t.Fatalf("%s step %d: got %v want %v", reasons[i], i, got, want)
		}
	}

	// Unproven idle gets 20s anti-flap cooldown; proven idle gets 0s and resets streaks.
	if got := b.cooldown("idle", false); got != 20*time.Second {
		t.Fatalf("unproven idle cooldown: got %v want 20s", got)
	}
	if got := b.cooldown("idle", true); got != 0 {
		t.Fatalf("proven idle cooldown: got %v want 0", got)
	}
	if got := b.cooldown("path_failed", false); got != 10*time.Second {
		t.Fatalf("expected proven idle to reset path_failed streak, got %v", got)
	}
	if got := b.cooldown("no_gain", false); got != time.Minute {
		t.Fatalf("expected proven idle to reset fail streak, got %v", got)
	}

	// Explicit epoch reset clears streaks immediately.
	b.reset()
	if got := b.cooldown("path_failed", false); got != 10*time.Second {
		t.Fatalf("after reset path_failed: got %v want 10s", got)
	}
	if got := b.cooldown("no_gain", false); got != time.Minute {
		t.Fatalf("after reset no_gain: got %v want 1m", got)
	}
	if got := b.cooldown("power_save", false); got != 0 {
		t.Fatalf("power_save cooldown: got %v want 0", got)
	}
}

func TestPresetsCalibrationIntervalAndTransitKeepalive(t *testing.T) {
	_, psk := newRandomPSK(t)
	for _, preset := range hostapi.SupportedPresetIDs() {
		raw := buildTestConfigJSON(t, "calib_preset", "127.0.0.1", []int{44301}, psk, preset)
		cfg, err := hostapi.ParseConfig(raw)
		if err != nil {
			t.Fatalf("ParseConfig(%s): %v", preset, err)
		}
		rc, _, err := hostapi.BuildRelayConfig(cfg)
		cfg.Wipe()
		if err != nil {
			t.Fatalf("BuildRelayConfig(%s): %v", preset, err)
		}
		hostapi.WipeBytes(rc.PSK)
		if rc.Calib.Interval != 30*time.Minute {
			t.Fatalf("preset %s Calib.Interval=%v want 30m", preset, rc.Calib.Interval)
		}
	}

	tc, err := hostapi.TransitConfig(netip.MustParseAddrPort("192.0.2.2:17445"), psk)
	if err != nil {
		t.Fatalf("TransitConfig: %v", err)
	}
	defer tc.Wipe()
	if tc.Keepalive != 25*time.Second {
		t.Fatalf("TransitConfig Keepalive=%v want 25s", tc.Keepalive)
	}
}

func TestStartTurboEventDrivenIdleSleepAndWake(t *testing.T) {
	origTick := turboTickInterval
	turboTickInterval = 30 * time.Millisecond
	t.Cleanup(func() { turboTickInterval = origTick })

	key, encoded := newRandomPSK(t)
	var offerCalls atomic.Int32
	addr, _, stop := startTestTsubasaServer(t, relay.Config{
		Peers:   []relay.Peer{{Name: "idle_sleep", PSK: key, StreamsOnly: true}},
		Streams: true, MaxWire: 1452, Win: sizing.Window{Lo: 312, Hi: 532}, Policy: sizing.Auto,
		Dial: func(_ context.Context, network, target string) (net.Conn, error) {
			if network != "tcp" || target != offerTarget {
				return nil, relay.ErrNoStreams
			}
			offerCalls.Add(1)
			c, w := net.Pipe()
			go func() {
				defer w.Close()
				_ = w.SetDeadline(time.Now().Add(2 * time.Second))
				var req struct {
					Version int
					Nonce   string
				}
				if json.NewDecoder(w).Decode(&req) == nil {
					_ = json.NewEncoder(w).Encode(map[string]any{"version": 1, "nonce": req.Nonce, "enabled": false})
				}
			}()
			return c, nil
		},
	})
	defer stop()

	oldRoutes := TurboRoutes
	TurboRoutes = addr.String() + "=127.0.0.2:17445"
	t.Cleanup(func() { TurboRoutes = oldRoutes })

	mgr := NewManager()
	raw := buildTestConfigJSON(t, "idle_sleep", "127.0.0.1", []int{addr.Port}, encoded, hostapi.PresetBalancedV1)
	h, _, err := mgr.Prepare(raw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	defer func() { _ = mgr.Stop(h, 3000) }()
	if _, err := mgr.Start(h, 10000); err != nil {
		t.Fatalf("Start: %v", err)
	}
	sess, err := mgr.lookupActive(h)
	if err != nil {
		t.Fatalf("lookupActive: %v", err)
	}

	// After 3 idle ticks (90ms), startTurbo must stop its ticker and enter sleeping=true.
	deadline := time.Now().Add(2 * time.Second)
	for !sess.turbo.sleeping.Load() && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if !sess.turbo.sleeping.Load() {
		t.Fatalf("expected startTurbo to enter zero-wakeup idle sleep")
	}
	if offerCalls.Load() != 0 {
		t.Fatalf("unexpected offer calls while idle: %d", offerCalls.Load())
	}

	// Simulating application traffic wakes startTurbo immediately and triggers a Turbo offer.
	sess.turbo.bytes.Add(1 << 20)
	sess.noteActivity()

	deadline = time.Now().Add(2 * time.Second)
	for offerCalls.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if offerCalls.Load() != 1 {
		t.Fatalf("expected traffic wakeup to trigger exactly 1 Turbo attempt, got %d", offerCalls.Load())
	}
}

func TestTurboPowerModeSuppressionAndDozeTeardown(t *testing.T) {
	origTick := turboTickInterval
	turboTickInterval = 30 * time.Millisecond
	t.Cleanup(func() { turboTickInterval = origTick })

	tcpEcho, closeEcho := startLoopbackTCPEcho(t)
	defer closeEcho()

	key, encoded := newRandomPSK(t)
	var offerCalls atomic.Int32
	offerStarted := make(chan struct{}, 4)
	releaseOffer := make(chan struct{})
	addr, _, stop := startTestTsubasaServer(t, relay.Config{
		Peers:   []relay.Peer{{Name: "power_mode", PSK: key, StreamsOnly: true}},
		Streams: true, MaxWire: 1452, Win: sizing.Window{Lo: 312, Hi: 532}, Policy: sizing.Auto,
		Dial: func(ctx context.Context, network, target string) (net.Conn, error) {
			if target == offerTarget {
				offerCalls.Add(1)
				select {
				case offerStarted <- struct{}{}:
				default:
				}
				c, w := net.Pipe()
				go func() {
					defer w.Close()
					select {
					case <-releaseOffer:
					case <-ctx.Done():
					case <-time.After(2 * time.Second):
					}
				}()
				return c, nil
			}
			return (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, network, target)
		},
	})
	defer stop()
	defer close(releaseOffer)

	oldRoutes := TurboRoutes
	TurboRoutes = addr.String() + "=127.0.0.2:17445"
	t.Cleanup(func() { TurboRoutes = oldRoutes })

	mgr := NewManager()
	raw := buildTestConfigJSON(t, "power_mode", "127.0.0.1", []int{addr.Port}, encoded, hostapi.PresetBalancedV1)
	h, prep, err := mgr.Prepare(raw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	defer func() { _ = mgr.Stop(h, 3000) }()

	// Invalid handle rejected.
	if err := mgr.SetPowerMode(0, hostapi.PowerScreenOff); hostapi.AsHostError(err).Code != hostapi.CodeInvalidHandle {
		t.Fatalf("expected CodeInvalidHandle, got %v", err)
	}

	// Set PowerPrimaryCell BEFORE Start -> no Turbo trial may start under burst.
	if err := mgr.SetPowerMode(h, hostapi.PowerPrimaryCell); err != nil {
		t.Fatalf("SetPowerMode(PowerPrimaryCell): %v", err)
	}
	if _, err := mgr.Start(h, 10000); err != nil {
		t.Fatalf("Start: %v", err)
	}
	sess, err := mgr.lookupActive(h)
	if err != nil {
		t.Fatalf("lookupActive: %v", err)
	}

	for _, tc := range []struct {
		mode   uint32
		reason string
	}{
		{hostapi.PowerPrimaryCell, "primary_cellular"},
		{hostapi.PowerScreenOff, "screen_off"},
		{hostapi.PowerDozeOrSaver, "power_save"},
	} {
		if err := mgr.SetPowerMode(h, tc.mode); err != nil {
			t.Fatalf("SetPowerMode(%d): %v", tc.mode, err)
		}
		deadline := time.Now().Add(time.Second)
		var st hostapi.StatsResponse
		for time.Now().Before(deadline) {
			st, _ = mgr.Stats(h)
			if st.TurboReason == tc.reason {
				break
			}
			time.Sleep(10 * time.Millisecond)
		}
		if st.TurboState != "waiting" || st.TurboReason != tc.reason {
			t.Fatalf("mode %d: got state=%q reason=%q want waiting/%s", tc.mode, st.TurboState, st.TurboReason, tc.reason)
		}
		sess.turbo.bytes.Add(2 << 20)
		sess.noteActivity()
		time.Sleep(120 * time.Millisecond)
		if offerCalls.Load() != 0 {
			t.Fatalf("mode %d (%s) must suppress Turbo trials, got %d offers", tc.mode, tc.reason, offerCalls.Load())
		}
	}

	// Clear power flags -> Turbo activates on next burst!
	if err := mgr.SetPowerMode(h, hostapi.PowerInteractive); err != nil {
		t.Fatalf("SetPowerMode(Interactive): %v", err)
	}
	time.Sleep(40 * time.Millisecond)
	sess.turbo.bytes.Add(2 << 20)
	sess.noteActivity()
	select {
	case <-offerStarted:
	case <-time.After(2 * time.Second):
		t.Fatalf("expected Turbo trial to start after returning to interactive mode")
	}

	// Triggering PowerDozeOrSaver while Turbo is active cancels the trial cleanly
	// without bumping epoch and keeps the primary tunnel healthy!
	sess.turbo.mu.Lock()
	epochBefore := sess.turbo.epoch
	sess.turbo.mu.Unlock()
	if err := mgr.SetPowerMode(h, hostapi.PowerDozeOrSaver); err != nil {
		t.Fatalf("SetPowerMode(DozeOrSaver): %v", err)
	}
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		st, _ := mgr.Stats(h)
		if st.TurboState == "waiting" && st.TurboReason == "power_save" {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	st, _ := mgr.Stats(h)
	if !st.Connected || st.TurboState != "waiting" || st.TurboReason != "power_save" {
		t.Fatalf("expected clean power_save teardown with primary connected, got %+v", st)
	}
	sess.turbo.mu.Lock()
	epochAfter := sess.turbo.epoch
	sess.turbo.mu.Unlock()
	if epochAfter != epochBefore {
		t.Fatalf("PowerDozeOrSaver must not bump epoch: before=%d after=%d", epochBefore, epochAfter)
	}

	// Primary tunnel must continue passing TCP traffic cleanly.
	proxyAddr := net.JoinHostPort(prep.ListenHost, itoaPort(prep.ListenPort))
	got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, []byte("primary-alive-after-doze"))
	if string(got) != "primary-alive-after-doze" {
		t.Fatalf("primary tunnel echo mismatch: %q", got)
	}
}

func TestTransitBridgeExpiryTimerAndRenewal(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	b := &bridge{
		ctx:     ctx,
		cancel:  cancel,
		renewCh: make(chan struct{}, 1),
	}
	// Unix second granularity: set initial expiry to now+1s, then immediately renew to now+2s.
	nowSec := time.Now().Unix()
	b.expiry.Store(nowSec + 1)

	done := make(chan struct{})
	go func() {
		defer close(done)
		b.watchExpiry()
	}()

	// Renew extends deadline before the initial expiry fires.
	b.renew(nowSec + 2)
	select {
	case <-done:
		t.Fatalf("watchExpiry exited prematurely before renewed deadline")
	case <-time.After(1100 * time.Millisecond):
	}
	if !b.live() {
		t.Fatalf("expected bridge to remain live after renewal")
	}

	// Should exit promptly once renewed deadline passes (without 250ms polling ticker).
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatalf("watchExpiry did not trigger at renewed deadline")
	}
	if b.live() {
		t.Fatalf("expected bridge to be cancelled after expiry")
	}
}

func TestOwnedPSKsBoundedAcrossRebinds(t *testing.T) {
	pskRaw, pskEnc := newRandomPSK(t)
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers:          []relay.Peer{{Name: "psk_bound", PSK: pskRaw, StreamsOnly: true}},
		Streams:        true,
		ClientToClient: false,
		MaxWire:        1452,
		Win:            sizing.Window{Lo: 312, Hi: 532},
		Policy:         sizing.Auto,
	})
	defer stopSrv()

	mgr := NewManager()
	raw := buildTestConfigJSON(t, "psk_bound", "127.0.0.1", []int{srvAddr.Port}, pskEnc, hostapi.PresetBalancedV1)
	h, _, err := mgr.Prepare(raw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	if _, err := mgr.Start(h, 10000); err != nil {
		_ = mgr.Stop(h, 3000)
		t.Fatalf("Start: %v", err)
	}
	sess, err := mgr.lookupActive(h)
	if err != nil {
		t.Fatalf("lookupActive: %v", err)
	}

	for i := 0; i < 4; i++ {
		if err := mgr.NetworkChanged(h, 5000); err != nil {
			t.Fatalf("NetworkChanged #%d: %v", i, err)
		}
		if err := mgr.Wake(h, 5000); err != nil {
			t.Fatalf("Wake #%d: %v", i, err)
		}
	}

	sess.mu.Lock()
	count := len(sess.ownedPSKs)
	sess.mu.Unlock()
	if count != 1 {
		t.Fatalf("expected O(1) ownedPSKs count == 1 across 8 rebinds, got %d", count)
	}

	if err := mgr.Stop(h, 3000); err != nil {
		t.Fatalf("Stop: %v", err)
	}
	sess.mu.Lock()
	afterStop := len(sess.ownedPSKs)
	sess.mu.Unlock()
	if afterStop != 0 {
		t.Fatalf("expected ownedPSKs wiped on Stop, got %d", afterStop)
	}
}

func TestOverlayIdleKeepaliveSuspensionAndNoMultiPortProbing(t *testing.T) {
	tcpEcho, closeEcho := startLoopbackTCPEcho(t)
	defer closeEcho()

	// Backup port decoy: in Paths==1 mode with [livePort, decoyPort], exploreLoop/holdEach
	// must NOT open sockets or blast probe packets to decoyPort after traffic flows.
	decoy, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP decoy: %v", err)
	}
	defer decoy.Close()
	decoyPort := decoy.LocalAddr().(*net.UDPAddr).Port

	var decoyHits atomic.Int32
	go func() {
		buf := make([]byte, 2048)
		for {
			if _, _, rerr := decoy.ReadFromUDP(buf); rerr != nil {
				return
			}
			decoyHits.Add(1)
		}
	}()

	pskRaw, pskEnc := newRandomPSK(t)
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers:          []relay.Peer{{Name: "overlay_power", PSK: pskRaw, StreamsOnly: true}},
		Streams:        true,
		ClientToClient: false,
		MaxWire:        1452,
		Win:            sizing.Window{Lo: 312, Hi: 532},
		Policy:         sizing.Auto,
		Dial: func(ctx context.Context, network, target string) (net.Conn, error) {
			return (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, network, target)
		},
	})
	defer stopSrv()

	// 1. Test multi-port config with Paths==1 via Manager: zero probe traffic to backup port.
	mgr := NewManager()
	raw := buildTestConfigJSON(t, "overlay_multiport", "127.0.0.1", []int{srvAddr.Port, decoyPort}, pskEnc, hostapi.PresetBalancedV1)
	h, prep, err := mgr.Prepare(raw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	if _, err := mgr.Start(h, 10000); err != nil {
		_ = mgr.Stop(h, 3000)
		t.Fatalf("Start: %v", err)
	}
	sess, err := mgr.lookupActive(h)
	if err != nil {
		t.Fatalf("lookupActive: %v", err)
	}
	hasOverlay := sess.powerClient.Load() != nil

	decoyHits.Store(0)
	proxyAddr := net.JoinHostPort(prep.ListenHost, itoaPort(prep.ListenPort))
	if got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, bytes.Repeat([]byte("a"), 32<<10)); len(got) != 32<<10 {
		t.Fatalf("echo length mismatch: %d", len(got))
	}
	time.Sleep(250 * time.Millisecond)
	if hasOverlay && decoyHits.Load() != 0 {
		t.Fatalf("Paths==1 multi-port config probed backup port %d (%d packets)", decoyPort, decoyHits.Load())
	}
	if err := mgr.Stop(h, 3000); err != nil {
		t.Fatalf("Stop: %v", err)
	}

	// 2. Direct overlay keepalive test with short keepalive (60ms) to verify:
	//    (a) fresh balanced-v1 session BEFORE first stream does NOT pause keepalives
	//        (server ss.comesBack is still false; pausing would starve past server idle timeout),
	//    (b) after a stream completes on the current link, zero-stream idle pauses keepalives (0 wire TX),
	//    (c) waking from paused rest sends an IMMEDIATE probe on the wire (even with long 5s beat),
	//    (d) after client.Take() rebind, per-link streamsUsed resets so keepalives stay active until
	//        a stream runs on the new link,
	//    (e) while a stream is open, relaxed beat slows keepalives without pausing.
	cfg, err := hostapi.ParseConfig(buildTestConfigJSON(t, "ka_overlay", "127.0.0.1", []int{srvAddr.Port}, pskEnc, hostapi.PresetBalancedV1))
	if err != nil {
		t.Fatalf("ParseConfig: %v", err)
	}
	defer cfg.Wipe()
	rc, _, err := hostapi.BuildRelayConfig(cfg)
	if err != nil {
		t.Fatalf("BuildRelayConfig: %v", err)
	}
	defer hostapi.WipeBytes(rc.PSK)
	rc.Calibrate = false

	var wire wireCounters
	rc.Control = makeSocketControl(&wire, false, func(fd int32) int32 {
		if fd >= 0 {
			return MobileNetwork
		}
		return 0
	}, nil, nil, nil, nil)

	pktIO := newStreamsOnlyPacketIO()
	defer pktIO.Close()
	client := relay.NewPacketClient(pktIO, []*net.UDPAddr{srvAddr}, rc, 60*time.Millisecond)
	pc, ok := any(client).(levikPowerClient)
	if !ok {
		// Plain uninstrumented build without scripts/relay-overlay.py.
		return
	}

	var allowIdle atomic.Bool
	var relaxedNs atomic.Int64
	pc.SetLevikPower(
		func() bool { return allowIdle.Load() },
		func() time.Duration { return time.Duration(relaxedNs.Load()) },
	)

	ctx, cancel := context.WithCancel(context.Background())
	defer func() {
		cancel()
		_ = pktIO.Close()
		client.Wait()
	}()
	if err := client.Start(ctx); err != nil {
		t.Fatalf("client.Start: %v", err)
	}

	// (a) Fresh balanced-v1 session before any stream must NOT pause keepalives even if allowIdle=true.
	allowIdle.Store(true)
	time.Sleep(220 * time.Millisecond)
	if pc.LevikKeepalivePaused() {
		t.Fatalf("fresh balanced-v1 session paused keepalives before any stream established server comesBack")
	}

	// Open and close one stream so server sets ss.comesBack = true (CapBack rest) on this link.
	allowIdle.Store(false)
	st1, err := client.OpenStream(tcpEcho.String())
	if err != nil {
		t.Fatalf("OpenStream #1: %v", err)
	}
	if _, err := st1.Write([]byte("hello")); err != nil {
		t.Fatalf("write #1: %v", err)
	}
	buf := make([]byte, 5)
	if _, err := st1.Read(buf); err != nil || string(buf) != "hello" {
		t.Fatalf("read #1: %q err=%v", buf, err)
	}
	_ = st1.Close()

	// (b) Allow idle rest with 0 open streams -> keepaliveLoop must pause promptly and emit 0 wire TX.
	allowIdle.Store(true)
	deadline := time.Now().Add(2 * time.Second)
	for !pc.LevikKeepalivePaused() && time.Now().Before(deadline) {
		time.Sleep(15 * time.Millisecond)
	}
	if !pc.LevikKeepalivePaused() {
		t.Fatalf("expected keepaliveLoop to pause during zero-stream idle rest")
	}
	time.Sleep(100 * time.Millisecond) // let any trailing stream FIN/ACK settle
	txBeforePause := wire.snapshot().DirectUp
	time.Sleep(250 * time.Millisecond) // >4 keepalive periods at 60ms
	txDuringPause := wire.snapshot().DirectUp - txBeforePause
	if txDuringPause != 0 {
		t.Fatalf("expected 0 wire TX bytes during paused keepalive idle rest, got %d", txDuringPause)
	}

	// (c) Waking from paused rest must send an IMMEDIATE keepalive probe on the wire
	// instead of waiting another long beat (set relaxedNs=5s to prove it fires immediately).
	allowIdle.Store(false)
	relaxedNs.Store(int64(5 * time.Second))
	txBeforeWake := wire.snapshot().DirectUp
	pc.LevikWakeKeepalive()
	deadline = time.Now().Add(500 * time.Millisecond)
	for (pc.LevikKeepalivePaused() || wire.snapshot().DirectUp == txBeforeWake) && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if pc.LevikKeepalivePaused() {
		t.Fatalf("expected keepaliveLoop to exit paused state on LevikWakeKeepalive")
	}
	if wire.snapshot().DirectUp == txBeforeWake {
		t.Fatalf("expected immediate keepalive probe upon waking from paused rest")
	}
	relaxedNs.Store(0)

	// (d) After Take() rebind (new link.Link), per-link streamsUsed resets so keepalives must NOT
	// pause again before a stream runs on the rebound session.
	takeCfg := rc
	takeCfg.PSK = append([]byte(nil), rc.PSK...)
	defer hostapi.WipeBytes(takeCfg.PSK)
	if err := client.Take(takeCfg, 60*time.Millisecond); err != nil {
		t.Fatalf("client.Take: %v", err)
	}
	allowIdle.Store(true)
	time.Sleep(220 * time.Millisecond)
	if pc.LevikKeepalivePaused() {
		t.Fatalf("rebound balanced-v1 session paused keepalives before a stream established server comesBack on new link")
	}

	// Opening a new stream works cleanly and keeps keepalives unpaused under relaxed beat.
	allowIdle.Store(false)
	st2, err := client.OpenStream(tcpEcho.String())
	if err != nil {
		t.Fatalf("OpenStream #2 after rebind: %v", err)
	}
	defer st2.Close()
	if _, err := st2.Write([]byte("woken")); err != nil {
		t.Fatalf("write #2: %v", err)
	}
	buf2 := make([]byte, 5)
	if _, err := st2.Read(buf2); err != nil || string(buf2) != "woken" {
		t.Fatalf("read #2: %q err=%v", buf2, err)
	}

	// (e) While a stream is open, even if allowIdle=true and relaxed beat=500ms, keepalive must NOT pause
	// and must send far fewer keepalive bytes than the 60ms interactive beat.
	allowIdle.Store(true)
	relaxedNs.Store(int64(500 * time.Millisecond))
	pc.LevikWakeKeepalive()
	time.Sleep(80 * time.Millisecond)
	txBeforeRelaxed := wire.snapshot().DirectUp
	time.Sleep(250 * time.Millisecond) // shorter than 500ms*0.7 = 350ms min jittered relaxed beat
	txDuringRelaxed := wire.snapshot().DirectUp - txBeforeRelaxed
	if pc.LevikKeepalivePaused() {
		t.Fatalf("keepaliveLoop must NOT pause while a stream is open")
	}
	if txDuringRelaxed != 0 {
		t.Fatalf("expected relaxed 500ms keepalive not to fire within 250ms, sent %d bytes", txDuringRelaxed)
	}
}

func TestManagerInteractiveModeNeverSuspendsKeepalive(t *testing.T) {
	origIdle := idleKeepaliveRestAfter
	idleKeepaliveRestAfter = 40 * time.Millisecond
	t.Cleanup(func() { idleKeepaliveRestAfter = origIdle })

	tcpEcho, closeEcho := startLoopbackTCPEcho(t)
	defer closeEcho()

	pskRaw, pskEnc := newRandomPSK(t)
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers:          []relay.Peer{{Name: "interactive_ka", PSK: pskRaw, StreamsOnly: true}},
		Streams:        true,
		ClientToClient: false,
		MaxWire:        1452,
		Win:            sizing.Window{Lo: 312, Hi: 532},
		Policy:         sizing.Auto,
		Dial: func(ctx context.Context, network, target string) (net.Conn, error) {
			return (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, network, target)
		},
	})
	defer stopSrv()

	mgr := NewManager()
	raw := buildTestConfigJSON(t, "interactive_ka", "127.0.0.1", []int{srvAddr.Port}, pskEnc, hostapi.PresetBalancedV1)
	h, prep, err := mgr.Prepare(raw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	defer func() { _ = mgr.Stop(h, 3000) }()
	if _, err := mgr.Start(h, 10000); err != nil {
		t.Fatalf("Start: %v", err)
	}
	sess, err := mgr.lookupActive(h)
	if err != nil {
		t.Fatalf("lookupActive: %v", err)
	}
	pcPtr := sess.powerClient.Load()
	if pcPtr == nil {
		return // Plain uninstrumented build without overlay.
	}

	// Run one stream so server comesBack=true, then wait past idleKeepaliveRestAfter.
	proxyAddr := net.JoinHostPort(prep.ListenHost, itoaPort(prep.ListenPort))
	if got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, []byte("ping")); string(got) != "ping" {
		t.Fatalf("echo mismatch: %q", got)
	}
	time.Sleep(100 * time.Millisecond)

	// Re-attach with a tiny test keepalive via Take so keepaliveLoop evaluates within ~60ms.
	takeCfg := sess.relayCfg
	takeCfg.PSK = sess.sessionTakePSK()
	if err := sess.client.Take(takeCfg, 60*time.Millisecond); err != nil {
		t.Fatalf("Take: %v", err)
	}
	// Run one stream on the new link so comesBack=true on this link too.
	if got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, []byte("ping2")); string(got) != "ping2" {
		t.Fatalf("echo2 mismatch: %q", got)
	}
	time.Sleep(220 * time.Millisecond)

	// In PowerInteractive (or PowerPrimaryCell alone), keepalive MUST NOT suspend.
	if (*pcPtr).LevikKeepalivePaused() {
		t.Fatalf("keepalive must NOT suspend in interactive mode")
	}
	if err := mgr.SetPowerMode(h, hostapi.PowerPrimaryCell); err != nil {
		t.Fatalf("SetPowerMode(PowerPrimaryCell): %v", err)
	}
	time.Sleep(180 * time.Millisecond)
	if (*pcPtr).LevikKeepalivePaused() {
		t.Fatalf("keepalive must NOT suspend when screen is ON even on primary cellular")
	}

	// Entering PowerScreenOff allows zero-stream idle keepalive suspension.
	if err := mgr.SetPowerMode(h, hostapi.PowerScreenOff); err != nil {
		t.Fatalf("SetPowerMode(PowerScreenOff): %v", err)
	}
	deadline := time.Now().Add(2 * time.Second)
	for !(*pcPtr).LevikKeepalivePaused() && time.Now().Before(deadline) {
		time.Sleep(15 * time.Millisecond)
	}
	if !(*pcPtr).LevikKeepalivePaused() {
		t.Fatalf("expected keepalive to suspend during zero-stream PowerScreenOff idle")
	}

	// Returning to PowerInteractive wakes keepalive immediately.
	if err := mgr.SetPowerMode(h, hostapi.PowerInteractive); err != nil {
		t.Fatalf("SetPowerMode(PowerInteractive): %v", err)
	}
	deadline = time.Now().Add(time.Second)
	for (*pcPtr).LevikKeepalivePaused() && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if (*pcPtr).LevikKeepalivePaused() {
		t.Fatalf("expected keepalive to wake immediately on PowerInteractive")
	}
}

func startSwitchableUDPProxy(t *testing.T, target *net.UDPAddr, drop *atomic.Bool, hits *atomic.Int64) (int, func()) {
	t.Helper()
	front, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("proxy listen: %v", err)
	}
	back, err := net.DialUDP("udp4", nil, target)
	if err != nil {
		_ = front.Close()
		t.Fatalf("proxy dial: %v", err)
	}
	var clientAddr atomic.Pointer[net.UDPAddr]
	go func() {
		buf := make([]byte, 4096)
		for {
			n, from, rerr := front.ReadFromUDP(buf)
			if rerr != nil {
				return
			}
			if hits != nil {
				hits.Add(1)
			}
			if drop != nil && drop.Load() {
				continue
			}
			cp := *from
			clientAddr.Store(&cp)
			_, _ = back.Write(buf[:n])
		}
	}()
	go func() {
		buf := make([]byte, 4096)
		for {
			n, rerr := back.Read(buf)
			if rerr != nil {
				return
			}
			if drop != nil && drop.Load() {
				continue
			}
			if dst := clientAddr.Load(); dst != nil {
				_, _ = front.WriteToUDP(buf[:n], dst)
			}
		}
	}()
	cleanup := func() {
		_ = front.Close()
		_ = back.Close()
	}
	return front.LocalAddr().(*net.UDPAddr).Port, cleanup
}

func TestSinglePathMultiPortLiveFailoverWhenPrimaryDies(t *testing.T) {
	tcpEcho, closeEcho := startLoopbackTCPEcho(t)
	defer closeEcho()

	pskRaw, pskEnc := newRandomPSK(t)
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers:          []relay.Peer{{Name: "live_failover", PSK: pskRaw, StreamsOnly: true}},
		Streams:        true,
		ClientToClient: false,
		MaxWire:        1452,
		Win:            sizing.Window{Lo: 312, Hi: 532},
		Policy:         sizing.Auto,
		Dial: func(ctx context.Context, network, target string) (net.Conn, error) {
			return (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, network, target)
		},
	})
	defer stopSrv()

	var dropPrimary atomic.Bool
	var backupHits atomic.Int64
	portA, closeA := startSwitchableUDPProxy(t, srvAddr, &dropPrimary, nil)
	defer closeA()
	portB, closeB := startSwitchableUDPProxy(t, srvAddr, nil, &backupHits)
	defer closeB()

	mgr := NewManager()
	raw := buildTestConfigJSON(t, "live_failover", "127.0.0.1", []int{portA, portB}, pskEnc, hostapi.PresetBalancedV1)
	h, prep, err := mgr.Prepare(raw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	defer func() { _ = mgr.Stop(h, 3000) }()
	if _, err := mgr.Start(h, 10000); err != nil {
		t.Fatalf("Start: %v", err)
	}
	sess, err := mgr.lookupActive(h)
	if err != nil {
		t.Fatalf("lookupActive: %v", err)
	}
	hasOverlay := sess.powerClient.Load() != nil

	// While primary portA is healthy, traffic flows over portA with ZERO probes to backup portB.
	backupHits.Store(0)
	proxyAddr := net.JoinHostPort(prep.ListenHost, itoaPort(prep.ListenPort))
	if got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, []byte("before-block")); string(got) != "before-block" {
		t.Fatalf("echo before block: %q", got)
	}
	time.Sleep(300 * time.Millisecond)
	if hasOverlay && backupHits.Load() != 0 {
		t.Fatalf("healthy Paths==1 session sent %d speculative packets to backup port", backupHits.Load())
	}

	// Blackhole primary portA mid-session: single-path session must fail over live to backup portB.
	dropPrimary.Store(true)
	if got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, []byte("after-failover")); string(got) != "after-failover" {
		t.Fatalf("echo after primary port block failed: %q", got)
	}
	if backupHits.Load() == 0 {
		t.Fatalf("expected live failover traffic on backup portB after primary portA died")
	}
}
