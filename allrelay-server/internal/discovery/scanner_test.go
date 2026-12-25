package discovery

import (
	"context"
	"errors"
	"net"
	"slices"
	"testing"
	"time"
)

func TestProbeSurvivesLostQuery(t *testing.T) {
	phone, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer phone.Close()
	go func() {
		buf := make([]byte, 256)
		_, _, _ = phone.ReadFromUDP(buf) // lost
		n, remote, err := phone.ReadFromUDP(buf)
		if err == nil && string(buf[:n]) == queryStr {
			_, _ = phone.WriteToUDP([]byte(`{"name":"Máy của \"Vũ\"","port":5000}`), remote)
		}
	}()

	got, err := probe(context.Background(), "127.0.0.1", phone.LocalAddr().(*net.UDPAddr).Port)
	if err != nil {
		t.Fatal(err)
	}
	if want := (Phone{Name: `Máy của "Vũ"`, IP: "127.0.0.1", Port: 5000}); got != want {
		t.Fatalf("got %+v, want %+v", got, want)
	}
}

func TestProbeStopsWhenCancelled(t *testing.T) {
	phone, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer phone.Close()
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(50*time.Millisecond, cancel)

	start := time.Now()
	if _, err := probe(ctx, "127.0.0.1", phone.LocalAddr().(*net.UDPAddr).Port); err == nil {
		t.Fatal("expected an error")
	}
	if elapsed := time.Since(start); elapsed > 250*time.Millisecond {
		t.Fatalf("probe returned %v after the cancellation", elapsed)
	}
}

// The queries may not reach an idle phone for several seconds.
func TestScanFindsPhoneWhichIsUnreachableAtFirst(t *testing.T) {
	phone, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer phone.Close()
	wakeUp := time.Now().Add(4 * time.Second)
	go func() {
		buf := make([]byte, 256)
		for {
			n, remote, err := phone.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if time.Now().After(wakeUp) && string(buf[:n]) == queryStr {
				_, _ = phone.WriteToUDP([]byte(`{"name":"Galaxy Z Flip3","port":5000}`), remote)
			}
		}
	}()

	addr := phone.LocalAddr().(*net.UDPAddr)
	got, err := scan(context.Background(), []net.IP{addr.IP}, addr.Port)
	if err != nil {
		t.Fatal(err)
	}
	if want := []Phone{{Name: "Galaxy Z Flip3", IP: "127.0.0.1", Port: 5000}}; !slices.Equal(got, want) {
		t.Fatalf("got %+v, want %+v", got, want)
	}
}

func TestScanStopsWhenCancelled(t *testing.T) {
	phone, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer phone.Close()
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(50*time.Millisecond, cancel)

	addr := phone.LocalAddr().(*net.UDPAddr)
	start := time.Now()
	if _, err := scan(ctx, []net.IP{addr.IP}, addr.Port); !errors.Is(err, context.Canceled) {
		t.Fatalf("got error %v, want %v", err, context.Canceled)
	}
	if elapsed := time.Since(start); elapsed > 250*time.Millisecond {
		t.Fatalf("scan returned %v after its start", elapsed)
	}
}
