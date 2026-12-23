// Package transport handles TCP connections to the Android AllRelay server.
//
// The Android server listens on a single port (5000). Each stream has its own
// connection: the PC first sends the ID of the stream, and the server answers
// with one byte when the stream is ready, or if it is not allowed.
package transport

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"strconv"
	"sync"
	"time"

	"github.com/allrelay/allrelay-server/internal/protocol"
)

const (
	connectTimeout = 5 * time.Second

	handshakeReady      = 0xAC
	handshakeNotAllowed = 0x00
	// Sent by the versions which have one port per stream, whatever the PC sends.
	handshakeLegacy = 0xAB
)

// Trying again cannot fix these errors.
var (
	errNotAllowed = errors.New("not allowed in the settings of the phone")
	errLegacy     = errors.New("AllRelay is too old on the phone, update the app and restart it")
)

// Connection holds all TCP connections to the Android server.
type Connection struct {
	mu     sync.RWMutex
	host   string
	closed bool

	video   net.Conn
	camera  net.Conn
	mic     net.Conn
	speaker net.Conn
	control net.Conn
}

// Connect opens the requested streams of the phone, in parallel.
func Connect(ctx context.Context, host string, port uint16, streamIDs ...uint32) (*Connection, error) {
	type result struct {
		id   uint32
		conn net.Conn
		err  error
	}
	results := make(chan result, len(streamIDs))
	for _, id := range streamIDs {
		go func() {
			conn, err := ConnectStream(ctx, host, port, id)
			results <- result{id, conn, err}
		}()
	}

	conn := &Connection{host: host}
	var firstErr error
	for range streamIDs {
		r := <-results
		if r.err == nil {
			r.err = conn.InstallStream(r.id, r.conn)
		}
		if r.err != nil && firstErr == nil {
			firstErr = r.err
		}
	}

	if firstErr != nil {
		conn.Close()
		return nil, firstErr
	}
	return conn, nil
}

// ConnectStream opens one stream of the phone. It tries again if the phone is not
// ready, and aborts promptly on context cancellation.
func ConnectStream(ctx context.Context, host string, port uint16, id uint32) (net.Conn, error) {
	var maxRetries int
	switch id {
	case protocol.StreamMic, protocol.StreamSpeaker:
		maxRetries = 5
	case protocol.StreamScreen, protocol.StreamCamera, protocol.StreamControl:
		maxRetries = 8
	default:
		return nil, fmt.Errorf("unknown stream id: %d", id)
	}
	name := protocol.StreamName(id)

	var lastErr error
	for i := range maxRetries {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		default:
		}

		conn, err := connectOnce(ctx, host, port, id)
		if err == nil {
			return conn, nil
		}
		if errors.Is(err, errNotAllowed) || errors.Is(err, errLegacy) {
			return nil, err
		}
		lastErr = err
		if i < maxRetries-1 {
			slog.Debug(name+" stream not ready, retrying...", "attempt", i+1, "error", err)
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-time.After(time.Duration(i+1) * 500 * time.Millisecond):
			}
		}
	}
	slog.Warn(name+" connection failed after retries", "attempts", maxRetries, "error", lastErr)
	return nil, lastErr
}

// connectOnce opens a connection, asks for a stream, and waits until it is ready.
func connectOnce(ctx context.Context, host string, port uint16, id uint32) (net.Conn, error) {
	name := protocol.StreamName(id)
	addr := net.JoinHostPort(host, strconv.Itoa(int(port)))

	dialer := net.Dialer{Timeout: connectTimeout}
	conn, err := dialer.DialContext(ctx, "tcp", addr)
	if err != nil {
		return nil, fmt.Errorf("dial %s: %w", name, err)
	}

	if tcpConn, ok := conn.(*net.TCPConn); ok {
		tcpConn.SetNoDelay(true)
		if id == protocol.StreamSpeaker {
			tcpConn.SetWriteBuffer(8 * 1024)
		} else {
			tcpConn.SetReadBuffer(256 * 1024)
		}
	}

	stopDone := make(chan struct{})
	defer close(stopDone)
	go func() {
		select {
		case <-ctx.Done():
			conn.Close()
		case <-stopDone:
		}
	}()

	conn.SetDeadline(time.Now().Add(15 * time.Second))

	answer := []byte{byte(id)}
	_, err = conn.Write(answer)
	if err == nil {
		_, err = io.ReadFull(conn, answer)
	}
	if err != nil {
		conn.Close()
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, fmt.Errorf("%s handshake: %w", name, err)
	}

	switch answer[0] {
	case handshakeReady:
		conn.SetDeadline(time.Time{})
		return conn, nil
	case handshakeNotAllowed:
		err = errNotAllowed
	case handshakeLegacy:
		err = errLegacy
	default:
		err = fmt.Errorf("unexpected answer 0x%02x", answer[0])
	}
	conn.Close()
	return nil, fmt.Errorf("%s handshake: %w", name, err)
}

// Close closes all connections.
func (c *Connection) Close() error {
	if c == nil {
		return nil
	}
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return nil
	}
	c.closed = true
	var conns []net.Conn
	if c.video != nil {
		conns = append(conns, c.video)
		c.video = nil
	}
	if c.camera != nil {
		conns = append(conns, c.camera)
		c.camera = nil
	}
	if c.mic != nil {
		conns = append(conns, c.mic)
		c.mic = nil
	}
	if c.speaker != nil {
		conns = append(conns, c.speaker)
		c.speaker = nil
	}
	if c.control != nil {
		conns = append(conns, c.control)
		c.control = nil
	}
	c.mu.Unlock()

	var errs []error
	for _, conn := range conns {
		if err := conn.Close(); err != nil {
			errs = append(errs, err)
		}
	}
	return errors.Join(errs...)
}

// VideoStream returns the video (screen) connection reader.
func (c *Connection) VideoStream() io.Reader {
	if c == nil {
		return nil
	}
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.video
}

// VideoConn returns the raw video (screen) TCP connection.
func (c *Connection) VideoConn() net.Conn {
	if c == nil {
		return nil
	}
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.video
}

// CameraStream returns the camera connection reader.
func (c *Connection) CameraStream() io.Reader {
	if c == nil {
		return nil
	}
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.camera
}

// MicStream returns the mic connection reader.
func (c *Connection) MicStream() io.Reader {
	if c == nil {
		return nil
	}
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.mic
}

// SpeakerWriter returns the speaker connection writer (PC → phone).
func (c *Connection) SpeakerWriter() io.Writer {
	if c == nil {
		return nil
	}
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.speaker
}

// ControlConn returns the control connection.
func (c *Connection) ControlConn() net.Conn {
	if c == nil {
		return nil
	}
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.control
}

// CloseControlConn closes conn and only clears the active control slot when it
// still refers to that exact connection. This lets a stale reconnect clean up
// its own socket without disrupting a newer control route.
func (c *Connection) CloseControlConn(conn net.Conn) {
	if c == nil || conn == nil {
		return
	}
	c.mu.Lock()
	if c.control == conn {
		c.control = nil
	}
	c.mu.Unlock()
	conn.Close()
}

// HasStream returns true if the given stream connection was established.
func (c *Connection) HasStream(id uint32) bool {
	if c == nil {
		return false
	}
	c.mu.RLock()
	defer c.mu.RUnlock()
	switch id {
	case protocol.StreamScreen:
		return c.video != nil
	case protocol.StreamCamera:
		return c.camera != nil
	case protocol.StreamMic:
		return c.mic != nil
	case protocol.StreamSpeaker:
		return c.speaker != nil
	case protocol.StreamControl:
		return c.control != nil
	default:
		return false
	}
}

// CloseStream closes and clears a single stream connection.
// This unblocks any goroutine blocked on reads from this stream.
func (c *Connection) CloseStream(id uint32) {
	if c == nil {
		return
	}
	var toClose net.Conn
	c.mu.Lock()
	switch id {
	case protocol.StreamScreen:
		if c.video != nil {
			slog.Info("Closing screen TCP connection")
			toClose = c.video
			c.video = nil
		}
	case protocol.StreamCamera:
		if c.camera != nil {
			slog.Info("Closing camera TCP connection")
			toClose = c.camera
			c.camera = nil
		}
	case protocol.StreamMic:
		if c.mic != nil {
			slog.Info("Closing mic TCP connection")
			toClose = c.mic
			c.mic = nil
		}
	case protocol.StreamSpeaker:
		if c.speaker != nil {
			slog.Info("Closing speaker TCP connection")
			toClose = c.speaker
			c.speaker = nil
		}
	case protocol.StreamControl:
		if c.control != nil {
			slog.Info("Closing control TCP connection")
			toClose = c.control
			c.control = nil
		}
	}
	c.mu.Unlock()
	if toClose != nil {
		toClose.Close()
	}
}

// InstallStream installs a dialed socket into the given stream slot, closing any previous socket.
func (c *Connection) InstallStream(id uint32, streamConn net.Conn) error {
	if c == nil {
		if streamConn != nil {
			streamConn.Close()
		}
		return fmt.Errorf("connection is nil")
	}
	var oldConn net.Conn
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		if streamConn != nil {
			streamConn.Close()
		}
		return fmt.Errorf("connection is closed")
	}
	switch id {
	case protocol.StreamScreen:
		oldConn = c.video
		c.video = streamConn
	case protocol.StreamCamera:
		oldConn = c.camera
		c.camera = streamConn
	case protocol.StreamMic:
		oldConn = c.mic
		c.mic = streamConn
	case protocol.StreamSpeaker:
		oldConn = c.speaker
		c.speaker = streamConn
	case protocol.StreamControl:
		oldConn = c.control
		c.control = streamConn
	default:
		c.mu.Unlock()
		if streamConn != nil {
			streamConn.Close()
		}
		return fmt.Errorf("unknown stream id: %d", id)
	}
	c.mu.Unlock()

	if oldConn != nil && oldConn != streamConn {
		oldConn.Close()
	}
	return nil
}
