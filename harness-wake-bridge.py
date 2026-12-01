#!/usr/bin/env python3
"""
Loopback-only HTTP bridge for MineCompanion active Harness wakeup.
Listens strictly on 127.0.0.1 and supports:
  - GET /health
  - POST /probe   (zero model calls)
  - POST /wake    (metadata-only wakeup dispatch to mock / dsh-headless / notify-only)
Never touches Electron private desktop profile locks.
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Callable, Optional


def resolve_dsh() -> str:
    """Locate the dsh launcher; on Windows the npm shim is dsh.cmd."""
    for name in ("dsh", "dsh.cmd", "dsh.exe"):
        found = shutil.which(name)
        if found:
            return found
    candidates = [
        Path(os.environ.get("APPDATA", "")) / "npm" / "dsh.cmd",
        Path(os.environ.get("APPDATA", "")) / "npm" / "dsh",
        Path.home() / "AppData" / "Roaming" / "npm" / "dsh.cmd",
    ]
    for candidate in candidates:
        if candidate.exists():
            return str(candidate)
    return ""


def build_dsh_prompt(payload: dict, work_id: str) -> str:
    """Build a direct MCP workflow prompt so cold-started headless agents do not grep the repo."""
    bot_name = str(payload.get("bot_name") or "伙伴").strip()
    sender = str(payload.get("sender_name") or "").strip()
    role = str(payload.get("role") or "MEMBER").strip().upper()
    mention_id = str(payload.get("mention_id") or "").strip()
    kind = str(payload.get("kind") or "WORK_REQUEST").strip().upper()
    summary = str(payload.get("summary") or "").strip()
    read_only = role == "GUEST" or kind in ("READ_ONLY_QUERY", "GUEST_CHAT", "SOCIAL_ACK")
    hint = str(payload.get("workflow_hint") or "").strip()
    if read_only or not hint:
        if read_only:
            hint = (
                "只读/安全聊天通道，严禁调用 claim_work / accept_mention_work / complete_mention_task 或任何写操作工具；"
                "直接调用 minecraft MCP：1) status 与 connect 2) 只读查看 status/work_journal/mentions "
                "3) reply_to_mention(lease, mention_id, text, phase='CHAT', resolve=true) 回复玩家。"
            )
        else:
            hint = (
                "直接调用 minecraft MCP 工具，不要搜索本地代码仓库：1) status 与 connect（若无有效租约） "
                "2) 调用 work_journal 与 mentions 一次性拉取全部待办/连续新单 "
                "3) claim_work(lease, work_id) 或 work_journal 核实进度 "
                "4) 通过 action 绑定 work_id+claim_generation 执行游戏工具并核实回执 "
                "5) complete_mention_task(lease, task_id=work_id, claim_generation, outcome, summary, reply_text) 结案并回复玩家。"
            )
    effective_work = "" if read_only else work_id
    parts = [
        f"你是游戏内 AI 伙伴「{bot_name}」。玩家 {sender}（role={role}）触发了事件：",
        f"work_id={effective_work}" if effective_work else "work_id=<none>",
        f"mention_id={mention_id}" if mention_id else "",
        f"kind={kind}",
        f"内容={summary}",
        hint,
    ]
    return "；".join(p for p in parts if p)


class BridgeState:
    def __init__(
        self,
        *,
        token: str = "",
        backend: str = "mock",
        session_id: str = "",
        cooldown_sec: float = 2.0,
        runner: Optional[Callable[[dict], int]] = None,
        dsh_cmd: str = "",
    ) -> None:
        self.token = token.strip()
        self.backend = backend
        self.session_id = session_id.strip()
        self.cooldown_sec = max(0.0, cooldown_sec)
        self.runner = runner
        self.dsh_cmd = dsh_cmd or resolve_dsh()
        self.lock = threading.Lock()
        self.seen_work_ids: dict[str, float] = {}
        self.last_wake_ts: float = 0.0
        self.probe_calls: int = 0
        self.wake_calls: int = 0
        self.model_invocations: int = 0

    def authorize(self, auth_header: str) -> bool:
        if not self.token:
            return True
        expected = f"Bearer {self.token}"
        return auth_header.strip() == expected

    def probe_info(self) -> dict:
        with self.lock:
            self.probe_calls += 1
        available = (
            self.backend in ("mock", "notify-only")
            or (self.backend == "dsh-headless" and bool(self.dsh_cmd))
        )
        return {
            "ok": True,
            "capability": "ACTIVE_WAKE" if self.backend != "notify-only" and available else "POLL_ONLY",
            "backend": self.backend,
            "model_calls": 0,
        }

    def session_ready(self) -> bool:
        """dsh rejects an unknown --session-id; only adopt it when explicitly configured and ready."""
        if not self.session_id:
            return False
        marker = Path(tempfile.gettempdir()) / ("minecompanion-wake-" + self.session_id + ".ok")
        return marker.exists()

    def build_dsh_command(self, payload: dict, work_id: str) -> list[str]:
        task_hint = build_dsh_prompt(payload, work_id)
        cmd = [self.dsh_cmd, "--profile", "headless", "--json"]
        if self.session_ready():
            cmd.extend(["--session-id", self.session_id])
        cmd.append(task_hint)
        return cmd

    def handle_wake(self, payload: dict) -> tuple[int, dict]:
        if not isinstance(payload, dict):
            return 400, {"accepted": False, "error": "invalid_json"}
        for secret_field in ("apiKey", "api_key", "localCredentials", "decisionLocalKey", "mcpToken"):
            if secret_field in payload:
                return 400, {"accepted": False, "error": "secret_fields_forbidden"}
        actual_work_id = str(payload.get("work_id") or "").strip()
        mention_id = str(payload.get("mention_id") or "").strip()
        dedupe_key = actual_work_id or mention_id
        now = time.monotonic()
        with self.lock:
            if dedupe_key and dedupe_key in self.seen_work_ids:
                return 200, {
                    "accepted": True,
                    "duplicate": True,
                    "stage": "DELIVERED",
                    "capability": "ACTIVE_WAKE" if self.backend != "notify-only" else "POLL_ONLY",
                    "work_id": actual_work_id,
                    "mention_id": mention_id,
                }
            if self.cooldown_sec > 0 and self.last_wake_ts > 0 and (now - self.last_wake_ts) < self.cooldown_sec:
                return 429, {"accepted": False, "stage": "RATE_LIMITED", "retry_after_sec": self.cooldown_sec}
            self.last_wake_ts = now
            self.wake_calls += 1

        if self.runner is not None:
            rc = self.runner(payload)
            with self.lock:
                self.model_invocations += 1
                if rc == 0 and dedupe_key:
                    self.seen_work_ids[dedupe_key] = now
            return (200 if rc == 0 else 502), {
                "accepted": rc == 0,
                "stage": "TURN_STARTED" if rc == 0 else "FAILED",
                "capability": "ACTIVE_WAKE",
                "work_id": actual_work_id,
                "mention_id": mention_id,
            }

        if self.backend == "notify-only":
            with self.lock:
                if dedupe_key:
                    self.seen_work_ids[dedupe_key] = now
            return 200, {
                "accepted": True,
                "stage": "DELIVERED",
                "capability": "POLL_ONLY",
                "work_id": actual_work_id,
                "mention_id": mention_id,
            }

        if self.backend == "mock":
            with self.lock:
                self.model_invocations += 1
                if dedupe_key:
                    self.seen_work_ids[dedupe_key] = now
            return 200, {
                "accepted": True,
                "stage": "TURN_STARTED",
                "capability": "ACTIVE_WAKE",
                "work_id": actual_work_id,
                "mention_id": mention_id,
            }

        if self.backend == "dsh-headless":
            if not self.dsh_cmd:
                return 503, {"accepted": False, "stage": "FAILED", "capability": "POLL_ONLY", "error": "dsh_not_found"}
            cmd = self.build_dsh_command(payload, actual_work_id)
            try:
                subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            except OSError as exc:
                return 503, {
                    "accepted": False,
                    "stage": "FAILED",
                    "capability": "POLL_ONLY",
                    "error": f"dsh_launch_failed:{exc.__class__.__name__}",
                }
            with self.lock:
                self.model_invocations += 1
                if dedupe_key:
                    self.seen_work_ids[dedupe_key] = now
            return 200, {
                "accepted": True,
                "stage": "TURN_STARTED",
                "capability": "ACTIVE_WAKE",
                "work_id": actual_work_id,
                "mention_id": mention_id,
            }

        return 503, {"accepted": False, "stage": "FAILED", "capability": "POLL_ONLY", "error": "unsupported_backend"}


def make_handler(state: BridgeState):
    class Handler(BaseHTTPRequestHandler):
        def _send(self, code: int, data: dict) -> None:
            raw = json.dumps(data, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def log_message(self, format: str, *args) -> None:  # noqa: A002
            return

        def do_GET(self) -> None:  # noqa: N802
            if self.path == "/health":
                self._send(200, {"ok": True, "backend": state.backend, "capability": state.probe_info()["capability"]})
                return
            self._send(404, {"error": "not_found"})

        def do_POST(self) -> None:  # noqa: N802
            if not state.authorize(self.headers.get("Authorization", "")):
                self._send(401, {"error": "unauthorized"})
                return
            length = int(self.headers.get("Content-Length", "0") or "0")
            if length > 65536:
                self._send(413, {"error": "payload_too_large"})
                return
            raw = self.rfile.read(length) if length > 0 else b"{}"
            try:
                payload = json.loads(raw.decode("utf-8"))
            except Exception:
                self._send(400, {"error": "invalid_json"})
                return
            if self.path == "/probe":
                self._send(200, state.probe_info())
                return
            if self.path == "/wake":
                code, resp = state.handle_wake(payload)
                self._send(code, resp)
                return
            self._send(404, {"error": "not_found"})

    return Handler


def start_server(port: int, state: BridgeState) -> ThreadingHTTPServer:
    server = ThreadingHTTPServer(("127.0.0.1", port), make_handler(state))
    return server


def main() -> int:
    parser = argparse.ArgumentParser(description="MineCompanion loopback Harness wakeup bridge")
    parser.add_argument("--port", type=int, default=25580)
    parser.add_argument("--token", default="")
    parser.add_argument("--backend", default="dsh-headless", choices=("mock", "dsh-headless", "notify-only"))
    parser.add_argument("--session-id", default="", help="Optional pre-existing dsh session id")
    parser.add_argument("--cooldown", type=float, default=5.0)
    parser.add_argument("--dsh-cmd", default="", help="path to the dsh launcher")
    args = parser.parse_args()
    state = BridgeState(
        token=args.token,
        backend=args.backend,
        session_id=args.session_id,
        cooldown_sec=args.cooldown,
        dsh_cmd=args.dsh_cmd,
    )
    server = start_server(args.port, state)
    print(f"harness-wake-bridge listening on http://127.0.0.1:{args.port} backend={args.backend}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
