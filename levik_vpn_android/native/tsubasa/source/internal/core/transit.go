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
type bridge struct {
	ctx        context.Context
	cancel     context.CancelFunc
	socket     *net.UDPConn
	endpoint   netip.AddrPort
	client     *relay.Client
	expiry     atomic.Int64
	stats      *turboState
	bindFailed atomic.Bool
	mu         sync.Mutex
	owners     map[netip.AddrPort]syscall.RawConn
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
	protect := s.alternate
	if protect == nil {
		protect = s.protectFn
	}
	ctx, cancel := context.WithCancel(parent)
	b := &bridge{stats: &s.turbo, ctx: ctx, cancel: cancel, owners: map[netip.AddrPort]syscall.RawConn{}, flows: map[netip.AddrPort]relay.DatagramFlow{}}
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
	rc.Control = b.protectWire(makeSocketControl(protect, nil, &s.stopping, nil, nil))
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
		tick := time.NewTicker(250 * time.Millisecond)
		defer tick.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-tick.C:
				if !b.live() {
					cancel()
					return
				}
			}
		}
	}()
	return b, nil
}
func (b *bridge) live() bool           { return b.ctx.Err() == nil && time.Now().Unix() < b.expiry.Load() }
func (b *bridge) renew(deadline int64) { b.expiry.Store(deadline) }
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
	// During Take the library races multiple UDP sockets to the primary.
	// Keeping both winners on A can fill the two-path budget before B
	// even receives its first measurement. Reserve one slot for B during
	// warm-up, then allow normal probing and make-before-break recovery.
	var opening sync.Mutex
	var first syscall.RawConn
	warmUntil := time.Now().Add(1500 * time.Millisecond)
	return func(network, address string, raw syscall.RawConn) error {
		if address != b.endpoint.String() {
			if b.live() && time.Now().Before(warmUntil) {
				opening.Lock()
				defer opening.Unlock()
				if first != nil && first.Control(func(uintptr) {}) == nil {
					return errors.New("primary path already open")
				}
				if err := primary(network, address, raw); err != nil {
					return err
				}
				first = raw
				return nil
			}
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
				if now, e := localPort(r, false); e != nil || now != a {
					delete(b.owners, a)
				}
			}
		}
		if len(b.owners) >= 32 || b.flows[addr] != nil {
			return ErrProtectFailed
		}
		b.owners[addr] = raw
		return nil
	}
}
func (b *bridge) owns(src netip.AddrPort) bool {
	b.mu.Lock()
	raw := b.owners[src]
	b.mu.Unlock()
	if raw == nil {
		return false
	}
	bound, e := localPort(raw, false)
	return e == nil && bound == src
}
func (b *bridge) forward() {
	defer b.wg.Done()
	var seq uint32
	var buf [turbowire.MaxPacket + 1]byte
	for b.live() {
		n, src, e := b.socket.ReadFromUDPAddrPort(buf[:])
		if e != nil {
			return
		}
		if !b.live() || n == 0 || n > turbowire.MaxPacket || !b.owns(src) {
			continue
		}
		b.mu.Lock()
		flow := b.flows[src]
		if flow == nil && len(b.flows) < 32 {
			flow, e = b.client.OpenUDP(transitTarget)
			if e == nil {
				b.flows[src] = flow
				b.wg.Add(1)
				go b.reverse(src, flow)
			}
		}
		b.mu.Unlock()
		if e != nil || flow == nil {
			continue
		}
		seq++
		for _, part := range turbowire.Split(seq, buf[:n]) {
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
	for b.live() {
		f.SetReadDeadline(time.Now().Add(20 * time.Second))
		part, e := f.ReadDatagram()
		if e != nil || !b.live() || !b.owns(src) {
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
