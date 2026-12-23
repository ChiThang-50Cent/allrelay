package web

import (
	"context"
	"encoding/json"
	"errors"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/allrelay/allrelay-server/internal/discovery"
)

func waitForPhone(t *testing.T, ws *WebServer, what string, ok func(*PhoneDevice) bool) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for {
		status := ws.snapshotStatus()
		if ok(status.Phone) {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("timeout waiting for %s, phone: %+v", what, status.Phone)
		}
		time.Sleep(time.Millisecond)
	}
}

func TestScanKnownPhonesOnlyReturnsTheOnesWhichReply(t *testing.T) {
	ws := NewWebServer(DefaultConfig())
	defer ws.hub.Stop()
	ws.probePhone = func(ctx context.Context, ip string) (discovery.Phone, error) {
		if ip != "192.0.2.1" {
			return discovery.Phone{}, errors.New("no reply")
		}
		return discovery.Phone{Name: "Galaxy Z Flip3", IP: ip, Port: 5000}, nil
	}
	ws.phones["192.0.2.1:5000"] = &PhoneDevice{IP: "192.0.2.1"}
	ws.phones["192.0.2.2:5000"] = &PhoneDevice{IP: "192.0.2.2"}

	response := httptest.NewRecorder()
	ws.handleScanPhones(response, httptest.NewRequest("POST", "/api/phones/scan?known=1", nil))

	var phones []PhoneDevice
	if err := json.Unmarshal(response.Body.Bytes(), &phones); err != nil {
		t.Fatalf("invalid response %q: %v", response.Body, err)
	}
	if len(phones) != 1 || phones[0].IP != "192.0.2.1" || phones[0].Name != "Galaxy Z Flip3" {
		t.Fatalf("unexpected phones: %+v", phones)
	}
}

func TestPhoneMonitorTracksTheConnectedPhone(t *testing.T) {
	ws := NewWebServer(DefaultConfig())
	defer ws.hub.Stop()
	ws.phoneProbeInterval = time.Millisecond
	var alive atomic.Bool
	alive.Store(true)
	stopped := make(chan struct{})
	ws.probePhone = func(ctx context.Context, ip string) (discovery.Phone, error) {
		if ip == "192.0.2.2" {
			<-ctx.Done()
			close(stopped)
			// Too late: the user disconnected.
			return discovery.Phone{Name: "Late"}, nil
		}
		if !alive.Load() {
			return discovery.Phone{}, errors.New("no reply")
		}
		return discovery.Phone{Name: "Galaxy Z Flip3", IP: ip, Port: 5000}, nil
	}

	ws.SetConnectionStatus(true, &PhoneDevice{ID: "a", IP: "192.0.2.1", Name: "Phone (192.0.2.1)"})
	waitForPhone(t, ws, "the phone name", func(p *PhoneDevice) bool { return p.Name == "Galaxy Z Flip3" && !p.Unresponsive })

	alive.Store(false)
	waitForPhone(t, ws, "the loss", func(p *PhoneDevice) bool { return p.Unresponsive && p.Name == "Galaxy Z Flip3" })

	alive.Store(true)
	waitForPhone(t, ws, "the recovery", func(p *PhoneDevice) bool { return !p.Unresponsive })

	// The monitor of the previous phone must not change the new one.
	alive.Store(false)
	ws.SetConnectionStatus(true, &PhoneDevice{ID: "b", IP: "192.0.2.2", Name: "Other"})
	time.Sleep(20 * time.Millisecond)
	if phone := ws.snapshotStatus().Phone; phone.Unresponsive || phone.Name != "Other" {
		t.Fatalf("stale monitor changed the phone: %+v", phone)
	}

	ws.SetConnectionStatus(false, nil)
	select {
	case <-stopped:
	case <-time.After(2 * time.Second):
		t.Fatal("the monitor still runs after the disconnection")
	}
	if phone := ws.snapshotStatus().Phone; phone != nil {
		t.Fatalf("phone set after the disconnection: %+v", phone)
	}
}
