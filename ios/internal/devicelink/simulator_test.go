// SimulatorLink tests run entirely against a stubbed exec seam — no real
// simctl, no macOS. The stub records every invocation so tests can assert the
// simctl subcommand shape and, critically, that Close never shuts the
// simulator down.
package devicelink

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"device-control/ios/internal/wda"
)

// stubExec replaces SimulatorLink.execCmd. fn receives the full argv AFTER the
// xcrun binary name (i.e. starting at "simctl"); every call is recorded.
type stubExec struct {
	mu    sync.Mutex
	calls [][]string
	fn    func(args []string) ([]byte, error)
}

func (s *stubExec) exec(_ context.Context, _ string, args ...string) ([]byte, error) {
	s.mu.Lock()
	s.calls = append(s.calls, append([]string(nil), args...))
	fn := s.fn
	s.mu.Unlock()
	return fn(args)
}

func (s *stubExec) recorded() [][]string {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([][]string, len(s.calls))
	copy(out, s.calls)
	return out
}

// hasCall reports whether some recorded invocation joined with spaces contains
// all the given substrings.
func (s *stubExec) hasCall(parts ...string) bool {
	for _, call := range s.recorded() {
		joined := strings.Join(call, " ")
		ok := true
		for _, p := range parts {
			if !strings.Contains(joined, p) {
				ok = false
				break
			}
		}
		if ok {
			return true
		}
	}
	return false
}

// tinyPNG encodes a w×h solid PNG so screenshot decode paths have real bytes.
func tinyPNG(t *testing.T, w, h int) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	for x := 0; x < w; x++ {
		for y := 0; y < h; y++ {
			img.Set(x, y, color.RGBA{R: 0x30, G: 0x30, B: 0x30, A: 0xff})
		}
	}
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatalf("encode png: %v", err)
	}
	return buf.Bytes()
}

// newStubLink builds a SimulatorLink whose exec is stubbed and fn handles the
// full simctl surface the link uses.
func newStubLink(t *testing.T, udid string, fn func(args []string) ([]byte, error)) (*SimulatorLink, *stubExec) {
	t.Helper()
	stub := &stubExec{fn: fn}
	l := NewSimulatorLink(udid, "/fake/xcrun", nil)
	l.execCmd = stub.exec
	return l, stub
}

func TestSimulatorStartToleratesAlreadyBooted(t *testing.T) {
	l, stub := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) {
		switch {
		case args[1] == "boot":
			// Xcode 15+ wording for booting a booted device.
			return nil, errors.New("xcrun simctl boot SIM-UDID: exit status 149: Unable to boot device in current state: Booted")
		case args[1] == "bootstatus":
			return []byte("SIM-UDID: booted\n"), nil
		}
		return nil, fmt.Errorf("unexpected call: %v", args)
	})
	if err := l.Start(context.Background()); err != nil {
		t.Fatalf("Start must tolerate an already-booted simulator: %v", err)
	}
	if !stub.hasCall("boot", "SIM-UDID") {
		t.Fatalf("boot was not invoked: %v", stub.recorded())
	}
	if !stub.hasCall("bootstatus", "SIM-UDID", "-b") {
		t.Fatalf("bootstatus -b was not invoked: %v", stub.recorded())
	}
}

func TestSimulatorStartOldWordingAlreadyBooted(t *testing.T) {
	// Older simctl phrasing ("Device already booted") must be tolerated too.
	l, _ := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) {
		if args[1] == "boot" {
			return []byte("Device already booted"), errors.New("xcrun: exit status 5")
		}
		return nil, nil
	})
	if err := l.Start(context.Background()); err != nil {
		t.Fatalf("Start must tolerate the legacy wording: %v", err)
	}
}

func TestSimulatorStartPropagatesBootFailure(t *testing.T) {
	l, _ := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) {
		if args[1] == "boot" {
			return nil, errors.New("xcrun: unable to find device SIM-UDID")
		}
		return nil, nil
	})
	err := l.Start(context.Background())
	if err == nil || !strings.Contains(err.Error(), "unable to find device") {
		t.Fatalf("a real boot failure must propagate, got: %v", err)
	}
	// A failed Start must leave the link unusable (same contract as *Link).
	if _, err := l.Screenshot(context.Background()); err == nil || !strings.Contains(err.Error(), "not started") {
		t.Fatalf("commands before a successful Start must fail, got: %v", err)
	}
}

func TestSimulatorStartRequiresUDID(t *testing.T) {
	l := NewSimulatorLink("", "", nil)
	if err := l.Start(context.Background()); err == nil || !strings.Contains(err.Error(), "UDID") {
		t.Fatalf("empty UDID must be rejected, got: %v", err)
	}
}

func TestSimulatorScreenshotReadsBackPNG(t *testing.T) {
	want := tinyPNG(t, 4, 2)
	l, stub := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) {
		switch {
		case args[1] == "boot" || args[1] == "bootstatus":
			return nil, nil
		case len(args) >= 4 && args[1] == "io" && args[2] == "SIM-UDID" && args[3] == "screenshot":
			// simctl only writes to a file; the stub mirrors that: write the
			// PNG to the path simctl was given.
			if err := os.WriteFile(args[4], want, 0o600); err != nil {
				return nil, err
			}
			return nil, nil
		}
		return nil, fmt.Errorf("unexpected call: %v", args)
	})
	if err := l.Start(context.Background()); err != nil {
		t.Fatalf("Start: %v", err)
	}
	got, err := l.Screenshot(context.Background())
	if err != nil {
		t.Fatalf("Screenshot: %v", err)
	}
	if !bytes.Equal(got, want) {
		t.Fatalf("screenshot bytes differ: got %d bytes, want %d", len(got), len(want))
	}
	if !stub.hasCall("io", "SIM-UDID", "screenshot") {
		t.Fatalf("simctl io screenshot was not invoked: %v", stub.recorded())
	}
}

func TestSimulatorScreenshotCleansTempFile(t *testing.T) {
	l, _ := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) {
		if len(args) >= 5 && args[3] == "screenshot" {
			path := args[4]
			if filepath.Ext(path) != ".png" {
				return nil, fmt.Errorf("screenshot path must be .png: %s", path)
			}
			if err := os.WriteFile(path, tinyPNG(t, 2, 2), 0o600); err != nil {
				return nil, err
			}
			return nil, nil
		}
		return nil, nil
	})
	if err := l.Start(context.Background()); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if _, err := l.Screenshot(context.Background()); err != nil {
		t.Fatalf("Screenshot: %v", err)
	}
	// The temp file the screenshot landed in must be gone (Close's "clean up
	// temp files" contract is satisfied per-call, so nothing leaks even if
	// Close is never called).
	left, err := filepath.Glob(filepath.Join(os.TempDir(), "simctl-screenshot-*.png"))
	if err != nil {
		t.Fatalf("glob temp: %v", err)
	}
	if len(left) != 0 {
		t.Fatalf("temp screenshots leaked: %v", left)
	}
}

func TestSimulatorScreenInfoFromPNG(t *testing.T) {
	l, _ := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) {
		if len(args) >= 5 && args[3] == "screenshot" {
			_ = os.WriteFile(args[4], tinyPNG(t, 1179, 2556), 0o600)
			return nil, nil
		}
		return nil, nil
	})
	if err := l.Start(context.Background()); err != nil {
		t.Fatalf("Start: %v", err)
	}
	info, scale, err := l.ScreenInfo(context.Background())
	if err != nil {
		t.Fatalf("ScreenInfo: %v", err)
	}
	if info.Width != 1179 || info.Height != 2556 {
		t.Fatalf("screen = %dx%d, want 1179x2556 (PNG dims are the physical pixels)", info.Width, info.Height)
	}
	if scale != 1 {
		t.Fatalf("scale = %d, want 1 (simulator screenshots are physical pixels)", scale)
	}
	if info.Orientation != "portrait" {
		t.Fatalf("orientation = %q, want portrait", info.Orientation)
	}
	if info.DensityDpi != 160 {
		t.Fatalf("density = %d, want 160 (160 * scale)", info.DensityDpi)
	}
}

func TestSimulatorCloseDoesNotShutdown(t *testing.T) {
	l, stub := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) { return nil, nil })
	if err := l.Start(context.Background()); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if err := l.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	for _, call := range stub.recorded() {
		if strings.Contains(strings.Join(call, " "), "shutdown") {
			t.Fatalf("Close must NOT shut the simulator down: %v", stub.recorded())
		}
	}
	// After Close the link is closed for commands, and Close is idempotent.
	if _, err := l.Screenshot(context.Background()); err == nil || !strings.Contains(err.Error(), "not started") {
		t.Fatalf("commands after Close must fail, got: %v", err)
	}
	if err := l.Close(); err != nil {
		t.Fatalf("second Close must be a no-op, got: %v", err)
	}
	// The optional Shutdown path is exercised separately below.
}

func TestSimulatorShutdownIsExplicit(t *testing.T) {
	l, stub := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) { return nil, nil })
	if err := l.Shutdown(context.Background()); err != nil {
		t.Fatalf("Shutdown: %v", err)
	}
	if !stub.hasCall("shutdown", "SIM-UDID") {
		t.Fatalf("Shutdown must call simctl shutdown: %v", stub.recorded())
	}
}

func TestSimulatorTouchAndSourceUnsupported(t *testing.T) {
	l, _ := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) { return nil, nil })
	if err := l.Start(context.Background()); err != nil {
		t.Fatalf("Start: %v", err)
	}
	ctx := context.Background()
	checks := []struct {
		name string
		call func() error
	}{
		{"Tap", func() error { return l.Tap(ctx, 1, 2, 0) }},
		{"DoubleTap", func() error { return l.DoubleTap(ctx, 1, 2) }},
		{"Swipe", func() error { return l.Swipe(ctx, 1, 2, 3, 4, 100) }},
		{"Scroll", func() error { return l.Scroll(ctx, "down") }},
		{"TypeText", func() error { return l.TypeText(ctx, "hi") }},
		{"SetValue", func() error { return l.SetValue(ctx, "n1", "hi") }},
		{"Key", func() error { return l.Key(ctx, "enter") }},
		{"DismissKeyboard", func() error { return l.DismissKeyboard(ctx) }},
		{"Home", func() error { return l.Home(ctx) }},
		{"Recents", func() error { return l.Recents(ctx) }},
	}
	for _, c := range checks {
		err := c.call()
		if !errors.Is(err, wda.ErrUnsupported) {
			t.Fatalf("%s must return wda.ErrUnsupported, got: %v", c.name, err)
		}
		if !strings.Contains(err.Error(), "WDA runner") {
			t.Fatalf("%s error must explain the placeholder: %v", c.name, err)
		}
	}
	if _, err := l.Source(ctx); !errors.Is(err, wda.ErrUnsupported) {
		t.Fatalf("Source must return wda.ErrUnsupported, got: %v", err)
	}
	if _, err := l.ForegroundApp(ctx); !errors.Is(err, wda.ErrUnsupported) {
		t.Fatalf("ForegroundApp must return wda.ErrUnsupported (not an empty foreground), got: %v", err)
	}
}

func TestSimulatorLaunchOpenURLTerminate(t *testing.T) {
	l, stub := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) {
		if len(args) > 2 && args[1] == "launch" {
			return []byte("com.example.app: 4242\n"), nil
		}
		return nil, nil
	})
	if err := l.Start(context.Background()); err != nil {
		t.Fatalf("Start: %v", err)
	}
	ctx := context.Background()
	if err := l.LaunchApp(ctx, "com.example.app"); err != nil {
		t.Fatalf("LaunchApp: %v", err)
	}
	if !stub.hasCall("launch", "SIM-UDID", "com.example.app") {
		t.Fatalf("simctl launch not invoked: %v", stub.recorded())
	}
	if err := l.TerminateApp(ctx, "com.example.app"); err != nil {
		t.Fatalf("TerminateApp: %v", err)
	}
	if !stub.hasCall("terminate", "SIM-UDID", "com.example.app") {
		t.Fatalf("simctl terminate not invoked: %v", stub.recorded())
	}
	if err := l.OpenURL(ctx, "https://example.com"); err != nil {
		t.Fatalf("OpenURL: %v", err)
	}
	if !stub.hasCall("openurl", "SIM-UDID", "https://example.com") {
		t.Fatalf("simctl openurl not invoked: %v", stub.recorded())
	}
	if err := l.InstallApp(ctx, "/tmp/App.app"); err != nil {
		t.Fatalf("InstallApp: %v", err)
	}
	if !stub.hasCall("install", "SIM-UDID", "/tmp/App.app") {
		t.Fatalf("simctl install not invoked: %v", stub.recorded())
	}
	if err := l.UninstallApp(ctx, "com.example.app"); err != nil {
		t.Fatalf("UninstallApp: %v", err)
	}
	if !stub.hasCall("uninstall", "SIM-UDID", "com.example.app") {
		t.Fatalf("simctl uninstall not invoked: %v", stub.recorded())
	}
}

func TestSimulatorListAppsParsesPlist(t *testing.T) {
	// simctl listapps prints an OpenStep-format plist keyed by bundle id.
	const listapps = `{
    "com.apple.mobilesafari" =     {
        ApplicationType = System;
        CFBundleDisplayName = Safari;
        CFBundleIdentifier = "com.apple.mobilesafari";
    };
    "com.example.demo" =     {
        ApplicationType = User;
        CFBundleIdentifier = "com.example.demo";
        CFBundleName = Demo;
    };
}`
	l, _ := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) {
		if args[1] == "listapps" {
			return []byte(listapps), nil
		}
		return nil, nil
	})
	if err := l.Start(context.Background()); err != nil {
		t.Fatalf("Start: %v", err)
	}
	userApps, err := l.ListApps(context.Background(), false)
	if err != nil {
		t.Fatalf("ListApps: %v", err)
	}
	if len(userApps) != 1 || userApps[0].BundleID != "com.example.demo" || userApps[0].Name != "Demo" {
		t.Fatalf("user apps = %+v, want only com.example.demo/Demo", userApps)
	}
	all, err := l.ListApps(context.Background(), true)
	if err != nil {
		t.Fatalf("ListApps(includeSystem): %v", err)
	}
	if len(all) != 2 {
		t.Fatalf("all apps = %+v, want 2", all)
	}
}

func TestSimulatorHostPortIsZero(t *testing.T) {
	l, _ := newStubLink(t, "SIM-UDID", func(args []string) ([]byte, error) { return nil, nil })
	if err := l.Start(context.Background()); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if got := l.HostPort(); got != 0 {
		t.Fatalf("HostPort = %d, want 0 (no forwarded endpoint on a simulator)", got)
	}
}

func TestNewLinkRoutesSimulatorTransport(t *testing.T) {
	got := NewLink(Options{UDID: "SIM-UDID", Transport: "simulator"})
	if _, ok := got.(*SimulatorLink); !ok {
		t.Fatalf("Transport=simulator must yield *SimulatorLink, got %T", got)
	}
	got = NewLink(Options{UDID: "real", Transport: "usb"})
	if _, ok := got.(*Link); !ok {
		t.Fatalf("Transport=usb must keep the real-device *Link, got %T", got)
	}
	got = NewLink(Options{UDID: "real"})
	if _, ok := got.(*Link); !ok {
		t.Fatalf("empty Transport must keep the real-device *Link, got %T", got)
	}
}
