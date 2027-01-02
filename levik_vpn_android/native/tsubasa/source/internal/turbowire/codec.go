// Package turbowire preserves UDP boundaries inside the authenticated transit
// datagram flow. This file is shared by the standalone Android and node builds.
package turbowire

import (
	"encoding/binary"
	"sync"
	"time"
)

// A full inner packet may exceed one outer datagram. Bound reassembly even
// under sustained loss. Each decoder belongs to exactly one authenticated flow.
const (
	chunk     = 1024
	header    = 6
	MaxFrame  = header + chunk
	MaxPacket = 2048
)

var fragPool = sync.Pool{
	New: func() any {
		var b [chunk]byte
		return &b
	},
}

func Split(seq uint32, packet []byte) [][]byte {
	if len(packet) == 0 || len(packet) > MaxPacket {
		return nil
	}
	out := make([][]byte, 0, 2)
	for offset := 0; offset < len(packet); offset += chunk {
		end := min(len(packet), offset+chunk)
		b := make([]byte, header+end-offset)
		b[0] = 1
		b[1] = byte(offset / chunk)
		if len(packet) > chunk {
			b[1] |= 2
		}
		binary.BigEndian.PutUint32(b[2:], seq)
		copy(b[header:], packet[offset:end])
		out = append(out, b)
	}
	return out
}

// SplitInto encodes packet into caller-owned scratch storage with zero heap allocations.
// The returned slices alias scratch and remain valid until the next SplitInto call.
func SplitInto(dst [][]byte, scratch *[2][MaxFrame]byte, seq uint32, packet []byte) [][]byte {
	if len(packet) == 0 || len(packet) > MaxPacket {
		return nil
	}
	out := dst[:0]
	idx := 0
	for offset := 0; offset < len(packet); offset += chunk {
		end := min(len(packet), offset+chunk)
		b := scratch[idx][:header+end-offset]
		b[0] = 1
		b[1] = byte(idx)
		if len(packet) > chunk {
			b[1] |= 2
		}
		binary.BigEndian.PutUint32(b[2:], seq)
		copy(b[header:], packet[offset:end])
		out = append(out, b)
		idx++
	}
	return out
}

type partial struct {
	seq   uint32
	at    time.Time
	parts [2]*[chunk]byte
	lens  [2]int
}

func (p *partial) release() {
	for i := range p.parts {
		if p.parts[i] != nil {
			fragPool.Put(p.parts[i])
			p.parts[i] = nil
		}
		p.lens[i] = 0
	}
}

type Decoder struct {
	slots [64]partial
	out   [MaxPacket]byte
}

// Reset releases any pooled fragment buffers retained by incomplete slots.
func (d *Decoder) Reset() {
	for i := range d.slots {
		d.slots[i].release()
		d.slots[i] = partial{}
	}
}

func (d *Decoder) Push(b []byte) []byte {
	if len(b) <= header || len(b) > header+chunk || b[0] != 1 {
		return nil
	}
	switch b[1] {
	case 0:
		return b[header:]
	case 2:
		if len(b) != header+chunk {
			return nil
		}
	case 3:
	default:
		return nil
	}
	id := binary.BigEndian.Uint32(b[2:])
	entry := &d.slots[id%uint32(len(d.slots))]
	now := time.Now()
	if entry.seq != id || now.Sub(entry.at) > time.Second {
		entry.release()
		*entry = partial{seq: id, at: now}
	}
	slot := b[1] & 1
	buf := entry.parts[slot]
	if buf == nil {
		buf = fragPool.Get().(*[chunk]byte)
		entry.parts[slot] = buf
	}
	payload := b[header:]
	copy(buf[:], payload)
	entry.lens[slot] = len(payload)
	if entry.parts[0] == nil || entry.parts[1] == nil {
		return nil
	}
	n0, n1 := entry.lens[0], entry.lens[1]
	copy(d.out[:n0], entry.parts[0][:n0])
	copy(d.out[n0:n0+n1], entry.parts[1][:n1])
	entry.release()
	*entry = partial{}
	return d.out[:n0+n1]
}
