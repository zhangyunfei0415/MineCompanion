#!/usr/bin/env python3
"""Unit tests for loopback Harness wakeup bridge."""

from __future__ import annotations

import importlib.util
import json
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

BRIDGE_PATH = Path(__file__).with_name("harness-wake-bridge.py")
SPEC = importlib.util.spec_from_file_location("harness_wake_bridge", BRIDGE_PATH)
assert SPEC and SPEC.loader
BRIDGE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BRIDGE)


class HarnessWakeBridgeTest(unittest.TestCase):
    def setUp(self) -> None:
        self.triggered: list[dict] = []
        self.state = BRIDGE.BridgeState(
            token="test-secret-token",
            backend="mock",
            cooldown_sec=0.25,
            runner=lambda p: (self.triggered.append(p) or 0),
        )
        self.server = BRIDGE.start_server(0, self.state)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()

    def _post(self, path: str, body: dict, token: str = "test-secret-token") -> tuple[int, dict]:
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}",
            data=json.dumps(body).encode("utf-8"),
            method="POST",
            headers={
                "Content-Type": "application/json",
                "Authorization": f"Bearer {token}",
            },
        )
        try:
            with urllib.request.urlopen(req, timeout=3) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as err:
            return err.code, json.loads(err.read().decode("utf-8"))

    def test_probe_runs_with_zero_model_calls_and_requires_auth(self) -> None:
        code_unauth, _ = self._post("/probe", {"probe": True}, token="wrong")
        self.assertEqual(401, code_unauth)
        self.assertEqual(0, self.state.model_invocations)

        code, body = self._post("/probe", {"probe": True, "model_calls": 0})
        self.assertEqual(200, code)
        self.assertTrue(body["ok"])
        self.assertEqual("ACTIVE_WAKE", body["capability"])
        self.assertEqual(0, body["model_calls"])
        self.assertEqual(0, self.state.model_invocations)

    def test_wake_rejects_secrets_dedupes_work_id_and_enforces_429_cooldown(self) -> None:
        bad_code, bad_body = self._post("/wake", {"work_id": "w-bad", "apiKey": "sk-leak"})
        self.assertEqual(400, bad_code)
        self.assertEqual("secret_fields_forbidden", bad_body["error"])
        self.assertEqual(0, len(self.triggered))

        c1, b1 = self._post("/wake", {"work_id": "w-1", "sender_name": "Alice"})
        self.assertEqual(200, c1)
        self.assertEqual("TURN_STARTED", b1["stage"])
        self.assertEqual(1, len(self.triggered))

        # Duplicate work_id acknowledges delivery without re-invoking backend model.
        c2, b2 = self._post("/wake", {"work_id": "w-1", "sender_name": "Alice"})
        self.assertEqual(200, c2)
        self.assertTrue(b2["duplicate"])
        self.assertEqual(1, len(self.triggered))

        # Different work_id within cooldown returns 429 RATE_LIMITED cleanly.
        c3, b3 = self._post("/wake", {"work_id": "w-2", "sender_name": "Bob"})
        self.assertEqual(429, c3)
        self.assertEqual("RATE_LIMITED", b3["stage"])
        self.assertEqual(1, len(self.triggered))

    def test_dsh_prompt_includes_claim_and_complete_and_command_skips_missing_session(self) -> None:
        prompt = BRIDGE.build_dsh_prompt(
            {
                "bot_name": "小勤",
                "sender_name": "Alice",
                "role": "MEMBER",
                "mention_id": "m-123",
                "kind": "WORK_REQUEST",
                "summary": "查脚下方块并报坐标",
            },
            "work-abc",
        )
        self.assertIn("work_id=work-abc", prompt)
        self.assertIn("mention_id=m-123", prompt)
        self.assertIn("claim_work", prompt)
        self.assertIn("complete_mention_task", prompt)
        self.assertIn("不要搜索本地代码仓库", prompt)

        st = BRIDGE.BridgeState(backend="dsh-headless", session_id="", dsh_cmd="C:\\npm\\dsh.cmd")
        cmd = st.build_dsh_command({"sender_name": "Alice", "summary": "hi"}, "work-1")
        self.assertEqual(["C:\\npm\\dsh.cmd", "--profile", "headless", "--json"], cmd[:4])
        self.assertNotIn("--session-id", cmd)

    def test_notify_only_backend_delivers_without_spawning_model(self) -> None:
        notify_state = BRIDGE.BridgeState(backend="notify-only", cooldown_sec=0.0)
        code, resp = notify_state.handle_wake({"work_id": "w-notify", "sender_name": "Alice"})
        self.assertEqual(200, code)
        self.assertEqual("DELIVERED", resp["stage"])
        self.assertEqual("POLL_ONLY", resp["capability"])
        self.assertEqual(0, notify_state.model_invocations)

    def test_failed_launch_does_not_poison_dedupe_and_guest_prompt_stays_readonly(self) -> None:
        attempts = {"n": 0}

        def flaky_runner(_payload: dict) -> int:
            attempts["n"] += 1
            return 1 if attempts["n"] == 1 else 0

        st = BRIDGE.BridgeState(backend="mock", cooldown_sec=0.0, runner=flaky_runner)
        c1, r1 = st.handle_wake({"work_id": "w-retry", "sender_name": "Alice"})
        self.assertEqual(502, c1)
        self.assertEqual("FAILED", r1["stage"])
        self.assertNotIn("w-retry", st.seen_work_ids)

        c2, r2 = st.handle_wake({"work_id": "w-retry", "sender_name": "Alice"})
        self.assertEqual(200, c2)
        self.assertFalse(r2.get("duplicate", False))
        self.assertIn("w-retry", st.seen_work_ids)

        guest_prompt = BRIDGE.build_dsh_prompt(
            {
                "bot_name": "小勤",
                "sender_name": "Stranger",
                "role": "GUEST",
                "mention_id": "m-g1",
                "kind": "WORK_REQUEST",
                "summary": "帮我挖钻石",
            },
            "w-should-strip",
        )
        self.assertIn("work_id=<none>", guest_prompt)
        self.assertIn("严禁调用 claim_work", guest_prompt)


if __name__ == "__main__":
    unittest.main()
