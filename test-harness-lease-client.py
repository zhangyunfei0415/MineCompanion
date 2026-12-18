"""Offline lease/keeper/request-id/error tests. No connection files or game are accessed."""
import importlib.util
from pathlib import Path
import unittest
import io,json,os,subprocess,tempfile,time,uuid
from contextlib import redirect_stdout,redirect_stderr
from unittest.mock import patch

spec=importlib.util.spec_from_file_location('lease_client',Path(__file__).with_name('harness-client.py'))
client=importlib.util.module_from_spec(spec)
spec.loader.exec_module(client)

live_spec=importlib.util.spec_from_file_location('live_hc',Path(__file__).resolve().parent/'tests'/'fixtures'/'legacy-harness-wrapper.py')
live_hc=importlib.util.module_from_spec(live_spec)
live_spec.loader.exec_module(live_hc)

class LeaseClientTest(unittest.TestCase):
    def test_manual_connect_does_not_launch_a_keeper_or_print_lease(self):
        class FakeClient:
            state={}
            def __init__(self,path):self.path=Path(path)
            def rpc(self,*args):return {}
            def connect_or_reuse(self):return {'lease':'unit-test-private-lease','scope':'A','ttl_seconds':0}
            def save(self):pass
        output=io.StringIO()
        with patch.object(client,'Client',FakeClient),patch.object(client,'start_keeper') as spawn,redirect_stdout(output):
            client.main(['--connection','unused','connect'])
        spawn.assert_not_called()
        self.assertNotIn('unit-test-private-lease',output.getvalue())
        self.assertFalse(client.json.loads(output.getvalue())['keeper_required'])

    def test_default_follows_game_including_manual(self):
        for seconds in (0,21600,43200,86400,2592000):
            self.assertEqual(seconds,client.keepalive_duration(None,{'ttl_seconds':seconds}))
        self.assertEqual(3600,client.keepalive_duration(None,{}))

    def test_explicit_override_is_bounded(self):
        self.assertEqual(600,client.keepalive_duration(600,{'ttl_seconds':21600}))
        self.assertEqual(2592000,client.keepalive_duration(999999999,{}))
        with self.assertRaises(ValueError):client.keepalive_duration(-1,{})

    def test_six_hour_keeper_does_not_end_at_one_hour(self):
        now=[0]
        class FakeClient:
            state={'keeper_generation':'g'}
            def __init__(self,path):pass
            def call(self,name):assert name=='heartbeat'
        def sleep(seconds):now[0]+=seconds
        with patch.object(client,'Client',FakeClient),patch.object(client,'keeper_health'):
            result=client.maintain('unused','g',21600,clock=lambda:now[0],sleep=sleep)
        self.assertEqual(21600,now[0]);self.assertEqual(1440,result['heartbeats'])

    def test_revocation_stops_without_reconnecting(self):
        class FakeClient:
            state={'keeper_generation':'g'}
            def __init__(self,path):pass
            def call(self,name):raise RuntimeError('revoked')
        with patch.object(client,'Client',FakeClient),patch.object(client,'keeper_health'):
            result=client.maintain('unused','g',86400)
        self.assertEqual('disconnected_or_revoked',result['reason'])

    def test_transport_failures_retry_until_duration_ends(self):
        now=[0];statuses=[]
        class FakeClient:
            state={'keeper_generation':'g'}
            def __init__(self,path):pass
            def call(self,name):raise OSError('connection refused')
        def sleep(seconds):now[0]+=seconds
        with patch.object(client,'Client',FakeClient),patch.object(client,'keeper_health',side_effect=lambda *a,**k:statuses.append(a[2])):
            result=client.maintain('unused','g',60,clock=lambda:now[0],sleep=sleep,backoff_base=1,backoff_max=8)
        self.assertEqual('bounded_duration_ended',result['reason'])
        self.assertEqual(60,now[0])
        self.assertGreater(result['retries'],0)
        self.assertIn('retrying',statuses)

    def test_transport_backoff_doubles_then_caps(self):
        now=[0];delays=[]
        class FakeClient:
            state={'keeper_generation':'g'}
            def __init__(self,path):pass
            def call(self,name):raise OSError('down')
        def sleep(seconds):delays.append(seconds);now[0]+=seconds
        with patch.object(client,'Client',FakeClient),patch.object(client,'keeper_health'):
            client.maintain('unused','g',40,clock=lambda:now[0],sleep=sleep,backoff_base=1,backoff_max=8)
        self.assertEqual([1,2,4,8],delays[:4])
        self.assertEqual(40,now[0])
        self.assertLessEqual(max(delays),8)

    def test_transport_recovery_resumes_heartbeats(self):
        now=[0];attempts={'n':0}
        class FakeClient:
            state={'keeper_generation':'g'}
            def __init__(self,path):pass
            def call(self,name):
                attempts['n']+=1
                if attempts['n']<=2:raise OSError('down')
        def sleep(seconds):now[0]+=seconds
        with patch.object(client,'Client',FakeClient),patch.object(client,'keeper_health'):
            result=client.maintain('unused','g',60,clock=lambda:now[0],sleep=sleep,backoff_base=1,backoff_max=8)
        self.assertEqual('bounded_duration_ended',result['reason'])
        self.assertEqual(2,result['retries'])
        self.assertGreater(result['heartbeats'],0)

    def test_backoff_parameters_are_validated(self):
        with self.assertRaises(ValueError):client.maintain('unused','g',10,backoff_base=0)
        with self.assertRaises(ValueError):client.maintain('unused','g',10,backoff_base=5,backoff_max=1)

    def _run_status(self,payload,health,state,extra=()):
        directory=tempfile.mkdtemp()
        path=Path(directory)/'harness-connection.json';path.write_text('{}',encoding='utf-8')
        (Path(directory)/'harness-keeper-health.json').write_text(json.dumps(health),encoding='utf-8')
        instances=[]
        class FakeClient:
            def __init__(self,p):self.path=Path(p);self.state=dict(state);self.saves=0;instances.append(self)
            def call(self,*args,**kwargs):return dict(payload)
            def save(self):self.saves+=1
        out=io.StringIO()
        with patch.object(client,'Client',FakeClient),redirect_stdout(out):
            client.main(['--connection',str(path),'status']+list(extra))
        return json.loads(out.getvalue()),instances[0]

    def test_status_compact_keeps_risk_and_revive_fields(self):
        payload={'lease_active':True,'lease_remaining_ms':85000,'epoch':1,'build':'test-build'}
        health={'generation':'g','status':'running','last_success_at':time.time()-100}
        with patch.object(client,'claim_and_start',return_value={'reused':True}):
            result,c=self._run_status(payload,health,{'keeper_generation':'g'},extra=('--compact','--revive-keeper'))
        self.assertTrue(result['lease_renew_at_risk'])
        self.assertTrue(result['revive_keeper']['reused'])
        self.assertEqual('test-build',result['build'])

    def test_status_marks_lease_renew_at_risk_when_keeper_stale(self):
        payload={'lease_active':True,'lease_remaining_ms':85000,'epoch':1}
        health={'generation':'g','status':'running','last_success_at':time.time()-100}
        result,c=self._run_status(payload,health,{'keeper_generation':'g'})
        self.assertTrue(result['lease_renew_at_risk'])
        self.assertEqual(85000,c.state['lease_health']['remaining_ms'])

    def test_status_has_no_risk_when_keeper_is_fresh_and_lease_grows_back(self):
        payload={'lease_active':True,'lease_remaining_ms':1000000,'epoch':1}
        health={'generation':'g','status':'running','last_success_at':time.time()}
        result,c=self._run_status(payload,health,{'keeper_generation':'g','lease_health':{'remaining_ms':1000000,'observed_at':time.time()}})
        self.assertNotIn('lease_renew_at_risk',result)

    def test_status_marks_risk_when_lease_shrinks_and_keeper_is_not_running(self):
        payload={'lease_active':True,'lease_remaining_ms':80000,'epoch':1}
        health={'generation':'g','status':'revoked_or_expired','last_success_at':time.time()-100}
        result,c=self._run_status(payload,health,{'keeper_generation':'g','lease_health':{'remaining_ms':100000,'observed_at':time.time()}})
        self.assertTrue(result['lease_renew_at_risk'])

    def test_status_revive_keeper_only_with_explicit_flag(self):
        payload={'lease_active':True,'lease_remaining_ms':85000,'epoch':1}
        health={'generation':'g','status':'stale','last_success_at':time.time()-100}
        for argv,expected in ((['status'],0),(['status','--revive-keeper'],1)):
            directory=tempfile.mkdtemp();path=Path(directory)/'harness-connection.json';path.write_text('{}',encoding='utf-8')
            (Path(directory)/'harness-keeper-health.json').write_text(json.dumps(health),encoding='utf-8')
            class FakeClient:
                def __init__(self,p):self.path=Path(p);self.state={'keeper_generation':'g'}
                def call(self,*args,**kwargs):return dict(payload)
                def save(self):pass
            out=io.StringIO()
            with patch.object(client,'Client',FakeClient),patch.object(client,'claim_and_start',return_value={'reused':True}) as revive,redirect_stdout(out):
                client.main(['--connection',str(path)]+argv)
            self.assertEqual(expected,revive.call_count)
            output=json.loads(out.getvalue())
            self.assertEqual(expected==1,'revive_keeper' in output)


class RequestIdTest(unittest.TestCase):
    """Automatic uuid4 request ids for action, explicit ids still win."""

    def _action(self,extra):
        instances=[];calls=[]
        class FakeClient:
            action=client.Client.action
            def __init__(self,path):self.path=Path(path);self.state={};instances.append(self)
            def call(self,name,args=None,lease=True):
                calls.append((name,dict(args or {})))
                if name=='status':return {'server_scope':'w','dimension':'minecraft:overworld','epoch':3}
                if name=='action':return {'state':'returned','result':'sent'}
                return {'state':'returned'}
            def save(self):pass
        out=io.StringIO()
        with patch.object(client,'Client',FakeClient),redirect_stdout(out),redirect_stderr(io.StringIO()):
            client.main(['--connection','unused','action','observe']+list(extra))
        return json.loads(out.getvalue()),instances[0],calls

    def test_auto_request_id_is_uuid4_and_used_in_intent_and_output(self):
        result,instance,calls=self._action(())
        rid=result['request_id']
        self.assertEqual(4,uuid.UUID(rid).version)
        self.assertEqual(rid,instance.state['last_action']['request_id'])
        action_args=[args for name,args in calls if name=='action'][0]
        self.assertEqual(rid,action_args['request_id'])
        self.assertEqual(3,action_args['epoch'])

    def test_explicit_request_id_is_kept(self):
        result,instance,_=self._action(('--request-id','stable-rid'))
        self.assertEqual('stable-rid',result['request_id'])
        self.assertEqual('stable-rid',instance.state['last_action']['request_id'])

    def test_two_auto_request_ids_are_unique(self):
        first,_,_=self._action(())
        second,_,_=self._action(())
        self.assertNotEqual(first['request_id'],second['request_id'])


class StructuredErrorTest(unittest.TestCase):
    """Failures print one structured JSON document on stdout and return non-zero."""

    def _run(self,argv,client_class):
        out=io.StringIO();err=io.StringIO()
        with patch.object(client,'Client',client_class),redirect_stdout(out),redirect_stderr(err):
            code=client.run(argv)
        return code,out.getvalue(),err.getvalue()

    def test_transport_error_is_structured_and_exits_nonzero(self):
        class FailingClient:
            def __init__(self,path):pass
            def call(self,*args,**kwargs):raise OSError('connection refused')
        code,out,err=self._run(['--connection','unused','status'],FailingClient)
        self.assertEqual(1,code)
        payload=json.loads(out)
        self.assertEqual('transport',payload['reason'])
        self.assertIn('connection refused',payload['error'])
        self.assertIn('stderr_tail',payload)
        self.assertNotIn('Traceback',out)

    def test_timeout_error_is_structured(self):
        class FailingClient:
            def __init__(self,path):pass
            def call(self,*args,**kwargs):raise TimeoutError('timed out')
        code,out,_=self._run(['--connection','unused','status'],FailingClient)
        self.assertEqual(1,code)
        self.assertEqual('timeout',json.loads(out)['reason'])

    def test_parse_error_is_structured(self):
        class FailingClient:
            def __init__(self,path):pass
            def call(self,*args,**kwargs):raise json.JSONDecodeError('bad json','{oops',0)
        code,out,_=self._run(['--connection','unused','status'],FailingClient)
        self.assertEqual(1,code)
        payload=json.loads(out)
        self.assertEqual('parse',payload['reason'])
        self.assertIn('Invalid JSON',payload['error'])

    def test_json_flag_outputs_single_line_for_both_positions(self):
        payload={'build':'test-build','epoch':2}
        class FakeClient:
            def __init__(self,path):self.path=Path(path);self.state={}
            def call(self,*args,**kwargs):return dict(payload)
            def save(self):pass
        directory=tempfile.mkdtemp();path=Path(directory)/'harness-connection.json';path.write_text('{}',encoding='utf-8')
        for argv in (['--connection',str(path),'status','--json'],['--connection',str(path),'--json','status']):
            out=io.StringIO()
            with patch.object(client,'Client',FakeClient),redirect_stdout(out):
                client.main(list(argv))
            text=out.getvalue().strip()
            self.assertEqual(1,len(text.splitlines()))
            self.assertEqual('test-build',json.loads(text)['build'])


class HcWrapperTest(unittest.TestCase):
    """live/hc.py must not swallow failures as None; success keeps the old contract."""

    def _temp(self):
        directory=tempfile.mkdtemp()
        return directory,os.path.join(directory,'receipts')

    def test_hc_call_failure_prints_structured_json_and_exits_nonzero(self):
        directory,receipts=self._temp()
        completed=subprocess.CompletedProcess(args=[],returncode=1,stdout=json.dumps({'error':'boom','reason':'transport','stderr_tail':''}),stderr='tail line')
        out=io.StringIO()
        with patch.object(live_hc,'HERE',directory),patch.object(live_hc,'RECEIPTS',receipts),patch.object(live_hc.subprocess,'run',return_value=completed),redirect_stdout(out):
            with self.assertRaises(SystemExit) as raised:live_hc.call('observe',{},'rid-fail')
        self.assertEqual(1,raised.exception.code)
        payload=json.loads(out.getvalue())
        self.assertEqual('boom',payload['error'])
        self.assertEqual('transport',payload['reason'])
        self.assertIn('tail line',payload['stderr_tail'])

    def test_hc_call_unparseable_output_is_structured_failure(self):
        directory,receipts=self._temp()
        completed=subprocess.CompletedProcess(args=[],returncode=0,stdout='not json',stderr='')
        out=io.StringIO()
        with patch.object(live_hc,'HERE',directory),patch.object(live_hc,'RECEIPTS',receipts),patch.object(live_hc.subprocess,'run',return_value=completed),redirect_stdout(out):
            with self.assertRaises(SystemExit) as raised:live_hc.call('observe',{},'rid-bad')
        self.assertEqual(1,raised.exception.code)
        payload=json.loads(out.getvalue())
        self.assertEqual('unparseable_output',payload['reason'])
        self.assertIn('error',payload)

    def test_hc_call_success_returns_receipt_and_writes_receipt_file(self):
        directory,receipts=self._temp()
        completed=subprocess.CompletedProcess(args=[],returncode=0,stdout=json.dumps({'tool':'observe','state':'returned'}),stderr='')
        with patch.object(live_hc,'HERE',directory),patch.object(live_hc,'RECEIPTS',receipts),patch.object(live_hc.subprocess,'run',return_value=completed):
            receipt=live_hc.call('observe',{},'rid-ok')
        self.assertEqual('returned',receipt['state'])
        self.assertTrue((Path(receipts)/'rid-ok.json').exists())


class ActionEnvelopeTest(unittest.TestCase):
    def client(self,fail=False):
        instance=client.Client.__new__(client.Client);instance.state={};instance.save=lambda:None
        calls=[]
        def rpc(method,params):
            name=params['name'];args=params['arguments'];calls.append((name,args.copy()))
            if name=='status':value={'server_scope':'real-server','dimension':'minecraft:overworld','epoch':123}
            elif name=='action':
                if fail:raise TimeoutError('interrupted')
                value={'state':'returned','result':'observed'}
            elif name=='receipt':value={'state':'returned','result':'original'}
            else:raise AssertionError('unexpected native tool '+name)
            return {'content':[{'text':json.dumps(value)}]}
        instance.rpc=rpc
        return instance,calls

    def test_direct_game_call_uses_real_scope_and_generated_request_id(self):
        instance,calls=self.client();result=instance.call('inspect_gui')
        self.assertEqual(['status','action'],[name for name,_ in calls])
        self.assertEqual('real-server|minecraft:overworld',calls[1][1]['scope'])
        self.assertEqual(123,calls[1][1]['epoch'])
        self.assertEqual(instance.state['last_action']['request_id'],result['request_id'])

    def test_repeat_id_queries_original_receipt_without_another_action(self):
        instance,calls=self.client();instance.action('fetch',{'count':32},request_id='same')
        result=instance.action('fetch',{'count':32},request_id='same')
        self.assertEqual(1,sum(name=='action' for name,_ in calls))
        self.assertEqual('receipt',calls[-1][0]);self.assertEqual('original',result['result'])

    def test_conflicting_repeat_cannot_overwrite_saved_intent(self):
        instance,_=self.client();instance.action('fetch',{'count':32},request_id='same')
        with self.assertRaises(ValueError):instance.action('fetch',{'count':64},request_id='same')
        self.assertEqual(32,instance.state['last_action']['args']['count'])

    def test_timeout_keeps_intent_and_does_not_resend(self):
        instance,calls=self.client(fail=True)
        with self.assertRaises(client.HarnessError) as raised:instance.action('place_block',{'item':'stone'},request_id='pending')
        self.assertEqual('action_outcome_unknown',raised.exception.reason)
        self.assertIn('pending',str(raised.exception))
        self.assertEqual('pending',instance.state['last_action']['request_id'])
        self.assertEqual(1,sum(name=='action' for name,_ in calls))


if __name__=='__main__':unittest.main()
