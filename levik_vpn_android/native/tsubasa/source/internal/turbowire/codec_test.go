package turbowire

import (
	"bytes"
	"testing"
	"time"
)

func TestDatagrams(t *testing.T) {
	var d Decoder
	for n := 1; n <= MaxPacket; n++ {
		packet := bytes.Repeat([]byte{byte(n)}, n)
		parts := Split(uint32(n), packet)
		if len(parts) == 2 && d.Push(parts[1]) != nil {
			t.Fatal("incomplete accepted")
		}
		if !bytes.Equal(d.Push(parts[0]), packet) {
			t.Fatal(n)
		}
	}
	if Split(1, nil) != nil || Split(1, make([]byte, MaxPacket+1)) != nil {
		t.Fatal("oversize or empty")
	}
	for _, p := range [][]byte{nil, {}, make([]byte, 4096), {1, 1, 1, 1, 1, 1, 1}, {1, 2, 1, 1, 1, 1, 1}, {2, 0, 1, 1, 1, 1, 1}} {
		if d.Push(p) != nil {
			t.Fatal("bad frame")
		}
	}
	a := Split(1, make([]byte, 1300))
	b := Split(65, make([]byte, 1300))
	if d.Push(a[0]) != nil || d.Push(b[1]) != nil || d.Push(a[1]) != nil {
		t.Fatal("combined unrelated fragments")
	}
	d.slots[1].at = time.Now().Add(-2 * time.Second)
	if d.Push(a[0]) != nil {
		t.Fatal("stale fragment")
	}
	d.Reset()
}

func TestSplitIntoMatchesSplitAndZeroAllocs(t *testing.T) {
	var scratch [2][MaxFrame]byte
	var partsBuf [2][]byte
	var dec Decoder
	defer dec.Reset()

	for _, n := range []int{1, 512, chunk, chunk + 1, 1450, MaxPacket} {
		pkt := bytes.Repeat([]byte{byte(n % 251)}, n)
		want := Split(uint32(n), pkt)
		got := SplitInto(partsBuf[:0], &scratch, uint32(n), pkt)
		if len(got) != len(want) {
			t.Fatalf("size %d: len=%d want=%d", n, len(got), len(want))
		}
		for i := range want {
			if !bytes.Equal(got[i], want[i]) {
				t.Fatalf("size %d part %d wire mismatch", n, i)
			}
		}
		var out []byte
		for _, p := range got {
			out = dec.Push(p)
		}
		if !bytes.Equal(out, pkt) {
			t.Fatalf("size %d round-trip mismatch", n)
		}
	}

	// Verify steady-state SplitInto + Decoder.Push allocates zero heap objects.
	sample := bytes.Repeat([]byte{0x5a}, 1450)
	// Warm pool once.
	for _, p := range SplitInto(partsBuf[:0], &scratch, 1, sample) {
		_ = dec.Push(p)
	}
	seq := uint32(2)
	allocs := testing.AllocsPerRun(50, func() {
		seq++
		var res []byte
		for _, p := range SplitInto(partsBuf[:0], &scratch, seq, sample) {
			res = dec.Push(p)
		}
		if len(res) != len(sample) {
			t.Fatal("unexpected decoded length")
		}
	})
	if allocs != 0 {
		t.Fatalf("expected 0 allocs/op on turbowire hot path, got %.1f", allocs)
	}
}
