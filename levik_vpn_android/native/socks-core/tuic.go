package main

import "context"

func startTransport(ctx context.Context, data []byte) (<-chan struct{}, error) {
	svc, err := newService(ctx, data)
	if err != nil {
		return nil, err
	}
	done := make(chan struct{})
	go func() { defer close(done); _ = svc.serve(ctx) }()
	return done, nil
}
