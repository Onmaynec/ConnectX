package bridge

import (
	"errors"
	"fmt"
	"net"
	"strconv"
	"sync"
	"sync/atomic"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/stack"

	"github.com/xjasonlyu/tun2socks/v2/core"
	"github.com/xjasonlyu/tun2socks/v2/core/adapter"
	"github.com/xjasonlyu/tun2socks/v2/core/device"
	"github.com/xjasonlyu/tun2socks/v2/proxy/socks5"
	"github.com/xjasonlyu/tun2socks/v2/tunnel"
	"github.com/xjasonlyu/tun2socks/v2/tunnel/statistic"
)

const (
	CodeOK             = 0
	CodeInvalidInput   = 1
	CodeAlreadyRunning = 2
	CodeProxyInit      = 3
	CodeDeviceInit     = 4
	CodeStackInit      = 5
)

const bridgeReleaseVersion = "0.3.0-alpha.8"

var upstreamCommit = "unknown"

var (
	tcpFlowCount atomic.Uint64
	udpFlowCount atomic.Uint64
)

// Session owns the duplicated Android TUN file descriptor passed to Start.
// The caller must not close that integer after ownership has been transferred.
type Session struct {
	device device.Device
	stack  *stack.Stack
	nicID  tcpip.NICID
	tunnel *tunnel.Tunnel
	flows  *flowTracker
	// Protected by stateMu; retry only the drain after a partial stop.
	teardownStarted bool
	detachError     error
}

type countingTransportHandler struct {
	delegate adapter.TransportHandler
	tracker  *flowTracker
}

func (h *countingTransportHandler) HandleTCP(conn adapter.TCPConn) {
	tcpFlowCount.Add(1)
	h.delegate.HandleTCP(h.tracker.trackTCPOrigin(conn))
}

func (h *countingTransportHandler) HandleUDP(conn adapter.UDPConn) {
	udpFlowCount.Add(1)
	h.delegate.HandleUDP(h.tracker.trackUDPOrigin(conn))
}

var (
	stateMu sync.Mutex
	active  *Session
)

func Version() string {
	return "connectx-go-bridge/" + bridgeReleaseVersion + " upstream/" + upstreamCommit
}

// TransportDiagnostics is deliberately payload-free and exposes only the
// number of TCP/UDP flows delivered by gVisor to the transport handler.
func TransportDiagnostics() string {
	return fmt.Sprintf(
		"tcpFlows=%d,udpFlows=%d",
		tcpFlowCount.Load(),
		udpFlowCount.Load(),
	)
}

// Start creates a userspace TCP/IP stack connected to an authenticated local
// SOCKS5 endpoint. Ownership of tunFD is transferred to this function even
// when startup fails, so every return path closes the descriptor exactly once.
func Start(
	tunFD int,
	mtu int,
	host string,
	port int,
	username string,
	password string,
) (int, error) {
	stateMu.Lock()
	defer stateMu.Unlock()

	if tunFD < 0 {
		return CodeInvalidInput, errors.New("invalid TUN file descriptor")
	}

	fdOwnedByBridge := false
	defer func() {
		if !fdOwnedByBridge {
			_ = unix.Close(tunFD)
		}
	}()

	if active != nil {
		return CodeAlreadyRunning, errors.New("native bridge is already running")
	}
	if mtu < 576 || mtu > 65535 {
		return CodeInvalidInput, fmt.Errorf("invalid MTU: %d", mtu)
	}
	if port < 1 || port > 65535 {
		return CodeInvalidInput, fmt.Errorf("invalid SOCKS5 port: %d", port)
	}
	if username == "" || password == "" {
		return CodeInvalidInput, errors.New("empty SOCKS5 credentials")
	}

	ip := net.ParseIP(host)
	if ip == nil || !ip.IsLoopback() {
		return CodeInvalidInput, errors.New("SOCKS5 endpoint must use a numeric loopback address")
	}

	rawProxy, err := socks5.New(
		net.JoinHostPort(host, strconv.Itoa(port)),
		username,
		password,
	)
	if err != nil {
		return CodeProxyInit, fmt.Errorf("create SOCKS5 proxy: %w", err)
	}

	dev, err := openChannelTun(tunFD, uint32(mtu))
	if err != nil {
		return CodeDeviceInit, fmt.Errorf("open TUN fd: %w", err)
	}
	fdOwnedByBridge = true

	tcpFlowCount.Store(0)
	udpFlowCount.Store(0)
	manager := statistic.DefaultManager
	manager.ResetStatistic()
	flows := newFlowTracker()
	transport := tunnel.New(
		&trackedDialer{
			delegate: rawProxy,
			tracker:  flows,
		},
		manager,
	)
	transport.ProcessAsync()
	countingHandler := &countingTransportHandler{
		delegate: transport,
		tracker:  flows,
	}

	netstack, err := core.CreateStack(&core.Config{
		LinkEndpoint:     dev,
		TransportHandler: countingHandler,
	})
	if err != nil {
		transport.Close()
		dev.Close()
		return CodeStackInit, fmt.Errorf("create gVisor stack: %w", err)
	}

	nicID, err := singleNICID(netstack.NICInfo())
	if err != nil {
		for id := range netstack.NICInfo() {
			_ = netstack.RemoveNIC(id)
		}
		netstack.Close()
		netstack.Wait()
		transport.Close()
		dev.Close()
		return CodeStackInit, err
	}

	active = &Session{
		device: dev,
		stack:  netstack,
		nicID:  nicID,
		tunnel: transport,
		flows:  flows,
	}
	return CodeOK, nil
}

func singleNICID(nics map[tcpip.NICID]stack.NICInfo) (tcpip.NICID, error) {
	if len(nics) != 1 {
		return 0, fmt.Errorf("expected exactly one gVisor NIC, got %d", len(nics))
	}
	for id := range nics {
		return id, nil
	}
	panic("unreachable: one-entry NIC map had no key")
}

// Stop serializes teardown with Start and other Stop callers. A failed drain
// keeps ownership of the session; a subsequent Stop can retry it rather than
// allowing a second stack to share global state with unfinished workers.
func Stop() error {
	return stopActiveSession(func(session *Session) error {
		return session.stop()
	})
}

func stopActiveSession(teardown func(*Session) error) error {
	stateMu.Lock()
	defer stateMu.Unlock()
	if active == nil {
		return nil
	}
	if err := teardown(active); err != nil {
		return err
	}
	active = nil
	return nil
}

func (session *Session) stop() error {
	if !session.teardownStarted {
		session.teardownStarted = true
		// Interrupt workers before removing the NIC; do not close the descriptor
		// until the endpoint has detached and its two workers have exited.
		session.flows.requestCloseAll()
		if session.stack.HasNIC(session.nicID) {
			if err := session.stack.RemoveNIC(session.nicID); err != nil {
				session.detachError = fmt.Errorf("detach gVisor NIC %d: %s", session.nicID, err)
			}
		}
		session.device.Close()
		session.stack.Close()
		session.stack.Wait()
		session.tunnel.Close()
	}
	session.flows.requestCloseAll()
	if !session.flows.waitEmpty(flowDrainTimeout) {
		return fmt.Errorf(
			"timed out draining %d native flow endpoint(s)",
			session.flows.count(),
		)
	}
	return session.detachError
}

func IsRunning() bool {
	stateMu.Lock()
	defer stateMu.Unlock()
	return active != nil
}
