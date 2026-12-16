package tsbridge

// These tests run the bridge against an in-process coordination server and
// relay, with a second tsnet node standing in for the computer. They need no
// network access and no Tailscale account.

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"tailscale.com/ipn/store/mem"
	"tailscale.com/net/netns"
	"tailscale.com/tailcfg"
	"tailscale.com/tstest/integration"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/tsnet"
	"tailscale.com/types/key"
	tslogger "tailscale.com/types/logger"
)

// Test ports stay clear of KDE Connect's own 1716-1764, which the computer
// running the tests may be using.
const (
	testControlLocal = 41717
	testRemote       = 1716
)

type testLog struct {
	t  *testing.T
	mu sync.Mutex
	l  []string
}

func (l *testLog) Log(msg string) {
	l.mu.Lock()
	l.l = append(l.l, msg)
	l.mu.Unlock()
	l.t.Log("bridge: " + msg)
}

func (l *testLog) has(sub string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	for _, m := range l.l {
		if strings.Contains(m, sub) {
			return true
		}
	}
	return false
}

func startControl(t *testing.T) (*testcontrol.Server, string) {
	t.Helper()
	netns.SetEnabled(false)
	t.Cleanup(func() { netns.SetEnabled(true) })
	derpMap := integration.RunDERPAndSTUN(t, tslogger.Discard, "127.0.0.1")
	c := &testcontrol.Server{
		DERPMap:        derpMap,
		DNSConfig:      &tailcfg.DNSConfig{Proxied: true},
		MagicDNSDomain: "tail-test.ts.net",
		Logf:           tslogger.Discard,
	}
	c.HTTPTestServer = httptest.NewUnstartedServer(c)
	c.HTTPTestServer.Start()
	t.Cleanup(c.HTTPTestServer.Close)
	return c, c.HTTPTestServer.URL
}

func startPeer(t *testing.T, controlURL, name string) (*tsnet.Server, netip.Addr) {
	t.Helper()
	dir := filepath.Join(t.TempDir(), name)
	os.MkdirAll(dir, 0o755)
	s := &tsnet.Server{
		Dir: dir, ControlURL: controlURL, Hostname: name,
		Store: new(mem.Store), Ephemeral: true, Logf: tslogger.Discard,
	}
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	st, err := s.Up(ctx)
	if err != nil {
		t.Fatalf("peer %s: %v", name, err)
	}
	return s, st.TailscaleIPs[0]
}

// startBridge runs Start against the test control server and stops the bridge
// when the test ends.
func startBridge(t *testing.T, controlURL, target string) *testLog {
	t.Helper()
	testControlURL = controlURL
	lg := &testLog{t: t}
	errc := make(chan error, 1)
	go func() {
		errc <- Start(t.TempDir(), "", "phone", target,
			testControlLocal, testRemote,
			// Empty payload ranges: no loopback payload ports, no reverse ports.
			testControlLocal+23, testControlLocal+22, 0, -1, lg)
	}()
	t.Cleanup(func() {
		Stop()
		testControlURL = ""
	})
	select {
	case err := <-errc:
		if err != nil {
			t.Fatalf("Start: %v", err)
		}
	case <-time.After(90 * time.Second):
		t.Fatal("Start did not return")
	}
	// testcontrol approves nodes without a login, so Start returns once up.
	return lg
}

func bridgeIP(t *testing.T) netip.Addr {
	mu.Lock()
	s := srv
	mu.Unlock()
	if s == nil {
		t.Fatal("bridge not running")
	}
	ip4, _ := s.TailscaleIPs()
	return ip4
}

func waitFor(t *testing.T, d time.Duration, what string, f func() bool) {
	t.Helper()
	end := time.Now().Add(d)
	for time.Now().Before(end) {
		if f() {
			return
		}
		time.Sleep(100 * time.Millisecond)
	}
	t.Fatalf("timed out after %s waiting for %s", d, what)
}

// computerSink accepts the bridge's control connections on the computer and
// reads from them until they close.
func computerSink(t *testing.T, s *tsnet.Server) {
	ln, err := s.Listen("tcp", ":"+strconv.Itoa(testRemote))
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go io.Copy(io.Discard, c)
		}
	}()
}

// openLink connects to the bridge's loopback control port, as KDE Connect
// does, and waits for the bridge to report a live link.
func openLink(t *testing.T) net.Conn {
	t.Helper()
	c, err := net.Dial("tcp", "127.0.0.1:"+strconv.Itoa(ControlPort()))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	c.Write([]byte("{}\n"))
	waitFor(t, 30*time.Second, "link up", func() bool { return ControlActive() == 1 })
	return c
}

// runSilentPeer links the bridge to a computer that then disappears without
// closing the connection, and reports whether the bridge noticed within wait.
func runSilentPeer(t *testing.T, keepAlive bool, wait time.Duration) bool {
	oldIdle, oldIntvl, oldCount := keepAliveIdle, keepAliveInterval, keepAliveCount
	t.Cleanup(func() { keepAliveIdle, keepAliveInterval, keepAliveCount = oldIdle, oldIntvl, oldCount })
	if keepAlive {
		keepAliveIdle, keepAliveInterval, keepAliveCount = time.Second, 500*time.Millisecond, 2
	} else {
		keepAliveIdle = 0
	}

	control, url := startControl(t)
	computer, computerIP := startPeer(t, url, "computer")
	computerSink(t, computer)
	startBridge(t, url, computerIP.String())
	openLink(t)

	// The computer's node stops without closing its connections, as a
	// computer that loses power does.
	_ = control
	computer.Close()

	end := time.Now().Add(wait)
	for time.Now().Before(end) {
		if ControlActive() == 0 {
			return true
		}
		time.Sleep(100 * time.Millisecond)
	}
	return false
}

func TestKeepAliveDetectsSilentPeer(t *testing.T) {
	if !runSilentPeer(t, true, 20*time.Second) {
		t.Fatal("bridge kept the link to a silent computer open")
	}
}

// TestSilentPeerWithoutKeepAlive checks that the test above is meaningful:
// without keepalive, the link to a silent computer stays open.
func TestSilentPeerWithoutKeepAlive(t *testing.T) {
	if runSilentPeer(t, false, 10*time.Second) {
		t.Fatal("link closed without keepalive; the silent-peer setup is not silent")
	}
}

func TestSetKeepAliveOnTsnetConn(t *testing.T) {
	_, url := startControl(t)
	computer, computerIP := startPeer(t, url, "computer")
	computerSink(t, computer)
	startBridge(t, url, computerIP.String())
	mu.Lock()
	s := srv
	mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	c, err := s.Dial(ctx, "tcp", net.JoinHostPort(computerIP.String(), strconv.Itoa(testRemote)))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if err := setKeepAlive(c); err != nil {
		t.Fatalf("setKeepAlive: %v", err)
	}
}

func TestHealth(t *testing.T) {
	if got := Health(); got != "not running" {
		t.Fatalf("Health before start = %q", got)
	}
	_, url := startControl(t)
	_, computerIP := startPeer(t, url, "computer")
	startBridge(t, url, computerIP.String())
	waitFor(t, 30*time.Second, "healthy node", func() bool { return Health() == "" })
	Stop()
	if got := Health(); got != "not running" {
		t.Fatalf("Health after stop = %q", got)
	}
}

func TestKeyExpiry(t *testing.T) {
	if got := KeyExpiry(); got != 0 {
		t.Fatalf("KeyExpiry before start = %d", got)
	}
	control, url := startControl(t)
	_, computerIP := startPeer(t, url, "computer")
	startBridge(t, url, computerIP.String())

	want := time.Now().Add(10 * 24 * time.Hour).Truncate(time.Second)
	n := control.Node(bridgeNodeKey(t))
	if n == nil {
		t.Fatal("bridge node not known to control")
	}
	n = n.Clone()
	n.KeyExpiry = want
	control.UpdateNode(n)
	waitFor(t, 30*time.Second, "key expiry from control", func() bool { return KeyExpiry() == want.Unix() })
}

type fakeProvider struct{}

func (fakeProvider) StatusText() string { return "link      : up\n" }
func (fakeProvider) StatusJSON() string { return `{"link":"up"}` }

func TestStatusPage(t *testing.T) {
	_, url := startControl(t)
	computer, _ := startPeer(t, url, "computer")
	other, _ := startPeer(t, url, "other")
	// The target is a bare host name, as users usually enter it.
	startBridge(t, url, "computer")
	if err := SetStatusPage(true, fakeProvider{}); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { SetStatusPage(false, nil) })
	base := "http://" + net.JoinHostPort(bridgeIP(t).String(), strconv.Itoa(StatusPagePort))

	get := func(s *tsnet.Server, method, path string) (int, string, string) {
		t.Helper()
		req, _ := http.NewRequest(method, base+path, nil)
		cl := s.HTTPClient()
		cl.Timeout = 20 * time.Second
		res, err := cl.Do(req)
		if err != nil {
			t.Fatalf("%s %s: %v", method, path, err)
		}
		defer res.Body.Close()
		b, _ := io.ReadAll(res.Body)
		return res.StatusCode, res.Header.Get("Content-Type"), string(b)
	}

	if code, _, body := get(computer, "GET", "/"); code != 200 || !strings.Contains(body, "link      : up") {
		t.Fatalf("computer GET / = %d %q", code, body)
	}
	if code, ctype, body := get(computer, "GET", "/json"); code != 200 || ctype != "application/json" || body != `{"link":"up"}` {
		t.Fatalf("computer GET /json = %d %s %q", code, ctype, body)
	}
	if code, _, _ := get(computer, "POST", "/"); code != http.StatusMethodNotAllowed {
		t.Fatalf("computer POST / = %d", code)
	}
	if code, _, _ := get(other, "GET", "/"); code != http.StatusForbidden {
		t.Fatalf("other peer GET / = %d, want 403", code)
	}

	if err := SetStatusPage(false, nil); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if c, err := computer.Dial(ctx, "tcp", strings.TrimPrefix(base, "http://")); err == nil {
		c.Close()
		t.Fatal("status page still accepts connections after it was turned off")
	}
}

// TestStatusPageOpensWithNode checks that a page turned on before the node is
// up opens once it is, as with the ADB listener.
func TestStatusPageOpensWithNode(t *testing.T) {
	if err := SetStatusPage(true, fakeProvider{}); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { SetStatusPage(false, nil) })
	_, url := startControl(t)
	_, computerIP := startPeer(t, url, "computer")
	lg := startBridge(t, url, computerIP.String())
	if !lg.has("status page: tailnet :1765 open") {
		t.Fatal("status page did not open with the node")
	}
}

func bridgeNodeKey(t *testing.T) key.NodePublic {
	t.Helper()
	mu.Lock()
	s := srv
	mu.Unlock()
	if s == nil {
		t.Fatal("bridge not running")
	}
	lc, err := s.LocalClient()
	if err != nil {
		t.Fatal(err)
	}
	st, err := lc.StatusWithoutPeers(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	return st.Self.PublicKey
}
