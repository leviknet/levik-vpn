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
}
