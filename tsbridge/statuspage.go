package tsbridge

import (
	"context"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// StatusPagePort is the tailnet port of the status page. It lies outside
// KDE Connect's port range 1716-1764.
const StatusPagePort = 1765

// StatusProvider supplies the status page's content. It is implemented in the
// app, which holds the state.
type StatusProvider interface {
	StatusText() string
	StatusJSON() string
}

var (
	statusWant     atomic.Bool
	statusProvider StatusProvider // guarded by cbMu
	statusSrv      *http.Server   // guarded by mu
)

// SetStatusPage opens or closes the read-only status page on the tailnet. It
// can be called at any time: before Start, the page opens once the node is up.
// Only the computer the bridge forwards to may read it.
func SetStatusPage(enabled bool, p StatusProvider) (err error) {
	defer recoverTo(&err)
	cbMu.Lock()
	statusProvider = p
	cbMu.Unlock()
	statusWant.Store(enabled)
	mu.Lock()
	defer mu.Unlock()
	if !enabled {
		closeStatusLocked()
		return nil
	}
	if statusSrv != nil || srv == nil || !ready {
		return nil
	}
	return openStatusLocked(srv)
}

// statusTarget is the address the bridge forwards to, the only peer allowed
// to read the status page. Set by Start.
var statusTarget atomic.Value // string

func openStatusLocked(s interface {
	Listen(network, addr string) (net.Listener, error)
}) error {
	ln, err := s.Listen("tcp", ":"+strconv.Itoa(StatusPagePort))
	if err != nil {
		return err
	}
	allow := &peerAllow{}
	h := http.NewServeMux()
	serve := func(json bool) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if r.Method != http.MethodGet && r.Method != http.MethodHead {
				http.Error(w, "read-only", http.StatusMethodNotAllowed)
				return
			}
			if !allow.ok(r.RemoteAddr) {
				logfLimited("status-denied:"+hostOf(r.RemoteAddr),
					"status page: refused %s (not the configured computer)", hostOf(r.RemoteAddr))
				http.Error(w, "forbidden", http.StatusForbidden)
				return
			}
			cbMu.RLock()
			p := statusProvider
			cbMu.RUnlock()
			if p == nil {
				http.Error(w, "unavailable", http.StatusServiceUnavailable)
				return
			}
			body, ctype := "", "text/plain; charset=utf-8"
			if json {
				body, ctype = providerCall(p.StatusJSON), "application/json"
			} else {
				body = providerCall(p.StatusText)
			}
			w.Header().Set("Content-Type", ctype)
			w.Header().Set("Cache-Control", "no-store")
			w.Write([]byte(body))
		}
	}
	h.HandleFunc("/", serve(false))
	h.HandleFunc("/json", serve(true))
	hs := &http.Server{Handler: h, ReadHeaderTimeout: 5 * time.Second, WriteTimeout: 10 * time.Second}
	statusSrv = hs
	go hs.Serve(ln)
	logf("status page: tailnet :%d open", StatusPagePort)
	return nil
}

func closeStatusLocked() {
	if statusSrv == nil {
		return
	}
	statusSrv.Close()
	statusSrv = nil
	logf("status page: tailnet :%d closed", StatusPagePort)
}

// providerCall calls into the app. A panic there must not cross JNI.
func providerCall(f func() string) (s string) {
	defer func() {
		if recover() != nil {
			s = "status unavailable"
		}
	}()
	return f()
}

func hostOf(addr string) string {
	h, _, err := net.SplitHostPort(addr)
	if err != nil {
		return addr
	}
	return h
}

// peerAllow decides whether a request comes from the configured computer. The
// computer's tailnet addresses are looked up from the node's peer list and
// cached briefly.
type peerAllow struct {
	mu    sync.Mutex
	ips   map[netip.Addr]bool
	until time.Time
}

func (a *peerAllow) ok(remote string) bool {
	ip, err := netip.ParseAddr(hostOf(remote))
	if err != nil {
		return false
	}
	ip = ip.Unmap()
	a.mu.Lock()
	defer a.mu.Unlock()
	if time.Now().After(a.until) || !a.ips[ip] {
		// Refresh on expiry and on a miss, so a computer that just got a new
		// address is not refused for the cache lifetime.
		a.ips = targetIPs()
		a.until = time.Now().Add(30 * time.Second)
	}
	return a.ips[ip]
}

// targetIPs returns the tailnet addresses of the peer that matches the
// bridge's target: an IP address, a MagicDNS name or a bare host name.
func targetIPs() map[netip.Addr]bool {
	out := map[netip.Addr]bool{}
	target, _ := statusTarget.Load().(string)
	target = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(target)), ".")
	if target == "" {
		return out
	}
	if ip, err := netip.ParseAddr(target); err == nil {
		out[ip.Unmap()] = true
		return out
	}
	mu.Lock()
	s := srv
	mu.Unlock()
	if s == nil {
		return out
	}
	lc, err := s.LocalClient()
	if err != nil {
		return out
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	st, err := lc.Status(ctx)
	if err != nil {
		return out
	}
	for _, p := range st.Peer {
		dns := strings.TrimSuffix(strings.ToLower(p.DNSName), ".")
		short, _, _ := strings.Cut(dns, ".")
		if dns == target || short == target || strings.EqualFold(p.HostName, target) {
			for _, ip := range p.TailscaleIPs {
				out[ip] = true
			}
		}
	}
	return out
}
