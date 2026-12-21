// Simulator transport: drives a CoreSimulator instance via `xcrun simctl`
// instead of go-ios + WebDriverAgent. It implements the same wda.Client
// surface (and the DeviceLink lifecycle) as the real-device *Link, so the
// command table and dispatcher serve a simulator with no changes.
//
// What simctl gives us for free:
//   - boot / bootstatus (device lifecycle)
//   - io <udid> screenshot <file> (PNG of the current screen)
//   - openurl, install/uninstall (not exposed by wda.Client yet)
//   - launch / terminate app
//   - listapps (OpenStep plist: bundle id → app info)
//
// What it does NOT give us: touch/keyboard injection and the accessibility
// tree. Those need a WDA/XCUITest runner on the simulator, which this driver
// deliberately does not launch yet — the methods return wda.ErrUnsupported
// with a Chinese explanation (the wire error code is Unsupported, not a
// fake success). Everything else in the command table keeps working.
package devicelink

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"image"
	_ "image/png" // register the PNG decoder for image.DecodeConfig
	"io"
	"log/slog"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"howett.net/plist"

	"device-control/ios/internal/screen"
	"device-control/ios/internal/wda"
)

// simBootTimeout bounds boot + bootstatus: a cold first boot of a recent
// runtime can take a minute-plus on a loaded host.
const simBootTimeout = 120 * time.Second

// SimulatorLink is a wda.Client backed by one CoreSimulator device. The
// simctl-backed methods (screenshot, screen info, app lifecycle, open URL)
// are fully implemented; touch injection and the UI tree are placeholders
// that return wda.ErrUnsupported until a WDA-on-simulator path exists.
type SimulatorLink struct {
	udid   string
	xcrun  string // default "xcrun"; every command is "<xcrun> simctl ..."
	logger *slog.Logger

	// execCmd is the process seam: tests replace it with a stub so no real
	// simctl runs. It returns combined stdout+stderr and an error on non-zero
	// exit (the error text carries the output for boot-state classification).
	execCmd func(ctx context.Context, name string, args ...string) ([]byte, error)

	// wdaRunner, when non-empty, is the WebDriverAgent runner app bundle
	// (a .app directory or .zip) installed into the simulator and launched to
	// expose the standard WDA HTTP API. When set, touch injection / the UI
	// tree / text entry delegate to it (simulator WDA listens on the shared
	// host loopback at wda.DeviceWDAPort, no port forwarding needed); simctl
	// keeps handling screenshot / app lifecycle / open-url (simpler, no session).
	wdaRunner    string
	wdaBundleID  string
	wdaClient    *wda.HTTPClient
	wdaStarted   bool
	wdaZipURL    string // prebuilt runner zip download URL (control-server mirror)
	wdaZipSHA256 string // zip content pin (hex)
	// simSession holds the IDE-side testmanagerd handshake (simtestmanagerd.go).
	// Non-nil while the runner's XCTest session is live; Close tears it down.
	simSession *simTestManagerd

	mu      sync.Mutex
	started bool
}

// NewSimulatorLink builds an unstarted simulator link. udid selects the
// CoreSimulator device (required); xcrunPath overrides the xcrun binary
// ("" = "xcrun" on PATH — the production value). logger may be nil.
func NewSimulatorLink(udid string, xcrunPath string, logger *slog.Logger) *SimulatorLink {
	if xcrunPath == "" {
		xcrunPath = "xcrun"
	}
	if logger == nil {
		logger = slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelWarn}))
	}
	return &SimulatorLink{
		udid:    strings.TrimSpace(udid),
		xcrun:   xcrunPath,
		logger:  logger,
		execCmd: runCommand,
	}
}

// SetWDARunner enables the WebDriverAgent UI backend: appPath (optional) is
// the runner .app/.zip simctl installs; bundleID is the runner's bundle id —
// with an empty appPath the bundle must already be installed in the simulator
// (the common case: the node's WDA artifact cache already provisioned it, or
// a previous run left it). Callers that skip this keep the simctl-only
// backend (touch/UI-tree remain ErrUnsupported).
func (s *SimulatorLink) SetWDARunner(appPath, bundleID string) {
	s.wdaRunner = strings.TrimSpace(appPath)
	s.wdaBundleID = strings.TrimSpace(bundleID)
}

// SetWDARunnerDownload points the link at a prebuilt runner zip (the node's
// control server mirrors Appium's official prebuilt simulator WDA). On Start,
// if the bundle is not already launchable, the zip is downloaded to a stable
// cache path, sha256-verified, unpacked, and installed via simctl.
func (s *SimulatorLink) SetWDARunnerDownload(zipURL, sha256Hex string) {
	s.wdaZipURL = strings.TrimSpace(zipURL)
	s.wdaZipSHA256 = strings.ToLower(strings.TrimSpace(sha256Hex))
}

// ensureRunnerApp resolves a local .app (or .zip of one) path for the WDA
// backend: the explicit wdaRunner wins; otherwise the configured zip is
// downloaded+verified+unpacked into a per-UDID cache. Empty on failure — the
// caller degrades to the simctl-only backend with a WARN (never fatal: an
// offline control server must not take simulators down).
func (s *SimulatorLink) ensureRunnerApp(ctx context.Context) string {
	if s.wdaRunner != "" {
		return s.wdaRunner
	}
	if s.wdaZipURL == "" || s.wdaZipSHA256 == "" || s.wdaBundleID == "" {
		s.logger.Warn("simulator wda runner not configured",
			"have_url", s.wdaZipURL != "", "have_sha", s.wdaZipSHA256 != "",
			"have_bundle", s.wdaBundleID != "")
		return ""
	}
	cacheDir := filepath.Join(os.TempDir(), "agent-compose-sim-wda")
	zipPath := filepath.Join(cacheDir, "WebDriverAgentRunner-Runner.zip")
	appPath := filepath.Join(cacheDir, "WebDriverAgentRunner-Runner.app")
	// Already unpacked and intact: reuse. "Present" is not "intact": a truncated
	// cache (the app dir exists but its main executable is missing) used to be
	// returned as-is, so every simctl install failed with "missing its bundle
	// executable" forever (2026-11-28). Require the CFBundleExecutable file,
	// else fall through to re-download+unpack.
	if appExecutablePresent(appPath) {
		return appPath
	}
	// Offline/404 fallback: buildXctestrunBundle stages a complete copy of the
	// runner beside the xctestrun (<cacheDir>/xctestrun/…app). When the control
	// server no longer serves the zip (misconfigured AGENT_COMPOSE_NODE_BIN_DIR →
	// 404) that staged copy is the only intact runner on the host — reuse it
	// instead of failing the whole simulator startup (2026-11-28).
	if staged := filepath.Join(cacheDir, "xctestrun", "WebDriverAgentRunner-Runner.app"); appExecutablePresent(staged) {
		s.logger.Warn("simulator wda runner cache incomplete; reusing staged copy", "app", staged)
		return staged
	}
	if err := os.MkdirAll(cacheDir, 0o755); err != nil {
		s.logger.Warn("simulator wda runner cache dir", "dir", cacheDir, "error", err)
		return ""
	}
	dlCtx, cancel := context.WithTimeout(ctx, 10*time.Minute)
	defer cancel()
	req, rerr := http.NewRequestWithContext(dlCtx, http.MethodGet, s.wdaZipURL, nil)
	if rerr != nil {
		s.logger.Warn("simulator wda runner request", "url", s.wdaZipURL, "error", rerr)
		return ""
	}
	resp, derr := http.DefaultClient.Do(req)
	if derr != nil {
		s.logger.Warn("simulator wda runner download failed", "url", s.wdaZipURL, "error", derr)
		return ""
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		s.logger.Warn("simulator wda runner download failed", "url", s.wdaZipURL, "status", resp.StatusCode)
		return ""
	}
	f, cerr := os.Create(zipPath)
	if cerr != nil {
		s.logger.Warn("simulator wda runner zip create", "path", zipPath, "error", cerr)
		return ""
	}
	hasher := sha256.New()
	_, werr := io.Copy(io.MultiWriter(f, hasher), resp.Body)
	f.Close()
	if werr != nil {
		os.Remove(zipPath)
		s.logger.Warn("simulator wda runner download copy", "error", werr)
		return ""
	}
	if got := hex.EncodeToString(hasher.Sum(nil)); got != s.wdaZipSHA256 {
		os.Remove(zipPath)
		s.logger.Warn("simulator wda runner sha256 mismatch", "got", got[:16], "want", s.wdaZipSHA256[:16])
		return ""
	}
	// Unpack: zip contains WebDriverAgentRunner-Runner.app at its root.
	if _, zerr := s.execCmd(ctx, "/usr/bin/ditto", "-x", "-k", zipPath, cacheDir); zerr != nil {
		// ditto is the macOS-native unzip that preserves executable bits;
		// fall back to unzip for exotic builds.
		if _, uerr := s.execCmd(ctx, "/usr/bin/unzip", "-o", "-q", zipPath, "-d", cacheDir); uerr != nil {
			s.logger.Warn("simulator wda runner unpack failed", "ditto_error", zerr, "unzip_error", uerr)
			return ""
		}
	}
	if appExecutablePresent(appPath) {
		return appPath
	}
	s.logger.Warn("simulator wda runner unpacked but app missing/incomplete", "app", appPath, "zip", zipPath)
	return ""
}

// appExecutablePresent reports whether the WDA runner bundle at appPath is a
// complete .app: the directory exists AND its CFBundleExecutable file
// (WebDriverAgentRunner-Runner) is present. A dir without the executable is a
// truncated cache and must not be reused — simctl install rejects it with
// "missing its bundle executable".
func appExecutablePresent(appPath string) bool {
	fi, err := os.Stat(appPath)
	if err != nil || !fi.IsDir() {
		return false
	}
	exe, err := os.Stat(filepath.Join(appPath, "WebDriverAgentRunner-Runner"))
	return err == nil && !exe.IsDir()
}

// runCommand is the production exec: capture combined output, fold it into
// the error so callers (and boot-state classification) see simctl's message.
func runCommand(ctx context.Context, name string, args ...string) ([]byte, error) {
	cmd := exec.CommandContext(ctx, name, args...)
	out, err := cmd.CombinedOutput()
	if err != nil {
		msg := strings.TrimSpace(string(out))
		if msg == "" {
			return out, fmt.Errorf("%s %s: %w", name, strings.Join(args, " "), err)
		}
		return out, fmt.Errorf("%s %s: %w: %s", name, strings.Join(args, " "), err, msg)
	}
	return out, nil
}

// runCommandWithEnv is runCommand with explicit process environment (used by
// the SIMCTL_CHILD_ launcher: simctl forwards prefixed vars into the app).
func runCommandWithEnv(ctx context.Context, env []string, name string, args ...string) ([]byte, error) {
	cmd := exec.CommandContext(ctx, name, args...)
	cmd.Env = env
	out, err := cmd.CombinedOutput()
	if err != nil {
		msg := strings.TrimSpace(string(out))
		if msg == "" {
			return out, fmt.Errorf("%s %s: %w", name, strings.Join(args, " "), err)
		}
		return out, fmt.Errorf("%s %s: %w: %s", name, strings.Join(args, " "), err, msg)
	}
	return out, nil
}

// simctl runs `<xcrun> simctl <args...>` — as the GUI-session user when the
// node is a root daemon. On macOS every CoreSimulator call is scoped to the
// caller's user (device sets live under <home>/Library/Developer/CoreSimulator),
// and the xcodebuild that will drive the runner runs as the GUI user, so ALL
// device operations (boot, install, screenshot, …) must use the SAME user's
// view or they address devices the other side has never seen (verified live
// 2026-11-22: root's and wuxin's device sets share no UDIDs).
func (s *SimulatorLink) simctl(ctx context.Context, args ...string) ([]byte, error) {
	full := append([]string{"simctl"}, args...)
	return s.runAsGUIUser(ctx, append([]string{s.xcrun}, full...)...)
}

// runAsGUIUser runs argv, wrapping with `sudo -u <user> -i` when this process
// is root and a GUI user is configured. The EXECUTABLE becomes sudo in that
// case — wrapping as `xcrun sudo …` would be nonsense (that was a real bug:
// xcrun has no `sudo` tool, so the wrapper was silently never applied and
// xcodebuild ran as root, failing inside DTServiceHub).
func (s *SimulatorLink) runAsGUIUser(ctx context.Context, argv ...string) ([]byte, error) {
	name, rest := argv[0], argv[1:]
	if wrapped := guiUserArgv(name, rest...); wrapped != nil {
		return s.execCmd(ctx, wrapped[0], wrapped[1:]...)
	}
	return s.execCmd(ctx, name, rest...)
}

// guiUserArgv returns a sudo-wrapped argv, or nil when no wrapping is needed.
func guiUserArgv(name string, args ...string) []string {
	user := guiSessionUser()
	if user == "" || user == "root" || !runningAsRoot() {
		return nil
	}
	return append([]string{"sudo", "-u", user, "-i", "--", name}, args...)
}

// Start boots the simulator (tolerating "already booted") and waits until it
// is fully booted. It performs no runner launch and no port forwarding.
func (s *SimulatorLink) Start(ctx context.Context) error {
	if s.udid == "" {
		return errors.New("simulator link start: UDID is required")
	}
	bootCtx, cancel := context.WithTimeout(ctx, simBootTimeout)
	defer cancel()

	if out, err := s.simctl(bootCtx, "boot", s.udid); err != nil {
		// Booting an already-booted simulator is not an error for us — the
		// caller asked for "this device is up", and it is.
		if !isAlreadyBooted(err, out) {
			return fmt.Errorf("simulator link start: boot %s: %w", s.udid, err)
		}
		s.logger.Debug("simulator already booted", "udid", s.udid)
	}
	if out, err := s.simctl(bootCtx, "bootstatus", s.udid, "-b"); err != nil {
		return fmt.Errorf("simulator link start: bootstatus %s: %w: %s", s.udid, err, strings.TrimSpace(string(out)))
	}

	if err := s.startWDARunner(bootCtx); err != nil {
		return fmt.Errorf("simulator link start: wda runner: %w", err)
	}

	s.mu.Lock()
	s.started = true
	s.mu.Unlock()
	s.markWDARunning()
	return nil
}

// startWDARunner installs (if needed) and launches the WebDriverAgent runner
// in the booted simulator, then waits for its HTTP server. Simulator WDA
// listens on the host-shared loopback (wda.DeviceWDAPort) — no port
// forwarding, unlike the real-device path where go-ios forwards 8100.
func (s *SimulatorLink) startWDARunner(ctx context.Context) error {
	if s.wdaBundleID == "" {
		return nil // simctl-only backend
	}
	if app := s.ensureRunnerApp(ctx); app != "" {
		s.wdaRunner = app
	}
	if s.wdaRunner == "" {
		// Download/unpack unavailable this round: degrade to simctl-only with
		// a WARN (next Start retries; simulators keep working without touch).
		s.logger.Warn("simulator wda runner app unavailable; touch/UI-tree stay unsupported", "bundle", s.wdaBundleID)
		return nil
	}
	// Install is idempotent but not free; skip when the exact bundle already
	// responds on the shared loopback (a previous run left it up).
	if s.wdaClient != nil {
		if err := s.wdaClient.Status(ctx); err == nil {
			return nil
		}
	}
	if s.wdaRunner != "" {
		if _, ierr := s.simctl(ctx, "install", s.udid, s.wdaRunner); ierr != nil {
			return fmt.Errorf("install runner: %w", ierr)
		}
	}
	// Launch the runner as an XCTest session via `xcodebuild
	// test-without-building`, spawned AS THE GUI-SESSION USER (the operator
	// account the node was installed under — SUDO_USER, e.g. wuxin). This is
	// the ONLY shape that works, verified live 2026-11-22 on the wuxin mac:
	//   - root / headless / daemon contexts: DTServiceHub refuses root
	//     ("Invalid or privileged uid"), simctl-launched runners die in
	//     Accessibility init ("Timed out while loading Accessibility" —
	//     backboardd rejects AX IPC without entitlements), and hand-signed
	//     entitlements trigger AMFI "Security policy issue" (launchd 163).
	//   - xcodebuild AS the GUI user: WDA boots first try,
	//     "ServerURLHere->http://…:8100"; any user can then curl 127.0.0.1:8100
	//     (shared loopback).
	// xcodebuild blocks for the lifetime of the test session, so it runs
	// detached; the /status poll below decides readiness and the process is
	// reaped when the link closes.
	wdaRoot := filepath.Join(os.TempDir(), "agent-compose-sim-wda")
	xcrDir := filepath.Join(wdaRoot, "xctestrun")
	if err := s.buildXctestrunBundle(xcrDir); err != nil {
		return fmt.Errorf("simulator runner: xctestrun bundle: %w", err)
	}
	// Kill any stale xcodebuild targeting THIS device before spawning a new
	// one: two sessions would fight over :8100, and a leftover from an earlier
	// node version (different destination or user) would block the port
	// forever. pkill's pattern anchors on the destination id.
	if _, perr := s.execCmd(ctx, "/usr/bin/pkill", "-f",
		"xcodebuild test-without-building.*"+s.udid); perr != nil {
		// pkill exits 1 when nothing matched — that's the happy path.
		s.logger.Debug("no stale xcodebuild to clear", "udid", s.udid)
	}
	done, err := s.spawnXcodebuildAsUser(ctx, xcrDir)
	if err != nil {
		return fmt.Errorf("simulator runner: xcodebuild spawn: %w", err)
	}
	s.mu.Lock()
	s.simSession = &simTestManagerd{done: done}
	s.mu.Unlock()
	s.wdaClient = wda.NewHTTPClient(fmt.Sprintf("http://127.0.0.1:%d", wda.DeviceWDAPort), 30*time.Second)
	waitCtx, cancel := context.WithTimeout(ctx, 150*time.Second)
	defer cancel()
	for {
		if err := s.wdaClient.Status(waitCtx); err == nil {
			break
		}
		select {
		case <-done:
			return fmt.Errorf("xcodebuild exited before WDA became ready (its output is in the node log)")
		case <-waitCtx.Done():
			return fmt.Errorf("wda runner did not answer /status within 150s (bundle %s)", s.wdaBundleID)
		case <-time.After(2 * time.Second):
		}
	}
	// Create the WebDriver session now — every UI command (tap/swipe/type/
	// source) is posted under /session/{id}/…, so without this the first touch
	// fails with "command failed on device" even though /status is healthy
	// (the real-device Link does this in its own Start; the simulator path
	// must mirror it). Retry briefly: WDA answers /status a moment before it
	// accepts session creation.
	var sessErr error
	for i := 0; i < 10; i++ {
		sessErr = s.wdaClient.CreateSession(waitCtx)
		if sessErr == nil {
			break
		}
		select {
		case <-waitCtx.Done():
			return fmt.Errorf("wda create session: %w", sessErr)
		case <-time.After(2 * time.Second):
		}
	}
	if sessErr != nil {
		return fmt.Errorf("wda create session after status-ready: %w", sessErr)
	}
	s.logger.Info("simulator wda runner up", "udid", s.udid, "bundle", s.wdaBundleID)
	return nil
}

// buildXctestrunBundle materializes what `xcodebuild build-for-testing` would
// have produced: a directory with the runner .app plus a FormatVersion-2
// .xctestrun pointing at it via __TESTROOT__. Live-verified against Xcode
// 27.2 (the FormatVersion-1 shape is rejected: "Dictionary does not contain
// key TestConfigurations").
func (s *SimulatorLink) buildXctestrunBundle(dir string) error {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	// The runner app must live next to the xctestrun (__TESTROOT__).
	appDst := filepath.Join(dir, "WebDriverAgentRunner-Runner.app")
	if s.wdaRunner != "" && s.wdaRunner != appDst {
		if err := syncDir(s.wdaRunner, appDst); err != nil {
			return fmt.Errorf("stage runner app: %w", err)
		}
	}
	if fi, err := os.Stat(appDst); err != nil || !fi.IsDir() {
		return fmt.Errorf("runner app not staged at %s", appDst)
	}
	xcr := `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>__xctestrun_metadata__</key>
	<dict>
		<key>FormatVersion</key>
		<integer>2</integer>
	</dict>
	<key>TestConfigurations</key>
	<array>
		<dict>
			<key>Name</key>
			<string>WDA-Sim</string>
			<key>TestTargets</key>
			<array>
				<dict>
					<key>BlueprintName</key>
					<string>WebDriverAgentRunner</string>
					<key>BundleID</key>
					<string>` + s.wdaBundleID + `</string>
					<key>EnvironmentVariables</key>
					<dict>
						<key>USE_PORT</key>
						<string>` + itoa(wda.DeviceWDAPort) + `</string>
					</dict>
					<key>IsAppHostedTestBundle</key>
					<true/>
					<key>IsUITestBundle</key>
					<true/>
					<key>Module</key>
					<string>WebDriverAgentRunner</string>
					<key>TestBundlePath</key>
					<string>__TESTHOST__/PlugIns/WebDriverAgentRunner.xctest</string>
					<key>TestHostPath</key>
					<string>__TESTROOT__/WebDriverAgentRunner-Runner.app</string>
					<key>TestProductName</key>
					<string>WebDriverAgentRunner</string>
					<key>UseUITargetAppProvidedByTests</key>
					<true/>
				</dict>
			</array>
		</dict>
	</array>
</dict>
</plist>
`
	path := filepath.Join(dir, "WebDriverAgentRunner_iphonesimulatorarm64.xctestrun")
	if err := os.WriteFile(path, []byte(xcr), 0o644); err != nil {
		return err
	}
	return nil
}

// spawnXcodebuildAsUser launches `xcodebuild test-without-building` as the
// GUI-session user (SUDO_USER; root itself when no elevation happened) in the
// background, logging its combined output into the node log on exit. Returns
// a channel closed when the process exits.
func (s *SimulatorLink) spawnXcodebuildAsUser(ctx context.Context, xcrDir string) (<-chan struct{}, error) {
	args := []string{
		"test-without-building",
		"-xctestrun", filepath.Join(xcrDir, "WebDriverAgentRunner_iphonesimulatorarm64.xctestrun"),
		"-destination", "platform=iOS Simulator,id=" + s.udid,
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		full := append([]string{"xcodebuild"}, args...)
		out, err := s.runAsGUIUser(ctx, full...)
		if err != nil {
			s.logger.Warn("simulator xcodebuild exited with error", "error", err, "output", tailString(string(out), 2000))
		} else {
			s.logger.Info("simulator xcodebuild exited", "output", tailString(string(out), 1000))
		}
	}()
	return done, nil
}

func runningAsRoot() bool {
	return os.Geteuid() == 0
}

// guiSessionUser returns the operator account the node was installed under.
// Priority: AGENT_COMPOSE_GUI_USER (LaunchDaemon plist) →
// AGENT_COMPOSE_ELEVATED_USER_HOME / HOME basename (a non-root home implies
// the installing account; HOME=/Users/wuxin is already in the daemon's launchd
// environment even before a plist reload) → SUDO_USER (manual sudo runs).
// "/var/root" / "/root" basenames are rejected — root has no GUI session.
func guiSessionUser() string {
	if v := strings.TrimSpace(os.Getenv("AGENT_COMPOSE_GUI_USER")); v != "" {
		return v
	}
	for _, home := range []string{
		strings.TrimSpace(os.Getenv("AGENT_COMPOSE_ELEVATED_USER_HOME")),
		strings.TrimSpace(os.Getenv("HOME")),
	} {
		if home == "" || home == "/var/root" || home == "/root" {
			continue
		}
		return filepath.Base(home)
	}
	return strings.TrimSpace(os.Getenv("SUDO_USER"))
}

// syncDir copies src into dst (dst replaced), preserving executable bits —
// a local cp -R equivalent so the xctestrun bundle is self-contained.
func syncDir(src, dst string) error {
	if err := os.RemoveAll(dst); err != nil {
		return err
	}
	return copyTree(src, dst)
}

func copyTree(src, dst string) error {
	entries, err := os.ReadDir(src)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(dst, 0o755); err != nil {
		return err
	}
	for _, e := range entries {
		s := filepath.Join(src, e.Name())
		d := filepath.Join(dst, e.Name())
		if e.IsDir() {
			if err := copyTree(s, d); err != nil {
				return err
			}
			continue
		}
		data, err := os.ReadFile(s)
		if err != nil {
			return err
		}
		perm := os.FileMode(0o644)
		if info, ierr := e.Info(); ierr == nil {
			perm = info.Mode().Perm()
		}
		if err := os.WriteFile(d, data, perm); err != nil {
			return err
		}
	}
	return nil
}

func itoa(v int) string {
	return fmt.Sprintf("%d", v)
}

func isAllDigits(s string) bool {
	for _, r := range s {
		if r < '0' || r > '9' {
			return false
		}
	}
	return len(s) > 0
}

// isAlreadyBooted recognizes simctl's "the device is already in the requested
// state" family across Xcode versions ("Unable to boot device in current
// state: Booted", older "Device already booted").
func isAlreadyBooted(err error, out []byte) bool {
	msg := strings.ToLower(err.Error() + " " + string(out))
	return strings.Contains(msg, "already booted") ||
		strings.Contains(msg, "current state: booted")
}

// Close releases the link WITHOUT shutting the simulator down: the booted
// scene is the operator's work in progress. It tears down the WDA runner's
// XCTest session (the IDE-side DTX handshake — closing it stops the runner)
// and marks the link closed. Temp screenshots are removed per-call, so
// normally nothing else is left to clean.
func (s *SimulatorLink) Close() error {
	s.mu.Lock()
	s.wdaStarted = false
	tm := s.simSession
	s.simSession = nil
	s.mu.Unlock()
	if tm != nil {
		tm.Close()
	}
	s.started = false
	return nil
}

// Shutdown powers the simulator off. It is NOT called by Close (and so not by
// the connection-loop teardown); a host that wants a clean teardown calls it
// explicitly.
func (s *SimulatorLink) Shutdown(ctx context.Context) error {
	_, err := s.simctl(ctx, "shutdown", s.udid)
	return err
}

// HostPort is always 0: simulators have no forwarded runner HTTP endpoint, so
// the MJPEG stream forwarder has nothing to build a /mjpeg URL from.
func (s *SimulatorLink) HostPort() int { return 0 }

// requireStarted mirrors Link's "devicelink: not started" guard so lifecycle
// misuse surfaces the same way on both transports.
func (s *SimulatorLink) requireStarted() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.started {
		return errors.New("simulator link: not started")
	}
	return nil
}

// ── wda.Client: implemented via simctl ───────────────────────────────────

// Screenshot captures the simulator screen to a temp PNG and reads it back.
// simctl writes to a file only — there is no stdout mode — so a per-call temp
// file is the bridge, removed before returning.
//
// The temp file must be writable by the GUI user that runs simctl (the node is
// root, simctl runs under sudo): a root-created 0600 placeholder makes simctl
// fail with "exit status 1: Detected file type from extension: PNG" (observed
// 2026-11-22). Reserving the path and DELETING the placeholder hands the file
// creation to simctl itself, which happens in the caller's identity.
func (s *SimulatorLink) Screenshot(ctx context.Context) ([]byte, error) {
	if err := s.requireStarted(); err != nil {
		return nil, err
	}
	// /tmp (not os.TempDir()): a LaunchDaemon's TMPDIR is a root-owned private
	// dir the sudo'd GUI user cannot write into. /tmp is world-writable (1777).
	f, err := os.CreateTemp("/tmp", "simctl-screenshot-*.png")
	if err != nil {
		return nil, fmt.Errorf("simulator screenshot: %w", err)
	}
	path := f.Name()
	_ = f.Close()
	// Let simctl create the file as the simctl user (see doc above).
	_ = os.Remove(path)
	defer func() { _ = os.Remove(path) }()

	if out, err := s.simctl(ctx, "io", s.udid, "screenshot", path); err != nil {
		return nil, fmt.Errorf("simulator screenshot: %w: %s", err, strings.TrimSpace(string(out)))
	}
	png, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("simulator screenshot: read back: %w", err)
	}
	if len(png) == 0 {
		return nil, errors.New("simulator screenshot: simctl produced an empty file")
	}
	return png, nil
}

// ScreenInfo derives the screen geometry from a screenshot: the PNG's
// dimensions ARE the physical pixels the wire spec wants, so scale is 1. The
// orientation is always reported portrait — a rotated simulator still
// screenshots rotated, but simctl exposes no orientation query; revisit if
// landscape automation is needed.
func (s *SimulatorLink) ScreenInfo(ctx context.Context) (screen.ScreenInfo, int, error) {
	png, err := s.Screenshot(ctx)
	if err != nil {
		return screen.ScreenInfo{}, 0, err
	}
	cfg, _, err := image.DecodeConfig(bytes.NewReader(png))
	if err != nil {
		return screen.ScreenInfo{}, 0, fmt.Errorf("simulator screen info: decode screenshot: %w", err)
	}
	return screen.ScreenInfo{
		Width:       cfg.Width,
		Height:      cfg.Height,
		DensityDpi:  160, // scale is 1: one screenshot pixel is one wire pixel
		Orientation: "portrait",
	}, 1, nil
}

// LaunchApp launches the app by bundle id (simctl launch).
func (s *SimulatorLink) LaunchApp(ctx context.Context, bundleID string) error {
	if err := s.requireStarted(); err != nil {
		return err
	}
	if bundleID == "" {
		return errors.New("simulator launch app: empty bundle id")
	}
	if out, err := s.simctl(ctx, "launch", s.udid, bundleID); err != nil {
		return fmt.Errorf("simulator launch app %s: %w: %s", bundleID, err, strings.TrimSpace(string(out)))
	}
	return nil
}

// TerminateApp stops the app if it is running (simctl terminate). Not part of
// wda.Client; exposed for hosts that need it.
func (s *SimulatorLink) TerminateApp(ctx context.Context, bundleID string) error {
	if err := s.requireStarted(); err != nil {
		return err
	}
	_, err := s.simctl(ctx, "terminate", s.udid, bundleID)
	return err
}

// OpenURL hands the URL to the simulator's default handler (simctl openurl).
func (s *SimulatorLink) OpenURL(ctx context.Context, url string) error {
	if err := s.requireStarted(); err != nil {
		return err
	}
	if out, err := s.simctl(ctx, "openurl", s.udid, url); err != nil {
		return fmt.Errorf("simulator open url: %w: %s", err, strings.TrimSpace(string(out)))
	}
	return nil
}

// InstallApp installs a .app/.ipa into the simulator (simctl install).
func (s *SimulatorLink) InstallApp(ctx context.Context, appPath string) error {
	if err := s.requireStarted(); err != nil {
		return err
	}
	if out, err := s.simctl(ctx, "install", s.udid, appPath); err != nil {
		return fmt.Errorf("simulator install %s: %w: %s", appPath, err, strings.TrimSpace(string(out)))
	}
	return nil
}

// UninstallApp removes an app by bundle id (simctl uninstall).
func (s *SimulatorLink) UninstallApp(ctx context.Context, bundleID string) error {
	if err := s.requireStarted(); err != nil {
		return err
	}
	if out, err := s.simctl(ctx, "uninstall", s.udid, bundleID); err != nil {
		return fmt.Errorf("simulator uninstall %s: %w: %s", bundleID, err, strings.TrimSpace(string(out)))
	}
	return nil
}

// ListApps parses `simctl listapps` (an OpenStep plist keyed by bundle id).
// includeSystem controls whether ApplicationType == "System" entries are
// returned.
func (s *SimulatorLink) ListApps(ctx context.Context, includeSystem bool) ([]wda.App, error) {
	if err := s.requireStarted(); err != nil {
		return nil, err
	}
	out, err := s.simctl(ctx, "listapps", s.udid)
	if err != nil {
		return nil, fmt.Errorf("simulator list apps: %w", err)
	}
	apps, err := parseSimctlApps(out, includeSystem)
	if err != nil {
		return nil, fmt.Errorf("simulator list apps: %w", err)
	}
	return apps, nil
}

// parseSimctlApps decodes simctl listapps output (OpenStep, XML, or binary
// plist — howett.net/plist sniffs all three) into the wire app shape.
func parseSimctlApps(raw []byte, includeSystem bool) ([]wda.App, error) {
	var entries map[string]map[string]any
	if _, err := plist.Unmarshal(raw, &entries); err != nil {
		return nil, fmt.Errorf("parse listapps plist: %w", err)
	}
	apps := make([]wda.App, 0, len(entries))
	for bundleID, info := range entries {
		if !includeSystem {
			if t, _ := info["ApplicationType"].(string); strings.EqualFold(t, "System") {
				continue
			}
		}
		name, _ := info["CFBundleDisplayName"].(string)
		if name == "" {
			name, _ = info["CFBundleName"].(string)
		}
		if name == "" {
			name = bundleID
		}
		apps = append(apps, wda.App{BundleID: bundleID, Name: name})
	}
	sort.Slice(apps, func(i, j int) bool { return apps[i].BundleID < apps[j].BundleID })
	return apps, nil
}

// ── wda.Client: UI-touching methods delegate to the WDA runner when one is
// configured; without it they stay unsupported (simctl cannot inject input).

var (
	errSimTouchUnsupported      = fmt.Errorf("%w: 模拟器触控注入需 WDA runner（未配置 WDA runner app）", wda.ErrUnsupported)
	errSimSourceUnsupported     = fmt.Errorf("%w: 模拟器 UI 树需 WDA runner（未配置 WDA runner app）", wda.ErrUnsupported)
	errSimForegroundUnsupported = fmt.Errorf("%w: simctl 无法查询前台应用（未配置 WDA runner）", wda.ErrUnsupported)
)

// delegate returns the WDA HTTP client when the runner backend is up, and a
// nil + the legacy unsupported error otherwise. Callers use it as
//
//	if c, ok := s.delegate(); ok { return c.Tap(...) }
//	return errSimTouchUnsupported
func (s *SimulatorLink) delegate() (*wda.HTTPClient, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.wdaClient != nil && s.wdaStarted && s.started {
		return s.wdaClient, true
	}
	return nil, false
}

// markWDARunning flips the delegate gate once Start has fully succeeded.
func (s *SimulatorLink) markWDARunning() {
	s.mu.Lock()
	s.wdaStarted = s.wdaClient != nil
	s.mu.Unlock()
}

func (s *SimulatorLink) Tap(ctx context.Context, x, y int, durationMS int) error {
	if c, ok := s.delegate(); ok {
		return c.Tap(ctx, x, y, durationMS)
	}
	return errSimTouchUnsupported
}
func (s *SimulatorLink) DoubleTap(ctx context.Context, x, y int) error {
	if c, ok := s.delegate(); ok {
		return c.DoubleTap(ctx, x, y)
	}
	return errSimTouchUnsupported
}
func (s *SimulatorLink) Swipe(ctx context.Context, x1, y1, x2, y2, durationMS int) error {
	if c, ok := s.delegate(); ok {
		return c.Swipe(ctx, x1, y1, x2, y2, durationMS)
	}
	return errSimTouchUnsupported
}
func (s *SimulatorLink) Scroll(ctx context.Context, direction string) error {
	if c, ok := s.delegate(); ok {
		return c.Scroll(ctx, direction)
	}
	return errSimTouchUnsupported
}
func (s *SimulatorLink) TypeText(ctx context.Context, text string) error {
	if c, ok := s.delegate(); ok {
		return c.TypeText(ctx, text)
	}
	return errSimTouchUnsupported
}
func (s *SimulatorLink) SetValue(ctx context.Context, nodeID, text string) error {
	if c, ok := s.delegate(); ok {
		return c.SetValue(ctx, nodeID, text)
	}
	return errSimTouchUnsupported
}
func (s *SimulatorLink) Key(ctx context.Context, key string) error {
	if c, ok := s.delegate(); ok {
		return c.Key(ctx, key)
	}
	return errSimTouchUnsupported
}
func (s *SimulatorLink) DismissKeyboard(ctx context.Context) error {
	if c, ok := s.delegate(); ok {
		return c.DismissKeyboard(ctx)
	}
	return errSimTouchUnsupported
}
func (s *SimulatorLink) Home(ctx context.Context) error {
	if c, ok := s.delegate(); ok {
		return c.Home(ctx)
	}
	return errSimTouchUnsupported
}
func (s *SimulatorLink) Recents(ctx context.Context) error {
	if c, ok := s.delegate(); ok {
		return c.Recents(ctx)
	}
	return errSimTouchUnsupported
}
func (s *SimulatorLink) Source(ctx context.Context) (*screen.MultiWindowResult, error) {
	if c, ok := s.delegate(); ok {
		return c.Source(ctx)
	}
	return nil, errSimSourceUnsupported
}
func (s *SimulatorLink) ForegroundApp(ctx context.Context) (string, error) {
	if c, ok := s.delegate(); ok {
		return c.ForegroundApp(ctx)
	}
	return "", errSimForegroundUnsupported
}

// CreateSession initializes the WDA WebDriver session (simctl backend needs
// nothing). Delegates when the runner is up; no-op otherwise.
func (s *SimulatorLink) CreateSession(ctx context.Context) error {
	if c, ok := s.delegate(); ok {
		return c.CreateSession(ctx)
	}
	return nil
}

// CloseSession closes the WDA session. No-op on the simctl-only backend.
func (s *SimulatorLink) CloseSession(ctx context.Context) {
	if c, ok := s.delegate(); ok {
		c.Close(ctx)
	}
}

// Compile-time check that SimulatorLink satisfies the shared interface.
var _ DeviceLink = (*SimulatorLink)(nil)
