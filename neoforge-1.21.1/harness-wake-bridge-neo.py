#!/usr/bin/env python3
"""Loopback NeoForge wake receiver. Spawn indicates delivery, not task completion."""
import argparse
import hmac
import importlib.util
import json
import shutil
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('neo_client', HERE / 'harness-neoforge.py')
neo = importlib.util.module_from_spec(spec)
spec.loader.exec_module(neo)


class Bridge:
    def __init__(self, connection, token, backend='notify-only', command=None):
        if not token:
            raise ValueError('A wake token is required')
        self.connection, self.token, self.backend = Path(connection), token, backend
        self.command = command
        self.seen_work_ids, self.seen_mention_ids = set(), set()
        self.lock = threading.Lock()

    def wake(self, payload):
        if not isinstance(payload, dict) or payload.get('platform') != neo.PLATFORM or payload.get('event') != 'player_mention':
            raise ValueError('Unexpected wake type')
        client = neo.instance_client(neo.client_module(), self.connection)
        event = neo.verified_mention(client, payload)
        work = str(payload.get('work_id') or '')
        mention = str(event['mention_id'])
        # Include the scope and server run in the key: IDs are not globally unique.
        scope = (str(payload.get('server_instance')), str(payload.get('scope')), str(payload.get('epoch')))
        wk, mk = (*scope, work), (*scope, mention)
        with self.lock:
            if (work and wk in self.seen_work_ids) or mk in self.seen_mention_ids:
                return {'accepted': True, 'duplicate': True, 'stage': 'DELIVERED'}
            if self.backend != 'notify-only':
                executable = self.command or shutil.which('codex' if self.backend == 'codex' else 'dsh')
                if not executable:
                    raise OSError('backend unavailable')
                prompt = ('A verified Minecraft mention is waiting. Inspect the active Harness and its work journal; '
                          'respect the player permissions and verify action receipts. ' +
                          json.dumps({'mention_id': mention, 'work_id': work}, ensure_ascii=False))
                command = ([executable, 'exec', prompt] if self.backend == 'codex'
                           else [executable, '--profile', 'headless', '--json', prompt])
                subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            if work:
                self.seen_work_ids.add(wk)
            self.seen_mention_ids.add(mk)
        return {'accepted': True, 'duplicate': False,
                'stage': 'DELIVERED' if self.backend == 'notify-only' else 'TURN_STARTED'}


def start_server(port, state):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def reply(self, status, data):
            raw = json.dumps(data, ensure_ascii=False).encode('utf-8')
            self.send_response(status)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.send_header('Content-Length', str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_POST(self):
            self.connection.settimeout(4)
            if self.headers.get('Origin') or self.headers.get('Host') != f'127.0.0.1:{self.server.server_port}':
                return self.reply(403, {'accepted': False})
            if not hmac.compare_digest(self.headers.get('Authorization', ''), 'Bearer ' + state.token):
                return self.reply(401, {'accepted': False})
            if self.path not in ('/wake', '/probe'):
                return self.reply(404, {'accepted': False})
            try:
                length = int(self.headers.get('Content-Length', '0'))
                if not 0 <= length <= 16384:
                    return self.reply(413, {'accepted': False})
                payload = json.loads(self.rfile.read(length) or b'{}')
                if self.path == '/probe':
                    client = neo.instance_client(neo.client_module(), state.connection)
                    status = client.call('status', lease=False)
                    if status['server_instance'] != client.connection.get('server_instance'):
                        raise ValueError('Wrong server')
                    return self.reply(200, {'ok': True, 'capability': 'POLL_ONLY' if state.backend == 'notify-only' else 'ACTIVE_WAKE', 'model_calls': 0})
                return self.reply(200, state.wake(payload))
            except (OSError, ValueError, KeyError, TypeError, IndexError, RuntimeError):
                return self.reply(503, {'accepted': False, 'error': 'verification_or_dispatch_failed'})
    return ThreadingHTTPServer(('127.0.0.1', port), Handler)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument('--instance', type=Path, default=None)
    group.add_argument('--connection', type=Path)
    parser.add_argument('--port', type=int, default=25580)
    parser.add_argument('--token', required=True)
    parser.add_argument('--backend', choices=('notify-only', 'codex', 'dsh-headless'), default='notify-only')
    parser.add_argument('--command', help='Backend executable path')
    args = parser.parse_args()
    connection = args.connection or (args.instance or neo.DEFAULT_INSTANCE) / 'config/logistics-companion/harness-connection.json'
    server = start_server(args.port, Bridge(connection, args.token, args.backend, args.command))
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == '__main__':
    main()
