package socks5

import (
	"bufio"
	"context"
	"crypto/subtle"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/AFK-in-RL/tsubasa/relay"
)

const (
	handshakeTimeout = 10 * time.Second
	udpMaxTargets    = 256
	udpTargetQueue   = 64
	maxUDPPayload    = 65535
	udpPooledPktCap  = 4096
)

var (
	udpIdleTimeout    = 2 * time.Minute
	udpDNSIdleTimeout = 30 * time.Second

	udpReadPool = sync.Pool{
		New: func() any {
			b := make([]byte, maxUDPPayload)
			return &b
		},
	}
	udpPktPool = sync.Pool{
		New: func() any {
			b := make([]byte, 0, 2048)
			return &b
		},
	}
)

func putPooledUDPPkt(pb *[]byte) {
	if pb == nil || cap(*pb) > udpPooledPktCap {
		return
	}
	*pb = (*pb)[:0]
	udpPktPool.Put(pb)
}

var loopbackV4 = netip.AddrFrom4([4]byte{127, 0, 0, 1})

// Dialer opens outbound TCP streams and UDP datagram flows through Tsubasa.
type Dialer interface {
	OpenTCP(ctx context.Context, target string) (net.Conn, error)
	OpenUDP(ctx context.Context, target string) (relay.DatagramFlow, error)
}

// Server is a loopback-only RFC 1928/1929 SOCKS5 server that strictly requires
// per-session username/password authentication EVEN on 127.0.0.1.
type Server struct {
	ln     *net.TCPListener
	dialer Dialer

	credMu   sync.RWMutex
	username []byte
	password []byte

	activeStreams atomic.Int64
	activeUDPs    atomic.Int64
	authFailures  atomic.Uint64

	closeOnce sync.Once
}

// ListenLoopback binds a fresh TCP listener strictly on 127.0.0.1:0 (OS-assigned port).
// username and password must be non-empty; their bytes are copied and wiped on WipeCredentials/Close.
func ListenLoopback(username, password []byte, dialer Dialer) (*Server, error) {
	if len(username) == 0 || len(password) == 0 || len(username) > 255 || len(password) > 255 {
		return nil, errors.New("socks5: non-empty credentials (<=255 bytes) are required")
	}
	if dialer == nil {
		return nil, errors.New("socks5: dialer is required")
	}
	ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		return nil, err
	}
	u := append([]byte(nil), username...)
	p := append([]byte(nil), password...)
	return &Server{
		ln:       ln,
		dialer:   dialer,
		username: u,
		password: p,
	}, nil
}

// ListenPort returns the OS-assigned loopback TCP port.
func (s *Server) ListenPort() uint16 {
	return uint16(s.ln.Addr().(*net.TCPAddr).Port)
}

// ListenAddr returns the loopback listener address ("127.0.0.1:<port>").
func (s *Server) ListenAddr() string {
	return s.ln.Addr().String()
}

// ActiveStreams returns the number of currently active SOCKS5 TCP CONNECT relays.
func (s *Server) ActiveStreams() int {
	return int(max(s.activeStreams.Load(), 0))
}

// ActiveUDPAssociations returns the number of currently active SOCKS5 UDP ASSOCIATE sessions.
func (s *Server) ActiveUDPAssociations() int {
	return int(max(s.activeUDPs.Load(), 0))
}

// AuthFailures returns the cumulative count of rejected SOCKS5 auth attempts.
func (s *Server) AuthFailures() uint64 {
	return s.authFailures.Load()
}

// Close closes the listening socket. Idempotent.
func (s *Server) Close() error {
	var err error
	s.closeOnce.Do(func() {
		err = s.ln.Close()
	})
	return err
}

// WipeCredentials zeroes the in-memory session credentials so subsequent handshakes fail closed.
func (s *Server) WipeCredentials() {
	s.credMu.Lock()
	defer s.credMu.Unlock()
	wipeBytes(s.username)
	wipeBytes(s.password)
	s.username = nil
	s.password = nil
}

// Serve accepts loopback SOCKS5 connections until ctx is cancelled or the listener closes.
// It waits for all active TCP and UDP handlers to finish before returning.
func (s *Server) Serve(ctx context.Context) error {
	runCtx, cancel := context.WithCancel(ctx)
	var wg sync.WaitGroup
	defer func() {
		cancel()
		_ = s.Close()
		wg.Wait()
	}()
	stopOnCancel := context.AfterFunc(runCtx, func() { _ = s.Close() })
	defer stopOnCancel()

	for {
		conn, err := s.ln.AcceptTCP()
		if err != nil {
			if runCtx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return nil
			}
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				continue
			}
			return err
		}
		if peerIP(conn.RemoteAddr()) != loopbackV4 {
			_ = conn.Close()
			s.authFailures.Add(1)
			continue
		}
		_ = conn.SetNoDelay(true)
		wg.Add(1)
		go func(c *net.TCPConn) {
			defer wg.Done()
			s.handleConn(runCtx, c)
		}(conn)
	}
}

func (s *Server) handleConn(ctx context.Context, conn *net.TCPConn) {
	defer conn.Close()
	stopConn := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stopConn()

	if err := conn.SetDeadline(time.Now().Add(handshakeTimeout)); err != nil {
		return
	}
	br := bufio.NewReaderSize(conn, 4096)

	// RFC 1928 Greeting: VER(1) NMETHODS(1) METHODS(1..255).
	var hdr [2]byte
	if _, err := io.ReadFull(br, hdr[:]); err != nil || hdr[0] != 0x05 || hdr[1] == 0 {
		return
	}
	methods := make([]byte, int(hdr[1]))
	if _, err := io.ReadFull(br, methods); err != nil {
		return
	}
	hasUserPass := false
	for _, m := range methods {
		if m == 0x02 {
			hasUserPass = true
			break
		}
	}
	// NEVER allow method 0x00 (No Authentication) — authentication is mandatory even on loopback.
	if !hasUserPass {
		s.authFailures.Add(1)
		_, _ = conn.Write([]byte{0x05, 0xFF})
		return
	}
	if _, err := conn.Write([]byte{0x05, 0x02}); err != nil {
		return
	}
	if !s.authenticateRFC1929(conn, br) {
		return
	}

	// RFC 1928 Request: VER(1) CMD(1) RSV(1) ATYP(1) DST.ADDR DST.PORT(2).
	var req [4]byte
	if _, err := io.ReadFull(br, req[:]); err != nil || req[0] != 0x05 || req[2] != 0x00 {
		return
	}
	host, err := readSocksAddr(br, req[3])
	if err != nil {
		_, _ = conn.Write([]byte{0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0}) // address type not supported
		return
	}
	var portBuf [2]byte
	if _, err := io.ReadFull(br, portBuf[:]); err != nil {
		return
	}
	port := int(binary.BigEndian.Uint16(portBuf[:]))

	switch req[1] {
	case 0x01: // CONNECT
		if host == "" || port == 0 {
			_, _ = conn.Write([]byte{0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
			return
		}
		s.handleConnect(ctx, conn, br, net.JoinHostPort(host, strconv.Itoa(port)))
	case 0x03: // UDP ASSOCIATE
		s.handleUDPAssociate(ctx, conn, br, port)
	default:
		_, _ = conn.Write([]byte{0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0}) // command not supported
	}
}

func (s *Server) authenticateRFC1929(conn net.Conn, br *bufio.Reader) bool {
	ver, err := br.ReadByte()
	if err != nil || ver != 0x01 {
		s.authFailures.Add(1)
		return false
	}
	ulen, err := br.ReadByte()
	if err != nil {
		s.authFailures.Add(1)
		return false
	}
	user := make([]byte, int(ulen))
	defer wipeBytes(user)
	if _, err := io.ReadFull(br, user); err != nil {
		s.authFailures.Add(1)
		return false
	}
	plen, err := br.ReadByte()
	if err != nil {
		s.authFailures.Add(1)
		return false
	}
	pass := make([]byte, int(plen))
	defer wipeBytes(pass)
	if _, err := io.ReadFull(br, pass); err != nil {
		s.authFailures.Add(1)
		return false
	}

	if !s.verifyCredentials(user, pass) {
		s.authFailures.Add(1)
		_, _ = conn.Write([]byte{0x01, 0x01})
		return false
	}
	_, err = conn.Write([]byte{0x01, 0x00})
	return err == nil
}

func (s *Server) verifyCredentials(user, pass []byte) bool {
	s.credMu.RLock()
	defer s.credMu.RUnlock()
	if len(s.username) == 0 || len(s.password) == 0 {
		return false
	}
	uMatch := subtle.ConstantTimeCompare(user, s.username)
	pMatch := subtle.ConstantTimeCompare(pass, s.password)
	return (uMatch & pMatch) == 1
}

func (s *Server) handleConnect(ctx context.Context, conn *net.TCPConn, br *bufio.Reader, target string) {
	dialCtx, cancelDial := context.WithTimeout(ctx, handshakeTimeout)
	remote, err := s.dialer.OpenTCP(dialCtx, target)
	cancelDial()
	if err != nil {
		_, _ = conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0}) // connection refused
		return
	}
	defer remote.Close()
	stopRemote := context.AfterFunc(ctx, func() { _ = remote.Close() })
	defer stopRemote()

	if _, err := conn.Write([]byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0}); err != nil {
		return
	}
	if err := conn.SetDeadline(time.Time{}); err != nil {
		return
	}

	s.activeStreams.Add(1)
	defer s.activeStreams.Add(-1)

	errCh := make(chan error, 1)
	go func() {
		_, copyErr := io.Copy(remote, br)
		if cw, ok := remote.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
		errCh <- copyErr
	}()
	_, _ = io.Copy(conn, remote)
	_ = conn.CloseWrite()
	// Ensure the reverse direction terminates cleanly if remote closed without client EOF.
	_ = conn.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
	_ = remote.Close()
	<-errCh
}

func (s *Server) handleUDPAssociate(ctx context.Context, conn *net.TCPConn, br *bufio.Reader, wantPort int) {
	pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		_, _ = conn.Write([]byte{0x05, 0x01, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	defer pc.Close()

	bndPort := uint16(pc.LocalAddr().(*net.UDPAddr).Port)
	reply := []byte{
		0x05, 0x00, 0x00, 0x01,
		127, 0, 0, 1,
		byte(bndPort >> 8), byte(bndPort),
	}
	if _, err := conn.Write(reply); err != nil {
		return
	}
	if err := conn.SetDeadline(time.Time{}); err != nil {
		return
	}

	s.activeUDPs.Add(1)
	defer s.activeUDPs.Add(-1)

	assocCtx, cancelAssoc := context.WithCancel(ctx)
	defer cancelAssoc()

	// The UDP association is strictly bound to the lifetime of the authenticated TCP control connection.
	tcpDone := make(chan struct{})
	go func() {
		defer close(tcpDone)
		_, _ = io.Copy(io.Discard, br)
		cancelAssoc()
	}()
	stopUDP := context.AfterFunc(assocCtx, func() {
		_ = pc.Close()
		_ = conn.Close()
	})
	defer stopUDP()

	assoc := &udpAssociation{
		dialer:   s.dialer,
		pc:       pc,
		wantPort: wantPort,
		targets:  make(map[string]*udpTarget),
	}
	assoc.run(assocCtx)
	assoc.waitAll()
	_ = conn.Close()
	<-tcpDone
}

type udpAssociation struct {
	dialer   Dialer
	pc       *net.UDPConn
	wantPort int

	mu      sync.Mutex
	client  netip.AddrPort
	targets map[string]*udpTarget
	wg      sync.WaitGroup
}

type udpTarget struct {
	dst  string
	q    chan *[]byte
	done chan struct{}
}

func (a *udpAssociation) run(ctx context.Context) {
	bp := udpReadPool.Get().(*[]byte)
	defer udpReadPool.Put(bp)
	buf := *bp
	for {
		n, from, err := a.pc.ReadFromUDPAddrPort(buf)
		if err != nil {
			return
		}
		from = netip.AddrPortFrom(from.Addr().Unmap(), from.Port())
		if from.Addr() != loopbackV4 {
			continue
		}
		if a.wantPort != 0 && int(from.Port()) != a.wantPort {
			continue
		}
		a.mu.Lock()
		if !a.client.IsValid() {
			a.client = from
		}
		matchesClient := from == a.client
		a.mu.Unlock()
		if !matchesClient {
			continue
		}

		dst, payload, ok := parseUDPHeader(buf[:n])
		if !ok {
			continue
		}
		pb := udpPktPool.Get().(*[]byte)
		*pb = append((*pb)[:0], payload...)
		a.forward(ctx, dst, pb)
	}
}

func (a *udpAssociation) forward(ctx context.Context, dst string, data *[]byte) {
	a.mu.Lock()
	if ctx.Err() != nil {
		a.mu.Unlock()
		putPooledUDPPkt(data)
		return
	}
	t := a.targets[dst]
	if t == nil {
		if len(a.targets) >= udpMaxTargets {
			a.mu.Unlock()
			putPooledUDPPkt(data)
			return
		}
		t = &udpTarget{
			dst:  dst,
			q:    make(chan *[]byte, udpTargetQueue),
			done: make(chan struct{}),
		}
		a.targets[dst] = t
		a.wg.Add(1)
		go func(target *udpTarget) {
			defer a.wg.Done()
			a.serveTarget(ctx, target)
		}(t)
	}
	a.mu.Unlock()

	select {
	case t.q <- data:
	case <-t.done:
		putPooledUDPPkt(data)
	default:
		// Drop when per-destination queue is saturated rather than blocking the UDP reader.
		putPooledUDPPkt(data)
	}
}

func (a *udpAssociation) serveTarget(ctx context.Context, t *udpTarget) {
	defer func() {
		a.mu.Lock()
		if a.targets[t.dst] == t {
			delete(a.targets, t.dst)
		}
		a.mu.Unlock()
		close(t.done)
		for {
			select {
			case pb := <-t.q:
				putPooledUDPPkt(pb)
			default:
				return
			}
		}
	}()

	dialCtx, cancelDial := context.WithTimeout(ctx, handshakeTimeout)
	flow, err := a.dialer.OpenUDP(dialCtx, t.dst)
	cancelDial()
	if err != nil {
		return
	}
	defer flow.Close()
	stopFlow := context.AfterFunc(ctx, func() { _ = flow.Close() })
	defer stopFlow()

	host, portStr, err := net.SplitHostPort(t.dst)
	if err != nil {
		return
	}
	portNum, err := strconv.Atoi(portStr)
	if err != nil || portNum <= 0 || portNum > 65535 {
		return
	}
	replyHdr := appendSocksAddr([]byte{0x00, 0x00, 0x00}, host, portNum)
	replyBuf := make([]byte, len(replyHdr), len(replyHdr)+2048)
	copy(replyBuf, replyHdr)

	idleTimeout := udpIdleTimeout
	if portNum == 53 {
		idleTimeout = udpDNSIdleTimeout
	}
	deadlineRefresh := min(2*time.Second, max(idleTimeout/4, time.Millisecond))

	var lastActive atomic.Int64
	lastActive.Store(time.Now().UnixNano())

	sendDone := make(chan struct{})
	stopSend := make(chan struct{})
	go func() {
		defer close(sendDone)
		for {
			select {
			case pb := <-t.q:
				lastActive.Store(time.Now().UnixNano())
				err := flow.SendDatagram(*pb)
				putPooledUDPPkt(pb)
				if err != nil && !errors.Is(err, relay.ErrDatagramTooLarge) {
					_ = flow.Close()
					return
				}
			case <-stopSend:
				return
			case <-ctx.Done():
				return
			}
		}
	}()
	defer func() {
		close(stopSend)
		<-sendDone
	}()

	var lastDeadline time.Time
	for {
		now := time.Now()
		if lastDeadline.IsZero() || now.Sub(lastDeadline) >= deadlineRefresh {
			_ = flow.SetReadDeadline(now.Add(idleTimeout))
			lastDeadline = now
		}
		resp, err := flow.ReadDatagram()
		if err != nil {
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				if time.Since(time.Unix(0, lastActive.Load())) < idleTimeout && ctx.Err() == nil {
					lastDeadline = time.Time{}
					continue
				}
			}
			return
		}
		lastActive.Store(time.Now().UnixNano())

		a.mu.Lock()
		client := a.client
		a.mu.Unlock()
		if !client.IsValid() {
			return
		}
		replyBuf = append(replyBuf[:len(replyHdr)], resp...)
		_, _ = a.pc.WriteToUDPAddrPort(replyBuf, client)
	}
}

func (a *udpAssociation) waitAll() {
	a.wg.Wait()
}

func readSocksAddr(br *bufio.Reader, atyp byte) (string, error) {
	switch atyp {
	case 0x01: // IPv4
		var b [4]byte
		if _, err := io.ReadFull(br, b[:]); err != nil {
			return "", err
		}
		return netip.AddrFrom4(b).String(), nil
	case 0x04: // IPv6
		var b [16]byte
		if _, err := io.ReadFull(br, b[:]); err != nil {
			return "", err
		}
		return netip.AddrFrom16(b).String(), nil
	case 0x03: // Domain
		n, err := br.ReadByte()
		if err != nil {
			return "", err
		}
		if n == 0 {
			return "", errors.New("socks5: empty domain")
		}
		b := make([]byte, int(n))
		if _, err := io.ReadFull(br, b); err != nil {
			return "", err
		}
		return string(b), nil
	default:
		return "", fmt.Errorf("socks5: unsupported atyp %d", atyp)
	}
}

func parseUDPHeader(b []byte) (dst string, payload []byte, ok bool) {
	if len(b) < 4 || b[0] != 0x00 || b[1] != 0x00 || b[2] != 0x00 {
		return "", nil, false
	}
	rest := b[4:]
	var host string
	switch b[3] {
	case 0x01: // IPv4
		if len(rest) < 4+2 {
			return "", nil, false
		}
		host = netip.AddrFrom4([4]byte(rest[:4])).String()
		rest = rest[4:]
	case 0x04: // IPv6
		if len(rest) < 16+2 {
			return "", nil, false
		}
		host = netip.AddrFrom16([16]byte(rest[:16])).String()
		rest = rest[16:]
	case 0x03: // Domain
		if len(rest) < 1 || rest[0] == 0 {
			return "", nil, false
		}
		n := int(rest[0])
		if len(rest) < 1+n+2 {
			return "", nil, false
		}
		host = string(rest[1 : 1+n])
		rest = rest[1+n:]
	default:
		return "", nil, false
	}
	port := binary.BigEndian.Uint16(rest[:2])
	if port == 0 {
		return "", nil, false
	}
	return net.JoinHostPort(host, strconv.Itoa(int(port))), rest[2:], true
}

func appendSocksAddr(b []byte, host string, port int) []byte {
	if ip, err := netip.ParseAddr(host); err == nil {
		ip = ip.Unmap()
		if ip.Is4() {
			a := ip.As4()
			b = append(append(b, 0x01), a[:]...)
		} else {
			a := ip.As16()
			b = append(append(b, 0x04), a[:]...)
		}
	} else {
		if len(host) > 255 {
			host = host[:255]
		}
		b = append(append(b, 0x03, byte(len(host))), host...)
	}
	return binary.BigEndian.AppendUint16(b, uint16(port))
}

func peerIP(addr net.Addr) netip.Addr {
	tcp, ok := addr.(*net.TCPAddr)
	if !ok {
		return netip.Addr{}
	}
	ip, ok := netip.AddrFromSlice(tcp.IP)
	if !ok {
		return netip.Addr{}
	}
	return ip.Unmap()
}

func wipeBytes(b []byte) {
	for i := range b {
		b[i] = 0
	}
}
