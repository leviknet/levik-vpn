package core

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/AFK-in-RL/tsubasa/relay"
	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
	"github.com/leviknet/levik-core-tsubasa/internal/turbowire"
)

// One private loopback endpoint for Config.Also, one authenticated OpenUDP
// flow per inner source port. B never receives an arbitrary destination.
type ownerEntry struct {
	raw        syscall.RawConn
	verifiedAt atomic.Int64
}

type bridge struct {
	ctx        context.Context
	cancel     context.CancelFunc
	socket     *net.UDPConn
	endpoint   netip.AddrPort
	client     *relay.Client
	expiry     atomic.Int64
	renewCh    chan struct{}
	stats      *turboState
	bindFailed atomic.Bool
	mu         sync.Mutex
	owners     map[netip.AddrPort]*ownerEntry
	flows      map[netip.AddrPort]relay.DatagramFlow
	wg         sync.WaitGroup
	wireMu     sync.Mutex
	wires      []syscall.RawConn
}

// Stop writes even on a reconnect already inside the upstream five-second
// handshake. Retain RawConn, never a borrowed fd number that could be reused.
func (b *bridge) protectWire(protect controlFn) controlFn {
	return func(network, address string, raw syscall.RawConn) error {
		b.wireMu.Lock()
		defer b.wireMu.Unlock()
		if !b.live() {
			return ErrProtectFailed
		}
		if len(b.wires) >= 32 {
			kept := b.wires[:0]
			for _, old := range b.wires {
				if old.Control(func(uintptr) {}) == nil {
					kept = append(kept, old)
				}
			}
			clear(b.wires[len(kept):])
			b.wires = kept
			if len(kept) >= 64 {
				return ErrProtectFailed
			}
		}
		if err := protect(network, address, raw); err != nil {
			b.bindFailed.Store(true)
			return err
		}
		if !b.live() {
			return ErrProtectFailed
		}
		b.wires = append(b.wires, raw)
		return nil
	}
}

func (b *bridge) stopWrites() {
	b.wireMu.Lock()
	defer b.wireMu.Unlock()
	for _, wire := range b.wires {
		_ = wire.Control(func(fd uintptr) { _ = syscall.Shutdown(int(fd), syscall.SHUT_WR) })
	}
	b.wires = nil
}

func (s *session) openBridge(parent context.Context, o offer) (*bridge, error) {
	// Reuse the same canonical key parser and stable preset as the ordinary path.
	cfg, err := hostapi.TransitConfig(o.endpoint(), o.PSK)
	if err != nil {
		return nil, err
	}
	defer cfg.Wipe()
	rc, _, err := hostapi.BuildRelayConfig(cfg)
	if err != nil {
		return nil, err
	}
	// Transit B is short-lived and carries turbowire chunks <= 1030 B (well under PMTU
	// and outside the drop window); skip periodic size-sweep calibration probes on B.
	rc.Calibrate = false
	protect := s.alternate
	if protect == nil {
		protect = s.protectFn
	}
	ctx, cancel := context.WithCancel(parent)
	b := &bridge{
		stats:   &s.turbo,
		ctx:     ctx,
		cancel:  cancel,
		renewCh: make(chan struct{}, 1),
		owners:  map[netip.AddrPort]*ownerEntry{},
		flows:   map[netip.AddrPort]relay.DatagramFlow{},
	}
	b.renew(o.ExpiresAt)
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		cancel()
		hostapi.WipeBytes(rc.PSK)
		return nil, err
	}
	b.socket = conn
	b.endpoint = netip.AddrPortFrom(netip.MustParseAddr("127.0.0.1"), uint16(conn.LocalAddr().(*net.UDPAddr).Port))
	io := newStreamsOnlyPacketIO()
	rc.Control = b.protectWire(makeSocketControl(&s.turbo.wire, true, protect, nil, &s.stopping, nil, nil))
	b.client = relay.NewPacketClient(io, []*net.UDPAddr{net.UDPAddrFromAddrPort(o.endpoint())}, rc, cfg.Keepalive)
	// An upstream startup may complete after cancellation. Keep the heap key
	// private to that client; don't zero it beneath an in-progress handshake.
	timer := time.AfterFunc(5*time.Second, cancel)
	err = b.client.Start(ctx)
	timer.Stop()
	if err != nil || !b.live() || !b.client.DatagramsAvailable() {
		cancel()
		b.stopWrites()
		conn.Close()
		io.Close()
		if b.bindFailed.Load() {
			return nil, ErrProtectFailed
		}
		return nil, errors.New("transit unavailable")
	}
	b.wg.Add(2)
	go b.forward()
	go func() {
		defer b.wg.Done()
		defer b.stopWrites()
		defer conn.Close()
		defer io.Close()
		b.watchExpiry()
	}()
	return b, nil
}

func (b *bridge) watchExpiry() {
	wait := time.Until(time.Unix(b.expiry.Load(), 0))
	if wait < 0 {
		wait = 0
	}
	timer := time.NewTimer(wait)
	defer timer.Stop()
	for {
		select {
		case <-b.ctx.Done():
			return
		case <-b.renewCh:
			if !timer.Stop() {
				select {
				case <-timer.C:
				default:
				}
			}
			w := time.Until(time.Unix(b.expiry.Load(), 0))
			if w < 0 {
				w = 0
			}
			timer.Reset(w)
		case <-timer.C:
			if !b.live() {
				b.cancel()
				return
			}
			w := time.Until(time.Unix(b.expiry.Load(), 0))
			if w <= 0 {
				b.cancel()
				return
			}
			timer.Reset(w)
		}
	}
}

func (b *bridge) live() bool { return b.ctx.Err() == nil && time.Now().Unix() < b.expiry.Load() }
func (b *bridge) renew(deadline int64) {
	b.expiry.Store(deadline)
	if b.renewCh != nil {
		select {
		case b.renewCh <- struct{}{}:
		default:
		}
	}
}
func (b *bridge) close() {
	b.cancel()
	b.socket.Close()
	b.mu.Lock()
	list := make([]relay.DatagramFlow, 0, len(b.flows))
	for _, f := range b.flows {
		list = append(list, f)
	}
	b.mu.Unlock()
	for _, f := range list {
		_ = f.SetReadDeadline(time.Now())
		f.Close()
	}
	b.wg.Wait()
	// All our loops, protected writes and host callbacks are now stopped.
	// The relay owns its cancelled workers until its handshake timer expires.
	// Don't hold the Android Stop request or a radio lease behind that timer.
}

// Bind only the internal path to loopback. Retain the actual owner so that a
// local process reusing a retired port cannot inject packets into transit.
func localPort(raw syscall.RawConn, bind bool) (addr netip.AddrPort, err error) {
	var inner error
	err = raw.Control(func(fd uintptr) {
		if bind {
			inner = syscall.Bind(int(fd), &syscall.SockaddrInet4{Addr: [4]byte{127, 0, 0, 1}})
			if inner != nil {
				return
			}
		}
		var sa syscall.Sockaddr
		sa, inner = syscall.Getsockname(int(fd))
		if a, ok := sa.(*syscall.SockaddrInet4); ok && a.Port > 0 {
			addr = netip.AddrPortFrom(netip.AddrFrom4(a.Addr), uint16(a.Port))
		}
	})
	if err == nil {
		err = inner
	}
	if err == nil && !addr.Addr().IsLoopback() {
		err = ErrProtectFailed
	}
	return
}

type controlFn func(string, string, syscall.RawConn) error

func (b *bridge) wrapControl(primary controlFn) controlFn {
	// The relay reserves a slot for B after the race. Never reject a
	// protected fallback A socket just because an earlier socket still exists.
	return func(network, address string, raw syscall.RawConn) error {
		if address != b.endpoint.String() {
			return primary(network, address, raw)
		}
		if !b.live() {
			return ErrProtectFailed
		}
		addr, err := localPort(raw, true)
		if err != nil {
			return err
		}
		b.mu.Lock()
		defer b.mu.Unlock()
		if len(b.owners) >= 32 {
			for a, r := range b.owners {
				if now, e := localPort(r.raw, false); e != nil || now != a {
					delete(b.owners, a)
				}
			}
		}
		if len(b.owners) >= 32 || b.flows[addr] != nil {
			return ErrProtectFailed
		}
		entry := &ownerEntry{raw: raw}
		entry.verifiedAt.Store(time.Now().UnixNano())
		b.owners[addr] = entry
		return nil
	}
}

const ownerVerifyInterval = time.Second

func (b *bridge) owns(src netip.AddrPort, force bool) bool {
	b.mu.Lock()
	entry := b.owners[src]
	b.mu.Unlock()
	if entry == nil {
		return false
	}
	now := time.Now().UnixNano()
	if !force && now-entry.verifiedAt.Load() < int64(ownerVerifyInterval) {
		return true
	}
	bound, e := localPort(entry.raw, false)
	if e == nil && bound == src {
		entry.verifiedAt.Store(now)
		return true
	}
	return false
}

const bridgeReadDeadline = 20 * time.Second
const bridgeDeadlineRefresh = 2 * time.Second

func (b *bridge) forward() {
	defer b.wg.Done()
	var seq uint32
	var buf [turbowire.MaxPacket + 1]byte
	var splitScratch [2][turbowire.MaxFrame]byte
	var partsBuf [2][]byte
	for b.live() {
		n, src, e := b.socket.ReadFromUDPAddrPort(buf[:])
		if e != nil {
			return
		}
		if !b.live() || n == 0 || n > turbowire.MaxPacket || !b.owns(src, false) {
			continue
		}
		b.mu.Lock()
		flow := b.flows[src]
		if flow == nil && len(b.flows) < 32 {
			b.mu.Unlock()
			if !b.owns(src, true) {
				continue
			}
			b.mu.Lock()
			flow = b.flows[src]
			if flow == nil && len(b.flows) < 32 {
				flow, e = b.client.OpenUDP(transitTarget)
				if e == nil {
					b.flows[src] = flow
					b.wg.Add(1)
					go b.reverse(src, flow)
				}
			}
		}
		b.mu.Unlock()
		if e != nil || flow == nil {
			continue
		}
		seq++
		for _, part := range turbowire.SplitInto(partsBuf[:0], &splitScratch, seq, buf[:n]) {
			if flow.SendDatagram(part) != nil {
				break
			}
			b.stats.up.Add(uint64(len(part)))
		}
	}
}
func (b *bridge) reverse(src netip.AddrPort, f relay.DatagramFlow) {
	defer b.wg.Done()
	defer func() {
		b.mu.Lock()
		delete(b.flows, src)
		b.mu.Unlock()
		f.Close()
	}()
	var dec turbowire.Decoder
	defer dec.Reset()
	var lastDeadline time.Time
	for b.live() {
		now := time.Now()
		if lastDeadline.IsZero() || now.Sub(lastDeadline) >= bridgeDeadlineRefresh {
			_ = f.SetReadDeadline(now.Add(bridgeReadDeadline))
			lastDeadline = now
		}
		part, e := f.ReadDatagram()
		if e != nil || !b.live() || !b.owns(src, false) {
			return
		}
		if pkt := dec.Push(part); pkt != nil {
			if _, e = b.socket.WriteToUDPAddrPort(pkt, src); e != nil {
				return
			}
			b.stats.down.Add(uint64(len(pkt)))
		}
	}
}
