# Device Control Protocol — v0 (final)

Status: **final for v0**. Resolves all open questions from the M0 draft (see
§15 for the decision log). Framing decisions inherited from [PLAN.md §3](../PLAN.md).

`protocol_version` for this document is **0**.

## 1. Scope and conventions

This document defines the wire protocol between a **device** (the phone running
the control app) and a **server** (self-hosted, operated by the device owner).
It does not define the server's northbound API to control clients — that is
implementation-defined.

- "MUST/SHOULD/MAY" are used in the RFC 2119 sense.
- All byte sizes are decimal (`KiB`/`MiB` are binary).
- All timestamps are RFC 3339 with a timezone offset, e.g. `2026-08-23T12:00:00Z`.
- All coordinates are **integer physical pixels**, origin top-left, in the
  screen's **current** orientation. There is no scaling and no dp anywhere in
  this protocol.
- Field names are `snake_case`. Message `type` values are `kebab-case`.

## 2. Transport and framing

- WebSocket (RFC 6455) over TLS. Plain `ws://` is permitted only for
  loopback/LAN development; a server SHOULD refuse non-TLS otherwise.
- One long-lived connection per device. The **device is always the dialer**.
- Payloads are WebSocket **text** frames, each carrying exactly one JSON object.
  Newlines inside the JSON are allowed but not meaningful; no framing delimiter
  is used beyond the WebSocket frame itself.
- Maximum frame size: **4 MiB**. Either side MAY close with `4002` on overflow.
  Compression (`permessage-deflate`) SHOULD be negotiated when available; it
  materially helps the UI-tree payloads in §8.
- The server endpoint path is implementation-defined and user-configured. The
  device app MUST NOT ship a default server address (PLAN.md §1).

## 3. Envelope

Every message is a JSON object with a `type` field. **Unknown `type` values MUST
be ignored** (not an error) — this is the forward-compatibility hinge. Unknown
*fields* within a known type MUST likewise be ignored.

### 3.1 Device → Server

```jsonc
// register — MUST be the first frame after WS open, exactly once per connection
{ "type": "register",
  "protocol_version": 0,
  "device_id": "dev_7f3a…",
  "auth": { "scheme": "token", "token": "…" },   // §11
  "capabilities": ["get_screen_state", "tap", "type_text", "swipe"],
  "device_info": {                               // informational, all optional
    "platform": "android",
    "os_version": "14",
    "model": "Pixel 7",
    "app_version": "0.1.0",
    "screen": { "w": 1080, "h": 2400, "density": 420 }
  }
}
```

```jsonc
// heartbeat — keepalive; see §10
{ "type": "heartbeat", "device_id": "dev_7f3a…", "seq": 42 }

// call-response — reply to exactly one server `call`, correlated by request_id
{ "type": "call-response",
  "request_id": "req_01J…",
  "ok": true,
  "data": { }                  // REQUIRED when ok=true (may be {})
}
{ "type": "call-response",
  "request_id": "req_01J…",
  "ok": false,
  "error": {                   // REQUIRED when ok=false — structured, see §12
    "code": "unsupported",
    "message": "cmd not in declared capabilities",
    "retryable": false,
    "details": { }             // optional, code-specific
  }
}

// event — unsolicited device→server push. v0 defines exactly two kinds (§9).
{ "type": "event", "kind": "control-revoked", "data": { "reason": "…" } }
```

### 3.2 Server → Device

```jsonc
// registered — ack of register; negotiated parameters live here
{ "type": "registered",
  "protocol_version": 0,
  "device_id": "dev_7f3a…",
  "server_time": "2026-08-23T12:00:00Z",
  "session_id": "ses_01J…",              // per-connection, for log correlation
  "heartbeat_interval_s": 15,            // device SHOULD adopt this
  "heartbeat_timeout_s": 60,
  "accepted_capabilities": ["get_screen_state", "tap", "type_text", "swipe"]
}

// call — server asks the device to execute one command
{ "type": "call",
  "request_id": "req_01J…",
  "cmd": "tap",
  "args": { "x": 540, "y": 1200 },
  "timeout_ms": 15000                    // optional; device default 15000
}

// call-cancel — best-effort cancellation of an in-flight call
{ "type": "call-cancel", "request_id": "req_01J…" }
```

### 3.3 Identifiers

- `device_id` — server-assigned at pairing, opaque, stable for the device's
  lifetime. Recommended shape `dev_` + 22 chars base62. Max 64 bytes.
- `request_id` — server-generated, unique **per connection** (uniqueness across
  reconnects is not required, since §7 discards in-flight state on reconnect).
  Max 64 bytes.
- `session_id` — server-generated per accepted connection.

## 4. Connection lifecycle

```
device dials  ──▶  WS open
              ──▶  register
              ◀──  registered            (or close with 4xxx, §13)
              ◀──▶ call / call-response / heartbeat / event …
```

1. The device MUST send `register` as the first frame, within **10 s** of WS
   open. A server that does not receive it in time closes with `4008`.
2. The server MUST reply `registered` before sending any `call`. A device that
   receives a `call` before `registered` MUST ignore it.
3. The server MUST NOT accept a second `register` on the same connection; it
   closes with `4007`.
4. If the same `device_id` registers on a new connection, the server MUST close
   the older connection with `4009` (`replaced`) — last writer wins. This is the
   normal outcome of a device reconnecting after a half-open network drop.
5. Either side may close cleanly at any time (WS `1000`/`1001`).

## 5. Request/response semantics

- Every `call` gets **exactly one** `call-response` with the same `request_id`,
  unless the connection drops first.
- The device MAY execute calls concurrently, but **MUST serialize commands that
  mutate UI state** (everything except `get_screen_state` and `list_apps`) in
  the order received. Interleaving two taps is a correctness hazard, not an
  optimization.
- In-flight limit: the server MUST NOT have more than **8** outstanding calls
  per device. A device receiving a 9th replies `error.code = "overloaded"`.
- `timeout_ms` is the device-side budget for producing a response. On expiry the
  device MUST reply with `error.code = "timeout"` rather than staying silent.
  Cap: the device MAY clamp `timeout_ms` to **60000**.
- The server SHOULD apply its own timeout of `timeout_ms` + 5 s, after which it
  abandons the `request_id` and MUST ignore a late `call-response` for it.
- `call-cancel` is advisory: the device SHOULD abandon the work and MUST still
  send a `call-response` — either the real result (if it already finished) or
  `error.code = "cancelled"`.

## 6. Idempotency

Input commands are **not** idempotent — a replayed `tap` taps twice. Therefore:

- The device MUST NOT re-execute a `call` whose `request_id` it has already
  seen on the current connection; it re-sends the cached response if it has one,
  otherwise replies `error.code = "duplicate_request"`.
- The server MUST NOT retry a `call` across a reconnect. After a reconnect the
  correct recovery is `get_screen_state`, then decide. This is the reason §7
  drops in-flight state instead of trying to resume it.

## 7. Liveness, reconnect, and reaping

- The device sends `heartbeat` every `heartbeat_interval_s` (default **15 s**),
  with a monotonically increasing `seq` per connection. Heartbeats are not
  acked; they exist so the server can reap.
- The server reaps a connection with no frame of any kind received within
  `heartbeat_timeout_s` (default **60 s**), closing with `4010` (`stale`).
  Any received frame (not only `heartbeat`) resets the timer.
- On any disconnect the device reconnects with **exponential backoff with full
  jitter**: `delay = random(0, min(cap, base * 2^attempt))`, `base = 1 s`,
  `cap = 30 s`. The attempt counter resets to 0 after a connection that stayed
  up longer than `cap`.
- On reconnect **all in-flight state is discarded** on both sides: the device
  abandons any running calls without sending responses; the server abandons all
  outstanding `request_id`s. Recovery is a fresh `get_screen_state` (§6).

## 8. Command vocabulary

The server MUST NOT send a `cmd` absent from the device's declared
`capabilities`; if it does, the device replies `error.code = "unsupported"`.
All coordinates are integer physical pixels in current orientation (§1).

The table is the 16-command v0 closed loop plus the two non-privileged
extensions of §8.8. **Both sides and the server must move together**: the
vocabulary is duplicated in `android/.../protocol/Capabilities.kt`
(`Capabilities.ALL`), `ios/internal/caps/caps.go` (`All`), the Python server's
`mcp_builtin/device_control/protocol.py` (`COMMANDS`), and the web console's
`user-frontend/src/api/builtinToolsClient.ts` (`DEVICE_COMMANDS`). Adding a
command means touching all five plus this table — a partial change surfaces as
either an undeclared command the server refuses to route, or a routed command
the device answers `unsupported`.

### 8.0 Honesty contract (normative)

A device MUST NOT reply `ok=true` unless the action actually took effect or is
genuinely fire-and-forget with no observable completion. This rule exists
because every one of these is a real bug found in this codebase's implementations,
each invisible to mocked tests (`startActivity` does not throw when the OS drops
it; a WDA route returns HTTP 200 with an error in the body; a `Result`/`Boolean`
return value that the caller ignores reads as success):

1. **Verify what is observable.** For `open_app`/`open_url`, the device MUST
   confirm the target reached the foreground when it can observe the foreground
   (`get_foreground_app`'s source), and reply `device_error` when it cannot. When
   the backend genuinely cannot observe the result, best-effort `ok` is permitted
   but the command MUST NOT be advertised as verified.
2. **Consume the return value.** Accessibility `performAction`, gesture dispatch,
   `InputConnection.commitText`/`sendKeyEvent`, and WDA/go-ios calls all return a
   failure signal; a handler that discards it is non-conforming. (`commitText`'s
   Boolean means "the input connection was there", never "the field accepted the
   text" — say so in the error, do not upgrade it to success.)
3. **Do not launder error classes.** A capability the platform cannot provide is
   `unsupported` (terminal), a stale id is `stale_node`, a genuinely absent target
   is `not_found`; mapping all three onto `device_error` (or onto `not_found`)
   hides whether a retry could help. The `message` for a non-`device_error` code
   MUST survive to the wire — scrubbing it destroys the actionable reason.
4. **Approximations must be declared.** A synthesized gesture standing in for a
   real system action (e.g. an app-switcher swipe where the platform has no such
   API) MUST be documented in the implementation and MUST NOT be reported as a
   verified success; if it cannot be made reliable, prefer not declaring it.
5. **Capabilities are runtime state, not a constant.** A command's availability can
   depend on the connected backend, OS level, and live service state (e.g. the
   accessibility IME being bound). Devices SHOULD emit
   `capabilities-changed` (§9) when availability changes rather than continuing to
   advertise a command that now only fails.

| cmd | args | data (on ok) | notes |
|---|---|---|---|
| `get_screen_state` | `{ include_screenshot?: bool, max_nodes?: int, cursor?: string }` | `{ screen, tree, screenshot?, next_cursor? }` | see §8.1–§8.3, §8.7 |
| `tap` | `{ x, y }` \| `{ node_id }` | `{}` | node_id: a11y action preferred (§8.4) |
| `long_press` | `{ x, y, duration_ms? }` \| `{ node_id }` | `{}` | default 500 ms |
| `double_tap` | `{ x, y }` \| `{ node_id }` | `{}` | |
| `swipe` | `{ x1, y1, x2, y2, duration_ms? }` | `{}` | default 300 ms |
| `scroll` | `{ direction, node_id? }` | `{}` | direction ∈ up/down/left/right; scrolls focused/target scrollable |
| `scroll_to_node` | `{ node_id }` | `{}` | bring `off` node on-screen; §8.5 |
| `type_text` | `{ text }` | `{}` | into currently focused editable |
| `set_text` | `{ node_id, text }` | `{}` | a11y `ACTION_SET_TEXT` on the node (replaces content) |
| `press_key` | `{ key }` | `{}` | key ∈ §8.6 enumeration |
| `dismiss_keyboard` | `{}` | `{}` | no-op if hidden → still `ok` |
| `press_back` | `{}` | `{}` | |
| `press_home` | `{}` | `{}` | |
| `press_recents` | `{}` | `{}` | |
| `open_app` | `{ package }` | `{}` | |
| `list_apps` | `{ include_system?: bool }` | `{ apps: [{ package, name }] }` | default excludes system apps |
| `get_foreground_app` | `{}` | `{ package, activity? }` | non-privileged extension; reads the foreground window state |
| `open_url` | `{ url, allow_unsafe_schemes?: bool }` | `{}` | non-privileged extension; default accepts only http/https |

`press_back`/`press_home`/`press_recents` are distinct commands (not `press_key`
values) so they can be capability-gated independently on read-only platforms.

### 8.1 `screen` object

```jsonc
"screen": { "w": 1080, "h": 2400, "density": 420, "orientation": "portrait" }
```
`orientation` ∈ `portrait` | `landscape`. `w`/`h` reflect current orientation.
`density` is the Android **densityDpi** integer (e.g. 420 for ~2.625x), matching
ARC-MCP `ScreenInfo.densityDpi` — not a float scale factor.

### 8.2 UI tree — `tree` (compact TSV)

`tree` is a single string carrying the accessibility tree in a compact,
token-frugal form. The format **aligns with ARC-MCP's `CompactTreeFormatter`**
(PLAN.md §2 reuse source), so the v0 device implementation can emit it with
little adaptation. Structure:

```
note:structural-only nodes are omitted from the tree
note:certain elements are custom and will not be properly reported, ...
note:flags: on=onscreen off=offscreen clk=clickable lclk=longClickable foc=focusable scr=scrollable edt=editable ena=enabled
note:offscreen items require scroll_to_node before interaction
screen:<w>x<h> density:<dpi> orientation:<orientation>
node_id	class	text	desc	res_id	bounds	flags
<one TSV row per kept node, pre-order>
hierarchy:
<node_id per line, indented 2 spaces per kept-depth>
```

**Node filtering (kept vs omitted):** a node is **kept** (emitted as a row) iff
any of: non-empty `text`, non-empty `desc`, non-empty `res_id`, `clickable`,
`longClickable`, `scrollable`, `editable`. Structural-only containers are
omitted from the TSV rows but their children are still walked; the separate
`hierarchy:` block encodes nesting by indentation. This is exactly ARC-MCP's
filter — it keeps the wire small and the meaningful nodes addressable.

**TSV header (fixed, ordered):**

```
node_id	class	text	desc	res_id	bounds	flags
```

| column | meaning |
|---|---|
| `node_id` | **string**, opaque node id. v0 recommends ARC-MCP's scheme: `node_` + hex of a hash over `resourceId\|className\|bounds\|depth\|index\|parentId`, which is **stable across re-parses while the UI is unchanged** (lets a caller correlate nodes across snapshots). Implementations MAY use any opaque string ≤ 64 chars; clients MUST treat it as opaque. |
| `class` | simple class name (last `.`-segment of the widget class), e.g. `Button`, `EditText`. `-` if unknown. |
| `text` | visible text, sanitized (TAB/newline → space, trimmed), `-` if empty. Truncated to **100 chars** + `...truncated`. Exception: a merged WebView node (whose text is collapsed from many DOM nodes and exists only in this output) is never truncated, since the content is otherwise unrecoverable. |
| `desc` | content-description / a11y label, same sanitization as `text`, `-` if empty. |
| `res_id` | resource-id entry name (segment after `/`), `-` if none. |
| `bounds` | `left,top,right,bottom` in physical pixels. |
| `flags` | comma-joined, **first token always `on`/`off`** (onscreen/offscreen), then any of `clk,lclk,foc,scr,edt,ena` when true. `-` is never used for flags (at minimum `on` or `off` appears). |

**Null/empty convention:** empty string fields are rendered as `-` (a single
dash), **not** as an empty field. This matches ARC-MCP and avoids ambiguous
adjacent tabs. TAB/newline/backslash inside a value are replaced with space
(ARC-MCP sanitization) — values are never quoted and never contain a literal
TAB, so columns split cleanly on `\t`.

**`hierarchy:` block:** after the TSV rows, a line `hierarchy:` then one line
per kept node containing only its `node_id`, indented by 2 spaces per
kept-depth. This is the structural companion to the flat TSV; clients that
only need to act on nodes can ignore it.

**Multi-window:** the device MAY emit one `--- window:N type:T pkg:P title:T
[activity:A] layer:L focused:B ---` header line before each window's TSV
section (ARC-MCP `formatMultiWindow`). v0 does not require multi-window; a
single-window device emits one section with no window header. If multi-window
is unavailable the device MAY emit a leading
`note:DEGRADED — multi-window unavailable, only active window reported`.

**`max_nodes` cap (default 1500):** caps the number of kept-node TSV rows
across all windows. If truncated, the device appends a final line

```
note:truncated at <n> of <total> nodes — narrow the query or use a cursor
```

after the last TSV row (before `hierarchy:`), so the caller knows the tree is
incomplete. A `note:` line is used rather than a fake TSV row because `node_id`
is an opaque string (§8.2) with no reserved sentinel value, and because `note:`
is already the format's out-of-band channel — a parser splitting rows on `\t`
sees a single-field line and skips it. The `hierarchy:` block is truncated to
the same set of nodes.

Example (single window):
```
note:structural-only nodes are omitted from the tree
note:certain elements are custom and will not be properly reported, ...
note:flags: on=onscreen off=offscreen clk=clickable lclk=longClickable foc=focusable scr=scrollable edt=editable ena=enabled
note:offscreen items require scroll_to_node before interaction
screen:1080x2400 density:420 orientation:portrait
node_id	class	text	desc	res_id	bounds	flags
node_b2e4	TextView	Settings	-	title	48,120,400,180	on,ena
node_9c01	EditText	-	Search	search_box	48,220,832,320	on,foc,edt,ena
node_3a7f	Button	Save	-	save_btn	864,220,1032,320	on,clk,ena
hierarchy:
node_b2e4
node_9c01
node_3a7f
```

Here the root container was structural-only and therefore omitted from the rows;
its three kept children all sit at kept-depth 0, so the `hierarchy:` block is
flat. Note that the TSV rows and the `hierarchy:` lines are in the **same
pre-order** — a conforming emitter walks the tree once and appends to both.

> **M1 reconciliation note:** the column set, flags, `-` null convention,
> 100-char truncation, `hierarchy:` block, and `note:` lines above are taken
> verbatim from ARC-MCP `CompactTreeFormatter` so the reused code emits this
> format directly. The only v0 deltas are the `max_nodes` cap + `note:truncated`
> line (ARC-MCP uses cursor pagination instead — see §8.7) and the
> recommendation that `node_id` be the ARC-MCP hash scheme.

### 8.3 Screenshot — `screenshot`

Present only when `include_screenshot=true`. Object:
```jsonc
"screenshot": { "format": "jpeg", "w": 1080, "h": 2400, "b64": "…" }
```
- Format **JPEG**, quality default **80** (matching ARC-MCP `ScreenCaptureProvider.DEFAULT_QUALITY`).
- **Longest side ≤ 700 px** (ARC-MCP `SCREENSHOT_MAX_SIZE = 700`). The device downscales before encoding; `w`/`h` reported are the emitted dimensions which may differ from `screen`.
- Base64 (standard, padded). Hard cap **1.5 MiB** encoded; if exceeded the device lowers quality/scale to fit rather than failing.
- **Annotation**: On-device MAY draw red dashed bounding boxes (stroke 2dp scaled) and pill-shaped semi-transparent red labels with white bold text showing the node's `node_id` with prefix stripped, but **this is not a protocol field** — annotations are a client-side rendering concern, invisible to the wire. (Resolves the "annotation format" question by ARC-MCP's own practice: annotation is drawn post-hoc on the client, not embedded.)
- On-device privacy redaction (PLAN.md §2 `privacy/*`) MAY blur regions before encoding; redaction happens before the bytes leave the device.

### 8.4 `node_id` targeting

Several commands accept `node_id` instead of coordinates. `node_id` is the
**string** id from the most recent `get_screen_state` tree on this connection.
IDs are **stable across re-parses while the UI is unchanged** (ARC-MCP hashes
`resourceId|className|bounds|depth|index|parentId`), so a caller may reuse ids
from a prior snapshot if nothing mutated; after any mutation, re-fetch.

The device resolves `node_id` via its internal node cache (ARC-MCP
`AccessibilityNodeCache`) and **MAY prefer an accessibility action over a
coordinate gesture** — i.e. on `tap {node_id}` it is permitted (and
recommended, matching ARC-MCP `ActionExecutorImpl.clickNode`) to call
`AccessibilityNodeInfo.performAction(ACTION_CLICK)` on the resolved node rather
than synthesizing a gesture at the bounds center. The two are observably
different in edge cases (WebView, custom views); v0 treats both as conforming
and does not wire a separate `click_node` vs `tap_node` command. If a caller
needs a *physical* tap specifically, it should use coordinate args.

If `node_id` cannot be resolved (stale, scrolled off and reaped, different
window), the device replies `error.code = "stale_node"`; the caller re-reads
and retries. Exactly one of a coordinate pair or `node_id` MUST be present for
targeting commands.

### 8.5 `scroll_to_node` and offscreen nodes

Nodes with the `off` flag (offscreen) cannot be acted on directly. v0 adopts
ARC-MCP's recovery: a `scroll_to_node` command scrolls the nearest scrollable
ancestor of the target into view.

| cmd | args | data | notes |
|---|---|---|---|
| `scroll_to_node` | `{ node_id }` | `{}` | scrolls target's nearest scrollable ancestor; ARC-MCP defaults: max **5** attempts, **300 ms** settle between attempts |

After `scroll_to_node`, the target should appear `on` in the next
`get_screen_state`; if still `off`, it is not scrollable into view and the
caller must give up or navigate. `scroll_to_node` on a node already on-screen
is a no-op returning `ok`.

### 8.6 `press_key` enumeration (v0)

`enter`, `tab`, `delete`, `backspace`, `escape`, `space`,
`dpad_up`, `dpad_down`, `dpad_left`, `dpad_right`, `dpad_center`.
Volume/power keys are intentionally excluded from v0.

### 8.7 Pagination (optional, ARC-MCP-aligned)

For very large trees, the device MAY support cursor pagination instead of the
`max_nodes` truncation in §8.2. If the device supports it, `get_screen_state`
accepts an optional `cursor` string and returns `next_cursor` in `data` when
more pages remain. The cursor format is `<snapshot_id>.<page>` where
`snapshot_id` is a base-36 timestamp and pages are **200** kept nodes each
(ARC-MCP `PAGE_SIZE = 200`, `CURSOR_RADIX = 36`). v0 does not require either
`max_nodes` truncation or cursor pagination to be implemented — but a device
MUST implement one of them so callers never receive an unbounded tree.

### 8.8 Non-privileged extensions

Two commands extend the 16-command v0 closed loop. They are **non-privileged** —
implementable by a normal sideloaded app (Android, via the accessibility service)
and a host driver over WDA (iOS) — and they close real gaps against the
mobile-next/mobile-mcp reference vocabulary without importing adb/shell/root
powers. A device that cannot honor one of them honestly MUST NOT declare it (§8
over-declaration rule); see Appendix A.

| cmd | args | data (on ok) | notes |
|---|---|---|---|
| `get_foreground_app` | `{}` | `{ package, activity? }` | The app currently holding the foreground window. Android reads the volatile `currentPackageName` maintained by `TYPE_WINDOW_STATE_CHANGED`; iOS reads WDA `/wda/activeAppInfo` (or DeviceKit `device.apps.foreground`). **`package` must never be empty in an ok response** — a backend that cannot observe the foreground returns `not_ready` or `unsupported`, not `{package:""}`, so an empty value can never masquerade as "no app is foregrounded". `activity` is the foreground activity/class when the backend exposes it (Android yes, iOS best-effort). |
| `open_url` | `{ url, allow_unsafe_schemes?: bool }` | `{}` | Opens `url` in the device's default handler. **Scheme policy: only `http`/`https` unless `allow_unsafe_schemes=true`** — custom schemes (`intent://`, `mailto:`, app-specific schemes) can trigger privileged actions in other apps, so the gate sits in front of the backend call, mirroring the reference tool's default-deny. No registered handler → `not_found` (the target does not exist), not `device_error`. |

`get_foreground_app` is added to the **read-only** set (§5): it touches no UI
state, so it may run concurrently with other calls rather than taking the
device's serial mutation lock. `open_url` is a **mutating** command — it brings
another app forward — and MUST take that lock and obey the same background-start
(BAL) constraints as `open_app` (§8 `open_app` note, Appendix A).

### 8.9 App install/uninstall extensions (platform split)

Two commands extend the vocabulary with app lifecycle management. The
implementation is a PLATFORM SPLIT, not a shared channel:

- **Android — on-device app**: `install_apk` runs entirely in the app.
  Two paths, selected by `route`: the self-connect adb channel (the app pairs
  ONCE with its own device's wireless debugging, Android 11+, and runs
  `adb install -r` — the shell uid carries `INSTALL_PACKAGES`, so most ROMs show
  no confirmation; MIUI/HyperOS still show a security-center prompt, which the
  on-device accessibility confirmer handles), or the system installer
  (FileProvider + ACTION_VIEW; the user — or the on-device accessibility
  confirmer when `confirm=true` — clicks "Install"). `route=auto` (default) tries
  adb first and falls back to the installer on adb failure. `install_status` is
  the job query.
- **iOS — host node job**: install/uninstall do NOT run in any on-device app.
  The server dispatches an app job to the iPhone's **host node** over the
  NodeConnect control plane (`NodeIosAppJob`, proto): download IPA (sha256
  pinned) → optionally re-sign through the same signing pipeline WDA jobs use
  (App Store Connect or supplied p12; `PRESIGNED` installs as-is) → install
  over zipconduit. Uninstall is `installationproxy.Uninstall` by bundle id.
  Progress/result ride the shared `NodeIosJobEvent`/`NodeIosJobResult` frames
  keyed by `job_id`. Only hosts advertising the `ios_app_job` capability label
  receive the frame (older nodes never see it, so nothing to retract).

The commands below are the ANDROID (on-device) surface. iOS install/uninstall
is node-side and never traverses the device-control WebSocket — a call routed
to an iOS device answers `unsupported`, and the caller must address the
platform through its node instead.

**Declaration rule (Android)**: a device declares `shell`/`set_device_setting`/
`grant_permission`/`push_file` ONLY while its adb channel is
ready (paired and connected). `install_apk`/`install_status`/`uninstall_app` are
exceptions — they are declared whenever the build implements them, because
`install_apk` has a working degradation path and `uninstall_app` runs on-device
(ACTION_DELETE), neither needing adb. A device whose channel drops
mid-connection SHOULD emit `capabilities-changed` to retract the adb-only
commands.

| cmd | args | data (on ok) | notes |
|---|---|---|---|
| `install_apk` | `{ apk_url, sha256?, route?: "auto"\|"adb"\|"installer", confirm?: bool, fallback?, job_id? }` | `{ job_id, route: "adb"\|"installer", stage?, confirm?, user_confirmation_required?, message? }` | **Async, Android.** The ack is immediate; download/verify/install proceed in the background with `install_progress` events carrying the same `job_id` (`job_id` is server-generated when present — the device generates one when absent, e.g. a web-console direct call). `route` selects the path: `adb` = silent `adb install -r` only (failure → job fails, no fallback); `installer` = system installer only; `auto` (default) = adb when the channel is ready, falling back to the installer on adb failure. The ack's `route` is the device's *initial* plan; if adb fails under `auto`, a later `install_progress.route` flips to `installer`. `fallback` is accepted and ignored (legacy clients; routing is now internal). `confirm` (default true) arms the device-side accessibility confirmer for the installer path; it only clicks "Install"/"Done", never "Open". sha256 mismatch aborts before any install. iOS equivalent: server-side `NodeIosAppJob` (above), not this command. |
| `install_status` | `{ job_id }` | `{ job_id, stage, progress, route, confirm?, package?, evidence?, reason?, error?, user_confirmation_required? }` | **Android.** The device is the source of truth for job state; the server may also mirror `install_progress` events, but queries go to the device. `stage` ∈ started/downloading/verifying/installing/awaiting_confirm/succeeded/failed. `succeeded` requires evidence: adb `Success`/exit 0, or the expected package's `PACKAGE_ADDED`/`PACKAGE_REPLACED`, or the installer success page's "Done" — stages `installing`/`awaiting_confirm` MUST NOT be reported as `succeeded` (honesty contract §8.0). On failure, `reason` ∈ needs_user_action / blocked_by_policy / installer_not_found / timeout / adb_failed / superseded. iOS job progress is mirrored by the HOST in the node inventory (`wda_progress`-style fields on the device row) and via `NodeIosJobEvent`, so there is no per-device query. |
| `shell` | `{ command }` | `{ exit_code, output }` | **Whitelist, Android adb-only.** The first word of `command` must be one of `pm`, `settings`, `input`, `wm`, `svc`, `dumpsys`. Anything else → `permission_denied`. The server's MCP schema documents the whitelist; the device MUST re-check it (defense in depth against non-MCP callers). |
| `set_device_setting` | `{ key, value }` | `{ applied: true }` | **Android adb-only.** Semantic wrapper over `settings put`. Known keys: `screen_off_timeout` (ms), `stay_on_while_plugged_in` (0/1), `screen_brightness` (0-255), `volume_music`/`volume_ring` (0-15), and `accessibility_service_enable` (`on`/`off`). The accessibility key is special: the value is only `on`/`off` and the service component is **always the device-control app's own** accessibility service — this command can never enable a third-party app's accessibility service. The write MERGES into the existing `enabled_accessibility_services` colon list (never overwrites other services) and read-back-verifies; a ROM that silently drops the write → `device_error` (not a false success). The device itself also uses the same merge logic to auto-restore accessibility after reboot (some Chinese ROMs, notably EMUI/HarmonyOS, clear the toggle on every boot). Unknown key or out-of-range value → `bad_args`. |
| `grant_permission` | `{ package, permission }` | `{ granted: true }` | **Android adb-only.** `pm grant` — runtime permissions only; the device maps "not a changeable permission type" to `bad_args`. iOS has no per-permission grant (the user confirms at install/first-launch time). |
| `uninstall_app` | `{ package }` | `{ uninstalled: false, pending_user_confirmation: true }` | **Android, on-device (not adb).** Opens the system uninstall confirmation (`ACTION_DELETE`, falling back to the app-details screen). The device cannot observe the user's final choice, so it returns `uninstalled: false` + `pending_user_confirmation: true`; callers confirm via `list_apps`. Missing package → `not_found` (no pointless dialog). iOS equivalent: node-side app job, action `UNINSTALL` (installationproxy), not this command. |
| `push_file` | `{ url, remote_path }` | `{ pushed: true }` | **Android adb-only.** Downloads `url` and writes it to the absolute `remote_path` via the adb channel (base64-through-shell until the embedded client implements the sync protocol). `remote_path` must be absolute. No iOS equivalent in v0 (a host-side file push would need aafc/afc over go-ios; not built). |

`install_status` is added to the **read-only** set (§5). All other §8.9
commands take the serial mutation lock.

The device emits an `install_progress` event (`data: { job_id, stage, progress,
error?, route?, confirm?, package?, evidence?, reason? }`) on every stage change —
ANDROID ONLY. Servers MUST ignore it
if they do not track jobs (§9 unknown-kind rule); the web console and MCP
adapter use it as a push-style progress mirror while the authoritative query
remains `install_status`. iOS app-job progress arrives on the node control
plane (`NodeIosJobEvent`), never as a device event.

The app reports `adb_paired` / `adb_connected` in `device_info` (register) and
via `device_status` events whenever the state changes — the web console's ADB
badge renders from these fields.

### 8.10 Screen recording (Android adb-only, 2026-11)

Screen recording rides the adb channel (§8.9): the app shells out to
`screenrecord`, which is a shell-uid capability — no MediaProjection consent
dialog is involved (and none is possible: Android blocks accessibility-injected
taps on that system dialog, so a non-privileged app cannot self-approve it;
the adb path sidesteps the problem entirely).

| cmd | args | data (on ok) | notes |
|---|---|---|---|
| `screen_record_start` | `{ max_seconds?, job_id? }` | `{ job_id, route: "adb_screenrecord", segment_seconds }` | **Async, Android adb-only.** The ack is immediate; the device runs `screenrecord --time-limit 180` per segment, pulls each finished mp4, uploads it to the server's record-upload endpoint, and appends the returned `attachment_id` to the job. Segments are ordered; there is no concatenation (no ffmpeg on device; server-side muxing is out of scope). Default `max_seconds` = 180; hard range 1-3600. Emits `screen_record_progress` events (`data: { job_id, stage, progress, segments, error? }`). |
| `screen_record_stop` | `{ job_id }` | `{ job_id, stopped }` | **Android adb-only.** Kills the running `screenrecord` (it finalizes the current mp4); segments already uploaded stay. |
| `screen_record_status` | `{ job_id }` | `{ job_id, stage, progress, segments, attachments: [{index, attachment_id, size_bytes}], error? }` | **Android adb-only, read-only (§5).** `stage` ∈ started/recording/stopping/pulling/uploading/completed/failed. The `attachment_id`s resolve to signed download URLs through the server's attachment API. |

Declaration: all three commands are declared ONLY while the adb channel is
ready, exactly like the other §8.9 commands. iOS never declares them (no adb
channel; iOS live screen streaming is a node-plane feature, not a
device-control command).

## 9. Events (device → server)

v0 keeps `event` **minimal** but not empty: unsolicited push is limited to two
operational kinds, both cheap and useful for a control UI. No screen-change
streaming in v0 (poll `get_screen_state` instead).

| kind | data | meaning |
|---|---|---|
| `control-revoked` | `{ reason }` | The device owner disabled control locally (accessibility service off, kill switch, app backgrounded past policy). Server SHOULD mark the device uncontrollable until re-`register`. |
| `capabilities-changed` | `{ capabilities: [...] }` | The device's capability set changed at runtime (e.g. a permission was granted). Server SHOULD replace its stored set; it does not re-`register`. |

Servers MUST ignore unknown `event.kind` values (§3). Devices are never required
to emit events; a server MUST function if none ever arrive.

## 10. Heartbeat

Covered operationally in §7. The only field beyond `type`/`device_id` is `seq`
(monotonic per connection, informational — lets the server spot gaps in logs).
Heartbeats are not acknowledged and carry no other payload in v0.

## 11. Pairing & auth

- **Pairing (one-time):** the server generates a short **pairing code** (out of
  band: shown in the server's admin UI). The device owner enters it in the app.
  The app POSTs the code to the server's pairing endpoint (implementation-defined
  HTTP route) and receives `{ device_id, token }` — a **long-lived bearer
  token**. Shown/returned once; the device persists it with `0600` perms.
- **Connect-time auth:** `register.auth` is:
  ```jsonc
  "auth": { "scheme": "token", "token": "<opaque bearer>" }
  ```
  `scheme` is an enum to allow future methods without a breaking change. **v0
  defines only `"token"`.** A server receiving an unknown scheme closes with
  `4003`. (Resolves the draft's token-vs-TOTP question: v0 is bearer token;
  `scheme` is the extension point, TOTP/mTLS can be added later as new schemes
  with no envelope change.)
- The token is opaque to the protocol (server decides format; random ≥ 256-bit
  recommended). It authenticates the device to the server only; it grants no
  ambient user identity (PLAN.md — device is not on the user's cookie/session).
- Token rotation/revocation is server-side and out of band; a revoked token
  causes `register` to be rejected with close `4003`.

## 12. Error taxonomy

`error` is **structured** (resolves the draft's string-vs-structured question):
```jsonc
{ "code": "…", "message": "…", "retryable": false, "details": { } }
```
- `code` — machine-readable, from the closed set below. Unknown codes MUST be
  treated by the server as a generic failure (forward-compat).
- `message` — human-readable, English, not for machine branching.
- `retryable` — whether an identical retry might succeed (transient vs terminal).
- `details` — optional, code-specific structured context.

| code | retryable | meaning |
|---|---|---|
| `unsupported` | no | `cmd` not in declared capabilities |
| `bad_args` | no | args missing/invalid for this `cmd` |
| `stale_node` | no | `node_id` not in latest tree (re-read) |
| `not_found` | no | target (app package, element) does not exist |
| `timeout` | yes | device exceeded `timeout_ms` |
| `cancelled` | no | superseded by `call-cancel` |
| `duplicate_request` | no | `request_id` already seen this connection |
| `overloaded` | yes | in-flight limit (§5) exceeded |
| `permission_denied` | no | OS/accessibility permission missing |
| `not_ready` | yes | service/permission still initializing |
| `device_error` | maybe | catch-all internal device failure (see `message`) |

## 13. WebSocket close codes (application range)

The device app MUST treat any close in `4000–4999` as terminal-for-this-attempt
and reconnect per §7, except `4003` (auth) which SHOULD surface to the user and
stop auto-retry until re-paired.

| code | name | who closes | meaning |
|---|---|---|---|
| `4002` | frame_too_large | either | frame exceeded §2 cap |
| `4003` | auth_failed | server | bad/expired token or unknown scheme |
| `4004` | protocol_version_unsupported | server | `register.protocol_version` not accepted |
| `4007` | duplicate_register | server | second `register` on one connection |
| `4008` | register_timeout | server | no `register` within 10 s |
| `4009` | replaced | server | same `device_id` reconnected elsewhere |
| `4010` | stale | server | heartbeat timeout (§7) |

## 14. Versioning

- `protocol_version` is an integer, **0** for this document, present on both
  `register` and `registered`.
- The server decides compatibility. If it cannot serve the device's version it
  closes with `4004` **before** any `call`. (Resolves the draft's versioning
  question: yes, an explicit integer on the handshake; server-authoritative.)
- Within a major version, additions are backward-compatible via the two ignore
  rules (unknown `type`, unknown fields). Removing/renaming a field or changing
  a `cmd`'s contract requires a version bump.

## 15. Decision log (M0 open questions → resolutions)

| draft §6 question | resolution | where |
|---|---|---|
| `register.auth` shape (token vs TOTP) | v0 = bearer `token`; `auth.scheme` enum is the extension point for TOTP/mTLS later | §11 |
| `get_screen_state` TSV columns | adopted ARC-MCP `CompactTreeFormatter` verbatim: 7 columns `node_id,class,text,desc,res_id,bounds,flags` + `note:` preamble + `hierarchy:` block; string (hash) `node_id`, `-` for empty, 100-char text truncation, `on/off,clk,lclk,foc,scr,edt,ena` flags | §8.2 |
| screenshot encoding/size + annotation | JPEG q≈70, ≤1600 px longest edge, ≤1.5 MiB b64; **annotation deferred** (client-side, tree bounds are truth) | §8.3 |
| does v0 need `event`? | yes, but minimal: only `control-revoked` + `capabilities-changed`; no screen streaming | §9 |
| error taxonomy (string vs structured) | structured `{code,message,retryable,details}` with a closed `code` set | §12 |
| `protocol_version` on handshake? | yes, integer `0` on `register`/`registered`, server-authoritative, close `4004` on mismatch | §14 |

Additional decisions made while finalizing: 4 MiB frame cap + `permessage-deflate`
(§2); exactly-one-response and mutating-command serialization (§5); non-idempotent
inputs → no cross-reconnect retry (§6); full-jitter backoff, discard in-flight on
reconnect (§7); `node_id` targets the latest tree with `stale_node` on miss
(§8.4); application close-code range (§13).

## Appendix A — Capability alignment and honest degradation

The project's reference point for feature coverage is mobile-next/mobile-mcp.
Its advantage is that its robot runs with **host privileges** — `adb shell`
(Android) or a host-side go-ios driver (iOS). Ours runs as a **non-privileged
on-device app** (Android) and a **host node over WDA/go-ios USB** (iOS), which
is a deliberate deployment trade (PLAN.md §1: no always-on host, no adb, no
root) and it costs real capability. This appendix records the gap honestly so
nobody re-derives it, and so nobody implements a command that would silently lie.

Legend: ✅ implemented · 🟡 possible with a user gesture per use ·
❌ not reachable for a non-privileged implementation.

| mobile-mcp tool | Android (app + a11y) | iOS (WDA + go-ios) | v0 status |
|---|---|---|---|
| `mobile_list_apps` | ✅ `queryIntentActivities` | ✅ `installationproxy.Browse*` | ✅ `list_apps` (§8) |
| `mobile_launch_app` | ✅ BAL-waived via §10 overlay | ✅ `/wda/launchApp` | ✅ `open_app` (§8) |
| `mobile_get_foreground_app` | ✅ a11y window state | ✅ `/wda/activeAppInfo` | ✅ `get_foreground_app` (§8.8) |
| `mobile_open_url` | ✅ `ACTION_VIEW` | ✅ `POST /session/{id}/url` | ✅ `open_url` (§8.8) |
| `mobile_click_on_screen_at_coordinates` | ✅ gesture / a11y click | ✅ W3C actions | ✅ `tap` (§8) |
| `mobile_double_tap_on_screen` | ✅ | ✅ | ✅ `double_tap` (§8) |
| `mobile_long_press_on_screen_at_coordinates` | ✅ | ✅ | ✅ `long_press` (§8) |
| `mobile_swipe_on_screen` | ✅ | ✅ | ✅ `swipe` (§8) |
| `mobile_list_elements_on_screen` | ✅ (richer: flags, hierarchy, offscreen) | ✅ WDA `/source` | ✅ `get_screen_state` (§8) |
| `mobile_type_keys` | ✅ accessibility IME (API 33+) | ✅ `/wda/keys` | ✅ `type_text` (§8) |
| `mobile_press_button` (HOME/BACK/ENTER/DPAD) | ✅ a11y global actions / IME keys | 🟡 HOME/ENTER/DPAD only | 🟡 `press_key`+`press_home/back/recents` (§8); iOS `press_back` is `unsupported` (§9 gap, honest) |
| `mobile_press_button` (VOLUME/POWER/LOCK) | ❌ no key-injection permission | ❌ no WDA route | ❌ deliberately excluded from §8.6 |
| `mobile_get_screen_size` / `mobile_get_orientation` | ✅ | ✅ (portrait hardcoded on the WDA path — see Appendix A.1) | ✅ `get_screen_state.screen` (§8) |
| `mobile_set_orientation` | ❌ needs `WRITE_SETTINGS` | 🟡 WDA `POST /orientation` / DeviceKit `device.io.orientation.set` | ❌ not in v0; iOS could add later |
| `mobile_install_app` | 🟢 adb `install -r` silent when channel ready (route=auto), else `REQUEST_INSTALL_PACKAGES` + installer dialog auto-confirmed on-device (§8.9) | ✅ host-node app job (`NodeIosAppJob`, zipconduit over USB, signed IPA) | 🟢 Android §8.9; iOS node-side (not a device command) |
| `mobile_uninstall_app` | 🟡 `ACTION_DELETE` confirm dialog (§8.9) | ✅ host-node app job (`installationproxy.Uninstall`) | 🟡 Android §8.9; iOS node-side (not a device command) |
| `mobile_terminate_app` | ❌ no `KILL_BACKGROUND_PROCESSES` real effect | 🟡 `/wda/apps/terminate` / `appservice.KillProcess` | ❌ not in v0 |
| `mobile_set_location` | ❌ mock-location appop needs manual dev-options setup | 🟡 `simlocation.SetLocation` (USB lockdown) | ❌ not in v0 |
| `mobile_clipboard` | 🟡 write only; read is blocked (Android 10+, a11y IME is not the default IME) | 🟡 `pasteboard` (iOS 17+ needs RSD tunnel) | ❌ not in v0 |
| `mobile_start/stop_screen_recording` | 🟡 `MediaProjection` consent **per session** | 🟡 MJPEG/H.264 stream, no record-to-file | ❌ not in v0 |
| `mobile_get_device_logs` | ❌ `READ_LOGS` is signature-level | ✅ `syslog` via go-ios (host-side, USB) | ❌ not in v0 (iOS only, needs a streaming primitive — see A.2) |
| `mobile_list_crashes` / `mobile_get_crash` | ❌ tombstones/ANR need root | ✅ `crashreport.ListReports`/`DownloadReports` | ❌ not in v0 (iOS only; 4 MiB frame cap → file reference) |
| `mobile_fold_device` | ❌ emulator-only | ❌ emulator-only | ❌ not implemented |
| `mobile_list_available_devices` | server-side registry | server-side registry + host enumeration | server-side (not a device command) |

**Capabilities deliberately NOT implemented**, with the reason a naive port
would have lied:

- `mobile_terminate_app` on Android — `killBackgroundProcesses` needs a
  permission we do not hold and would not kill a foreground process anyway; the
  "swipe it away in recents" fallback is fragile and ROM/locale-dependent. The
  honest answer is `unsupported`, not a gesture that reports success.
- `mobile_get_device_logs` / crashes on Android — `READ_LOGS` is
  `signature|privileged`; a sideloaded app sees only its own process. `unsupported`.
- `mobile_fold_device` — hinge control exists only as emulator/simulator APIs.
- `mobile_set_orientation`, `mobile_set_location`, `mobile_clipboard` (read) on
  Android — each requires either a special-access setting the user must grant in
  Settings (`WRITE_SETTINGS`, mock-location developer option) or is blocked by the
  Android 10+ background clipboard rule. Per §8.0 a device that cannot honor these
  must not declare them.

### A.1 Known iOS accuracy gaps (not silent, but wrong)

- `get_screen_state.screen.orientation` is hardcoded `"portrait"` on the WDA
  backend (`wda/client_http.go` `readScreenInfo`); DeviceKit reports the real
  value. Rotation on a WDA-served device therefore reports a stale orientation
  while the tree itself stays correct.
- `readScreenInfo` probes once per session; the cached size/scale is not
  refreshed on rotation, so `scroll`/`press_recents` on the WDA path use the
  original geometry until the connection is re-established.

### A.2 Streaming commands need a different shape

`call`/`call-response` is one-request-one-response. A syslog stream does not fit
it, so if logs are added for iOS-host the design is a cursor ring buffer:
`start_syslog` → handle, `get_syslog{since}` per poll, `stop_syslog`. Anything
larger than the 4 MiB frame cap (§2) — crash reports, log dumps — is returned as
a host-side file reference rather than inline.

