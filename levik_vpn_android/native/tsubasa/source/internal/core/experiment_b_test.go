package core

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"io"
	"net"
	"net/netip"
	"strconv"
	"testing"
	"time"

	"github.com/AFK-in-RL/tsubasa/crypto"
	"github.com/AFK-in-RL/tsubasa/relay"
	"github.com/AFK-in-RL/tsubasa/sizing"

	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
)

// TestExperimentB_TCP_UDP_DNS_AndLoopbackAuth validates the complete Experiment B
// client <-> server transport stack:
//   - real tsubasa-main relay.Server (StreamsOnly, per-peer PSK, no shared key)
//   - our Host API v1 core.Manager with authenticated loopback SOCKS5
//   - loopback SOCKS5 auth enforcement (rejecting no-auth and wrong password)
//   - TCP CONNECT (small + 128 KiB stream)
//   - UDP ASSOCIATE (small + 1100-byte datagram)
//   - DNS wire query/response over UDP ASSOCIATE
//   - sanitized telemetry Stats()
func TestExperimentB_TCP_UDP_DNS_AndLoopbackAuth(t *testing.T) {
	tcpEcho, closeTCPEcho := startLoopbackTCPEcho(t)
	defer closeTCPEcho()

	udpEcho, closeUDPEcho := startLoopbackUDPEcho(t)
	defer closeUDPEcho()

	dnsServer, closeDNS := startMockDNSServer(t, [4]byte{203, 0, 113, 42})
	defer closeDNS()

	pskRaw, pskEnc := newRandomPSK(t)
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers: []relay.Peer{{
			Name:        "cred_exp_b_dev1",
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

	mgr := NewManager()
	cfgRaw := buildTestConfigJSON(t, "exp_b_primary", "127.0.0.1", []int{srvAddr.Port}, pskEnc, hostapi.PresetBalancedV1)
	handle, prep, err := mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	defer func() {
		if err := mgr.Stop(handle, 3000); err != nil {
			t.Errorf("Stop: %v", err)
		}
	}()

	startResp, err := mgr.Start(handle, 10000)
	if err != nil {
		t.Fatalf("Start: %v", err)
	}
	if !startResp.Connected || startResp.WireProtocol != 2 {
		t.Fatalf("unexpected StartResponse: %+v", startResp)
	}

	proxyAddr := net.JoinHostPort(prep.ListenHost, itoaPort(prep.ListenPort))

	// 1. Loopback SOCKS5 auth enforcement (reject 0x00 and wrong password).
	assertSocks5NoAuthRejected(t, proxyAddr)
	assertSocks5WrongPasswordRejected(t, proxyAddr, prep.SocksUsername, "invalid-password")

	// 2. TCP CONNECT: small + 128 KiB stream.
	small := []byte("exp-b-tcp-hello")
	if got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, small); !bytes.Equal(got, small) {
		t.Fatalf("small TCP echo mismatch: got %q want %q", got, small)
	}
	large := make([]byte, 128*1024)
	for i := range large {
		large[i] = byte((i * 31) & 0xff)
	}
	if got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, large); !bytes.Equal(got, large) {
		t.Fatalf("128 KiB TCP stream mismatch (len got=%d want=%d)", len(got), len(large))
	}

	// 3. UDP ASSOCIATE: regular + 1100-byte datagram.
	if got := socks5UDPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, udpEcho, []byte("exp-b-udp-hello")); string(got) != "exp-b-udp-hello" {
		t.Fatalf("UDP echo mismatch: got %q", got)
	}
	largeUDP := bytes.Repeat([]byte("QUIC-MTU-"), 120) // 1080 bytes
	if got := socks5UDPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, udpEcho, largeUDP); !bytes.Equal(got, largeUDP) {
		t.Fatalf("large UDP echo mismatch: len got=%d want=%d", len(got), len(largeUDP))
	}

	// 4. DNS query/response over UDP ASSOCIATE.
	dnsQuery := buildDNSQuery(0x4242, "example.test")
	dnsResp := socks5UDPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, dnsServer, dnsQuery)
	if len(dnsResp) < len(dnsQuery)+16 {
		t.Fatalf("DNS response too short: %d bytes", len(dnsResp))
	}
	if binary.BigEndian.Uint16(dnsResp[0:2]) != 0x4242 {
		t.Fatalf("DNS transaction ID mismatch: 0x%x", binary.BigEndian.Uint16(dnsResp[0:2]))
	}
	gotIP := dnsResp[len(dnsResp)-4:]
	if !bytes.Equal(gotIP, []byte{203, 0, 113, 42}) {
		t.Fatalf("DNS A record mismatch: got %v want [203 0 113 42]", gotIP)
	}

	// 5. Verify Stats().
	st, err := mgr.Stats(handle)
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}
	if !st.Connected || !st.SecuredPQ || st.RxBytes == 0 || st.TxBytes == 0 {
		t.Fatalf("unexpected Stats after traffic: %+v", st)
	}
	if st.TurboState != "inactive" || st.TurboReason != "no_route" || st.TurboAttempts != 0 || st.TurboBytesUp+st.TurboBytesDown != 0 {
		t.Fatal("Stats should report no transit on an unconfigured endpoint")
	}
	if st.AuthFailures < 2 || st.ProtectFailures != 0 || st.DroppedRawPackets != 0 {
		t.Fatalf("unexpected counters in Stats: %+v", st)
	}
}

// TestExperimentB_SingleDeviceRevocationLeavesSecondAlive verifies Plan Section 2 & 8:
// revoking device 1 closes device 1's sessions while device 2's live and new traffic
// stay completely unaffected.
func TestExperimentB_SingleDeviceRevocationLeavesSecondAlive(t *testing.T) {
	tcpEcho, closeTCPEcho := startLoopbackTCPEcho(t)
	defer closeTCPEcho()

	udpEcho, closeUDPEcho := startLoopbackUDPEcho(t)
	defer closeUDPEcho()

	psk1Raw, psk1Enc := newRandomPSK(t)
	psk2Raw, psk2Enc := newRandomPSK(t)

	peer1 := relay.Peer{Name: "cred_device_1", PSK: psk1Raw, StreamsOnly: true}
	peer2 := relay.Peer{Name: "cred_device_2", PSK: psk2Raw, StreamsOnly: true}

	srvAddr, users, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers:          []relay.Peer{peer1, peer2},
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

	mgr1 := NewManager()
	h1, prep1, err := mgr1.Prepare(buildTestConfigJSON(t, "dev1", "127.0.0.1", []int{srvAddr.Port}, psk1Enc, hostapi.PresetBalancedV1), func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare dev1: %v", err)
	}
	defer func() { _ = mgr1.Stop(h1, 3000) }()
	if _, err := mgr1.Start(h1, 10000); err != nil {
		t.Fatalf("Start dev1: %v", err)
	}

	mgr2 := NewManager()
	h2, prep2, err := mgr2.Prepare(buildTestConfigJSON(t, "dev2", "127.0.0.1", []int{srvAddr.Port}, psk2Enc, hostapi.PresetBalancedV1), func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare dev2: %v", err)
	}
	defer func() { _ = mgr2.Stop(h2, 3000) }()
	if _, err := mgr2.Start(h2, 10000); err != nil {
		t.Fatalf("Start dev2: %v", err)
	}

	proxy1 := net.JoinHostPort(prep1.ListenHost, itoaPort(prep1.ListenPort))
	proxy2 := net.JoinHostPort(prep2.ListenHost, itoaPort(prep2.ListenPort))

	// Open long-lived TCP connections on both devices BEFORE revoking device 1.
	conn1 := openSocks5TCP(t, proxy1, prep1.SocksUsername, prep1.SocksPassword, tcpEcho)
	defer conn1.Close()
	conn2 := openSocks5TCP(t, proxy2, prep2.SocksUsername, prep2.SocksPassword, tcpEcho)
	defer conn2.Close()

	assertEchoOnConn(t, conn1, []byte("dev1-before-revoke"))
	assertEchoOnConn(t, conn2, []byte("dev2-before-revoke"))

	// Revoke ONLY device 1.
	reloaded, err := users.Reload([]relay.Peer{peer2})
	if err != nil {
		t.Fatalf("users.Reload revoke dev1: %v", err)
	}
	if len(reloaded.Removed) != 1 || reloaded.Removed[0] != "cred_device_1" {
		t.Fatalf("unexpected Reloaded result: %+v", reloaded)
	}
	if reloaded.SessionsClosed < 1 {
		t.Fatalf("expected >=1 closed session for revoked dev1, got %d", reloaded.SessionsClosed)
	}

	// Device 2's EXISTING stream and NEW TCP + UDP MUST stay alive without interruption!
	assertEchoOnConn(t, conn2, []byte("dev2-existing-stream-alive"))
	if got := socks5TCPEcho(t, proxy2, prep2.SocksUsername, prep2.SocksPassword, tcpEcho, []byte("dev2-new-tcp")); string(got) != "dev2-new-tcp" {
		t.Fatalf("dev2 new TCP failed after dev1 revoke: %q", got)
	}
	if got := socks5UDPEcho(t, proxy2, prep2.SocksUsername, prep2.SocksPassword, udpEcho, []byte("dev2-new-udp")); string(got) != "dev2-new-udp" {
		t.Fatalf("dev2 new UDP failed after dev1 revoke: %q", got)
	}

	// Device 1's existing stream MUST fail / close promptly.
	_ = conn1.SetDeadline(time.Now().Add(3 * time.Second))
	_, _ = conn1.Write([]byte("dev1-should-be-dead"))
	buf := make([]byte, 32)
	if n, rerr := conn1.Read(buf); rerr == nil && n > 0 {
		t.Fatalf("CRITICAL: revoked device 1 still received %d bytes on old stream!", n)
	}

	// A fresh client using revoked device 1's key MUST NOT be able to handshake.
	mgr1Retry := NewManager()
	h1r, _, err := mgr1Retry.Prepare(buildTestConfigJSON(t, "dev1_retry", "127.0.0.1", []int{srvAddr.Port}, psk1Enc, hostapi.PresetBalancedV1), func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare dev1_retry: %v", err)
	}
	defer func() { _ = mgr1Retry.Stop(h1r, 2000) }()
	if _, err := mgr1Retry.Start(h1r, 1500); err == nil {
		t.Fatalf("CRITICAL: revoked device 1 reconnected successfully!")
	}
}

func TestExperimentB_AllRestrictedPresets(t *testing.T) {
	tcpEcho, closeTCPEcho := startLoopbackTCPEcho(t)
	defer closeTCPEcho()
	udpEcho, closeUDPEcho := startLoopbackUDPEcho(t)
	defer closeUDPEcho()

	pskRaw, pskEnc := newRandomPSK(t)
	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers: []relay.Peer{{
			Name:        "cred_presets",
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

	for _, presetID := range hostapi.SupportedPresetIDs() {
		t.Run(presetID, func(t *testing.T) {
			mgr := NewManager()
			cfgRaw := buildTestConfigJSON(t, "preset_"+presetID, "127.0.0.1", []int{srvAddr.Port}, pskEnc, presetID)
			handle, prep, err := mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
			if err != nil {
				t.Fatalf("Prepare(%s): %v", presetID, err)
			}
			defer func() { _ = mgr.Stop(handle, 3000) }()

			if _, err := mgr.Start(handle, 10000); err != nil {
				t.Fatalf("Start(%s): %v", presetID, err)
			}
			proxyAddr := net.JoinHostPort(prep.ListenHost, itoaPort(prep.ListenPort))
			msg := []byte("preset-tcp-" + presetID)
			if got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, msg); !bytes.Equal(got, msg) {
				t.Fatalf("TCP mismatch on %s: got %q", presetID, got)
			}
			umsg := []byte("preset-udp-" + presetID)
			if got := socks5UDPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, udpEcho, umsg); !bytes.Equal(got, umsg) {
				t.Fatalf("UDP mismatch on %s: got %q", presetID, got)
			}
		})
	}
}

func TestExperimentB_StockDerivePSKInterop(t *testing.T) {
	tcpEcho, closeTCPEcho := startLoopbackTCPEcho(t)
	defer closeTCPEcho()

	// Simulates interop with stock upstream tsubasa-tun configured with a password derived via Argon2id.
	derivedPSK := crypto.DerivePSK("exp-b-stock-reference-password")
	encodedPSK := base64.RawURLEncoding.EncodeToString(derivedPSK)

	srvAddr, _, stopSrv := startTestTsubasaServer(t, relay.Config{
		Peers: []relay.Peer{{
			Name:        "stock_ref",
			PSK:         derivedPSK,
			StreamsOnly: true,
		}},
		Streams:        true,
		ClientToClient: false,
		MaxWire:        1452,
		Policy:         sizing.Auto,
		Dial: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, network, addr)
		},
	})
	defer stopSrv()

	mgr := NewManager()
	cfgRaw := buildTestConfigJSON(t, "stock_interop", "127.0.0.1", []int{srvAddr.Port}, encodedPSK, hostapi.PresetBalancedV1)
	handle, prep, err := mgr.Prepare(cfgRaw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	defer func() { _ = mgr.Stop(handle, 3000) }()

	if _, err := mgr.Start(handle, 10000); err != nil {
		t.Fatalf("Start: %v", err)
	}
	proxyAddr := net.JoinHostPort(prep.ListenHost, itoaPort(prep.ListenPort))
	if got := socks5TCPEcho(t, proxyAddr, prep.SocksUsername, prep.SocksPassword, tcpEcho, []byte("stock-interop-ok")); string(got) != "stock-interop-ok" {
		t.Fatalf("interop echo mismatch: %q", got)
	}
}

// --- Test helpers ---

func itoaPort(p uint16) string { return strconv.Itoa(int(p)) }

func startLoopbackTCPEcho(t *testing.T) (*net.TCPAddr, func()) {
	t.Helper()
	ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("ListenTCP: %v", err)
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()
	return ln.Addr().(*net.TCPAddr), func() { _ = ln.Close() }
}

func startLoopbackUDPEcho(t *testing.T) (*net.UDPAddr, func()) {
	t.Helper()
	pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP: %v", err)
	}
	go func() {
		buf := make([]byte, 65535)
		for {
			n, from, err := pc.ReadFromUDP(buf)
			if err != nil {
				return
			}
			_, _ = pc.WriteToUDP(buf[:n], from)
		}
	}()
	return pc.LocalAddr().(*net.UDPAddr), func() { _ = pc.Close() }
}

func startMockDNSServer(t *testing.T, answerIP [4]byte) (*net.UDPAddr, func()) {
	t.Helper()
	pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP DNS: %v", err)
	}
	go func() {
		buf := make([]byte, 1500)
		for {
			n, from, err := pc.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if n < 12 {
				continue
			}
			// Build minimal valid DNS response with 1 A record pointing to answerIP.
			resp := make([]byte, 0, n+16)
			resp = append(resp, buf[:n]...)
			resp[2] = 0x81 // QR=1, RD=1
			resp[3] = 0x80 // RA=1, RCODE=0
			resp[6] = 0x00
			resp[7] = 0x01 // ANCOUNT=1
			// Name pointer to offset 12 (0xC00C), Type A (1), Class IN (1), TTL 60, RDLENGTH 4, IPv4.
			resp = append(resp, 0xC0, 0x0C, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x04)
			resp = append(resp, answerIP[:]...)
			_, _ = pc.WriteToUDP(resp, from)
		}
	}()
	return pc.LocalAddr().(*net.UDPAddr), func() { _ = pc.Close() }
}

func buildDNSQuery(txID uint16, name string) []byte {
	pkt := make([]byte, 12, 64)
	binary.BigEndian.PutUint16(pkt[0:2], txID)
	pkt[2] = 0x01 // RD=1
	pkt[5] = 0x01 // QDCOUNT=1
	start := 0
	for i := 0; i <= len(name); i++ {
		if i == len(name) || name[i] == '.' {
			label := name[start:i]
			if len(label) > 0 {
				pkt = append(pkt, byte(len(label)))
				pkt = append(pkt, label...)
			}
			start = i + 1
		}
	}
	pkt = append(pkt, 0x00, 0x00, 0x01, 0x00, 0x01) // root, QTYPE=A, QCLASS=IN
	return pkt
}

func assertSocks5NoAuthRejected(t *testing.T, proxyAddr string) {
	t.Helper()
	c, err := net.DialTimeout("tcp", proxyAddr, 2*time.Second)
	if err != nil {
		t.Fatalf("dial proxy: %v", err)
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(2 * time.Second))
	_, _ = c.Write([]byte{0x05, 0x01, 0x00})
	var rep [2]byte
	if _, err := io.ReadFull(c, rep[:]); err != nil {
		t.Fatalf("read no-auth reply: %v", err)
	}
	if rep != [2]byte{0x05, 0xFF} {
		t.Fatalf("expected loopback no-auth rejection [5 255], got %v", rep)
	}
}

func assertSocks5WrongPasswordRejected(t *testing.T, proxyAddr, user, wrongPass string) {
	t.Helper()
	c, err := net.DialTimeout("tcp", proxyAddr, 2*time.Second)
	if err != nil {
		t.Fatalf("dial proxy: %v", err)
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(2 * time.Second))
	_, _ = c.Write([]byte{0x05, 0x01, 0x02})
	var m [2]byte
	if _, err := io.ReadFull(c, m[:]); err != nil || m != [2]byte{0x05, 0x02} {
		t.Fatalf("method reply: %v err=%v", m, err)
	}
	req := append([]byte{0x01, byte(len(user))}, []byte(user)...)
	req = append(req, byte(len(wrongPass)))
	req = append(req, []byte(wrongPass)...)
	_, _ = c.Write(req)
	var rep [2]byte
	if _, err := io.ReadFull(c, rep[:]); err != nil {
		t.Fatalf("read auth fail reply: %v", err)
	}
	if rep != [2]byte{0x01, 0x01} {
		t.Fatalf("expected wrong-password rejection [1 1], got %v", rep)
	}
}

func openSocks5TCP(t *testing.T, proxyAddr, user, pass string, target *net.TCPAddr) net.Conn {
	t.Helper()
	c, err := net.DialTimeout("tcp", proxyAddr, 3*time.Second)
	if err != nil {
		t.Fatalf("dial proxy: %v", err)
	}
	_ = c.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := c.Write([]byte{0x05, 0x01, 0x02}); err != nil {
		c.Close()
		t.Fatalf("greeting write: %v", err)
	}
	var m [2]byte
	if _, err := io.ReadFull(c, m[:]); err != nil || m != [2]byte{0x05, 0x02} {
		c.Close()
		t.Fatalf("greeting reply: %v err=%v", m, err)
	}
	auth := append([]byte{0x01, byte(len(user))}, []byte(user)...)
	auth = append(auth, byte(len(pass)))
	auth = append(auth, []byte(pass)...)
	if _, err := c.Write(auth); err != nil {
		c.Close()
		t.Fatalf("auth write: %v", err)
	}
	var a [2]byte
	if _, err := io.ReadFull(c, a[:]); err != nil || a != [2]byte{0x01, 0x00} {
		c.Close()
		t.Fatalf("auth reply: %v err=%v", a, err)
	}
	ip4 := target.IP.To4()
	req := []byte{0x05, 0x01, 0x00, 0x01, ip4[0], ip4[1], ip4[2], ip4[3], byte(target.Port >> 8), byte(target.Port)}
	if _, err := c.Write(req); err != nil {
		c.Close()
		t.Fatalf("CONNECT write: %v", err)
	}
	var rep [10]byte
	if _, err := io.ReadFull(c, rep[:]); err != nil || rep[1] != 0x00 {
		c.Close()
		t.Fatalf("CONNECT reply: %v err=%v", rep, err)
	}
	_ = c.SetDeadline(time.Time{})
	return c
}

func assertEchoOnConn(t *testing.T, conn net.Conn, payload []byte) {
	t.Helper()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := conn.Write(payload); err != nil {
		t.Fatalf("write payload: %v", err)
	}
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(conn, got); err != nil {
		t.Fatalf("read payload: %v", err)
	}
	if !bytes.Equal(got, payload) {
		t.Fatalf("echo mismatch: got %q want %q", got, payload)
	}
}

func socks5TCPEcho(t *testing.T, proxyAddr, user, pass string, target *net.TCPAddr, payload []byte) []byte {
	t.Helper()
	c := openSocks5TCP(t, proxyAddr, user, pass, target)
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(10 * time.Second))
	go func() {
		_, _ = c.Write(payload)
	}()
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(c, got); err != nil {
		t.Fatalf("read TCP echo: %v", err)
	}
	return got
}

func socks5UDPEcho(t *testing.T, proxyAddr, user, pass string, target *net.UDPAddr, payload []byte) []byte {
	t.Helper()
	ctrl, err := net.DialTimeout("tcp", proxyAddr, 3*time.Second)
	if err != nil {
		t.Fatalf("dial proxy UDP ctrl: %v", err)
	}
	defer ctrl.Close()
	_ = ctrl.SetDeadline(time.Now().Add(5 * time.Second))
	_, _ = ctrl.Write([]byte{0x05, 0x01, 0x02})
	var m [2]byte
	if _, err := io.ReadFull(ctrl, m[:]); err != nil || m != [2]byte{0x05, 0x02} {
		t.Fatalf("UDP greeting reply: %v err=%v", m, err)
	}
	auth := append([]byte{0x01, byte(len(user))}, []byte(user)...)
	auth = append(auth, byte(len(pass)))
	auth = append(auth, []byte(pass)...)
	_, _ = ctrl.Write(auth)
	var a [2]byte
	if _, err := io.ReadFull(ctrl, a[:]); err != nil || a != [2]byte{0x01, 0x00} {
		t.Fatalf("UDP auth reply: %v err=%v", a, err)
	}
	_, _ = ctrl.Write([]byte{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
	var rep [10]byte
	if _, err := io.ReadFull(ctrl, rep[:]); err != nil || rep[1] != 0x00 {
		t.Fatalf("UDP ASSOCIATE reply: %v err=%v", rep, err)
	}
	_ = ctrl.SetDeadline(time.Time{})

	relayPort := int(binary.BigEndian.Uint16(rep[8:10]))
	udpConn, err := net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: relayPort})
	if err != nil {
		t.Fatalf("dial UDP relay: %v", err)
	}
	defer udpConn.Close()

	ip4 := target.IP.To4()
	dg := []byte{0, 0, 0, 0x01, ip4[0], ip4[1], ip4[2], ip4[3], byte(target.Port >> 8), byte(target.Port)}
	dg = append(dg, payload...)

	// Retry up to 3 times to tolerate any transient first-datagram setup race on loopback.
	buf := make([]byte, 65535)
	for attempt := 0; attempt < 3; attempt++ {
		if _, err := udpConn.Write(dg); err != nil {
			t.Fatalf("write UDP dg: %v", err)
		}
		_ = udpConn.SetReadDeadline(time.Now().Add(2 * time.Second))
		n, err := udpConn.Read(buf)
		if err != nil {
			continue
		}
		if n < 10 || buf[3] != 0x01 {
			t.Fatalf("unexpected SOCKS5 UDP reply header: %v", buf[:min(n, 10)])
		}
		fromAddr := netip.AddrFrom4([4]byte(buf[4:8]))
		fromPort := int(binary.BigEndian.Uint16(buf[8:10]))
		if fromAddr.String() != target.IP.String() || fromPort != target.Port {
			t.Fatalf("unexpected UDP source %s:%d want %s", fromAddr, fromPort, target)
		}
		return append([]byte(nil), buf[10:n]...)
	}
	t.Fatalf("timed out waiting for SOCKS5 UDP echo from %s", target)
	return nil
}
