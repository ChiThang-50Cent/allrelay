package transport

import (
	"context"
	"errors"
	"io"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"github.com/allrelay/allrelay-server/internal/protocol"
)

// fakePhone listens on a loopback port. It answers one byte per connection, and
// counts the connections which asked for the expected stream.
func fakePhone(t *testing.T, id uint32, answer byte) (port uint16, asked *atomic.Int32) {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Failed to listen: %v", err)
	}
	t.Cleanup(func() { listener.Close() })
	asked = new(atomic.Int32)
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			t.Cleanup(func() { conn.Close() })
			got := make([]byte, 1)
			if _, err := io.ReadFull(conn, got); err == nil && uint32(got[0]) == id {
				asked.Add(1)
			}
			conn.Write([]byte{answer})
		}
	}()
	return uint16(listener.Addr().(*net.TCPAddr).Port), asked
}

func TestConnectStreamAsksForTheStream(t *testing.T) {
	port, asked := fakePhone(t, protocol.StreamCamera, handshakeReady)
	conn, err := ConnectStream(context.Background(), "127.0.0.1", port, protocol.StreamCamera)
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
	if asked.Load() != 1 {
		t.Fatal("the phone did not receive the stream ID")
	}
}

// Trying again would only delay the error by many seconds.
func TestConnectStreamDoesNotRetryDefinitiveErrors(t *testing.T) {
	tests := []struct {
		name   string
		answer byte
		want   error
	}{
		{"not allowed", handshakeNotAllowed, errNotAllowed},
		{"legacy phone", handshakeLegacy, errLegacy},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			port, asked := fakePhone(t, protocol.StreamCamera, tt.answer)
			conn, err := ConnectStream(context.Background(), "127.0.0.1", port, protocol.StreamCamera)
			if conn != nil || !errors.Is(err, tt.want) {
				t.Fatalf("got %v, error %v, want %v", conn, err, tt.want)
			}
			if n := asked.Load(); n != 1 {
				t.Fatalf("%d attempts, want 1", n)
			}
		})
	}
}

// TestConnectionEmptyClose verifies no panic on empty connection close.
func TestConnectionEmptyClose(t *testing.T) {
	conn := &Connection{}
	err := conn.Close()
	if err != nil {
		t.Errorf("Close() failed: %v", err)
	}
}

func TestInstallStreamReplacesThePreviousSocket(t *testing.T) {
	oldSpeaker, oldPeer := net.Pipe()
	defer oldPeer.Close()
	newSpeaker, newPeer := net.Pipe()
	defer newPeer.Close()

	conn := &Connection{speaker: oldSpeaker}
	defer conn.Close()
	if err := conn.InstallStream(protocol.StreamSpeaker, newSpeaker); err != nil {
		t.Fatal(err)
	}
	if conn.SpeakerWriter() != newSpeaker {
		t.Fatal("speaker connection was not replaced")
	}
	if _, err := oldPeer.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("the previous socket is still open: %v", err)
	}
}

// TestConnectFailsWhenPhoneOffline verifies that requested stream failures are not swallowed.
func TestConnectFailsWhenPhoneOffline(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Failed to listen: %v", err)
	}
	port := uint16(listener.Addr().(*net.TCPAddr).Port)
	listener.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()

	conn, err := Connect(ctx, "127.0.0.1", port, protocol.StreamSpeaker)
	if err == nil {
		conn.Close()
		t.Fatal("expected Connect to fail when the phone is offline, but it succeeded")
	}
}

// TestConnectContextCancellation verifies prompt abort on context cancellation.
func TestConnectContextCancellation(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()

	start := time.Now()
	_, err := ConnectStream(ctx, "127.0.0.1", 59999, protocol.StreamSpeaker)
	if err == nil {
		t.Fatal("expected error on cancelled context")
	}
	if elapsed := time.Since(start); elapsed > 500*time.Millisecond {
		t.Fatalf("cancellation took too long: %v", elapsed)
	}
}
