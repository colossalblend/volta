package main

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

// Every dial goes to the test server, including any attempted redirect.
type probeLoopback struct {
	upstream
	addr string
}

func (u probeLoopback) DialTCP(ctx context.Context, _ string, _ uint16) (net.Conn, error) {
	return (&net.Dialer{}).DialContext(ctx, "tcp", u.addr)
}

func TestProbeRequiresExpectedHTTPResponse(t *testing.T) {
	for _, tc := range []struct {
		name   string
		path   string
		status int
		ok     bool
	}{
		{"no content", "/generate_204", 204, true},
		{"ordinary page", "/", 200, true},
		{"portal page", "/generate_204", 200, false},
		{"redirect", "/", 302, false},
		{"proxy authentication", "/", 407, false},
		{"gateway error", "/", 502, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				if tc.status == 302 {
					w.Header().Set("Location", "/login")
				}
				w.WriteHeader(tc.status)
			}))
			defer server.Close()
			ms, err := probe(probeLoopback{addr: server.Listener.Addr().String()}, server.URL+tc.path, 2*time.Second)
			if (err == nil) != tc.ok || (ms > 0) != tc.ok {
				t.Fatalf("status %d: delay=%d error=%v, want success=%v", tc.status, ms, err, tc.ok)
			}
		})
	}
}
