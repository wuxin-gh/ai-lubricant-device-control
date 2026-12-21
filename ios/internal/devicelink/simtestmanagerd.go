// Simulator XCTest session: the "IDE side" of the testmanagerd handshake, so a
// prebuilt WebDriverAgent runner starts its UI-test session on a CoreSimulator
// device WITHOUT xcodebuild (which hangs headless on some hosts — observed on
// the wuxin mac, 2026-11-21/22).
//
// WHY THIS EXISTS: a runner app launched via `simctl launch` (even with
// XCTestConfigurationFilePath in its environment) only completes the
// runner→testmanagerd half of the handshake. The XCTest session — and with it
// WDA's HTTP server on :8100 — starts only after an IDE-side process connects
// to the simulator's testmanagerd socket and drives
// initiateSession → authorize → startExecutingTestPlan. `xcodebuild
// test-without-building` plays that role normally; idb implements it
// natively (TestBundleDTXConnection.swift). This file is the Go equivalent,
// reusing go-ios's exported DTX codec + nskeyedarchiver — the same protocol
// stack the real-device path (go-ios testmanagerd.RunTestWithConfig) speaks
// to the on-device testmanagerd over an RSD tunnel. On a simulator there is
// no tunnel: testmanagerd exposes the SAME DTX protocol on a host-side
// launchd unix socket, reported by the device as TESTMANAGERD_SIM_SOCK
// (verified live 2026-11-22:
// /private/var/tmp/com.apple.launchd.*/com.apple.testmanagerd.unix-domain.socket).
//
// Handshake sequence (mirrors go-ios runXUITestWithBundleIdsXcode15Ctx):
//  1. conn1: DTX over the unix socket; request the
//     "dtxproxy:XCTestManager_IDEInterface:XCTestManager_DaemonConnectionInterface"
//     channel; _IDE_initiateSessionWithIdentifier:capabilities: with a fresh UUID.
//  2. Write the XCTestConfiguration (NSKeyedArchiver XML, sessionIdentifier =
//     the SAME UUID) into the runner app's container, and launch the runner
//     with XCTestConfigurationFilePath (+ XCTestBundlePath etc.) in its env.
//  3. conn2: second DTX connection; _IDE_initiateControlSessionWithCapabilities:
//     then _IDE_authorizeTestSessionWithProcessID: (pid from simctl launch).
//  4. On conn1: _IDE_startExecutingTestPlanWithProtocolVersion:36. WDA now
//     starts its HTTP server.
//  5. Keep both connections open for the lifetime of the link (the session
//     dies with them); a dispatcher answers the runner's
//     _XCT_testRunnerReadyWithCapabilities: with the test config.
package devicelink

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	ios "github.com/danielpaulus/go-ios/ios"
	dtx "github.com/danielpaulus/go-ios/ios/dtx_codec"
	"github.com/danielpaulus/go-ios/ios/nskeyedarchiver"
	"github.com/Masterminds/semver"
	"github.com/google/uuid"
)

// ideToDaemonChannel is the DTX channel both handshake sides speak on. Same
// constant the real-device path uses.
const ideToDaemonChannel = "dtxproxy:XCTestManager_IDEInterface:XCTestManager_DaemonConnectionInterface"

// testPlanProtocolVersion is the XCTest protocol the runner negotiates; 36 is
// what Xcode 15+ / go-ios's 17+ path uses.
const testPlanProtocolVersion = uint64(36)

// simTestManagerd holds the lifetime handle of the runner's XCTest session.
// When the session is driven by our in-process DTX handshake the connections
// are live; when it is driven by the spawned xcodebuild (the production path,
// see simulator.go startWDARunner) only the process-exit channel is kept.
type simTestManagerd struct {
	conn1 *dtx.Connection // session channel (startExecutingTestPlan) — DTX path
	conn2 *dtx.Connection // control channel (authorize) — DTX path
	// done is closed when the spawned xcodebuild process exits (xcodebuild path).
	done <-chan struct{}
}

// Close tears both DTX connections down (the xcodebuild path has nothing to
// close here: the detached process dies with the node).
func (tm *simTestManagerd) Close() {
	if tm.conn2 != nil {
		_ = tm.conn2.Close()
	}
	if tm.conn1 != nil {
		_ = tm.conn1.Close()
	}
}

// testmanagerdSocketPath asks the simulator for its testmanagerd unix socket
// (`launchctl getenv TESTMANAGERD_SIM_SOCK` inside the device). The path is a
// HOST filesystem path (launchd creates it under /private/var/tmp/…) directly
// dialable from this process.
func (s *SimulatorLink) testmanagerdSocketPath(ctx context.Context) (string, error) {
	out, err := s.simctl(ctx, "spawn", s.udid, "launchctl", "getenv", "TESTMANAGERD_SIM_SOCK")
	if err != nil {
		return "", fmt.Errorf("getenv TESTMANAGERD_SIM_SOCK: %w: %s", err, strings.TrimSpace(string(out)))
	}
	sock := strings.TrimSpace(string(out))
	if sock == "" {
		return "", fmt.Errorf("TESTMANAGERD_SIM_SOCK is empty (simulator not fully booted?)")
	}
	return sock, nil
}

// startTestSession performs the full IDE-side handshake so the installed WDA
// runner (bundle s.wdaBundleID) starts its UI-test session and opens :8100.
// xcconfigPath is the .xctestconfiguration file written by writeXCTestConfig.
// Returns a handle whose Close ends the session.
func (s *SimulatorLink) startTestSession(ctx context.Context, xcconfigPath string, testBundlePath string, cfg nskeyedarchiver.XCTestConfiguration, sessionID uuid.UUID) (*simTestManagerd, error) {
	sock, err := s.testmanagerdSocketPath(ctx)
	if err != nil {
		return nil, err
	}

	// Both connections speak raw DTX on the launchd socket — no SSL, no
	// usbmuxd framing (unlike the usbmuxd/tunnel transports go-ios wraps for
	// real devices).
	conn1, err := dtxOverUnixSocket(sock)
	if err != nil {
		return nil, fmt.Errorf("testmanagerd conn1: %w", err)
	}
	tm := &simTestManagerd{conn1: conn1}
	cleanup := func() { tm.Close() }

	// Step 1: initiate the session on conn1 BEFORE the runner starts (the
	// real-device path does the same ordering — testmanagerd matches the
	// runner's session attach against the initiated identifier).
	proxy1 := newSimDtxProxy(conn1, cfg)
	if _, err := proxy1.daemon.initiateSession(sessionID); err != nil {
		cleanup()
		return nil, fmt.Errorf("initiateSession: %w", err)
	}

	// Step 2: launch the runner with the session env (simctl in place of the
	// real path's appservice LaunchAppWithStdIo).
	pid, err := s.launchRunnerWithSessionEnv(ctx, xcconfigPath, testBundlePath, sessionID)
	if err != nil {
		cleanup()
		return nil, err
	}

	// Step 3: control session + authorize on a second connection.
	conn2, err := dtxOverUnixSocket(sock)
	if err != nil {
		cleanup()
		return nil, fmt.Errorf("testmanagerd conn2: %w", err)
	}
	tm.conn2 = conn2
	proxy2 := newSimDtxProxy(conn2, cfg)
	if _, err := proxy2.daemon.initiateControlSession(); err != nil {
		cleanup()
		return nil, fmt.Errorf("initiateControlSession: %w", err)
	}
	if _, err := proxy2.daemon.authorizeTestSession(pid); err != nil {
		cleanup()
		return nil, fmt.Errorf("authorizeTestSession(pid=%d): %w", pid, err)
	}

	// Step 4: start the test plan — the runner now spins up XCTest and WDA.
	if err := proxy1.daemon.startExecutingTestPlan(); err != nil {
		cleanup()
		return nil, fmt.Errorf("startExecutingTestPlan: %w", err)
	}
	s.logger.Info("simulator xctest session started",
		"udid", s.udid, "bundle", s.wdaBundleID, "pid", pid, "session", sessionID.String())
	return tm, nil
}

// dtxOverUnixSocket opens one raw DTX connection to a host-side unix socket.
func dtxOverUnixSocket(sockPath string) (*dtx.Connection, error) {
	conn, err := ios.NewDeviceConnection("unix://" + sockPath)
	if err != nil {
		return nil, err
	}
	return dtx.NewWithDeviceConnection(conn)
}

// simDtxProxy is the IDE-side DTX proxy: it requests the IDE↔daemon channel
// and answers the runner's lifecycle calls. Mirrors go-ios's proxyDispatcher
// but only handles what a long-lived WDA session actually exchanges: the
// testRunnerReady config reply, begin/finish test plan, and log noise.
type simDtxProxy struct {
	channel     *dtx.Channel
	daemon      XCTestManagerDaemon
	dtxConn     *dtx.Connection
	testConfig  nskeyedarchiver.XCTestConfiguration
}

// XCTestManagerDaemon is the subset of the daemon-facing selectors the
// handshake needs (same method names the real-device path uses).
type XCTestManagerDaemon struct {
	proxy *dtx.Channel
}

func (d XCTestManagerDaemon) initiateSession(sessionID uuid.UUID) (nskeyedarchiver.XCTCapabilities, error) {
	var val nskeyedarchiver.XCTCapabilities
	rply, err := d.proxy.MethodCall("_IDE_initiateSessionWithIdentifier:capabilities:",
		nskeyedarchiver.NewNSUUID(sessionID), nskeyedarchiver.XCTCapabilities{CapabilitiesDictionary: map[string]interface{}{}})
	if err != nil {
		return val, err
	}
	if len(rply.Payload) == 0 {
		return val, nil // some testmanagerd builds reply empty on success
	}
	if v, ok := rply.Payload[0].(nskeyedarchiver.XCTCapabilities); ok {
		return v, nil
	}
	return val, nil
}

func (d XCTestManagerDaemon) initiateControlSession() (nskeyedarchiver.XCTCapabilities, error) {
	var val nskeyedarchiver.XCTCapabilities
	rply, err := d.proxy.MethodCall("_IDE_initiateControlSessionWithCapabilities:",
		nskeyedarchiver.XCTCapabilities{CapabilitiesDictionary: map[string]interface{}{}})
	if err != nil {
		return val, err
	}
	if len(rply.Payload) == 0 {
		return val, nil
	}
	if v, ok := rply.Payload[0].(nskeyedarchiver.XCTCapabilities); ok {
		return v, nil
	}
	return val, nil
}

func (d XCTestManagerDaemon) authorizeTestSession(pid int) (bool, error) {
	rply, err := d.proxy.MethodCall("_IDE_authorizeTestSessionWithProcessID:", uint64(pid))
	if err != nil {
		return false, err
	}
	if len(rply.Payload) == 0 {
		return true, nil
	}
	v, _ := rply.Payload[0].(bool)
	return v, nil
}

func (d XCTestManagerDaemon) startExecutingTestPlan() error {
	return d.proxy.MethodCallAsync("_IDE_startExecutingTestPlanWithProtocolVersion:", testPlanProtocolVersion)
}

func newSimDtxProxy(conn *dtx.Connection, cfg nskeyedarchiver.XCTestConfiguration) *simDtxProxy {
	p := &simDtxProxy{dtxConn: conn, testConfig: cfg}
	p.channel = conn.RequestChannelIdentifier(ideToDaemonChannel, p)
	p.daemon = XCTestManagerDaemon{proxy: p.channel}
	return p
}

// Dispatch answers the runner→IDE method calls on the shared channel. Only
// the calls a long-lived WDA session exchanges are handled; everything else
// is logged at debug and acked.
func (p *simDtxProxy) Dispatch(m dtx.Message) {
	if len(m.Payload) == 1 {
		if method, ok := m.Payload[0].(string); ok {
			switch method {
			case "_XCT_testRunnerReadyWithCapabilities:":
				// Reply with the test config (the runner waits for it).
				payload, _ := nskeyedarchiver.ArchiveBin(p.testConfig)
				msgBytes, encErr := dtx.Encode(m.Identifier, 1, m.ChannelCode, false,
					dtx.ResponseWithReturnValueInPayload, payload, dtx.NewPrimitiveDictionary())
				if encErr == nil {
					_ = p.dtxConn.Send(msgBytes)
				}
				return // response, not an ack
			case "_XCT_testBundleReadyWithProtocolVersion:minimumVersion:",
				"_XCT_didBeginExecutingTestPlan",
				"_XCT_didBeginInitializingForUITesting":
				// lifecycle noise: log level only; fall through to ack
			default:
			}
		}
	}
	dtx.SendAckIfNeeded(p.dtxConn, m)
}

// launchRunnerWithSessionEnv starts the runner via simctl with the env the
// XCTest loader expects (mirrors startTestRunner17's variable set; the
// SIMCTL_CHILD_ prefix passes each var into the app's environment).
func (s *SimulatorLink) launchRunnerWithSessionEnv(ctx context.Context, xcconfigPath, testBundlePath string, sessionID uuid.UUID) (int, error) {
	// Terminate any stale instance first (launch fails on a running bundle).
	_, _ = s.simctl(ctx, "terminate", s.udid, s.wdaBundleID)

	env := map[string]string{
		// The simulator runtime's frameworks — same values the real-device
		// path injects via appservice (startTestRunner17), adjusted for the
		// simruntime layout (Developer/ sits at the runtime root).
		"CA_ASSERT_MAIN_THREAD_TRANSACTIONS": "0",
		"CA_DEBUG_TRANSACTIONS":              "0",
		"DYLD_FRAMEWORK_PATH":                "/System/Developer/Library/Frameworks",
		"DYLD_LIBRARY_PATH":                  "/System/Developer/usr/lib",
		"MTC_CRASH_ON_REPORT":                "1",
		"NSUnbufferedIO":                     "YES",
		"OS_ACTIVITY_DT_MODE":                "YES",
		"SQLITE_ENABLE_THREAD_ASSERTIONS":    "1",
		"XCTestBundlePath":                   testBundlePath,
		"XCTestConfigurationFilePath":        xcconfigPath,
		"XCTestManagerVariant":               "DDI",
		// testmanagerd matches the session by identifier (uppercased UUID).
		"XCTestSessionIdentifier": strings.ToUpper(sessionID.String()),
	}

	// The --setenv split form ("--setenv", "K=V") is rejected by this simctl
	// build with "Invalid device: --setenv" (Xcode 27.2, observed 2026-11-22
	// in the node log). Use the SIMCTL_CHILD_ prefix form directly — vars set
	// in simctl's own environment with the prefix are forwarded to the
	// launched app stripped of the prefix (documented simctl behaviour, live
	// verified on the same host).
	childEnv := make([]string, 0, len(env))
	for k, v := range env {
		childEnv = append(childEnv, "SIMCTL_CHILD_"+k+"="+v)
	}
	out, err := s.execCmdWithEnv(ctx, childEnv, s.xcrun, "simctl", "launch", "--terminate-running-process", s.udid, s.wdaBundleID)
	if err != nil {
		return 0, fmt.Errorf("simctl launch runner: %w: %s", err, strings.TrimSpace(string(out)))
	}
	// "com.x.y: <pid>" — the pid is needed for authorizeTestSession.
	pid := 0
	for _, f := range strings.Fields(string(out)) {
		if isAllDigits(f) {
			fmt.Sscanf(f, "%d", &pid)
		}
	}
	if pid == 0 {
		return 0, fmt.Errorf("simctl launch printed no pid: %s", strings.TrimSpace(string(out)))
	}
	return pid, nil
}

// writeXCTestConfig generates the NSKeyedArchiver XCTestConfiguration the
// runner unarchives at startup — NOT the .xctestrun plist xcodebuild consumes
// (a runner never reads that; confirmed against idb's TestConfiguration.swift
// which allocates the private XCTestConfiguration class and NSKeyedArchives
// it). Returns the config file path, the .xctest bundle path inside the
// installed app, and the session UUID the config carries.
func (s *SimulatorLink) writeXCTestConfig(ctx context.Context) (xcconfigPath, testBundlePath string, sessionID uuid.UUID, cfg nskeyedarchiver.XCTestConfiguration, err error) {
	containerOut, cerr := s.simctl(ctx, "get_app_container", s.udid, s.wdaBundleID, "app")
	if cerr != nil {
		return "", "", uuid.Nil, cfg, fmt.Errorf("get_app_container: %w", cerr)
	}
	installedApp := strings.TrimSpace(string(containerOut))
	if installedApp == "" {
		return "", "", uuid.Nil, cfg, fmt.Errorf("get_app_container returned empty path")
	}
	testBundlePath = filepath.Join(installedApp, "PlugIns", "WebDriverAgentRunner.xctest")

	sessionID = uuid.New()
	// productModuleName = the .xctest bundle name without extension (same rule
	// as go-ios's createTestConfig). No target app: WDA is a pure UI-test
	// runner — initializeForUITesting=true (isXCTest=false) is what arms the
	// accessibility stack. automationFrameworkPath branches 17+ →
	// /System/Developer/Library/PrivateFrameworks (the NewXCTestConfiguration
	// constructor reads Major() from the version arg).
	cfg = nskeyedarchiver.NewXCTestConfiguration(
		"WebDriverAgentRunner",
		sessionID,
		"", // targetApplicationBundleID — none
		"", // targetApplicationPath — none
		testBundlePath,
		nil, nil, // testsToRun / testsToSkip
		false, // isXCTest=false → UI test (initializeForUITesting=true)
		semver17(),
	)
	xml, aerr := nskeyedarchiver.ArchiveXML(cfg)
	if aerr != nil {
		return "", "", uuid.Nil, cfg, fmt.Errorf("archive XCTestConfiguration: %w", aerr)
	}
	dir := filepath.Join(os.TempDir(), "agent-compose-sim-wda")
	if mkErr := os.MkdirAll(dir, 0o755); mkErr != nil {
		return "", "", uuid.Nil, cfg, mkErr
	}
	path := filepath.Join(dir, fmt.Sprintf("WebDriverAgentRunner-%s.xctestconfiguration", sessionID.String()))
	if wErr := os.WriteFile(path, []byte(xml), 0o644); wErr != nil {
		return "", "", uuid.Nil, cfg, wErr
	}
	return path, testBundlePath, sessionID, cfg, nil
}

// execCmdWithEnv runs execCmd with an explicit process environment (the
// SIMCTL_CHILD_ launcher needs it). Tests stub execCmd, not this, so it
// delegates to the env-aware production exec directly.
func (s *SimulatorLink) execCmdWithEnv(ctx context.Context, env []string, name string, args ...string) ([]byte, error) {
	return runCommandWithEnv(ctx, env, name, args...)
}

// semver17 pins the "iOS 17+" branch of nskeyedarchiver.NewXCTestConfiguration
// (automationFrameworkPath → /System/Developer/...). Every current simulator
// runtime is 17+; a per-device lookup buys nothing for the WDA runner path.
func semver17() *semver.Version {
	return semver.MustParse("17.0.0")
}
