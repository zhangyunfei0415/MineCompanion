import importlib.util
import json
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('bridge', HERE / 'harness-wake-bridge-neo.py')
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)

EVENT = {'mention_id': 'm1', 'trust': 'VERIFIED_PLAYER_CHAT', 'role': 'MEMBER',
         'scope': 's', 'epoch': 1, 'server_instance': 'run'}
PAYLOAD = {'platform': 'neoforge-1.21.1', 'event': 'player_mention', 'mention_id': 'm1',
           'scope': 's', 'epoch': 1, 'server_instance': 'run', 'work_id': 'w1'}


class MockHarness(BaseHTTPRequestHandler):
    def log_message(self, *args): pass

    def do_POST(self):
        req = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        name = req['params']['name']
        data = ({'server_instance': 'run', 'epoch': 1, 'server_scope': 's', 'dimension': 'd'}
                if name == 'status' else {'events': [EVENT], 'scope': 's', 'epoch': 1, 'server_instance': 'run'}
                if name == 'mentions' else {'state': 'returned', 'tool': name})
        raw = json.dumps({'jsonrpc': '2.0', 'id': req['id'], 'result': {'content': [{'text': json.dumps(data)}]}}).encode()
        self.send_response(200); self.send_header('Content-Length', str(len(raw))); self.end_headers(); self.wfile.write(raw)


class HarnessTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(dir=HERE)
        cls.server = ThreadingHTTPServer(('127.0.0.1', 0), MockHarness)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.connection = Path(cls.tmp.name) / 'harness-connection.json'
        cls.connection.write_text(json.dumps({'url': f'http://127.0.0.1:{cls.server.server_port}/mcp',
                                              'token': 'local', 'platform': bridge.neo.PLATFORM,
                                              'server_instance': 'run'}), encoding='utf-8')

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown(); cls.server.server_close(); cls.tmp.cleanup()

    def test_client_status(self):
        result = subprocess.run([sys.executable, '-X', 'utf8', str(HERE / 'harness-neoforge.py'),
                                 '--connection', str(self.connection), 'status', '--json'],
                                capture_output=True, text=True, encoding='utf-8')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout)['server_instance'], 'run')

    def test_game_tool_commands_use_action_envelope(self):
        for name in ('work_journal', 'claim_work', 'complete_mention_task', 'chest_receipt',
                     'open_nearby_storage', 'close_storage'):
            with self.subTest(name=name):
                result = subprocess.run([sys.executable, '-X', 'utf8', str(HERE / 'harness-neoforge.py'),
                                         '--connection', str(self.connection), name, '--args', '{}'],
                                        capture_output=True, text=True, encoding='utf-8')
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(json.loads(result.stdout)['tool'], 'action')

    def test_bridge_http_probe_and_duplicate(self):
        state = bridge.Bridge(self.connection, 'secret')
        server = bridge.start_server(0, state)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        def post(path, payload, token='secret'):
            req = urllib.request.Request(f'http://127.0.0.1:{server.server_port}/{path}',
                data=json.dumps(payload).encode(), headers={'Authorization': 'Bearer ' + token})
            return json.load(urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req))
        try:
            self.assertEqual(post('probe', {})['model_calls'], 0)
            self.assertFalse(post('wake', PAYLOAD)['duplicate'])
            self.assertTrue(post('wake', PAYLOAD)['duplicate'])
            with self.assertRaises(urllib.error.HTTPError) as error: post('wake', PAYLOAD, 'bad')
            error.exception.close()
        finally:
            server.shutdown(); server.server_close()

    def test_failed_spawn_does_not_poison_ids(self):
        state = bridge.Bridge(self.connection, 'secret', 'codex', 'missing')
        with patch.object(bridge.subprocess, 'Popen', side_effect=OSError):
            with self.assertRaises(OSError): state.wake(PAYLOAD)
        self.assertFalse(state.seen_work_ids); self.assertFalse(state.seen_mention_ids)
        with patch.object(bridge.subprocess, 'Popen'):
            self.assertFalse(state.wake(PAYLOAD)['duplicate'])


if __name__ == '__main__':
    unittest.main(verbosity=2)
