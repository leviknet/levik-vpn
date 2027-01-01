package main

import "context"

func startTransport(ctx context.Context, data []byte) (<-chan struct{}, error) {
	instance, err := startTrustTunnel(ctx, data)
	if err != nil {
		return nil, err
	}
	done := make(chan struct{})
	go func() { defer close(done); <-ctx.Done(); _ = instance.Close() }()
	return done, nil
}
