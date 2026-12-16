package tsbridge

import (
	"context"
	"fmt"
	"net"
	"reflect"
	"time"
	"unsafe"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
)

// ---- control link keepalive --------------------------------------------------

// Keepalive timing for the control link to the computer. A computer that
// disappears without closing the connection (sleep, power loss, a network
// that drops silently) is detected after about
// keepAliveIdle + keepAliveCount*keepAliveInterval, one minute by default.
// Without keepalive, netstack keeps such a connection for about two hours,
// and KDE Connect does not reconnect while it is open.
var (
	keepAliveIdle     = 30 * time.Second
	keepAliveInterval = 10 * time.Second
	keepAliveCount    = 3
)

// setKeepAlive turns on TCP keepalive on a connection dialed through tsnet.
//
// tsnet returns a *gonet.TCPConn, which does not expose its endpoint, so the
// endpoint is read from the unexported field. If a gvisor update renames the
// field, this returns an error and the link works as before, without
// keepalive; TestKeepAliveDetectsSilentPeer catches that.
func setKeepAlive(c net.Conn) error {
	if keepAliveIdle <= 0 {
		return nil
	}
	tc, ok := c.(*gonet.TCPConn)
	if !ok {
		return fmt.Errorf("unexpected connection type %T", c)
	}
	f := reflect.ValueOf(tc).Elem().FieldByName("ep")
	if !f.IsValid() {
		return fmt.Errorf("gonet.TCPConn has no endpoint field")
	}
	ep, ok := reflect.NewAt(f.Type(), unsafe.Pointer(f.UnsafeAddr())).Elem().Interface().(tcpip.Endpoint)
	if !ok || ep == nil {
		return fmt.Errorf("gonet.TCPConn endpoint has unexpected type")
	}
	idle := tcpip.KeepaliveIdleOption(keepAliveIdle)
	if err := ep.SetSockOpt(&idle); err != nil {
		return fmt.Errorf("keepalive idle: %v", err)
	}
	intvl := tcpip.KeepaliveIntervalOption(keepAliveInterval)
	if err := ep.SetSockOpt(&intvl); err != nil {
		return fmt.Errorf("keepalive interval: %v", err)
	}
	if err := ep.SetSockOptInt(tcpip.KeepaliveCountOption, keepAliveCount); err != nil {
		return fmt.Errorf("keepalive count: %v", err)
	}
	ep.SocketOptions().SetKeepAlive(true)
	return nil
}

// ---- node health -------------------------------------------------------------

// derpStale is how long the home relay may stay silent before the node counts
// as unhealthy. Relay servers send a keepalive frame every minute.
const derpStale = 3 * time.Minute

// Health reports why the node is not working, or "" if it is. It checks that
// the node is running and that its home relay (DERP) connection is receiving.
// It can block for up to 5 seconds, so it must not run on the UI thread.
//
// A node that has stalled, for example after a long time in Doze, can keep
// running without reaching the tailnet. The app restarts it when Health keeps
// reporting a problem.
func Health() (reason string) {
	defer func() {
		if r := recover(); r != nil {
			reason = fmt.Sprintf("health check failed: %v", r)
		}
	}()
	mu.Lock()
	s, up := srv, ready
	mu.Unlock()
	if s == nil {
		return "not running"
	}
	if !up {
		return "starting"
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	lc, err := s.LocalClient()
	if err != nil {
		return "no local client: " + err.Error()
	}
	st, err := lc.StatusWithoutPeers(ctx)
	if err != nil {
		return "status unavailable: " + err.Error()
	}
	if st.BackendState != "Running" {
		return "node state " + st.BackendState
	}
	sys := s.Sys()
	ms, ok := sys.MagicSock.GetOK()
	if !ok {
		return "no transport"
	}
	rep := ms.GetLastNetcheckReport(ctx)
	if rep == nil || rep.PreferredDERP == 0 {
		return "no home relay"
	}
	h, ok := sys.HealthTracker.GetOK()
	if !ok {
		return ""
	}
	last := h.GetDERPRegionReceivedTime(rep.PreferredDERP)
	if last.IsZero() {
		return "home relay not connected"
	}
	if age := time.Since(last); age > derpStale {
		return fmt.Sprintf("home relay silent for %s", age.Round(time.Second))
	}
	return ""
}

// KeyExpiry returns when the node's key expires, in Unix seconds. It returns 0
// if the key does not expire or the node is not running. It can block for up
// to 5 seconds.
func KeyExpiry() (sec int64) {
	defer func() {
		if recover() != nil {
			sec = 0
		}
	}()
	mu.Lock()
	s, up := srv, ready
	mu.Unlock()
	if s == nil || !up {
		return 0
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	lc, err := s.LocalClient()
	if err != nil {
		return 0
	}
	st, err := lc.StatusWithoutPeers(ctx)
	if err != nil || st.Self == nil || st.Self.KeyExpiry == nil {
		return 0
	}
	return st.Self.KeyExpiry.Unix()
}
