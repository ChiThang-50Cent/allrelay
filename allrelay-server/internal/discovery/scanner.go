// Package discovery handles UDP-based phone discovery.
//
// Strategy: quick unicast scan of local subnet.
// Broadcast is unreliable (many Wi-Fi routers block client-to-client broadcast).
// Each host of the subnet is queried once per second until a phone replies.
package discovery

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"maps"
	"net"
	"os"
	"slices"
	"strconv"
	"sync"
	"sync/atomic"
	"time"
)

const (
	beaconPort = 5000
	queryStr   = `{"query":"allrelay"}`

	// Most ARP requests for an idle phone get no answer. The kernel sends at most
	// one per second and per host, and only while a query waits for the answer. In
	// 37 measures, it took up to 40 seconds, but less than 15 in 31 of them.
	queryInterval = time.Second
	minScanTime   = 3 * time.Second // several phones may reply
	maxScanTime   = 15 * time.Second

	// batchSize is how many hosts share one socket. The kernel charges about
	// 960 bytes to the socket's send buffer for each query that waits for ARP,
	// and writes block once the buffer is full. At most 4 queries per host wait at
	// once, and those of 48 hosts (184320 bytes) fit in the default Linux buffer
	// (212992 bytes).
	batchSize = 48
)

// Phone represents a discovered AllRelay phone.
type Phone struct {
	Name string `json:"name"`
	IP   string `json:"ip"`
	Port int    `json:"port"`
}

// Beacon is the UDP message format.
type Beacon struct {
	Name string `json:"name"`
	Port int    `json:"port"`
}

// Scan finds phones on the local network via unicast probing. It returns between
// minScanTime and maxScanTime, as soon as a phone has replied. It fails on
// configuration errors (no usable subnet, cannot bind socket), and with the
// context error once ctx is done.
func Scan(ctx context.Context) ([]Phone, error) {
	subnet, localIP := detectSubnet()
	if subnet == nil {
		slog.Warn("discovery: cannot detect local subnet")
		return nil, errors.New("cannot detect local subnet")
	}

	// Use the real subnet mask (not a hardcoded /24) so /16, /8, VPN and
	// Docker networks are scanned correctly. Fall back to /24 only when the
	// detected mask is nil for some reason.
	mask := subnet.Mask
	if mask == nil {
		mask = net.CIDRMask(24, 32)
	}
	ones, bits := mask.Size()
	if bits == 0 {
		mask = net.CIDRMask(24, 32)
		ones = 24
	}
	// Guard against huge /8 networks with 16M hosts.
	if ones < 16 {
		slog.Warn("discovery: subnet suspiciously broad, clamping to /16", "mask", mask.String())
		mask = net.CIDRMask(16, 32)
		ones = 16
	}
	baseIP := subnet.IP.Mask(mask)

	// Enumerate host addresses in the subnet.
	hostCount := (1 << (bits - ones)) - 2 // exclude network + broadcast
	if hostCount > 65534 {
		hostCount = 65534
	}

	var targets []net.IP
	for i := 1; i <= hostCount+1; i++ {
		ip := incIP(baseIP, uint32(i))
		if ip.Equal(localIP) {
			continue // skip self
		}
		targets = append(targets, ip)
	}

	start := time.Now()
	phones, err := scan(ctx, targets, beaconPort)
	if err != nil {
		return nil, err
	}

	slog.Info("discovery: scan complete",
		"found", len(phones),
		"subnet", subnet.String(),
		"mask", mask.String(),
		"hosts", hostCount,
		"took", time.Since(start).Round(time.Millisecond))

	return phones, nil
}

// scan queries the targets on the given port, and returns the phones which replied.
func scan(ctx context.Context, targets []net.IP, port int) ([]Phone, error) {
	if len(targets) == 0 {
		return []Phone{}, nil
	}

	scanCtx, stop := context.WithTimeout(ctx, maxScanTime)
	defer stop()
	var (
		wg      sync.WaitGroup
		conns   []*net.UDPConn
		openErr error
		skipped int          // hosts without a socket
		unsent  atomic.Int64 // queries that never left, so hosts may be missed
	)
	replies := make(chan Phone)
	for batch := range slices.Chunk(targets, batchSize) {
		// Use an ephemeral port: the phone replies to the source port of the
		// query, and beaconPort may be taken by something else on this host.
		conn, err := net.ListenUDP("udp4", nil)
		if err != nil {
			openErr = err
			skipped += len(batch)
			continue
		}
		conns = append(conns, conn)

		wg.Add(2)
		go func() {
			defer wg.Done()
			unsent.Add(sendQueries(scanCtx, conn, batch, port))
		}()
		go func() {
			defer wg.Done()
			collect(scanCtx, conn, replies)
		}()
	}
	if openErr != nil {
		slog.Warn("discovery: cannot open UDP socket", "error", openErr, "skippedHosts", skipped)
		if len(conns) == 0 {
			return nil, fmt.Errorf("cannot open UDP socket: %w", openErr)
		}
	}

	phones := make(map[string]Phone)
	minTimer := time.After(minScanTime)
	minElapsed := false
	for scanCtx.Err() == nil && !(minElapsed && len(phones) > 0) {
		select {
		case phone := <-replies:
			phones[phone.IP] = phone
		case <-minTimer:
			minElapsed = true
		case <-scanCtx.Done():
		}
	}

	stop()
	for _, conn := range conns {
		conn.Close() // unblocks the goroutines
	}
	wg.Wait()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if n := unsent.Load(); n > 0 {
		slog.Warn("discovery: some queries were not sent", "unsent", n)
	}
	return slices.AppendSeq(make([]Phone, 0, len(phones)), maps.Values(phones)), nil
}

// sendQueries queries every host once per queryInterval until ctx is done. It
// returns how many queries could not be sent.
func sendQueries(ctx context.Context, conn *net.UDPConn, hosts []net.IP, port int) (unsent int64) {
	query := []byte(queryStr)
	ticker := time.NewTicker(queryInterval)
	defer ticker.Stop()
	for {
		for _, ip := range hosts {
			if _, err := conn.WriteToUDP(query, &net.UDPAddr{IP: ip, Port: port}); err != nil {
				if ctx.Err() != nil {
					return unsent // closed by scan
				}
				unsent++
			}
		}
		select {
		case <-ticker.C:
		case <-ctx.Done():
			return unsent
		}
	}
}

// collect sends the phones that reply on conn to replies, until conn is closed.
func collect(ctx context.Context, conn *net.UDPConn, replies chan<- Phone) {
	buf := make([]byte, 512)
	for {
		n, remote, err := conn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		var beacon Beacon
		if err := json.Unmarshal(buf[:n], &beacon); err != nil {
			continue
		}
		if beacon.Name == "" || beacon.Port == 0 {
			continue // ignore malformed replies
		}
		select {
		case replies <- Phone{Name: beacon.Name, IP: remote.IP.String(), Port: beacon.Port}:
		case <-ctx.Done():
			return
		}
	}
}

// probeWaits is how long Probe waits for a reply after each query. UDP on Wi-Fi
// is lossy, so a single lost packet must not look like a stopped phone.
var probeWaits = []time.Duration{300 * time.Millisecond, 500 * time.Millisecond, 1200 * time.Millisecond}

// Probe asks a single phone to identify itself. It fails if AllRelay is not
// running on it, or if it is not reachable.
func Probe(ctx context.Context, ip string) (Phone, error) {
	return probe(ctx, ip, beaconPort)
}

func probe(ctx context.Context, ip string, port int) (Phone, error) {
	var dialer net.Dialer
	conn, err := dialer.DialContext(ctx, "udp4", net.JoinHostPort(ip, strconv.Itoa(port)))
	if err != nil {
		return Phone{}, fmt.Errorf("probe %s: %w", ip, err)
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()

	buf := make([]byte, 512)
	for _, wait := range probeWaits {
		if _, err = conn.Write([]byte(queryStr)); err != nil {
			break
		}
		_ = conn.SetReadDeadline(time.Now().Add(wait))
		var n int
		n, err = conn.Read(buf)
		if errors.Is(err, os.ErrDeadlineExceeded) {
			continue
		}
		if err != nil {
			break
		}
		var beacon Beacon
		if err = json.Unmarshal(buf[:n], &beacon); err != nil {
			break
		}
		return Phone{Name: beacon.Name, IP: ip, Port: beacon.Port}, nil
	}
	return Phone{}, fmt.Errorf("probe %s: %w", ip, err)
}

// incIP returns base + n as a 4-byte IPv4.
func incIP(base net.IP, n uint32) net.IP {
	out := make(net.IP, 4)
	copy(out, base)
	// Add with carry over the 32-bit address.
	b := uint32(base[0])<<24 | uint32(base[1])<<16 | uint32(base[2])<<8 | uint32(base[3])
	b += n
	out[0] = byte(b >> 24)
	out[1] = byte(b >> 16)
	out[2] = byte(b >> 8)
	out[3] = byte(b)
	return out
}

// detectSubnet finds the local IP and subnet for the primary network interface.
// It prefers the interface that owns the IPv4 default route, falling back to
// the first up, non-loopback, non-link-local interface. Docker bridges and
// virtual "br-*" interfaces are skipped.
func detectSubnet() (*net.IPNet, net.IP) {
	if ipnet, ip := detectDefaultRouteSubnet(); ipnet != nil {
		return ipnet, ip
	}

	interfaces, _ := net.Interfaces()
	var fallback *net.IPNet
	var fallbackIP net.IP
	for _, iface := range interfaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, _ := iface.Addrs()
		for _, a := range addrs {
			ipnet, ok := a.(*net.IPNet)
			if !ok || ipnet.IP.To4() == nil || ipnet.IP.IsLoopback() || ipnet.IP.IsLinkLocalUnicast() {
				continue
			}
			// Skip Docker bridges and virtual interfaces.
			if iface.Name == "docker0" || (len(iface.Name) >= 3 && iface.Name[:3] == "br-") {
				continue
			}
			if ipnet.IP.IsPrivate() {
				return ipnet, ipnet.IP.To4()
			}
			if fallback == nil {
				fallback = ipnet
				fallbackIP = ipnet.IP.To4()
			}
		}
	}
	return fallback, fallbackIP
}

// detectDefaultRouteSubnet inspects the kernel IPv4 routing table and returns
// the subnet of the interface used for the default route (0.0.0.0/0). This
// avoids picking the wrong interface on multi-homed hosts (Wi-Fi + VPN +
// Docker bridges, etc.).
func detectDefaultRouteSubnet() (*net.IPNet, net.IP) {
	routes, err := readIPv4Routes()
	if err != nil {
		return nil, nil
	}
	var defaultIface string
	for _, r := range routes {
		if r.Dst == nil || r.Dst.IP.IsUnspecified() {
			defaultIface = r.Iface
			break
		}
	}
	if defaultIface == "" {
		return nil, nil
	}

	iface, err := net.InterfaceByName(defaultIface)
	if err != nil || iface == nil {
		return nil, nil
	}
	addrs, err := iface.Addrs()
	if err != nil {
		return nil, nil
	}
	for _, a := range addrs {
		if ipnet, ok := a.(*net.IPNet); ok && ipnet.IP.To4() != nil && !ipnet.IP.IsLoopback() && !ipnet.IP.IsLinkLocalUnicast() {
			return ipnet, ipnet.IP.To4()
		}
	}
	return nil, nil
}