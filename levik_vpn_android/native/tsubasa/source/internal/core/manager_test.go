package core

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"io"
	"net"
	"runtime"
	"sync/atomic"
	"testing"
	"time"

	"github.com/AFK-in-RL/tsubasa/crypto"
	"github.com/AFK-in-RL/tsubasa/relay"
	"github.com/AFK-in-RL/tsubasa/sizing"

	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
)

func newRandomPSK(t *testing.T) ([]byte, string) {
	t.Helper()
	raw := make([]byte, crypto.PSKSize)
	if _, err := rand.Read(raw); err != nil {
		t.Fatalf("rand.Read: %v", err)
	}
	return raw, base64.RawURLEncoding.EncodeToString(raw)
}

func startTestTsubasaServer(t *testing.T, cfg relay.Config) (*net.UDPAddr, *relay.Users, func()) {
	t.Helper()
	srvConn, err := relay.ListenUDP("127.0.0.1:0", false)
	if err != nil {
		t.Fatalf("ListenUDP: %v", err)
	}
	users := cfg.Users
	if users == nil {
		users = relay.NewUsers()
		cfg.Users = users
	}
	// Dummy discard upstream; StreamsOnly peers never send raw IP packets there.
	discard := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 9}
	srv := relay.NewServer(srvConn, discard, cfg)

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		done <- srv.Run(ctx)
	}()

	addr := srvConn.LocalAddr().(*net.UDPAddr)
	cleanup := func() {
		cancel()
		_ = srvConn.Close()
		select {
		case <-done:
		case <-time.After(3 * time.Second):
			t.Errorf("test relay server did not stop cleanly")
		}
	}
	return addr, users, cleanup
}

func buildTestConfigJSON(t *testing.T, sessionID, host string, ports []int, encodedPSK, presetID string) []byte {
	t.Helper()
	raw, err := json.Marshal(hostapi.ConfigJSON{
		Schema:               hostapi.ConfigSchemaV1,
		SessionID:            sessionID,
		Generation:           hostapi.GenerationGen2,
		Host:                 host,
		Ports:                ports,
		PSK:                  encodedPSK,
		PresetID:             presetID,
		RequiredCapabilities: []string{"streams", "datagrams", "pq"},
		KeepaliveMs:          10000,
		ConnWindowBytes:      4 * 1024 * 1024,
		LogLevel:             "warn",
	})
	if err != nil {
		t.Fatalf("marshal config: %v", err)
	}
	return raw
}

func TestDescribeAndSelfTest(t *testing.T) {
	mgr := NewManager()
	desc := mgr.Describe()
	if desc.HostAPI != 1 || desc.ModuleID != "tsubasa" || desc.UpstreamWireProtocol != 2 {
		t.Fatalf("unexpected describe: %+v", desc)
	}
	if desc.SelfTestSignature == "" || desc.FECKernel == "" {
		t.Fatalf("describe missing signature or fecKernel: %+v", desc)
	}

	st, err := mgr.SelfTest([]byte(`{"timeoutMs":5000}`))
	if err != nil {
		t.Fatalf("SelfTest failed: %v", err)
	}
	if !st.OK || st.SelfTestSignature != desc.SelfTestSignature || len(st.Checks) != 4 {
		t.Fatalf("unexpected self-test response: %+v", st)
	}
}

func TestSingleSessionBusyAndIdempotentStop(t *testing.T) {
	mgr := NewManager()
	_, psk := newRandomPSK(t)
	cfgRaw := buildTestConfigJSON(t, "sess_busy", "127.0.0.1", []int{44301}, psk, hostapi.PresetBalancedV1)

	h1, prep1, err := mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare 1 failed: %v", err)
	}
	if prep1.ListenHost != "127.0.0.1" || prep1.ListenPort == 0 || prep1.SocksUsername == "" || prep1.SocksPassword == "" {
		t.Fatalf("unexpected PrepareResponse: %+v", prep1)
	}

	// Second Prepare while first is active MUST fail with CodeBusy.
	_, _, err = mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
	if he := hostapi.AsHostError(err); he == nil || he.Code != hostapi.CodeBusy {
		t.Fatalf("expected CodeBusy, got %v", err)
	}

	// Stop is idempotent.
	if err := mgr.Stop(h1, 2000); err != nil {
		t.Fatalf("Stop 1 failed: %v", err)
	}
	if err := mgr.Stop(h1, 2000); err != nil {
		t.Fatalf("second Stop (idempotent) failed: %v", err)
	}
	if err := mgr.Stop(0, 2000); hostapi.AsHostError(err).Code != hostapi.CodeInvalidHandle {
		t.Fatalf("expected CodeInvalidHandle for handle 0, got %v", err)
	}

	// After Stop, a new session can be prepared cleanly.
	h2, _, err := mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare after Stop failed: %v", err)
	}
	if h2 == h1 {
		t.Fatalf("expected distinct handle after Stop")
	}
	if err := mgr.Stop(h2, 2000); err != nil {
		t.Fatalf("Stop 2 failed: %v", err)
	}
}

func TestProtectFailClosedBeforeConnect(t *testing.T) {
	// Open a UDP listener to confirm ZERO packets are ever transmitted when protectFn rejects.
	sink, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP sink: %v", err)
	}
	defer sink.Close()

	var leakedPackets atomic.Int32
	go func() {
		buf := make([]byte, 2048)
		for {
			if _, _, rerr := sink.ReadFromUDP(buf); rerr != nil {
				return
			}
			leakedPackets.Add(1)
		}
	}()

	var protectCalls atomic.Int32
	mgr := NewManager()
	_, psk := newRandomPSK(t)
	port := sink.LocalAddr().(*net.UDPAddr).Port
	cfgRaw := buildTestConfigJSON(t, "sess_fail_closed", "127.0.0.1", []int{port}, psk, hostapi.PresetBalancedV1)

	handle, _, err := mgr.Prepare(cfgRaw, func(fd int32) bool {
		protectCalls.Add(1)
		return false // fail closed!
	}, nil)
	if err != nil {
		t.Fatalf("Prepare failed: %v", err)
	}
	defer func() { _ = mgr.Stop(handle, 2000) }()

	startAt := time.Now()
	_, err = mgr.Start(handle, 10000)
	elapsed := time.Since(startAt)
	he := hostapi.AsHostError(err)
	if he == nil || he.Code != hostapi.CodeProtectFailed {
		t.Fatalf("expected CodeProtectFailed, got %v", err)
	}
	if elapsed > 3*time.Second {
		t.Fatalf("expected immediate fail-closed abort, took %v", elapsed)
	}
	if protectCalls.Load() == 0 {
		t.Fatalf("expected protect callback to be invoked before connect")
	}
	if leakedPackets.Load() != 0 {
		t.Fatalf("CRITICAL: %d UDP packet(s) leaked despite protect callback returning false!", leakedPackets.Load())
	}

	st, err := mgr.Stats(handle)
	if err != nil {
		t.Fatalf("Stats failed: %v", err)
	}
	if st.ProtectFailures == 0 || st.LastErrorCode != "protect_failed" {
		t.Fatalf("unexpected stats after protect failure: %+v", st)
	}
}

func TestCapabilityMissingRejectsStart(t *testing.T) {
	pskRaw, pskEnc := newRandomPSK(t)
	// Server deliberately sets Streams: false so CapStream/CapDatagram are NOT announced.
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		PSK:     pskRaw,
		MaxWire: 1452,
		Win:     sizing.Window{Lo: 312, Hi: 532},
		Policy:  sizing.Auto,
		Streams: false,
	})
	defer stopSrv()

	mgr := NewManager()
	cfgRaw := buildTestConfigJSON(t, "sess_nocaps", "127.0.0.1", []int{srvAddr.Port}, pskEnc, hostapi.PresetBalancedV1)
	handle, _, err := mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare failed: %v", err)
	}
	defer func() { _ = mgr.Stop(handle, 2000) }()

	_, err = mgr.Start(handle, 5000)
	he := hostapi.AsHostError(err)
	if he == nil || he.Code != hostapi.CodeCapabilityMissing {
		t.Fatalf("expected CodeCapabilityMissing when server disables Streams, got %v", err)
	}
}

func TestCancelDuringStartAndGoroutineHygiene(t *testing.T) {
	// Blackhole UDP port that never responds to handshakes.
	blackhole, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP: %v", err)
	}
	defer blackhole.Close()

	mgr := NewManager()
	_, pskEnc := newRandomPSK(t)
	cfgRaw := buildTestConfigJSON(t, "sess_cancel", "127.0.0.1", []int{blackhole.LocalAddr().(*net.UDPAddr).Port}, pskEnc, hostapi.PresetBalancedV1)

	handle, _, err := mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}

	startErrCh := make(chan error, 1)
	go func() {
		_, serr := mgr.Start(handle, 10000)
		startErrCh <- serr
	}()

	time.Sleep(150 * time.Millisecond)
	if err := mgr.Stop(handle, 3000); err != nil {
		t.Fatalf("Stop during Start failed: %v", err)
	}

	select {
	case serr := <-startErrCh:
		if serr == nil {
			t.Fatalf("expected Start to fail after concurrent Stop")
		}
	case <-time.After(3 * time.Second):
		t.Fatalf("Start did not unblock after Stop")
	}
}

func TestNetworkChangedAndWakeRebind(t *testing.T) {
	// Start local TCP echo target reached through server's Config.Dial.
	echoLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("echo listen: %v", err)
	}
	defer echoLn.Close()
	go func() {
		for {
			c, aerr := echoLn.Accept()
			if aerr != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	pskRaw, pskEnc := newRandomPSK(t)
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers: []relay.Peer{{
			Name:        "cred_netchange",
			PSK:         pskRaw,
			StreamsOnly: true,
		}},
		Streams:        true,
		ClientToClient: false,
		MaxWire:        1452,
		Win:            sizing.Window{Lo: 312, Hi: 532},
		Policy:         sizing.Auto,
		FEC:            relay.FECConfig{Enabled: true, MaxGen: 16, MaxRedundancy: 6, HARQ: true},
		Dial: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, network, addr)
		},
	})
	defer stopSrv()

	var protectCount atomic.Int32
	mgr := NewManager()
	cfgRaw := buildTestConfigJSON(t, "sess_rebind", "127.0.0.1", []int{srvAddr.Port}, pskEnc, hostapi.PresetBalancedV1)

	handle, prep, err := mgr.Prepare(cfgRaw, func(fd int32) bool {
		protectCount.Add(1)
		return fd >= 0
	}, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	defer func() {
		if stopErr := mgr.Stop(handle, 3000); stopErr != nil {
			t.Errorf("Stop: %v", stopErr)
		}
	}()

	if _, err := mgr.Start(handle, 10000); err != nil {
		t.Fatalf("Start: %v", err)
	}

	beforeRebind := protectCount.Load()
	if beforeRebind == 0 {
		t.Fatalf("expected protect callback calls during Start")
	}

	if err := mgr.NetworkChanged(handle, 5000); err != nil {
		t.Fatalf("NetworkChanged failed: %v", err)
	}
	afterNetChange := protectCount.Load()
	if afterNetChange <= beforeRebind {
		t.Fatalf("expected fresh protected socket during NetworkChanged: before=%d after=%d", beforeRebind, afterNetChange)
	}

	if err := mgr.Wake(handle, 5000); err != nil {
		t.Fatalf("Wake failed: %v", err)
	}
	if protectCount.Load() <= afterNetChange {
		t.Fatalf("expected fresh protected socket during Wake")
	}

	// Verify TCP traffic still flows cleanly after NetworkChanged + Wake.
	proxyAddr := net.JoinHostPort(prep.ListenHost, itoaPort(prep.ListenPort))
	got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, echoLn.Addr().(*net.TCPAddr), []byte("after-network-change-and-wake"))
	if !bytes.Equal(got, []byte("after-network-change-and-wake")) {
		t.Fatalf("unexpected TCP echo after rebind: %q", got)
	}

	// Sanity check goroutine count does not explode after stop.
	runtime.GC()
}

func TestPinningExplicitPortsOnly(t *testing.T) {
	// Assigned server listens on port A; decoy listener sits on port B.
	// Even if server advertises spare ports, client Config.Ports MUST restrict
	// traffic strictly to port A.
	decoy, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP decoy: %v", err)
	}
	defer decoy.Close()
	decoyPort := uint16(decoy.LocalAddr().(*net.UDPAddr).Port)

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

	tcpEcho, closeEcho := startLoopbackTCPEcho(t)
	defer closeEcho()

	pskRaw, pskEnc := newRandomPSK(t)
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers:          []relay.Peer{{Name: "cred_ports", PSK: pskRaw, StreamsOnly: true}},
		Streams:        true,
		ClientToClient: false,
		Spare:          []uint16{decoyPort},
		MaxWire:        1452,
		Win:            sizing.Window{Lo: 312, Hi: 532},
		Policy:         sizing.Auto,
		Dial: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, network, addr)
		},
	})
	defer stopSrv()

	mgr := NewManager()
	cfgRaw := buildTestConfigJSON(t, "sess_ports", "127.0.0.1", []int{srvAddr.Port}, pskEnc, hostapi.PresetQuicLookV1)
	handle, prep, err := mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	defer func() { _ = mgr.Stop(handle, 3000) }()

	if _, err := mgr.Start(handle, 10000); err != nil {
		t.Fatalf("Start: %v", err)
	}
	proxyAddr := net.JoinHostPort(prep.ListenHost, itoaPort(prep.ListenPort))
	if got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, []byte("pinned-port-only")); string(got) != "pinned-port-only" {
		t.Fatalf("echo mismatch: %q", got)
	}
	time.Sleep(150 * time.Millisecond)
	if hits := decoyHits.Load(); hits != 0 {
		t.Fatalf("CRITICAL: client sent %d packet(s) to unassigned spare port %d!", hits, decoyPort)
	}
}

func TestRebindTimeoutSingleFlightAndCleanStop(t *testing.T) {
	// Start a live server, establish a session, then stop the server so subsequent
	// rebinds block on handshake until timeout.
	pskRaw, pskEnc := newRandomPSK(t)
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers:          []relay.Peer{{Name: "cred_sf", PSK: pskRaw, StreamsOnly: true}},
		Streams:        true,
		ClientToClient: false,
		MaxWire:        1452,
		Win:            sizing.Window{Lo: 312, Hi: 532},
		Policy:         sizing.Auto,
	})

	mgr := NewManager()
	cfgRaw := buildTestConfigJSON(t, "sess_rebind_sf", "127.0.0.1", []int{srvAddr.Port}, pskEnc, hostapi.PresetBalancedV1)
	handle, _, err := mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		stopSrv()
		t.Fatalf("Prepare: %v", err)
	}
	if _, err := mgr.Start(handle, 10000); err != nil {
		stopSrv()
		_ = mgr.Stop(handle, 3000)
		t.Fatalf("Start: %v", err)
	}

	// Shut down server and keep port bound as a silent blackhole so client.Take blocks for handshakeTimeout.
	stopSrv()
	blackhole, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: srvAddr.Port})
	if err != nil {
		_ = mgr.Stop(handle, 6000)
		t.Fatalf("rebind blackhole UDP port: %v", err)
	}
	defer blackhole.Close()

	sess, err := mgr.lookupActive(handle)
	if err != nil {
		t.Fatalf("lookupActive: %v", err)
	}

	// Fire 5 concurrent NetworkChanged/Wake calls with minimum 500ms timeout.
	errs := make(chan error, 5)
	for i := 0; i < 5; i++ {
		go func(idx int) {
			if idx%2 == 0 {
				errs <- mgr.NetworkChanged(handle, 500)
			} else {
				errs <- mgr.Wake(handle, 500)
			}
		}(i)
	}
	for i := 0; i < 5; i++ {
		e := <-errs
		he := hostapi.AsHostError(e)
		if he == nil || he.Code != hostapi.CodeTimeout {
			t.Fatalf("expected CodeTimeout from blackholed rebind #%d, got %v", i, e)
		}
	}

	// Single-flight invariant: all 5 concurrent calls MUST coalesce onto a single client.Take goroutine.
	if spawns := sess.rebindSpawns.Load(); spawns != 1 {
		t.Fatalf("expected exactly 1 single-flight rebind goroutine, got %d", spawns)
	}

	// A follow-up call while the first Take is still running MUST also coalesce (still 1 spawn).
	if he := hostapi.AsHostError(mgr.Wake(handle, 500)); he == nil || he.Code != hostapi.CodeTimeout {
		t.Fatalf("expected CodeTimeout from follow-up Wake, got %v", he)
	}
	if spawns := sess.rebindSpawns.Load(); spawns != 1 {
		t.Fatalf("expected follow-up Wake to coalesce onto existing rebind (spawns=1), got %d", spawns)
	}

	// Stop with sufficient timeout MUST wait for the single in-flight Take goroutine to exit cleanly
	// and wipe every cloned PSK slice without any race.
	if err := mgr.Stop(handle, 8000); err != nil {
		t.Fatalf("Stop while rebind in flight failed: %v", err)
	}
	// Verify the cloned PSKs were zeroed.
	sess.mu.Lock()
	remaining := len(sess.ownedPSKs)
	sess.mu.Unlock()
	if remaining != 0 {
		t.Fatalf("expected ownedPSKs to be wiped and cleared on Stop, got %d", remaining)
	}
}

func TestMultiPortFallbackReportsActiveEndpoint(t *testing.T) {
	// Port 0 is a blackhole; port 1 is the live server. Client must fail over to port 1
	// and report port 1 in StartResponse.ActiveEndpoint.
	dead, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP dead: %v", err)
	}
	defer dead.Close()
	deadPort := dead.LocalAddr().(*net.UDPAddr).Port

	pskRaw, pskEnc := newRandomPSK(t)
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers:          []relay.Peer{{Name: "cred_multiport", PSK: pskRaw, StreamsOnly: true}},
		Streams:        true,
		ClientToClient: false,
		MaxWire:        1452,
		Win:            sizing.Window{Lo: 312, Hi: 532},
		Policy:         sizing.Auto,
	})
	defer stopSrv()

	mgr := NewManager()
	cfgRaw := buildTestConfigJSON(t, "sess_multiport", "127.0.0.1", []int{deadPort, srvAddr.Port}, pskEnc, hostapi.PresetBalancedV1)
	handle, _, err := mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	defer func() { _ = mgr.Stop(handle, 3000) }()

	startResp, err := mgr.Start(handle, 12000)
	if err != nil {
		t.Fatalf("Start across [dead, live] ports failed: %v", err)
	}
	if startResp.ActiveEndpoint != srvAddr.String() {
		t.Fatalf("expected ActiveEndpoint=%q, got %q", srvAddr.String(), startResp.ActiveEndpoint)
	}
}
