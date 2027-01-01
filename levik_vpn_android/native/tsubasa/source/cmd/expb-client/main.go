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
	"sync"
	"syscall"
	"time"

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
	var secondary core.ProtectFunc
	if route := os.Getenv("LEVIK_TEST_LOOPBACK_PAIR"); route != "" {
		// This command is a local integration harness, never built into the APK.
		core.TurboRoutes = route
		secondary = func(fd int32) bool {
			fmt.Fprintln(os.Stderr, "alternate socket protected")
			return fd >= 0
		}
	}
	primary := func(fd int32) bool { return fd >= 0 }
	var radio sync.Once
	events := func(session uint64, ev string) {
		fmt.Fprintf(os.Stderr, "event: %s\n", ev)
		if os.Getenv("LEVIK_TEST_RADIO_REBIND") == "1" {
			var event struct{ Type, Code string }
			if json.Unmarshal([]byte(ev), &event) == nil && event.Type == "turbo" && event.Code == "starting" {
				radio.Do(func() {
					// Model an Android cellular network becoming available
					// just after Turbo started on the primary network.
					time.AfterFunc(200*time.Millisecond, func() {
						if mgr.NetworkChanged(session, hostapi.DefaultControlTimeoutMs) == nil {
							fmt.Fprintln(os.Stderr, "radio rebound")
						}
					})
				})
			}
		}
	}
	var handle uint64
	var prep hostapi.PrepareResponse
	if os.Getenv("LEVIK_TEST_LEGACY") == "1" {
		handle, prep, err = mgr.Prepare(raw, primary, events)
	} else {
		handle, prep, err = mgr.PrepareWithPaths(raw, primary, secondary, events)
	}
	if err != nil {
		fmt.Fprintf(os.Stderr, "prepare: %v\n", err)
		os.Exit(1)
	}
	defer func() {
		if err := mgr.Stop(handle, hostapi.DefaultStopTimeoutMs); err != nil {
			fmt.Fprintln(os.Stderr, "stop failed")
			os.Exit(1)
		}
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
