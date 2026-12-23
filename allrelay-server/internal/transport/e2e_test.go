package transport_test

import (
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"sync"
	"testing"
	"time"

	"github.com/allrelay/allrelay-server/internal/protocol"
	"github.com/allrelay/allrelay-server/internal/transport"
)

// TestE2EMultiStream is a full end-to-end integration test:
// 1. Starts a mock Android server
// 2. Connects the AllRelay Go client
// 3. Sends tagged test packets on each stream
// 4. Verifies all packets are received and routed correctly
func TestE2EMultiStream(t *testing.T) {
	streamIDs := []uint32{0x01, 0x02, 0x03, 0x04}

	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()

	var wg sync.WaitGroup
	for range streamIDs {
		wg.Add(1)
		go func() {
			defer wg.Done()
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			defer conn.Close()

			id := make([]byte, 1)
			if _, err := io.ReadFull(conn, id); err != nil {
				return
			}
			conn.Write([]byte{0xAC})

			// Send a tagged test packet
			streamID := uint32(id[0])
			payload := fmt.Sprintf("HELLO_FROM_%s", protocol.StreamName(streamID))
			header := make([]byte, 16)
			binary.BigEndian.PutUint32(header[0:4], streamID)
			binary.BigEndian.PutUint64(header[4:12], uint64(streamID*1000))
			binary.BigEndian.PutUint32(header[12:16], uint32(len(payload)))
			conn.Write(header)
			conn.Write([]byte(payload))

			// Keep connection alive briefly
			time.Sleep(200 * time.Millisecond)
		}()
	}

	// Connect client
	port := uint16(listener.Addr().(*net.TCPAddr).Port)
	conn, err := transport.Connect(context.Background(), "127.0.0.1", port, streamIDs...)
	if err != nil {
		t.Fatalf("Connect failed: %v", err)
	}
	defer conn.Close()

	// Verify all streams connected
	for _, id := range streamIDs {
		if !conn.HasStream(id) {
			t.Errorf("Stream %s not connected", protocol.StreamName(id))
		}
	}

	// Collect received data
	received := make(map[uint32]string)
	var mu sync.Mutex
	var doneOnce sync.Once
	done := make(chan struct{})
	recordReceived := func(streamID uint32, payload []byte) {
		mu.Lock()
		received[streamID] = string(payload)
		complete := len(received) >= 3 // screen, camera, and mic
		mu.Unlock()
		if complete {
			doneOnce.Do(func() { close(done) })
		}
	}

	// Screen handler
	go func() {
		demuxer := protocol.NewDemuxer(conn.VideoStream())
		demuxer.RegisterHandler(0x01, func(h *protocol.Header, payload []byte) error {
			recordReceived(0x01, payload)
			return nil
		})
		demuxer.Run()
	}()

	// Camera handler
	go func() {
		demuxer := protocol.NewDemuxer(conn.CameraStream())
		demuxer.RegisterHandler(0x02, func(h *protocol.Header, payload []byte) error {
			recordReceived(0x02, payload)
			return nil
		})
		demuxer.Run()
	}()

	// Mic handler
	go func() {
		demuxer := protocol.NewDemuxer(conn.MicStream())
		demuxer.RegisterHandler(0x03, func(h *protocol.Header, payload []byte) error {
			recordReceived(0x03, payload)
			return nil
		})
		demuxer.Run()
	}()

	// Wait for all streams to deliver data (with timeout)
	select {
	case <-done:
		// success
	case <-time.After(5 * time.Second):
		t.Fatal("Timeout waiting for stream data")
	}

	// Verify each stream received the expected data
	mu.Lock()
	defer mu.Unlock()

	expected := map[uint32]string{
		0x01: "HELLO_FROM_screen",
		0x02: "HELLO_FROM_camera",
		0x03: "HELLO_FROM_mic",
	}

	for id, exp := range expected {
		got, ok := received[id]
		if !ok {
			t.Errorf("Stream %s: no data received", protocol.StreamName(id))
		} else if got != exp {
			t.Errorf("Stream %s: got %q, want %q", protocol.StreamName(id), got, exp)
		}
	}

	t.Logf("E2E multi-stream test passed: %d streams verified", len(received))

	// Wait for mock servers to finish
	wg.Wait()
}
