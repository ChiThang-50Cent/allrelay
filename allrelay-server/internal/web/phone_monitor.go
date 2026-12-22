package web

import (
	"context"
	"log/slog"
	"time"
)

const (
	phoneProbeInterval = 5 * time.Second
	// A probe already retransmits, but the phone may briefly leave the Wi-Fi.
	phoneProbeMaxFailures = 2
)

// startPhoneMonitorLocked watches the connected phone. Only the speaker stream is
// open by default, and writing to a phone which disappeared may succeed for
// minutes, so the streams do not tell that it is gone. The caller holds ws.mu.
func (ws *WebServer) startPhoneMonitorLocked(ip string) {
	ws.stopPhoneMonitorLocked()
	ctx, cancel := context.WithCancel(context.Background())
	ws.phoneMonitorCancel = cancel
	go ws.monitorPhone(ctx, ip)
}

func (ws *WebServer) stopPhoneMonitorLocked() {
	if ws.phoneMonitorCancel != nil {
		ws.phoneMonitorCancel()
		ws.phoneMonitorCancel = nil
	}
}

func (ws *WebServer) monitorPhone(ctx context.Context, ip string) {
	ticker := time.NewTicker(ws.phoneProbeInterval)
	defer ticker.Stop()
	failures := 0
	for {
		phone, err := ws.probePhone(ctx, ip)
		if ctx.Err() != nil {
			return
		}
		if err != nil {
			failures++
		} else {
			failures = 0
		}
		ws.updateMonitoredPhone(ctx, phone.Name, failures >= phoneProbeMaxFailures)
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

func (ws *WebServer) updateMonitoredPhone(ctx context.Context, name string, unresponsive bool) {
	ws.mu.Lock()
	phone := ws.currentConn.Phone
	// The monitor is cancelled with ws.mu held, so it still owns the phone here.
	if ctx.Err() != nil || phone == nil {
		ws.mu.Unlock()
		return
	}
	if name == "" {
		name = phone.Name
	}
	changed := phone.Name != name || phone.Unresponsive != unresponsive
	if phone.Unresponsive != unresponsive {
		slog.Info("Phone availability changed", "ip", phone.IP, "responding", !unresponsive)
	}
	phone.Name = name
	phone.Unresponsive = unresponsive
	ws.mu.Unlock()

	if changed {
		ws.publishCanonicalStatus()
	}
}
