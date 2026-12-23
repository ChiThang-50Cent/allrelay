package web

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func TestParseADBDeviceState(t *testing.T) {
	output := "List of devices attached\n192.168.1.24:5555\tunauthorized\n[fd00::24]:5555\tdevice product:phone\n"

	if state := parseADBDeviceState(output, "192.168.1.24", 5555); state != "unauthorized" {
		t.Fatalf("IPv4 state = %q, want unauthorized", state)
	}
	if state := parseADBDeviceState(output, "fd00::24", 5555); state != "device" {
		t.Fatalf("IPv6 state = %q, want device", state)
	}
	if state := parseADBDeviceState(output, "192.168.1.25", 5555); state != "disconnected" {
		t.Fatalf("absent device state = %q, want disconnected", state)
	}
}

func TestHeartbeatRequiresConnectedDevice(t *testing.T) {
	tests := []struct {
		name   string
		status ADBStatus
		want   bool
	}{
		{name: "connected device", status: ADBStatus{HostState: "device", PhoneEnabled: true}, want: true},
		{name: "unauthorized host", status: ADBStatus{HostState: "unauthorized", PhoneEnabled: true}, want: false},
		{name: "disabled phone", status: ADBStatus{HostState: "device", PhoneEnabled: false}, want: false},
		{name: "disconnected host", status: ADBStatus{HostState: "disconnected", PhoneEnabled: true}, want: false},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := shouldHeartbeatADB(tt.status); got != tt.want {
				t.Fatalf("shouldHeartbeatADB(%+v) = %t, want %t", tt.status, got, tt.want)
			}
		})
	}
}

func TestADBMonitorOwnsOnlyItsCurrentPhone(t *testing.T) {
	ws := &WebServer{
		currentConn:      &ConnectionStatus{Phone: &PhoneDevice{IP: "192.168.1.24"}},
		adbMonitorCancel: func() {},
		adbMonitorID:     7,
	}

	if !ws.adbMonitorOwnsPhone(7, "192.168.1.24") {
		t.Fatal("current monitor should own the current phone")
	}
	if ws.adbMonitorOwnsPhone(6, "192.168.1.24") {
		t.Fatal("superseded monitor must not own the phone")
	}
	if ws.adbMonitorOwnsPhone(7, "192.168.1.25") {
		t.Fatal("monitor must not own a replaced phone")
	}

	status := ADBStatus{IP: "192.168.1.24", PhoneEnabled: true}
	if ws.setADBStatusForMonitor(6, "192.168.1.24", status) {
		t.Fatal("superseded monitor must not publish cached status")
	}
	if ws.currentConn.ADB != (ADBStatus{}) {
		t.Fatalf("superseded monitor published status: %+v", ws.currentConn.ADB)
	}
	if !ws.setADBStatusForMonitor(7, "192.168.1.24", status) {
		t.Fatal("current monitor should publish cached status")
	}
}

func TestBuildADBStatusPreservesCachedLease(t *testing.T) {
	ws := &WebServer{}
	status := ws.buildADBStatus("192.168.1.24", phoneADBStatus{
		OK:              true,
		Enabled:         true,
		Listening:       true,
		Port:            5555,
		AutoDisableAtMs: 1_234_567,
		Message:         "ADB TCP listening on port 5555",
	})

	if !status.PhoneReachable || !status.PhoneEnabled || !status.PhoneListening {
		t.Fatalf("phone cache flags = %+v, want reachable enabled listener", status)
	}
	if status.AutoDisableAtMs != 1_234_567 {
		t.Fatalf("lease = %d, want 1234567", status.AutoDisableAtMs)
	}
	if status.Port != 5555 || status.Message != "ADB TCP listening on port 5555" {
		t.Fatalf("cached protocol fields = %+v", status)
	}
}

// fakeADB puts an adb command in PATH whose only device state is stored in the
// returned file, and serves the phone ADB API on a loopback address.
func fakeADB(t *testing.T, phone *phoneADBStatus) (ws *WebServer, stateFile string) {
	t.Helper()
	const phoneIP = "127.0.0.9"
	dir := t.TempDir()
	stateFile = filepath.Join(dir, "state")
	script := `#!/bin/sh
case "$1" in
connect)
	if [ "$(cat "` + stateFile + `")" = offline ]; then
		echo "already connected to $2"
	else
		echo device > "` + stateFile + `"
	fi ;;
disconnect) echo disconnected > "` + stateFile + `" ;;
devices) printf '` + phoneIP + `:5555\t%s\n' "$(cat "` + stateFile + `")" ;;
esac
`
	if err := os.WriteFile(filepath.Join(dir, "adb"), []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir+":"+os.Getenv("PATH"))

	listener, err := net.Listen("tcp", net.JoinHostPort(phoneIP, strconv.Itoa(phoneControlPort)))
	if err != nil {
		t.Skipf("phone API port unavailable: %v", err)
	}
	server := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/adb/enable" {
			phone.Enabled, phone.Listening, phone.LeaseExpired = true, true, false
		}
		json.NewEncoder(w).Encode(phone)
	})}
	go server.Serve(listener)
	t.Cleanup(func() { server.Close() })

	return &WebServer{
		adbMonitorCancel: func() {},
		adbMonitorID:     1,
		currentConn:      &ConnectionStatus{Phone: &PhoneDevice{IP: phoneIP}},
	}, stateFile
}

func TestConnectADBReplacesOfflineConnection(t *testing.T) {
	ws, stateFile := fakeADB(t, &phoneADBStatus{OK: true})
	if err := os.WriteFile(stateFile, []byte("offline"), 0o644); err != nil {
		t.Fatal(err)
	}
	status, err := ws.connectADB()
	if err != nil || !status.HostConnected {
		t.Fatalf("status = %+v, error = %v", status, err)
	}
}

func TestADBMonitorReconnectsLostConnection(t *testing.T) {
	tests := []struct {
		name          string
		phone         phoneADBStatus
		hostState     string
		wantKeepGoing bool
		wantState     string
	}{
		{"offline", phoneADBStatus{OK: true, Enabled: true, Listening: true}, "offline", true, "device"},
		{"lease expired", phoneADBStatus{OK: true, LeaseExpired: true}, "offline", true, "device"},
		{"turned off on the phone", phoneADBStatus{OK: true}, "offline", false, "offline"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			ws, stateFile := fakeADB(t, &tt.phone)
			if err := os.WriteFile(stateFile, []byte(tt.hostState), 0o644); err != nil {
				t.Fatal(err)
			}
			if got := ws.refreshADBLease(context.Background(), 1); got != tt.wantKeepGoing {
				t.Fatalf("keep going = %t, want %t", got, tt.wantKeepGoing)
			}
			state, _ := os.ReadFile(stateFile)
			if got := strings.TrimSpace(string(state)); got != tt.wantState {
				t.Fatalf("adb state = %q, want %q", got, tt.wantState)
			}
		})
	}
}
