// Command expb-client is a local Experiment B development harness that runs the
// exact Host API v1 core.Manager client wrapper against a specified Tsubasa server
// (e.g., levik_tsubasa or reference tsubasa-tun) and exposes the authenticated
// loopback SOCKS5 endpoint. Config JSON is read from stdin (never CLI flags/files).
package main

import (
	"encoding/json"
	"fmt"
	"io"
	"os"
	"os/signal"
	"syscall"

	"github.com/leviknet/levik-core-tsubasa/internal/core"
	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
)

func main() {
	raw, err := io.ReadAll(io.LimitReader(os.Stdin, hostapi.MaxConfigBytes+1))
	if err != nil {
		fmt.Fprintf(os.Stderr, "read config: %v\n", err)
		os.Exit(2)
	}
	defer hostapi.WipeBytes(raw)

	mgr := core.NewManager()
	handle, prep, err := mgr.Prepare(raw, func(fd int32) bool { return fd >= 0 }, func(_ uint64, ev string) {
		fmt.Fprintf(os.Stderr, "event: %s\n", ev)
	})
	if err != nil {
		fmt.Fprintf(os.Stderr, "prepare: %v\n", err)
		os.Exit(1)
	}
	defer func() {
		_ = mgr.Stop(handle, hostapi.DefaultStopTimeoutMs)
	}()

	startResp, err := mgr.Start(handle, hostapi.DefaultStartTimeoutMs)
	if err != nil {
		fmt.Fprintf(os.Stderr, "start: %v\n", err)
		os.Exit(1)
	}

	readyPayload := struct {
		Prepare hostapi.PrepareResponse `json:"prepare"`
		Start   hostapi.StartResponse   `json:"start"`
	}{
		Prepare: prep,
		Start:   startResp,
	}
	if err := json.NewEncoder(os.Stdout).Encode(readyPayload); err != nil {
		fmt.Fprintf(os.Stderr, "encode ready: %v\n", err)
		os.Exit(1)
	}

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	<-sigCh
}
