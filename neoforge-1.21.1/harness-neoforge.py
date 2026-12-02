"""Run the existing Harness CLI or a local Phase 1 wake receiver for a selected game instance."""

import argparse
import hmac
import importlib.util
import json
import sys
from collections import OrderedDict
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import urlsplit


PLATFORM = "neoforge-1.21.1"
DEFAULT_INSTANCE = Path(r"D:\123\.minecraft\versions\All the Mods 10")
FORGE_CLIENT = Path(__file__).resolve().parents[1] / "companion-mod" / "harness-client.py"


def client_module():
    spec = importlib.util.spec_from_file_location("companion_harness_client", FORGE_CLIENT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def instance_client(module, connection):
    client = module.Client(connection)
    if client.connection.get("platform") != PLATFORM:
        raise ValueError("The selected instance does not expose the NeoForge Phase 1 Harness")
    return client


def verified_mention(client, payload):
    result = client.rpc("tools/call", {"name": "mentions", "arguments": {}})
    if result.get("isError"):
        raise ValueError("Harness is stopped or disconnected")
    page = json.loads(result["content"][0]["text"])
    for field in ("scope", "epoch", "server_instance"):
        if page[field] != payload.get(field):
            raise ValueError("Wake does not belong to the active Harness scope")
    if page["server_instance"] != client.connection.get("server_instance"):
        raise ValueError("Discovery file belongs to another Harness run")
    for event in page["events"]:
        if event["mention_id"] == payload.get("mention_id"):
            if event["trust"] == "VERIFIED_PLAYER_CHAT" and event["role"] == "MEMBER":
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
                    if status["server_instance"] != client.connection.get("server_instance"):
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
                print(json.dumps({
                    "event": "wake_delivered",
                    "scope": event["scope"],
                    "epoch": event["epoch"],
                    "mention_id": mention_id,
                    "sender_uuid": event["sender_uuid"],
                    "kind": event["kind"],
                }, ensure_ascii=False), flush=True)
            self.reply(200, {
                "accepted": True,
                "duplicate": duplicate,
                "stage": "DELIVERED",
                "capability": "ACTIVE_WAKE",
                "model_calls": 0,
                "mention_id": mention_id,
            })

    return Handler


def wake_bridge(module, connection):
    config = json.loads(connection.with_name("harness-neo.json").read_text(encoding="utf-8"))
    endpoint = urlsplit(config["wake_url"])
    token = config["wake_token"]
    if (endpoint.scheme != "http" or endpoint.hostname != "127.0.0.1"
            or not endpoint.port or endpoint.username or endpoint.password
            or endpoint.path != "/wake" or endpoint.query or endpoint.fragment
            or not isinstance(token, str) or not token.strip()):
        raise ValueError("Expected a loopback wake_url ending in /wake and a local wake_token")
    handler = wake_handler(module, connection, token.strip(), endpoint.hostname, endpoint.port)
    with HTTPServer((endpoint.hostname, endpoint.port), handler) as server:
        print(f"NeoForge wake receiver listening on {endpoint.hostname}:{endpoint.port}", flush=True)
        server.serve_forever()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--instance", type=Path, help="Game instance directory")
    selection.add_argument("--connection", type=Path, help="Harness connection JSON")
    parser.add_argument("command", nargs=argparse.REMAINDER,
                        help="status, connect, tools, events, action, stop, wake-bridge, etc.")
    args = parser.parse_args()
    connection = (args.connection.resolve() if args.connection else
                  (args.instance or DEFAULT_INSTANCE).resolve() / "config" / "logistics-companion" / "harness-connection.json")
    module = client_module()
    try:
        if args.command == ["wake-bridge"]:
            wake_bridge(module, connection)
            return 0
        if not args.command or any(item.startswith("--connection") for item in args.command):
            parser.error("Provide a Harness command and select its connection with --instance")
        instance_client(module, connection)
        if args.command[0] in {"work_journal", "claim_work", "complete_mention_task", "chest_receipt", "open_nearby_storage", "close_storage"}:
            # These are game tools, so use the existing action envelope and receipt semantics.
            return module.run(["--connection", str(connection), "action", *args.command])
        return module.run(["--connection", str(connection), *args.command])
    except KeyboardInterrupt:
        return 0
    except (OSError, ValueError, KeyError, TypeError) as failure:
        print(json.dumps({"error": type(failure).__name__, "message": "Check the selected instance and local Harness settings"}))
        return 1


if __name__ == "__main__":
    sys.exit(main())
