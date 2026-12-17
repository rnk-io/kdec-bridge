package tsbridge

import (
	"bufio"
	"crypto/rand"
	"crypto/rsa"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"math/big"
	"net"
	"testing"
	"time"
)

// fakeWirelessAdbd plays adbd's Wireless debugging port: it answers CNXN
// with STLS, upgrades to TLS 1.3 and, if trust is false, refuses the client
// certificate. Otherwise it completes the connection with CNXN.
func fakeWirelessAdbd(t *testing.T, trust bool) (string, int) {
	t.Helper()
	sk, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{SerialNumber: big.NewInt(1), NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour)}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &sk.PublicKey, sk)
	if err != nil {
		t.Fatal(err)
	}
	cfg := &tls.Config{
		MinVersion:   tls.VersionTLS13,
		Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: sk}},
		ClientAuth:   tls.RequireAnyClientCert,
		VerifyPeerCertificate: func([][]byte, [][]*x509.Certificate) error {
			if trust {
				return nil
			}
			return errors.New("key not in adb_keys")
		},
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			raw, err := ln.Accept()
			if err != nil {
				return
			}
			go func(raw net.Conn) {
				defer raw.Close()
				raw.SetDeadline(time.Now().Add(10 * time.Second))
				a := &adbConn{c: raw, r: bufio.NewReader(raw)}
				if m, err := a.recv(); err != nil || m.cmd != aCNXN {
					return
				}
				a.send(aSTLS, stlsVersion, 0, nil)
				if m, err := a.recv(); err != nil || m.cmd != aSTLS {
					return
				}
				// The reader may already hold the start of the handshake.
				tc := tls.Server(bufferedConn{raw, a.r}, cfg)
				if err := tc.Handshake(); err != nil {
					return
				}
				b := &adbConn{c: tc, r: bufio.NewReader(tc)}
				b.send(aCNXN, adbVersion, maxPayload, []byte("device::\x00"))
			}(raw)
		}
	}()
	addr := ln.Addr().(*net.TCPAddr)
	return addr.IP.String(), addr.Port
}

type bufferedConn struct {
	net.Conn
	r *bufio.Reader
}

func (c bufferedConn) Read(p []byte) (int, error) { return c.r.Read(p) }

func TestAdbRefusedCertIsNotAuthorized(t *testing.T) {
	dir := t.TempDir()
	host, port := fakeWirelessAdbd(t, false)
	err := AdbCheck(dir, host, port, 5)
	if !errors.Is(err, errNotAuthorized) {
		t.Fatalf("AdbCheck = %v, want errNotAuthorized", err)
	}
	t.Logf("refused: %v", err)
}

func TestAdbTrustedCertConnects(t *testing.T) {
	dir := t.TempDir()
	host, port := fakeWirelessAdbd(t, true)
	if err := AdbCheck(dir, host, port, 5); err != nil {
		t.Fatalf("AdbCheck = %v", err)
	}
}

func TestIsCertRefusal(t *testing.T) {
	for _, c := range []struct {
		err  error
		want bool
	}{
		{tls.AlertError(46), true},
		{tls.AlertError(42), true},
		{tls.AlertError(116), true},
		{tls.AlertError(80), false},
		{errors.New("remote error: tls: unknown certificate"), true},
		{errors.New("connection reset by peer"), false},
		{net.ErrClosed, false},
	} {
		if got := isCertRefusal(c.err); got != c.want {
			t.Errorf("isCertRefusal(%v) = %v, want %v", c.err, got, c.want)
		}
	}
}
