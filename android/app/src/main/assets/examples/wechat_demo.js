// device-control 无障碍脚本示例（参考实现，不是生产 bot 业务）。
//
// 展示 dc 桥接的五个域怎么组合：log / args / screen / events / net。
// 部署：script_deploy（manifest=assets/examples/wechat_demo.manifest.json，
// source_b64=本文件）后 script_start。它只读屏幕、采样事件、演示 WS 回传，
// 不做任何微信业务操作——真正的微信群收发是内置 Kotlin 模块（系统脚本），
// 不在脚本层实现。
//
// 权限与超时由 manifest 决定：本例 timeout_ms=300000（5 分钟后 watchdog 强杀），
// heartbeat_ms=2000（>4s 无桥接调用判假死——所以循环每轮都有 dc 调用）。

var args = {};
try { args = JSON.parse(dc.args()); } catch (e) { dc.log("args not JSON: " + e); }

dc.log("demo started, args=" + dc.args());

// app 已配对的服务端地址（纯 ws origin，如 ws://host:8000；未配对为空串）。
// 免权限门：脚本可以直接用它拼服务端 API/WS 地址，免去运维传参。
dc.log("server origin=" + dc.serverUrl());

// ── screen：读当前树（与 get_screen_state 命令同源同格式） ──────────────────
function dumpScreenHead() {
  var state = JSON.parse(dc.screen.state());
  var lines = (state.tree || "").split("\n").slice(0, 5).join(" | ");
  dc.log("screen " + state.screen.w + "x" + state.screen.h + " head: " + lines);
}

// ── events：采样无障碍事件流（窗口变化/内容变化） ──────────────────────────
function drainEvents() {
  var events = dc.events.poll(3000); // 3s 内无事件返回 null
  if (!events) return 0;
  var list = JSON.parse(events);
  for (var i = 0; i < list.length; i++) {
    var e = list[i];
    dc.log("event type=" + e.type + " pkg=" + (e.pkg || "?") +
           " texts=" + (e.texts || []).slice(0, 3).join("/"));
  }
  return list.length;
}

// ── net：把事件采样回传服务端（生产里这里是 bot 业务通道） ──────────────────
var ws = null;
if (args.relay_url) {
  try {
    ws = dc.net.wsConnect(args.relay_url, { "x-script-id": args["script_id"] || "example.demo" });
    dc.log("ws connected id=" + ws);
  } catch (e) {
    dc.log("ws connect failed: " + e);
  }
}

var rounds = args.rounds || 10;
for (var round = 0; round < rounds; round++) {
  dumpScreenHead();
  var n = drainEvents();

  if (ws !== null) {
    dc.net.wsSend(ws, JSON.stringify({ kind: "sample", round: round, events: n }));
    var reply = dc.net.wsPoll(ws, 2000); // {"msg":...}|{"closed":...}|null
    if (reply !== null) {
      dc.log("ws reply: " + reply);
      var parsed = JSON.parse(reply);
      if (parsed.closed) {
        dc.log("ws closed by peer, code=" + parsed.code);
        ws = null;
      }
    }
  }

  // 合法的长等待：sleep 按切片更新心跳戳，watchdog 不会误杀。
  dc.sleep(2000);
}

dc.log("demo finished " + rounds + " rounds");
