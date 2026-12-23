// mock-android-server: Simulates an AllRelay Android server for end-to-end testing.
//
// Listens on TCP port 5000, and sends dummy data with proper 16-byte headers on
// each connection, mimicking the real Android server behavior.
//
// Usage: go run ./cmd/mock-android-server/
// Then in another terminal: ./bin/allrelay-server --host 127.0.0.1
package main

import (
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"strings"
	"time"

	"github.com/allrelay/allrelay-server/internal/protocol"
)

const address = "127.0.0.1:5000"
const handshakeReady = 0xAC

// Packet header helpers (matching the real protocol)
const (
	HeaderSize    = 16
	FlagKeyFrame  = uint64(1 << 61)
	FlagConfig    = uint64(1 << 62)
)

func makeHeader(streamID uint32, pts uint64, flags uint64, payloadSize uint32) []byte {
	buf := make([]byte, HeaderSize)
	binary.BigEndian.PutUint32(buf[0:4], streamID)
	binary.BigEndian.PutUint64(buf[4:12], pts|flags)
	binary.BigEndian.PutUint32(buf[12:16], payloadSize)
	return buf
}

func handleConnection(conn net.Conn) {
	defer conn.Close()

	// The client chooses the stream, then waits until it is ready
	id := make([]byte, 1)
	if _, err := io.ReadFull(conn, id); err != nil {
		return
	}
	streamID := uint32(id[0])
	name := protocol.StreamName(streamID)
	conn.Write([]byte{handshakeReady})

	fmt.Printf("[%s] client connected from %s\n", name, conn.RemoteAddr())

	// Send stream config (codec info)
	configPayload := []byte(fmt.Sprintf("CONFIG %s codec=opus/h264", name))
	header := makeHeader(streamID, 0, FlagConfig, uint32(len(configPayload)))
	conn.Write(header)
	conn.Write(configPayload)

	// Send regular data packets
	frameCount := 0
	ticker := time.NewTicker(100 * time.Millisecond)
	defer ticker.Stop()

	for range ticker.C {
		frameCount++
		var payload string

		switch streamID {
		case 0x01: // screen
			payload = fmt.Sprintf("SCREEN_FRAME_%d_%s", frameCount, strings.Repeat(" ", 200))
		case 0x02: // camera
			payload = fmt.Sprintf("CAMERA_FRAME_%d_%s", frameCount, strings.Repeat(" ", 100))
		case 0x03: // mic
			payload = fmt.Sprintf("MIC_PACKET_%d_%s", frameCount, strings.Repeat(" ", 40))
		default:
			payload = fmt.Sprintf("DATA_%d", frameCount)
		}

		flags := uint64(0)
		if frameCount == 1 {
			flags = FlagKeyFrame // first frame is keyframe
		}

		header := makeHeader(streamID, uint64(frameCount*33333), flags, uint32(len(payload)))
		conn.Write(header)
		conn.Write([]byte(payload))

		// Stop after 10 frames per stream
		if frameCount >= 10 {
			break
		}
	}
}

func main() {
	listener, err := net.Listen("tcp", address)
	if err != nil {
		fmt.Printf("Failed to listen: %v\n", err)
		return
	}
	fmt.Printf("AllRelay mock Android server listening on %s. Press Ctrl+C to stop.\n", address)
	fmt.Println("Test with: ./bin/allrelay-server --host 127.0.0.1")

	for {
		conn, err := listener.Accept()
		if err != nil {
			fmt.Printf("Accept error: %v\n", err)
			return
		}
		go handleConnection(conn)
	}
}
