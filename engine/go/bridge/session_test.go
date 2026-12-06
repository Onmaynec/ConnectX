package bridge

import (
	"errors"
	"strings"
	"testing"
	"time"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

func TestVersionContainsReleaseAndPinnedCommit(t *testing.T) {
	previous := upstreamCommit
	upstreamCommit = "test-commit"
	t.Cleanup(func() { upstreamCommit = previous })

	got := Version()
	if !strings.HasPrefix(got, "connectx-go-bridge/0.3.0-alpha.9 upstream/") {
		t.Fatalf("Version() = %q, expected alpha.9 release prefix", got)
	}
	if !strings.Contains(got, "test-commit") {
		t.Fatalf("Version() = %q, expected pinned commit", got)
	}
}

func TestStartRejectsInvalidDescriptor(t *testing.T) {
	code, err := Start(
		-1,
		1500,
		"127.0.0.1",
		1080,
		"connectx",
		"secret",
	)
	if code != CodeInvalidInput || err == nil {
		t.Fatalf("Start() = (%d, %v), expected invalid input", code, err)
	}
}

func TestRejectedStartClosesTransferredDescriptor(t *testing.T) {
	fds := []int{0, 0}
	if err := unix.Pipe(fds); err != nil {
		t.Fatal(err)
	}
	defer unix.Close(fds[1])

	code, err := Start(
		fds[0],
		1500,
		"not-a-loopback-address",
		1080,
		"connectx",
		"secret",
	)
	if code != CodeInvalidInput || err == nil {
		t.Fatalf("Start() = (%d, %v), expected invalid input", code, err)
	}

	if _, err := unix.FcntlInt(uintptr(fds[0]), unix.F_GETFD, 0); err == nil {
		t.Fatal("transferred descriptor remains open after failed start")
	}
}

func TestSingleNICIDRequiresExactlyOneNIC(t *testing.T) {
	if _, err := singleNICID(nil); err == nil {
		t.Fatal("singleNICID(nil) succeeded")
	}
	if _, err := singleNICID(map[tcpip.NICID]stack.NICInfo{
		1: {},
		2: {},
	}); err == nil {
		t.Fatal("singleNICID(two NICs) succeeded")
	}

	got, err := singleNICID(map[tcpip.NICID]stack.NICInfo{7: {}})
	if err != nil {
		t.Fatalf("singleNICID(one NIC): %v", err)
	}
	if got != 7 {
		t.Fatalf("singleNICID(one NIC) = %d, expected 7", got)
	}
}

func TestStopIsIdempotent(t *testing.T) {
	if err := Stop(); err != nil {
		t.Fatalf("first Stop(): %v", err)
	}
	if err := Stop(); err != nil {
		t.Fatalf("second Stop(): %v", err)
	}
}

// A fake teardown barrier makes the serialization test independent of a
// kernel TUN and checks both Start and a second Stop during teardown.
func TestStartAndStopWaitForActiveTeardown(t *testing.T) {
	stateMu.Lock()
	active = &Session{}
	stateMu.Unlock()
	t.Cleanup(func() {
		stateMu.Lock()
		active = nil
		stateMu.Unlock()
	})
	entered, release := make(chan struct{}), make(chan struct{})
	first := make(chan error, 1)
	go func() {
		first <- stopActiveSession(func(*Session) error {
			close(entered)
			<-release
			return nil
		})
	}()
	<-entered
	startDone := make(chan int, 1)
	stopDone := make(chan error, 1)
	go func() {
		code, _ := Start(-1, 1500, "127.0.0.1", 1080, "test", "test")
		startDone <- code
	}()
	go func() { stopDone <- Stop() }()
	timer := time.NewTimer(50 * time.Millisecond)
	select {
	case <-startDone:
		t.Error("Start returned while teardown was in progress")
	case <-stopDone:
		t.Error("second Stop returned while teardown was in progress")
	case <-timer.C:
	}
	timer.Stop()
	close(release)
	if err := <-first; err != nil {
		t.Fatal(err)
	}
	select {
	case <-startDone:
	case <-time.After(time.Second):
		// If Start was consumed above, the assertion has already failed.
		if !t.Failed() {
			t.Error("Start did not resume")
		}
	}
	select {
	case <-stopDone:
	case <-time.After(time.Second):
		if !t.Failed() {
			t.Error("Stop did not resume")
		}
	}
}

func TestFailedTeardownRetainsOwnershipUntilSuccessfulRetry(t *testing.T) {
	stateMu.Lock()
	session := &Session{}
	active = session
	stateMu.Unlock()
	t.Cleanup(func() {
		stateMu.Lock()
		active = nil
		stateMu.Unlock()
	})
	err := stopActiveSession(func(*Session) error { return errors.New("drain failed") })
	if err == nil || !IsRunning() {
		t.Fatal("failed teardown lost ownership")
	}
	fds := []int{0, 0}
	if err := unix.Pipe(fds); err != nil {
		t.Fatal(err)
	}
	defer unix.Close(fds[1])
	code, _ := Start(fds[0], 1500, "127.0.0.1", 1080, "test", "test")
	if code != CodeAlreadyRunning {
		t.Fatalf("Start accepted quarantined session: %d", code)
	}
	if err := stopActiveSession(func(s *Session) error {
		if s != session {
			return errors.New("wrong session")
		}
		return nil
	}); err != nil || IsRunning() {
		t.Fatalf("successful retry did not release ownership: %v", err)
	}
}

func TestTeardownTaskTimeoutKeepsSingleWorkItem(t *testing.T) {
	unblock := make(chan struct{})
	task := newTeardownTask(func() error { <-unblock; return nil })
	started := time.Now()
	if err := task.wait(30 * time.Millisecond); err == nil {
		t.Fatal("blocked teardown did not time out")
	}
	if elapsed := time.Since(started); elapsed > time.Second {
		t.Fatalf("bounded wait took %s", elapsed)
	}
	close(unblock)
	if err := task.wait(time.Second); err != nil {
		t.Fatalf("same teardown did not complete: %v", err)
	}
}

func TestTerminalSessionIsNotRunningButRetainsOwnership(t *testing.T) {
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_STREAM, 0)
	if err != nil { t.Fatal(err) }
	code, err := Start(fds[0], 1500, "127.0.0.1", 1080, "test", "test")
	if err != nil || code != CodeOK {
		unix.Close(fds[1])
		t.Fatalf("start: %d %v", code, err)
	}
	t.Cleanup(func() { _ = Stop() })
	unix.Close(fds[1])
	deadline := time.Now().Add(2 * time.Second)
	for TerminalError() == nil && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if TerminalError() == nil || IsRunning() || !HasSession() {
		t.Fatalf("failure status: terminal=%v running=%v ownership=%v", TerminalError(), IsRunning(), HasSession())
	}
	started := time.Now()
	if err := Stop(); err != nil { t.Fatal(err) }
	if HasSession() || IsRunning() || TerminalError() != nil {
		t.Fatal("cleanup failed to relinquish ownership")
	}
	t.Logf("terminal teardown duration: %s", time.Since(started))
}
