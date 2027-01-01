// Package turbowire preserves UDP boundaries inside the authenticated transit
// datagram flow. This file is shared by the standalone Android and node builds.
package turbowire

import (
	"encoding/binary"
	"time"
)

// A full inner packet may exceed one outer datagram. Bound reassembly even
// under sustained loss. Each decoder belongs to exactly one authenticated flow.
const (
	chunk     = 1024
	header    = 6
	MaxPacket = 2048
)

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

type partial struct {
	seq   uint32
	at    time.Time
	parts [2][]byte
}
type Decoder struct{ slots [64]partial }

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
		*entry = partial{seq: id, at: now}
	}
	entry.parts[b[1]&1] = append([]byte(nil), b[header:]...)
	if entry.parts[0] == nil || entry.parts[1] == nil {
		return nil
	}
	packet := append(entry.parts[0], entry.parts[1]...)
	*entry = partial{}
	return packet
}
