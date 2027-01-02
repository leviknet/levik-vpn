package main

import (
	"testing"
	"time"
)

func TestShouldEmitStatusOnlyOnChangeOrHeartbeat(t *testing.T) {
	t0 := time.Date(2027, 1, 1, 12, 0, 0, 0, time.UTC)
	s1 := []byte("{\"state\":\"protected\",\"playing\":false}\n")
	s2 := []byte("{\"state\":\"single\",\"playing\":false}\n")

	if !shouldEmitStatus(s1, nil, t0, time.Time{}, idleStatusHeartbeat) {
		t.Fatal("expected initial status to emit")
	}
	if shouldEmitStatus(s1, s1, t0.Add(10*time.Second), t0, idleStatusHeartbeat) {
		t.Fatal("expected unchanged status at 10s to be suppressed")
	}
	if shouldEmitStatus(s1, s1, t0.Add(59*time.Second), t0, idleStatusHeartbeat) {
		t.Fatal("expected unchanged status before 60s heartbeat to be suppressed")
	}
	if !shouldEmitStatus(s2, s1, t0.Add(10*time.Second), t0, idleStatusHeartbeat) {
		t.Fatal("expected changed status to emit immediately")
	}
	if !shouldEmitStatus(s1, s1, t0.Add(60*time.Second), t0, idleStatusHeartbeat) {
		t.Fatal("expected unchanged status to emit at 60s heartbeat")
	}
}
