"""Run the NeoForge 1.21.1 Harness CLI or a local Phase 1 wake receiver for a selected game instance."""

import argparse
import hmac
import importlib.util
import json
import sys
import time
import uuid
from collections import OrderedDict
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import urlsplit


PLATFORM = "neoforge-1.21.1"
DEFAULT_INSTANCE = Path(r"D:\123\.minecraft\versions\All the Mods 10")
REPO_ROOT = Path(__file__).resolve().parents[1]
FORGE_CLIENT = REPO_ROOT / "companion-mod" / "harness-client.py"
if not FORGE_CLIENT.is_file():
    FORGE_CLIENT = REPO_ROOT / "harness-client.py"

READONLY_MCP_TOOLS = frozenset(
    {
        "status",
        "capabilities",
        "game_tools",
        "events",
        "wait_events",
        "mentions",
        "work_journal",
        "receipt",
    }
)
LEASED_MCP_TOOLS = frozenset(
    {
        "heartbeat",
        "release",
        "reply",
        "reply_to_mention",
        "claim_work",
        "accept_mention_work",
        "complete_mention_task",
        "record",
        "screenshot",
    }
)
TOP_LEVEL_MCP_TOOLS = READONLY_MCP_TOOLS | LEASED_MCP_TOOLS | frozenset({"connect", "stop", "task", "action"})
GAME_ACTION_TOOLS = frozenset(
    {
        "chest_receipt",
        "open_nearby_storage",
        "close_storage",
        "open_container",
        "inspect_gui",
        "close_screen",
        "inspect_menu",
        "observe",
        "observe_compact",
    }
)
VERIFIED_TRUSTS = frozenset({"SIGNED_PLAYER_CHAT", "SESSION_PLAYER_CHAT", "VERIFIED_PLAYER_CHAT"})
AUTHORIZED_WORK_ROLES = frozenset({"OWNER", "ADMIN", "TRUSTED", "MEMBER"})


def classify_blocked_reason(receipt):
    """Map blocked/running/timeout harness receipts into safe next actions without auto-retrying."""
    if not isinstance(receipt, dict):
        return {"reason_code": "UNKNOWN", "next_action": "inspect_receipt"}
    code = str(receipt.get("reason_code") or "").strip().upper()
    text = json.dumps(receipt, ensure_ascii=False)
    if not code:
        for candidate in (
            "HUMAN_PAUSED",
            "NEEDS_APPROVAL",
            "RECOVERY_REQUIRED",
            "LEASE_INVALID",
            "BUSY",
            "ACTION_TIMEOUT",
        ):
            if candidate in text:
                code = candidate
                break
    mapping = {
        "BUSY": "wait_idle_and_retry",
        "HUMAN_PAUSED": "respect_human_pause_wait_resume",
        "NEEDS_APPROVAL": "wait_player_approval",
        "RECOVERY_REQUIRED": "wait_health_recovery",
        "LEASE_INVALID": "reacquire_lease",
        "ACTION_TIMEOUT": "poll_existing_request_id",
    }
    return {
        "reason_code": code or "BLOCKED",
        "next_action": mapping.get(code, "inspect_state_and_replan"),
    }


def run_action_to_completion(
    client,
    tool,
    args=None,
    request_id=None,
    poll_interval=0.25,
    timeout=30.0,
    clock=time.monotonic,
    sleep=time.sleep,
):
    """Submit an action once and poll the same request_id until terminal state; never parse running bodies."""
    req_id = request_id or str(uuid.uuid4())
    payload_args = dict(args or {})
    res = client.action(tool, payload_args, request_id=req_id, wait=0)
    if isinstance(res, dict):
        res.setdefault("request_id", req_id)
    deadline = clock() + max(0.1, float(timeout))
    while isinstance(res, dict) and res.get("state") == "running":
        if clock() >= deadline:
            return {
                "state": "timeout",
                "tool": tool,
                "request_id": req_id,
                "reason_code": "ACTION_TIMEOUT",
                "next_action": "poll_existing_request_id",
                "last_receipt": res,
            }
        sleep(max(0.05, min(float(poll_interval), max(0.05, deadline - clock()))))
        res = client.call("receipt", {"request_id": req_id}, lease=False)
        if isinstance(res, dict):
            res.setdefault("request_id", req_id)
    if isinstance(res, dict) and res.get("state") == "blocked":
        info = classify_blocked_reason(res)
        res = dict(res)
        res.setdefault("blocked_classification", info)
    return res


def wait_idle(
    client,
    timeout=15.0,
    poll_interval=0.25,
    clock=time.monotonic,
    sleep=time.sleep,
):
    """Wait until no active foreground/background job is busy before starting a new menu action."""
    deadline = clock() + max(0.1, float(timeout))
    last_status = {}
    while True:
        st = client.call("status", lease=False)
        last_status = st if isinstance(st, dict) else {}
        if last_status.get("paused") or last_status.get("human_paused"):
            return {
                "idle": False,
                "reason_code": "HUMAN_PAUSED",
                "next_action": "respect_human_pause_wait_resume",
                "status": last_status,
            }
        busy = bool(last_status.get("busy") or last_status.get("job_running") or last_status.get("compacting"))
        if not busy:
            return {"idle": True, "status": last_status}
        if clock() >= deadline:
            return {
                "idle": False,
                "reason_code": "BUSY",
                "next_action": "wait_idle_and_retry",
                "status": last_status,
            }
        sleep(max(0.05, min(float(poll_interval), max(0.05, deadline - clock()))))


def observe_sync(client, compact=False, timeout=10.0):
    """Run read-only observe cleanly and parse payload only after terminal returned state."""
    tool = "observe_compact" if compact else "observe"
    res = run_action_to_completion(client, tool, {}, timeout=timeout)
    if not isinstance(res, dict) or res.get("state") != "returned":
        return {"ok": False, "receipt": res}
    raw = res.get("result")
    if isinstance(raw, dict):
        return {"ok": True, "observation": raw, "receipt": res}
    if isinstance(raw, str):
        try:
            parsed = json.loads(raw)
            if isinstance(parsed, dict):
                return {"ok": True, "observation": parsed, "receipt": res}
        except ValueError:
            pass
    return {"ok": False, "receipt": res}


def organize_and_wait(client, timeout=30.0):
    """Run inventory compaction and deterministically wait until idle before container interactions."""
    res = run_action_to_completion(client, "organize_inventory", {}, timeout=timeout)
    if not isinstance(res, dict) or res.get("state") != "returned":
        return {"ok": False, "receipt": res}
    idle = wait_idle(client, timeout=timeout)
    return {"ok": bool(idle.get("idle")), "receipt": res, "idle_check": idle}


def client_module():
    if not FORGE_CLIENT.is_file():
        raise FileNotFoundError(f"Missing Forge harness-client.py at {FORGE_CLIENT}")
    spec = importlib.util.spec_from_file_location("companion_harness_client", FORGE_CLIENT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def instance_client(module, connection):
    client = module.Client(connection)
    if client.connection.get("platform") != PLATFORM:
        raise ValueError("The selected instance does not expose the NeoForge Phase 1 Harness")
    server_instance = str(client.connection.get("server_instance") or "").strip()
    if not server_instance:
        raise ValueError("Discovery file is missing required server_instance")
    token = str(client.connection.get("token") or "").strip()
    if not token:
        raise ValueError("Discovery file is missing required token")
    return client


def _call_top_level_mcp(client, tool_name, raw_args):
    args = dict(raw_args or {})
    needs_lease = tool_name in LEASED_MCP_TOOLS
    if needs_lease and not args.get("lease"):
        lease = str(client.state.get("lease") or "").strip()
        if not lease:
            conn_resp = client.call("connect", lease=False)
            lease = str(conn_resp.get("lease") or "").strip()
            if lease:
                client.state["lease"] = lease
                client.save()
        if not lease:
            raise ValueError(f"Active lease is required for {tool_name}; run connect first")
        args["lease"] = lease
    res = client.rpc("tools/call", {"name": tool_name, "arguments": args})
    if res.get("isError"):
        detail = res.get("structuredContent") or res.get("content", [{}])[0].get("text", "MCP error")
        raise RuntimeError(json.dumps(detail, ensure_ascii=False) if isinstance(detail, dict) else str(detail))
    text = res["content"][0]["text"]
    return json.loads(text)


def verified_mention(client, payload):
    result = client.rpc("tools/call", {"name": "mentions", "arguments": {}})
    if result.get("isError"):
        raise ValueError("Harness is stopped or disconnected")
    page = json.loads(result["content"][0]["text"])
    expected_instance = client.connection.get("server_instance")
    if page.get("server_instance") != expected_instance:
        raise ValueError("Discovery file belongs to another Harness run")
    for field in ("scope", "epoch", "server_instance"):
        if page.get(field) != payload.get(field):
            raise ValueError("Wake does not belong to the active Harness scope")
    events = page.get("events")
    if events is None:
        events = page.get("mentions", [])
    for event in events:
        if event.get("mention_id") == payload.get("mention_id"):
            role = str(event.get("role") or (event.get("sender") or {}).get("role") or "")
            trust = str(event.get("trust") or "")
            if trust in VERIFIED_TRUSTS and role in AUTHORIZED_WORK_ROLES:
                return event
    raise ValueError("Mention is unavailable or no longer authorized")


def wake_handler(module, connection, token, host, port):
    delivered = OrderedDict()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def reply(self, status, data):
            raw = json.dumps(data, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(raw)

        def do_POST(self):
            self.connection.settimeout(4)
            if self.headers.get("Origin") or self.headers.get("Host") != f"{host}:{port}":
                self.reply(403, {"accepted": False})
                return
            actual = self.headers.get("Authorization", "").encode("utf-8")
            if not hmac.compare_digest(actual, f"Bearer {token}".encode("utf-8")):
                self.reply(401, {"accepted": False})
                return
            if self.path not in ("/wake", "/probe"):
                self.reply(404, {"accepted": False})
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 <= length <= 16_384:
                    self.reply(413, {"accepted": False})
                    return
                payload = json.loads(self.rfile.read(length)) if length else {}
                if not isinstance(payload, dict):
                    raise ValueError("Invalid payload")
                client = instance_client(module, connection)
                if self.path == "/probe":
                    status = client.call("status", lease=False)
                    if status.get("server_instance") != client.connection.get("server_instance"):
                        raise ValueError("Not the selected Harness")
                    self.reply(200, {"ok": True, "capability": "ACTIVE_WAKE", "model_calls": 0})
                    return
                if payload.get("platform") != PLATFORM or payload.get("event") != "player_mention":
                    raise ValueError("Unexpected wake type")
                event = verified_mention(client, payload)
            except (OSError, RuntimeError, ValueError, KeyError, TypeError, IndexError):
                self.reply(403, {"accepted": False, "error": "wake_verification_failed"})
                return

            mention_id = event["mention_id"]
            duplicate = mention_id in delivered
            if not duplicate:
                delivered[mention_id] = True
                if len(delivered) > 256:
                    delivered.popitem(last=False)
                print(
                    json.dumps(
                        {
                            "event": "wake_delivered",
                            "scope": event.get("scope"),
                            "epoch": event.get("epoch"),
                            "mention_id": mention_id,
                            "sender_uuid": event.get("sender_uuid", ""),
                            "kind": event.get("kind", ""),
                        },
                        ensure_ascii=False,
                    ),
                    flush=True,
                )
            self.reply(
                200,
                {
                    "accepted": True,
                    "duplicate": duplicate,
                    "stage": "DELIVERED",
                    "capability": "ACTIVE_WAKE",
                    "model_calls": 0,
                    "mention_id": mention_id,
                },
            )

    return Handler


def _contract_version(data, default=0):
    if not isinstance(data, dict):
        return default
    raw = data.get("contract_version")
    if raw is None or isinstance(raw, bool):
        return default
    try:
        return int(raw)
    except (TypeError, ValueError):
        return default


def _has_wake_config(cfg):
    return (
        isinstance(cfg, dict)
        and isinstance(cfg.get("wake_url"), str)
        and bool(cfg["wake_url"].strip())
        and isinstance(cfg.get("wake_token"), str)
        and bool(cfg["wake_token"].strip())
    )


def _load_wake_config(connection):
    connection_path = Path(connection)
    conn_version = 0
    if connection_path.is_file():
        conn_version = _contract_version(json.loads(connection_path.read_text(encoding="utf-8")), 0)

    neo_path = connection_path.with_name("harness-neo.json")
    neo_cfg = json.loads(neo_path.read_text(encoding="utf-8")) if neo_path.is_file() else None

    settings_path = connection_path.with_name("settings.json")
    settings_raw = json.loads(settings_path.read_text(encoding="utf-8")) if settings_path.is_file() else None
    settings_cfg = None
    if isinstance(settings_raw, dict):
        settings_cfg = {
            "wake_url": settings_raw.get("harnessWakeEndpoint", ""),
            "wake_token": settings_raw.get("harnessWakeToken", ""),
        }
        if "contract_version" in settings_raw:
            settings_cfg["contract_version"] = settings_raw["contract_version"]

    if neo_cfg is None and settings_cfg is None:
        raise FileNotFoundError("Missing harness-neo.json and settings.json")
    if neo_cfg is None:
        return settings_cfg
    if settings_cfg is None:
        return neo_cfg

    if _has_wake_config(settings_cfg) and not _has_wake_config(neo_cfg):
        return settings_cfg
    if _has_wake_config(neo_cfg) and not _has_wake_config(settings_cfg):
        return neo_cfg

    neo_ver = _contract_version(neo_cfg, 1)
    # Active settings.json targets the live mod contract unless explicitly tagged otherwise.
    settings_ver = _contract_version(settings_raw, conn_version if conn_version > 0 else 2)
    neo_rank = (neo_ver >= conn_version, neo_ver, 0)
    settings_rank = (settings_ver >= conn_version, settings_ver, 1)
    return settings_cfg if settings_rank >= neo_rank else neo_cfg


def wake_bridge(module, connection):
    config = _load_wake_config(connection)
    endpoint = urlsplit(config["wake_url"])
    token = config["wake_token"]
    if (
        endpoint.scheme != "http"
        or endpoint.hostname != "127.0.0.1"
        or not endpoint.port
        or endpoint.username
        or endpoint.password
        or endpoint.path != "/wake"
        or endpoint.query
        or endpoint.fragment
        or not isinstance(token, str)
        or not token.strip()
    ):
        raise ValueError("Expected a loopback wake_url ending in /wake and a local wake_token")
    handler = wake_handler(module, connection, token.strip(), endpoint.hostname, endpoint.port)
    with HTTPServer((endpoint.hostname, endpoint.port), handler) as server:
        print(f"NeoForge wake receiver listening on {endpoint.hostname}:{endpoint.port}", flush=True)
        server.serve_forever()


def _parse_cli_args(rest):
    p = argparse.ArgumentParser(add_help=False)
    p.add_argument("--args", default=None)
    p.add_argument("--args-file", type=Path, default=None)
    p.add_argument("--json", action="store_true")
    known, unknown = p.parse_known_args(rest)
    if known.args_file is not None:
        raw = json.loads(known.args_file.read_text(encoding="utf-8"))
    elif known.args is not None:
        raw = json.loads(known.args)
    else:
        raw = {}
    if not isinstance(raw, dict):
        raise ValueError("Expected JSON object for --args")
    if unknown:
        raise ValueError("Unrecognized arguments for top-level MCP tool: " + " ".join(unknown))
    return raw


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--instance", type=Path, help="Game instance directory")
    selection.add_argument("--connection", type=Path, help="Harness connection JSON")
    parser.add_argument(
        "command",
        nargs=argparse.REMAINDER,
        help="status, connect, mentions, work_journal, claim_work, action, stop, wake-bridge, etc.",
    )
    args = parser.parse_args()
    connection = (
        args.connection.resolve()
        if args.connection
        else (args.instance or DEFAULT_INSTANCE).resolve()
        / "config"
        / "logistics-companion"
        / "harness-connection.json"
    )
    module = client_module()
    try:
        if args.command == ["wake-bridge"]:
            wake_bridge(module, connection)
            return 0
        if not args.command or any(item.startswith("--connection") for item in args.command):
            parser.error("Provide a Harness command and select its connection with --instance or --connection")
        client = instance_client(module, connection)
        cmd = args.command[0]
        rest = args.command[1:]
        if cmd in ("mentions", "work_journal", "claim_work", "accept_mention_work", "complete_mention_task", "reply_to_mention", "wait_events"):
            parsed_args = _parse_cli_args(rest)
            out = _call_top_level_mcp(client, cmd, parsed_args)
            print(json.dumps(out, ensure_ascii=False, indent=2))
            return 0
        if cmd in GAME_ACTION_TOOLS:
            return module.run(["--connection", str(connection), "action", cmd, *rest])
        return module.run(["--connection", str(connection), *args.command])
    except KeyboardInterrupt:
        return 0
    except (OSError, RuntimeError, ValueError, KeyError, TypeError) as failure:
        print(
            json.dumps(
                {
                    "error": type(failure).__name__,
                    "message": str(failure) or "Check the selected instance and local Harness settings",
                },
                ensure_ascii=False,
            )
        )
        return 1


if __name__ == "__main__":
    sys.exit(main())
