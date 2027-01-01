package core

import (
	"sync"
	"sync/atomic"

	"github.com/AFK-in-RL/tsubasa/relay"
)

// streamsOnlyPacketIO implements relay.PacketIO and relay.ReadWaker for a
// Tsubasa client operating strictly in streams + datagrams-on-streams mode.
//
// It intentionally never originates or accepts arbitrary IP packets (no TUN,
// no gVisor netstack fallback). Stream datagram packets are intercepted by
// relay.Client.handUp before WritePacket is invoked; any unexpected raw IP
// packet is dropped and counted.
type streamsOnlyPacketIO struct {
	wake        chan struct{}
	closed      chan struct{}
	closeOnce   sync.Once
	droppedRaw  atomic.Uint64
}

func newStreamsOnlyPacketIO() *streamsOnlyPacketIO {
	return &streamsOnlyPacketIO{
		wake:   make(chan struct{}, 1),
		closed: make(chan struct{}),
	}
}

func (p *streamsOnlyPacketIO) ReadPacket() ([]byte, error) {
	select {
	case <-p.wake:
		return nil, relay.ErrNoPacket
	case <-p.closed:
		return nil, relay.ErrNoPacket
	}
}

func (p *streamsOnlyPacketIO) WritePacket(pkt []byte) error {
	if len(pkt) > 0 {
		p.droppedRaw.Add(1)
	}
	return nil
}

func (p *streamsOnlyPacketIO) WakeRead() {
	select {
	case p.wake <- struct{}{}:
	default:
	}
}

func (p *streamsOnlyPacketIO) Close() error {
	p.closeOnce.Do(func() {
		close(p.closed)
		p.WakeRead()
	})
	return nil
}

func (p *streamsOnlyPacketIO) DroppedRawPackets() uint64 {
	return p.droppedRaw.Load()
}
