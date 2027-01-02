package socks5

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/AFK-in-RL/tsubasa/relay"
)

type localTestDialer struct {
	udpFlowsClosed atomic.Int32
}

func (d *localTestDialer) OpenTCP(ctx context.Context, target string) (net.Conn, error) {
	return (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, "tcp", target)
}

func (d *localTestDialer) OpenUDP(ctx context.Context, target string) (relay.DatagramFlow, error) {
	c, err := (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, "udp", target)
	if err != nil {
		return nil, err
	}
	return &udpConnFlow{conn: c, onClose: func() { d.udpFlowsClosed.Add(1) }}, nil
}

type udpConnFlow struct {
	conn    net.Conn
	closed  atomic.Bool
	onClose func()
}

func (u *udpConnFlow) SendDatagram(p []byte) error {
	_, err := u.conn.Write(p)
	return err
}

func (u *udpConnFlow) ReadDatagram() ([]byte, error) {
	buf := make([]byte, 65535)
	n, err := u.conn.Read(buf)
	if err != nil {
		return nil, err
	}
	return buf[:n], nil
}

func (u *udpConnFlow) SetReadDeadline(t time.Time) error { return u.conn.SetReadDeadline(t) }
func (u *udpConnFlow) Close() error {
	if u.closed.CompareAndSwap(false, true) && u.onClose != nil {
		u.onClose()
	}
	return u.conn.Close()
}

func TestLoopbackAuthEnforced(t *testing.T) {
	dialer := &localTestDialer{}
	srv, err := ListenLoopback([]byte("u_session_1"), []byte("p_secret_session_1"), dialer)
	if err != nil {
		t.Fatalf("ListenLoopback: %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- srv.Serve(ctx) }()
	defer func() {
		cancel()
		if err := <-done; err != nil {
			t.Fatalf("Serve error: %v", err)
		}
	}()

	// 1. Offering only NO AUTH (0x00) on loopback MUST be rejected with 0xFF.
	c1, err := net.DialTimeout("tcp", srv.ListenAddr(), 2*time.Second)
	if err != nil {
		t.Fatalf("dial c1: %v", err)
	}
	defer c1.Close()
	_, _ = c1.Write([]byte{0x05, 0x01, 0x00})
	var r1 [2]byte
	if _, err := io.ReadFull(c1, r1[:]); err != nil {
		t.Fatalf("read r1: %v", err)
	}
	if r1 != [2]byte{0x05, 0xFF} {
		t.Fatalf("expected [5 255] rejecting no-auth on loopback, got %v", r1)
	}

	// 2. Wrong password on loopback MUST be rejected with RFC 1929 status != 0.
	c2, err := net.DialTimeout("tcp", srv.ListenAddr(), 2*time.Second)
	if err != nil {
		t.Fatalf("dial c2: %v", err)
	}
	defer c2.Close()
	_, _ = c2.Write([]byte{0x05, 0x02, 0x00, 0x02})
	var r2 [2]byte
	if _, err := io.ReadFull(c2, r2[:]); err != nil {
		t.Fatalf("read r2: %v", err)
	}
	if r2 != [2]byte{0x05, 0x02} {
		t.Fatalf("expected server to force method 0x02 even when 0x00 offered, got %v", r2)
	}
	authReq := []byte{0x01, byte(len("u_session_1"))}
	authReq = append(authReq, []byte("u_session_1")...)
	authReq = append(authReq, byte(len("wrong_pass")))
	authReq = append(authReq, []byte("wrong_pass")...)
	_, _ = c2.Write(authReq)
	var a2 [2]byte
	if _, err := io.ReadFull(c2, a2[:]); err != nil {
		t.Fatalf("read a2: %v", err)
	}
	if a2 != [2]byte{0x01, 0x01} {
		t.Fatalf("expected auth rejection [1 1], got %v", a2)
	}

	if srv.AuthFailures() < 2 {
		t.Fatalf("expected >=2 auth failures recorded, got %d", srv.AuthFailures())
	}
}

func TestTCPConnectAndUDPAssociateAndTeardown(t *testing.T) {
	// Start local TCP echo server.
	tcpEcho, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("tcpEcho listen: %v", err)
	}
	defer tcpEcho.Close()
	go func() {
		for {
			c, err := tcpEcho.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	// Start local UDP echo server.
	udpEcho, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("udpEcho listen: %v", err)
	}
	defer udpEcho.Close()
	go func() {
		buf := make([]byte, 4096)
		for {
			n, from, err := udpEcho.ReadFromUDP(buf)
			if err != nil {
				return
			}
			_, _ = udpEcho.WriteToUDP(buf[:n], from)
		}
	}()

	dialer := &localTestDialer{}
	user := []byte("user_abc")
	pass := []byte("pass_xyz_123456")
	srv, err := ListenLoopback(user, pass, dialer)
	if err != nil {
		t.Fatalf("ListenLoopback: %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- srv.Serve(ctx) }()

	// --- TCP CONNECT ---
	tcpConn := dialAndAuthSocks5(t, srv.ListenAddr(), user, pass)
	defer tcpConn.Close()
	tcpTarget := tcpEcho.Addr().(*net.TCPAddr)
	req := []byte{0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, byte(tcpTarget.Port >> 8), byte(tcpTarget.Port)}
	if _, err := tcpConn.Write(req); err != nil {
		t.Fatalf("write CONNECT: %v", err)
	}
	var rep [10]byte
	if _, err := io.ReadFull(tcpConn, rep[:]); err != nil {
		t.Fatalf("read CONNECT rep: %v", err)
	}
	if rep[1] != 0x00 {
		t.Fatalf("CONNECT failed with status %d", rep[1])
	}
	payload := []byte("hello-socks5-tcp")
	if _, err := tcpConn.Write(payload); err != nil {
		t.Fatalf("write payload: %v", err)
	}
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(tcpConn, got); err != nil {
		t.Fatalf("read echo: %v", err)
	}
	if !bytes.Equal(got, payload) {
		t.Fatalf("TCP echo mismatch: got %q want %q", got, payload)
	}
	_ = tcpConn.Close()

	// --- UDP ASSOCIATE ---
	udpCtrl := dialAndAuthSocks5(t, srv.ListenAddr(), user, pass)
	if _, err := udpCtrl.Write([]byte{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0}); err != nil {
		t.Fatalf("write UDP ASSOCIATE: %v", err)
	}
	var udpRep [10]byte
	if _, err := io.ReadFull(udpCtrl, udpRep[:]); err != nil {
		t.Fatalf("read UDP ASSOCIATE rep: %v", err)
	}
	if udpRep[1] != 0x00 || udpRep[3] != 0x01 {
		t.Fatalf("UDP ASSOCIATE failed: %v", udpRep)
	}
	relayPort := int(binary.BigEndian.Uint16(udpRep[8:10]))
	if relayPort == 0 {
		t.Fatalf("expected non-zero UDP relay port")
	}

	udpClient, err := net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: relayPort})
	if err != nil {
		t.Fatalf("dial UDP relay: %v", err)
	}
	defer udpClient.Close()

	udpTarget := udpEcho.LocalAddr().(*net.UDPAddr)
	dg := []byte{0, 0, 0, 0x01, 127, 0, 0, 1, byte(udpTarget.Port >> 8), byte(udpTarget.Port)}
	dg = append(dg, []byte("hello-socks5-udp")...)
	if _, err := udpClient.Write(dg); err != nil {
		t.Fatalf("write UDP dg: %v", err)
	}
	_ = udpClient.SetReadDeadline(time.Now().Add(3 * time.Second))
	respBuf := make([]byte, 2048)
	n, err := udpClient.Read(respBuf)
	if err != nil {
		t.Fatalf("read UDP echo: %v", err)
	}
	dst, body, ok := parseUDPHeader(respBuf[:n])
	if !ok || string(body) != "hello-socks5-udp" || dst != udpTarget.String() {
		t.Fatalf("UDP echo mismatch: ok=%v dst=%q body=%q", ok, dst, string(body))
	}

	// Closing the TCP control connection MUST tear down the UDP association and close its upstream flow.
	_ = udpCtrl.Close()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if dialer.udpFlowsClosed.Load() > 0 && srv.ActiveUDPAssociations() == 0 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if dialer.udpFlowsClosed.Load() == 0 {
		t.Fatalf("expected UDP upstream flow to close when TCP control connection closed")
	}

	// Clean server shutdown.
	srv.WipeCredentials()
	cancel()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("Serve returned error: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatalf("Serve did not exit cleanly within timeout")
	}
}

type fakeTimeoutDialer struct {
	mu     sync.Mutex
	closed map[string]chan struct{}
}

func (d *fakeTimeoutDialer) OpenTCP(context.Context, string) (net.Conn, error) {
	return nil, errors.New("unused")
}

func (d *fakeTimeoutDialer) OpenUDP(_ context.Context, target string) (relay.DatagramFlow, error) {
	ch := make(chan struct{})
	d.mu.Lock()
	if d.closed == nil {
		d.closed = map[string]chan struct{}{}
	}
	d.closed[target] = ch
	d.mu.Unlock()
	return &silentUDPFlow{closed: ch}, nil
}

func (d *fakeTimeoutDialer) closedCh(target string) chan struct{} {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.closed[target]
}

type silentUDPFlow struct {
	mu       sync.Mutex
	deadline time.Time
	wake     chan struct{}
	closed   chan struct{}
	once     sync.Once
}

func (f *silentUDPFlow) SendDatagram([]byte) error { return nil }
func (f *silentUDPFlow) SetReadDeadline(t time.Time) error {
	f.mu.Lock()
	f.deadline = t
	if f.wake != nil {
		select {
		case f.wake <- struct{}{}:
		default:
		}
	}
	f.mu.Unlock()
	return nil
}
func (f *silentUDPFlow) ReadDatagram() ([]byte, error) {
	f.mu.Lock()
	if f.wake == nil {
		f.wake = make(chan struct{}, 1)
	}
	wake := f.wake
	f.mu.Unlock()
	for {
		f.mu.Lock()
		dl := f.deadline
		f.mu.Unlock()
		var timerCh <-chan time.Time
		var timer *time.Timer
		if !dl.IsZero() {
			wait := time.Until(dl)
			if wait <= 0 {
				return nil, os.ErrDeadlineExceeded
			}
			timer = time.NewTimer(wait)
			timerCh = timer.C
		}
		select {
		case <-f.closed:
			if timer != nil {
				timer.Stop()
			}
			return nil, net.ErrClosed
		case <-wake:
			if timer != nil {
				timer.Stop()
			}
		case <-timerCh:
			return nil, os.ErrDeadlineExceeded
		}
	}
}
func (f *silentUDPFlow) Close() error {
	f.once.Do(func() { close(f.closed) })
	return nil
}

func TestUDPIdleTimeoutDNSVsNonDNS(t *testing.T) {
	origDNS, origOther := udpDNSIdleTimeout, udpIdleTimeout
	udpDNSIdleTimeout = 80 * time.Millisecond
	udpIdleTimeout = 450 * time.Millisecond
	t.Cleanup(func() {
		udpDNSIdleTimeout = origDNS
		udpIdleTimeout = origOther
	})

	dialer := &fakeTimeoutDialer{}
	user, pass := []byte("dns_u"), []byte("dns_p_secret")
	srv, err := ListenLoopback(user, pass, dialer)
	if err != nil {
		t.Fatalf("ListenLoopback: %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- srv.Serve(ctx) }()
	defer func() {
		cancel()
		<-done
	}()

	ctrl := dialAndAuthSocks5(t, srv.ListenAddr(), user, pass)
	defer ctrl.Close()
	if _, err := ctrl.Write([]byte{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0}); err != nil {
		t.Fatalf("write UDP ASSOCIATE: %v", err)
	}
	var rep [10]byte
	if _, err := io.ReadFull(ctrl, rep[:]); err != nil || rep[1] != 0x00 {
		t.Fatalf("UDP ASSOCIATE failed: %v %v", rep, err)
	}
	relayPort := int(binary.BigEndian.Uint16(rep[8:10]))
	udpClient, err := net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: relayPort})
	if err != nil {
		t.Fatalf("dial UDP: %v", err)
	}
	defer udpClient.Close()

	sendTo := func(port uint16) {
		dg := []byte{0, 0, 0, 0x01, 198, 51, 100, 1, byte(port >> 8), byte(port), 'q'}
		if _, err := udpClient.Write(dg); err != nil {
			t.Fatalf("write udp port %d: %v", port, err)
		}
	}
	sendTo(53)
	sendTo(443)

	// Wait for both targets to be registered.
	deadline := time.Now().Add(time.Second)
	for (dialer.closedCh("198.51.100.1:53") == nil || dialer.closedCh("198.51.100.1:443") == nil) && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	dnsCh := dialer.closedCh("198.51.100.1:53")
	quicCh := dialer.closedCh("198.51.100.1:443")
	if dnsCh == nil || quicCh == nil {
		t.Fatalf("expected both DNS and non-DNS UDP targets to open")
	}

	// DNS flow (port 53) MUST close promptly (~80ms) while non-DNS (port 443) stays open (~450ms).
	select {
	case <-dnsCh:
	case <-time.After(300 * time.Millisecond):
		t.Fatalf("DNS port-53 UDP flow did not expire at shorter DNS idle timeout")
	}
	select {
	case <-quicCh:
		t.Fatalf("non-DNS port-443 UDP flow expired too early (should retain longer udpIdleTimeout)")
	default:
	}
	select {
	case <-quicCh:
	case <-time.After(1 * time.Second):
		t.Fatalf("non-DNS port-443 UDP flow did not expire after udpIdleTimeout")
	}
}

func dialAndAuthSocks5(t *testing.T, addr string, user, pass []byte) net.Conn {
	t.Helper()
	c, err := net.DialTimeout("tcp", addr, 2*time.Second)
	if err != nil {
		t.Fatalf("dial socks5: %v", err)
	}
	if _, err := c.Write([]byte{0x05, 0x01, 0x02}); err != nil {
		t.Fatalf("write greeting: %v", err)
	}
	var m [2]byte
	if _, err := io.ReadFull(c, m[:]); err != nil || m != [2]byte{0x05, 0x02} {
		t.Fatalf("unexpected method reply: %v err=%v", m, err)
	}
	req := make([]byte, 0, 3+len(user)+len(pass))
	req = append(req, 0x01, byte(len(user)))
	req = append(req, user...)
	req = append(req, byte(len(pass)))
	req = append(req, pass...)
	if _, err := c.Write(req); err != nil {
		t.Fatalf("write auth: %v", err)
	}
	var a [2]byte
	if _, err := io.ReadFull(c, a[:]); err != nil || a != [2]byte{0x01, 0x00} {
		t.Fatalf("unexpected auth reply: %v err=%v", a, err)
	}
	return c
}
