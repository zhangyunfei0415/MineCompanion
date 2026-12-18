"""Offline async Harness helper tests. No connection files, credentials, or game are accessed."""
import importlib.util
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("harness_client", Path(__file__).with_name("harness-client.py"))
client = importlib.util.module_from_spec(spec)
spec.loader.exec_module(client)


class AsyncHarnessTest(unittest.TestCase):
    def test_running_action_is_polled_with_the_same_request_id(self):
        class Fake:
            def __init__(self):
                self.submitted = []
                self.receipts = 0

            def action(self, tool, args=None, request_id=None, wait=0):
                self.submitted.append((tool, request_id, wait))
                return {"state": "running", "request_id": request_id}

            def call(self, name, args=None, lease=False):
                if name != "receipt":
                    raise AssertionError(name)
                self.result = args["request_id"]
                self.receipts += 1
                return {"state": "returned", "result": {"ok": True}} if self.receipts > 1 else {"state": "running"}

        fake = Fake()
        out = client.run_action_to_completion(fake, "observe", {}, request_id="fixed", timeout=2)
        self.assertEqual("returned", out["state"])
        self.assertEqual(1, len(fake.submitted))
        self.assertEqual("fixed", fake.submitted[0][1])
        self.assertEqual(0, fake.submitted[0][2])
        self.assertEqual("fixed", fake.result)
        self.assertEqual(2, fake.receipts)

    def test_timeout_keeps_the_original_request_and_never_resubmits(self):
        class Fake:
            def __init__(self):
                self.submits = 0

            def action(self, tool, args=None, request_id=None, wait=0):
                self.submits += 1
                return {"state": "running", "request_id": request_id}

            def call(self, name, args=None, lease=False):
                return {"state": "running", "request_id": args["request_id"]}

        now = [0.0]

        def clock():
            return now[0]

        def sleep(seconds):
            now[0] += seconds

        fake = Fake()
        out = client.run_action_to_completion(
            fake, "observe", {}, request_id="same", timeout=1, poll_interval=0.25, clock=clock, sleep=sleep
        )
        self.assertEqual("timeout", out["state"])
        self.assertEqual("same", out["request_id"])
        self.assertEqual("ACTION_TIMEOUT", out["reason_code"])
        self.assertEqual(1, fake.submits)

    def test_blocked_receipt_is_classified_without_retry(self):
        self.assertEqual(
            "respect_human_pause_wait_resume",
            client.classify_blocked_reason({"reason_code": "HUMAN_PAUSED"})["next_action"],
        )
        self.assertEqual(
            "wait_idle_and_retry", client.classify_blocked_reason({"reason": "BUSY"})["next_action"]
        )

    def test_wait_idle_returns_on_pause_and_does_not_probe(self):
        class Fake:
            def __init__(self):
                self.calls = 0

            def call(self, name, args=None, lease=False):
                self.calls += 1
                if name != "status":
                    raise AssertionError(name)
                return {"paused": True, "busy": True}

        fake = Fake()
        out = client.wait_idle(fake, timeout=1)
        self.assertFalse(out["idle"])
        self.assertEqual("HUMAN_PAUSED", out["reason_code"])
        self.assertEqual(1, fake.calls)

    def test_observe_sync_only_parses_terminal_result(self):
        class Fake:
            def action(self, tool, args=None, request_id=None, wait=0):
                return {"state": "running", "request_id": request_id}

            def call(self, name, args=None, lease=False):
                return {"state": "returned", "result": '{"inventory":[]}'}

        out = client.observe_sync(Fake(), timeout=1)
        self.assertTrue(out["ok"])
        self.assertEqual({"inventory": []}, out["observation"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
