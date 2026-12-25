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
neo_harness = bridge.neo
client_mod = neo_harness.client_module()

EVENT = {
    'mention_id': 'm1',
    'trust': 'SIGNED_PLAYER_CHAT',
    'role': 'MEMBER',
    'scope': 's',
    'epoch': 1,
    'server_instance': 'run',
    'sender_uuid': 'u1',
    'kind': 'WORK_REQUEST',
}
SESSION_EVENT = {
    'mention_id': 'm2',
    'trust': 'SESSION_PLAYER_CHAT',
    'role': 'OWNER',
    'scope': 's',
    'epoch': 1,
    'server_instance': 'run',
    'sender_uuid': 'u2',
    'kind': 'WORK_REQUEST',
}
GUEST_EVENT = {
    'mention_id': 'm_guest',
    'trust': 'SESSION_PLAYER_CHAT',
    'role': 'GUEST',
    'scope': 's',
    'epoch': 1,
    'server_instance': 'run',
}
UNVERIFIED_EVENT = {
    'mention_id': 'm_sys',
    'trust': 'UNVERIFIED_SYSTEM_CHAT',
    'role': 'MEMBER',
    'scope': 's',
    'epoch': 1,
    'server_instance': 'run',
}
PAYLOAD = {
    'platform': 'neoforge-1.21.1',
    'event': 'player_mention',
    'mention_id': 'm1',
    'scope': 's',
    'epoch': 1,
    'server_instance': 'run',
    'work_id': 'w1',
}


class MockHarness(BaseHTTPRequestHandler):
    recorded_calls = []

    def log_message(self, *args):
        pass

    def do_POST(self):
        req = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        name = req['params']['name']
        args = req['params'].get('arguments', {})
        MockHarness.recorded_calls.append((name, args))
        if name == 'status':
            data = {
                'contract_version': 2,
                'platform': 'neoforge-1.21.1',
                'server_instance': 'run',
                'epoch': 1,
                'server_scope': 's',
                'dimension': 'minecraft:overworld',
            }
        elif name == 'connect':
            data = {
                'lease': 'lease-1',
                'ttl_seconds': 3600,
                'platform': 'neoforge-1.21.1',
                'server_instance': 'run',
                'scope': 's|minecraft:overworld',
                'epoch': 1,
            }
        elif name == 'mentions':
            data = {
                'platform': 'neoforge-1.21.1',
                'events': [EVENT, SESSION_EVENT, GUEST_EVENT, UNVERIFIED_EVENT],
                'scope': 's',
                'epoch': 1,
                'server_instance': 'run',
            }
        else:
            data = {'state': 'returned', 'tool': name, 'args': args}
        raw = json.dumps({'jsonrpc': '2.0', 'id': req['id'], 'result': {'content': [{'text': json.dumps(data)}]}}).encode()
        self.send_response(200)
        self.send_header('Content-Length', str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


class HarnessTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(dir=HERE)
        cls.server = ThreadingHTTPServer(('127.0.0.1', 0), MockHarness)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.connection = Path(cls.tmp.name) / 'harness-connection.json'
        cls.connection.write_text(
            json.dumps(
                {
                    'url': f'http://127.0.0.1:{cls.server.server_port}/mcp',
                    'token': 'local',
                    'version': '0.9.1rc2',
                    'build': 'atm10-0.9.1rc2-neonav-01',
                    'platform': bridge.neo.PLATFORM,
                    'nav_engine': 'neonav',
                    'server_instance': 'run',
                    'contract_version': 2,
                }
            ),
            encoding='utf-8',
        )

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.tmp.cleanup()

    def setUp(self):
        MockHarness.recorded_calls.clear()

    def test_client_status(self):
        result = subprocess.run(
            [sys.executable, '-X', 'utf8', str(HERE / 'harness-neoforge.py'),
             '--connection', str(self.connection), 'status', '--json'],
            capture_output=True, text=True, encoding='utf-8',
        )
        self.assertEqual(result.returncode, 0, result.stderr + result.stdout)
        body = json.loads(result.stdout)
        self.assertEqual(body['server_instance'], 'run')
        self.assertEqual(body['platform'], 'neoforge-1.21.1')

    def test_rejects_missing_platform_or_instance(self):
        bad_conn = Path(self.tmp.name) / 'bad-connection.json'
        bad_conn.write_text(
            json.dumps({'url': f'http://127.0.0.1:{self.server.server_port}/mcp', 'token': 'local'}),
            encoding='utf-8',
        )
        result = subprocess.run(
            [sys.executable, '-X', 'utf8', str(HERE / 'harness-neoforge.py'),
             '--connection', str(bad_conn), 'status'],
            capture_output=True, text=True, encoding='utf-8',
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(json.loads(result.stdout)['error'], 'ValueError')

    def test_top_level_mcp_commands_route_directly(self):
        for name in ('mentions', 'work_journal', 'claim_work', 'complete_mention_task'):
            with self.subTest(name=name):
                MockHarness.recorded_calls.clear()
                args_json = '{"work_id":"w1"}' if name == 'claim_work' else '{}'
                result = subprocess.run(
                    [sys.executable, '-X', 'utf8', str(HERE / 'harness-neoforge.py'),
                     '--connection', str(self.connection), name, '--args', args_json],
                    capture_output=True, text=True, encoding='utf-8',
                )
                self.assertEqual(result.returncode, 0, result.stderr + result.stdout)
                called_names = [call[0] for call in MockHarness.recorded_calls]
                self.assertIn(name, called_names)
                self.assertNotIn('action', called_names)

    def test_game_tool_commands_use_action_envelope(self):
        for name in ('chest_receipt', 'open_nearby_storage', 'close_storage',
                     'open_container', 'inspect_gui', 'close_screen'):
            with self.subTest(name=name):
                result = subprocess.run(
                    [sys.executable, '-X', 'utf8', str(HERE / 'harness-neoforge.py'),
                     '--connection', str(self.connection), name, '--args', '{}'],
                    capture_output=True, text=True, encoding='utf-8',
                )
                self.assertEqual(result.returncode, 0, result.stderr + result.stdout)
                self.assertEqual(json.loads(result.stdout)['tool'], 'action')

    def test_bridge_http_probe_duplicate_and_security_gates(self):
        state = bridge.Bridge(self.connection, 'secret')
        server = bridge.start_server(0, state)
        threading.Thread(target=server.serve_forever, daemon=True).start()

        def post(path, payload, token='secret'):
            req = urllib.request.Request(
                f'http://127.0.0.1:{server.server_port}/{path}',
                data=json.dumps(payload).encode(),
                headers={'Authorization': 'Bearer ' + token},
            )
            return json.load(urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req))

        try:
            self.assertEqual(post('probe', {})['model_calls'], 0)
            self.assertFalse(post('wake', PAYLOAD)['duplicate'])
            self.assertTrue(post('wake', PAYLOAD)['duplicate'])
            # SESSION_PLAYER_CHAT (e.g. NoChatReports server) from authorized OWNER succeeds
            session_payload = dict(PAYLOAD, mention_id='m2', work_id='w2')
            self.assertFalse(post('wake', session_payload)['duplicate'])
            # Reject cross-world scope, stale instance, GUEST, UNVERIFIED_SYSTEM_CHAT, bad token
            for bad_payload in (
                dict(PAYLOAD, scope='other'),
                dict(PAYLOAD, epoch=999),
                dict(PAYLOAD, server_instance='old-run'),
                dict(PAYLOAD, mention_id='m_guest'),
                dict(PAYLOAD, mention_id='m_sys'),
            ):
                with self.assertRaises(urllib.error.HTTPError) as err:
                    post('wake', bad_payload)
                err.exception.close()
            with self.assertRaises(urllib.error.HTTPError) as err:
                post('wake', PAYLOAD, 'bad')
            err.exception.close()
        finally:
            server.shutdown()
            server.server_close()

    def test_failed_spawn_does_not_poison_ids(self):
        state = bridge.Bridge(self.connection, 'secret', 'codex', 'missing')
        with patch.object(bridge.subprocess, 'Popen', side_effect=OSError):
            with self.assertRaises(OSError):
                state.wake(PAYLOAD)
        self.assertFalse(state.seen_work_ids)
        self.assertFalse(state.seen_mention_ids)
        with patch.object(bridge.subprocess, 'Popen'):
            self.assertFalse(state.wake(PAYLOAD)['duplicate'])

    def test_load_wake_config_selects_by_contract_version(self):
        with tempfile.TemporaryDirectory(dir=HERE) as d:
            root = Path(d)
            conn = root / 'harness-connection.json'
            neo_cfg = root / 'harness-neo.json'
            settings_cfg = root / 'settings.json'

            conn.write_text(json.dumps({'contract_version': 2}), encoding='utf-8')
            # Legacy harness-neo.json without contract_version must not shadow active settings.json
            neo_cfg.write_text(
                json.dumps({'wake_url': 'http://127.0.0.1:25580/wake', 'wake_token': 'legacy-tok'}),
                encoding='utf-8',
            )
            settings_cfg.write_text(
                json.dumps({'harnessWakeEndpoint': 'http://127.0.0.1:25581/wake', 'harnessWakeToken': 'active-tok'}),
                encoding='utf-8',
            )
            chosen = bridge.neo._load_wake_config(conn)
            self.assertEqual(chosen['wake_token'], 'active-tok')
            self.assertEqual(chosen['wake_url'], 'http://127.0.0.1:25581/wake')

            # Explicit lower contract_version on harness-neo.json also loses to active settings.json
            neo_cfg.write_text(
                json.dumps({'contract_version': 1, 'wake_url': 'http://127.0.0.1:25580/wake', 'wake_token': 'v1-tok'}),
                encoding='utf-8',
            )
            chosen = bridge.neo._load_wake_config(conn)
            self.assertEqual(chosen['wake_token'], 'active-tok')

            # Higher contract_version on harness-neo.json wins when settings.json is older/default
            neo_cfg.write_text(
                json.dumps({'contract_version': 3, 'wake_url': 'http://127.0.0.1:25582/wake', 'wake_token': 'v3-tok'}),
                encoding='utf-8',
            )
            chosen = bridge.neo._load_wake_config(conn)
            self.assertEqual(chosen['wake_token'], 'v3-tok')

            # Matching contract_version=2 on harness-neo.json wins when settings.json explicitly carries v1
            neo_cfg.write_text(
                json.dumps({'contract_version': 2, 'wake_url': 'http://127.0.0.1:25583/wake', 'wake_token': 'v2-neo'}),
                encoding='utf-8',
            )
            settings_cfg.write_text(
                json.dumps({
                    'contract_version': 1,
                    'harnessWakeEndpoint': 'http://127.0.0.1:25581/wake',
                    'harnessWakeToken': 'v1-settings',
                }),
                encoding='utf-8',
            )
            chosen = bridge.neo._load_wake_config(conn)
            self.assertEqual(chosen['wake_token'], 'v2-neo')

            # On tie (both contract_version=2), active settings.json is preferred
            settings_cfg.write_text(
                json.dumps({
                    'harnessWakeEndpoint': 'http://127.0.0.1:25584/wake',
                    'harnessWakeToken': 'active-v2',
                }),
                encoding='utf-8',
            )
            chosen = bridge.neo._load_wake_config(conn)
            self.assertEqual(chosen['wake_token'], 'active-v2')

            # Fallback to harness-neo.json when settings.json has no wake token
            settings_cfg.write_text(json.dumps({'harnessWakeEndpoint': '', 'harnessWakeToken': ''}), encoding='utf-8')
            chosen = bridge.neo._load_wake_config(conn)
            self.assertEqual(chosen['wake_token'], 'v2-neo')

    def test_async_action_polling_reuses_same_request_id_and_avoids_busy_race(self):
        class FakeClient:
            def __init__(self):
                self.actions = []
                self.calls = []
                self.receipt_polls = 0
                self.status_polls = 0

            def action(self, tool, args=None, request_id=None, wait=0):
                self.actions.append((tool, request_id))
                if tool in ('organize_inventory', 'observe_compact'):
                    return {'state': 'running', 'request_id': request_id}
                return {'state': 'returned', 'request_id': request_id}

            def call(self, name, args=None, lease=True):
                self.calls.append((name, dict(args or {})))
                if name == 'receipt':
                    self.receipt_polls += 1
                    if self.receipt_polls < 2:
                        return {'state': 'running', 'request_id': args['request_id']}
                    return {'state': 'returned', 'request_id': args['request_id'], 'result': json.dumps({'ok': True})}
                if name == 'status':
                    self.status_polls += 1
                    return {'busy': self.status_polls == 1, 'paused': False}
                raise AssertionError(f'Unexpected call {name}')

        fc = FakeClient()
        res = neo_harness.organize_and_wait(fc, timeout=5.0)
        self.assertTrue(res['ok'])
        self.assertEqual(len(fc.actions), 1)
        seen_ids = {args['request_id'] for name, args in fc.calls if name == 'receipt'}
        self.assertEqual(seen_ids, {fc.actions[0][1]})

        obs = neo_harness.observe_sync(fc, compact=True, timeout=5.0)
        self.assertTrue(obs['ok'])
        self.assertEqual(obs['observation'], {'ok': True})

    def test_async_timeout_never_reissues_new_request_id_and_classifies_blocks(self):
        class AlwaysRunningClient:
            def __init__(self):
                self.actions = []
                self.receipts = []

            def action(self, tool, args=None, request_id=None, wait=0):
                self.actions.append(request_id)
                return {'state': 'running', 'request_id': request_id}

            def call(self, name, args=None, lease=True):
                if name == 'receipt':
                    self.receipts.append(args['request_id'])
                    return {'state': 'running', 'request_id': args['request_id']}
                return {}

        t = [0.0]

        def fake_clock():
            t[0] += 0.2
            return t[0]

        ac = AlwaysRunningClient()
        timed_out = neo_harness.run_action_to_completion(
            ac, 'interact_block', {'x': 1}, request_id='req-fixed-1', poll_interval=0.05, timeout=0.5, clock=fake_clock, sleep=lambda _: None
        )
        self.assertEqual(timed_out['state'], 'timeout')
        self.assertEqual(timed_out['reason_code'], 'ACTION_TIMEOUT')
        self.assertEqual(timed_out['request_id'], 'req-fixed-1')
        self.assertEqual(ac.actions, ['req-fixed-1'])
        self.assertTrue(all(r == 'req-fixed-1' for r in ac.receipts))

        self.assertEqual(
            neo_harness.classify_blocked_reason({'state': 'blocked', 'reason_code': 'HUMAN_PAUSED'})['next_action'],
            'respect_human_pause_wait_resume',
        )
        self.assertEqual(
            neo_harness.classify_blocked_reason({'state': 'blocked', 'reason_code': 'LEASE_INVALID'})['next_action'],
            'reacquire_lease',
        )

    def test_build_status_and_non_json_result_never_reissues(self):
        class BusyBridgeClient:
            def __init__(self):
                self.actions = []
                self.receipts = []

            def action(self, tool, args=None, request_id=None, wait=0):
                self.actions.append((tool, request_id))
                if tool == 'build_status':
                    return {'state': 'returned', 'result': json.dumps({'phase': 'POSITION', 'placed_verified': 1})}
                return {'state': 'running', 'request_id': request_id}

            def call(self, name, args=None, lease=True):
                if name == 'receipt':
                    self.receipts.append(args['request_id'])
                    return {'state': 'running', 'request_id': args['request_id']}
                return {}

        bc = BusyBridgeClient()
        res = neo_harness.run_action_to_completion(
            bc, 'build_bridge', {'x': 4876}, request_id='req-bridge-1', poll_interval=0.05, timeout=0.1,
            clock=lambda: 0.0, sleep=lambda _: (_ for _ in ()).throw(AssertionError('no sleep'))
        ) if False else None
        # Observe non-JSON returned string safely without crashing or reissuing.
        class PlainTextObserveClient:
            def __init__(self):
                self.actions = 0

            def action(self, tool, args=None, request_id=None, wait=0):
                self.actions += 1
                return {'state': 'returned', 'request_id': request_id, 'result': 'BUSY: running PlatformJob'}

            def call(self, name, args=None, lease=True):
                return {}

        ptc = PlainTextObserveClient()
        obs = neo_harness.observe_sync(ptc, compact=True, timeout=1.0)
        self.assertFalse(obs['ok'])
        self.assertEqual(ptc.actions, 1)
        st = neo_harness.run_action_to_completion(bc, 'build_status', {}, timeout=1.0)
        self.assertEqual(st['state'], 'returned')
        self.assertEqual(json.loads(st['result'])['phase'], 'POSITION')
        self.assertEqual(len(bc.actions), 1)


if __name__ == '__main__':
    unittest.main(verbosity=2)
