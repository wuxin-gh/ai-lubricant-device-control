package devicecontrol

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"log/slog"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// RunDeviceWithRetry 的重试原本完全静默：启动失败循环重试，日志里零错误，
// 设备呈现「初始化完成但永不就绪」且无任何报错。Logger 字段把每次重试记成
// WARN。测试用 runDeviceOnce 注入假启动函数，不打真设备。

func restoreRunDeviceOnce(t *testing.T, fn func(context.Context, RunConfig) error) {
	t.Helper()
	orig := runDeviceOnce
	runDeviceOnce = fn
	t.Cleanup(func() { runDeviceOnce = orig })
}

func TestRunDeviceWithRetryLogsEachFailedAttempt(t *testing.T) {
	var calls int32
	failTimes := 3
	restoreRunDeviceOnce(t, func(ctx context.Context, _ RunConfig) error {
		n := atomic.AddInt32(&calls, 1)
		if int(n) <= failTimes {
			return fmt.Errorf("%w: dead rsp tunnel", ErrStartFailed)
		}
		return nil // device "appeared"
	})

	var buf bytes.Buffer
	cfg := RunConfig{
		Device: Options{UDID: "00008120-001A11D13662601E"},
		Logger: slog.New(slog.NewTextHandler(&buf, nil)),
	}
	if err := RunDeviceWithRetry(context.Background(), cfg); err != nil {
		t.Fatalf("retry loop must exit cleanly once start succeeds: %v", err)
	}
	if got := atomic.LoadInt32(&calls); got != int32(failTimes+1) {
		t.Fatalf("start attempts = %d, want %d", got, failTimes+1)
	}

	out := buf.String()
	warns := strings.Count(out, "device start failed; retrying")
	if warns != failTimes {
		t.Fatalf("warn lines = %d, want %d (was: %s)", warns, failTimes, out)
	}
	for i := 1; i <= failTimes; i++ {
		want := fmt.Sprintf("attempt=%d", i)
		if !strings.Contains(out, want) {
			t.Fatalf("missing %q in warn lines: %s", want, out)
		}
	}
	if !strings.Contains(out, "udid=00008120-001A11D13662601E") {
		t.Fatalf("warn lines must carry the udid: %s", out)
	}
}

func TestRunDeviceWithRetryTerminalErrorNoWarn(t *testing.T) {
	var calls int32
	restoreRunDeviceOnce(t, func(context.Context, RunConfig) error {
		atomic.AddInt32(&calls, 1)
		return ErrNotPaired // terminal: never retried
	})

	var buf bytes.Buffer
	cfg := RunConfig{
		Device: Options{UDID: "u1"},
		Logger: slog.New(slog.NewTextHandler(&buf, nil)),
	}
	if err := RunDeviceWithRetry(context.Background(), cfg); !errors.Is(err, ErrNotPaired) {
		t.Fatalf("err = %v, want ErrNotPaired", err)
	}
	if got := atomic.LoadInt32(&calls); got != 1 {
		t.Fatalf("terminal error must not retry: calls = %d", got)
	}
	if buf.Len() != 0 {
		t.Fatalf("terminal errors are not logged as retry warnings: %s", buf.String())
	}
}

func TestRunDeviceWithRetryNilLoggerIsSafe(t *testing.T) {
	var calls int32
	restoreRunDeviceOnce(t, func(context.Context, RunConfig) error {
		atomic.AddInt32(&calls, 1)
		if atomic.LoadInt32(&calls) < 2 {
			return fmt.Errorf("%w: transient", ErrStartFailed)
		}
		return nil
	})
	// 不传 Logger：重试照样跑，只是不记日志（与旧行为一致的后门）。
	if err := RunDeviceWithRetry(context.Background(), RunConfig{Device: Options{UDID: "u1"}}); err != nil {
		t.Fatalf("nil logger must not break the loop: %v", err)
	}
}

func TestRunDeviceWithRetryHonoursCancellation(t *testing.T) {
	restoreRunDeviceOnce(t, func(context.Context, RunConfig) error {
		return fmt.Errorf("%w: still broken", ErrStartFailed)
	})
	ctx, cancel := context.WithCancel(context.Background())
	go func() {
		time.Sleep(50 * time.Millisecond) // 让第一/二次重试先发生
		cancel()
	}()
	err := RunDeviceWithRetry(ctx, RunConfig{Device: Options{UDID: "u1"}})
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("err = %v, want context.Canceled", err)
	}
}
