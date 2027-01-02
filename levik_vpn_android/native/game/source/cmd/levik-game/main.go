// levik-game is the Levik Game sidecar of the Direct Android app (liblevikgame.so).
// The app writes the configuration (game.Config, with the SOCKS password and the relay
// token) to stdin and closes it; nothing is written to disk. stdout carries "ready <port>"
// and then one JSON status line every two seconds; stderr carries log lines without
// addresses. Every socket it opens is loopback: Xray owns and protects the real ones.
package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"os/signal"
	"syscall"
	"time"

	"levik.local/levik-game/game"
)

const (
	activeStatusInterval = 2 * time.Second
	idleStatusInterval   = 10 * time.Second
	idleStatusHeartbeat  = 60 * time.Second
)

func shouldEmitStatus(encoded, lastEncoded []byte, now, lastEmit time.Time, heartbeat time.Duration) bool {
	if lastEmit.IsZero() || !bytes.Equal(encoded, lastEncoded) {
		return true
	}
	return now.Sub(lastEmit) >= heartbeat
}

func main() {
	raw, e := io.ReadAll(io.LimitReader(os.Stdin, 64*1024+1))
	if e != nil {
		fail("configuration unreadable")
	}
	cfg, e := game.ParseConfig(raw)
	clear(raw)
	if e != nil {
		fail(e.Error())
	}
	logger := bufio.NewWriter(os.Stderr)
	log := func(line string) { _, _ = logger.WriteString(line + "\n"); _ = logger.Flush() }
	client := game.New(cfg, nil, log)
	port, e := client.Listen(cfg.Listen.Port)
	if e != nil {
		fail("listener unavailable")
	}
	fmt.Printf("ready %d\n", port)
	go client.Run()
	signals := make(chan os.Signal, 1)
	signal.Notify(signals, syscall.SIGTERM, syscall.SIGINT)
	var (
		lastLine []byte
		lastEmit time.Time
	)
	timer := time.NewTimer(activeStatusInterval)
	defer timer.Stop()
	for {
		select {
		case <-signals:
			client.Stop()
			return
		case <-timer.C:
			status := client.Status()
			line, err := json.Marshal(status)
			if err != nil {
				client.Stop()
				return
			}
			line = append(line, '\n')
			now := time.Now()
			if shouldEmitStatus(line, lastLine, now, lastEmit, idleStatusHeartbeat) {
				// The app stopped reading: it is gone, and so is this sidecar.
				if _, err := os.Stdout.Write(line); err != nil {
					client.Stop()
					return
				}
				lastLine = line
				lastEmit = now
			}
			next := idleStatusInterval
			if status.Playing || status.Flows > 0 || status.State == "unavailable" {
				next = activeStatusInterval
			}
			timer.Reset(next)
		}
	}
}

func fail(reason string) {
	fmt.Fprintln(os.Stderr, "levik-game: "+reason)
	os.Exit(2)
}
