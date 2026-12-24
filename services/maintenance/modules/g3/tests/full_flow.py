#!/usr/bin/env python3
"""G3 public handlers with real G4/G5/G6, three packaged services, isolated PG17 and SMTP.

Reuses G2's process/database safety harness only. G3 scenarios below are the tests being run.
Private credentials/logs stay outside Git; only sanitized HTTP responses are evidence.
"""
import datetime as dt
import importlib.util
import json
import os
from pathlib import Path
import re
import sys
import time
import unittest
import urllib.parse
import uuid

ROOT=Path(__file__).resolve().parents[5]
spec=importlib.util.spec_from_file_location('g2_acceptance_runtime',ROOT/'services/approval/modules/g2/tests/full_flow.py')
base=importlib.util.module_from_spec(spec)
spec.loader.exec_module(base)

class Runtime(base.FullApproval):
    g3_responses={}
    @classmethod
    def request(cls,module,method,path,body=None,session=None,headers=None,request_key=None):
        status,envelope,result_headers=super().request(module,method,path,body,session,headers,request_key)
        route=path.split('?')[0]
        if module=='m3' and (route.startswith('/api/m3/work-orders') or route.startswith('/api/m3/operations/') or route in ('/api/m3/admin/operations','/api/m3/admin/metrics') or re.fullmatch(r'/api/m3/admin/operations/[0-9a-f-]+/retry',route)):
            template=re.sub(r'/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}(?=/|$)','/{id}',route)
            cls.g3_responses[(method,template,status,envelope.get('code'))]={'method':method.lower(),'path':template,'status':str(status),'body':envelope}
        return status,envelope,result_headers
    @classmethod
    def save_evidence(cls):
        super().save_evidence()
        if hasattr(cls,'output'):
            (cls.output/'g3-http-evidence.json').write_text(json.dumps(list(cls.g3_responses.values()),ensure_ascii=False,indent=2),encoding='utf-8')

class FullRepair(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        Runtime.setUpClass()
        try:
            cls.repairer=Runtime.user('repairer',[Runtime.roles['REPAIRER'],Runtime.roles['ROOM_ADMIN']])
            cls.other=Runtime.user('other-repairer',[Runtime.roles['REPAIRER']])
            process=Runtime.fixture('SEED_SEAT',Runtime.room)
            output,_=process.communicate(timeout=30)
            if process.returncode: raise AssertionError('G4-owned isolated seat fixture failed')
            cls.seat=output.strip().split()[-1]
            uuid.UUID(cls.seat)
            fixture=json.loads(Runtime.private.read_text())
            fixture.update(repairer=cls.repairer['code'],otherRepairer=cls.other['code'],student=Runtime.student['code'])
            Runtime.private.write_text(json.dumps(fixture,indent=2),encoding='utf-8')
        except BaseException:
            Runtime.stop()
            raise
    @classmethod
    def tearDownClass(cls):
        Runtime.save_evidence()
        Runtime.tearDownClass()
    def call(self,method,path,body=None,actor=None,status=200,key=None,headers=None):
        original=key or base.key()
        for attempt in range(6):
            actual,envelope,_=Runtime.request('m3',method,path,body,actor or Runtime.student,headers,original)
            if actual==status:return envelope['data'] if status<300 else envelope
            if actual==503 and status!=503 and envelope.get('code') in ('AUTH_UNAVAILABLE','DEPENDENCY_UNAVAILABLE'):
                # A remote isolated DB may exhaust a five-second authorization fact.
                # Preserve the exact original key/body; never invent a second decision.
                time.sleep(.5)
                continue
            raise AssertionError(f'{method} {path.split("?")[0]} expected {status}, got {actual}: {envelope.get("code")} trace={envelope.get("traceId")}')
        raise AssertionError('Original request did not recover after bounded dependency retries: '+path.split('?')[0])
    def report(self,seat=False):
        body={'roomId':Runtime.room,'category':'ELECTRICITY','description':'隔离验收插座故障','contact':{'name':'合成报修人','value':'qa@example.invalid'}}
        if seat: body['seatId']=self.seat
        return self.call('POST','/api/m3/work-orders',body,status=201)
    def mutate(self,order,action,extra=None,actor=None,status=200,key=None):
        body={'expectedVersion':order['version']}
        body.update(extra or {})
        return self.call('POST','/api/m3/work-orders/'+order['id']+'/'+action,body,actor,status,key)
    def wait(self,identity,status,actor=None):
        deadline=time.monotonic()+65
        last={}
        while time.monotonic()<deadline:
            last=self.call('GET','/api/m3/work-orders/'+identity,actor=actor)
            if last['status']==status and last['processingPhase']=='NONE' and last['claim']['verified']:
                return last
            time.sleep(.4)
        self.fail('G3/current G4 claim did not converge: '+str((last.get('status'),last.get('processingPhase'),last.get('claim',{}).get('state'))))
    def assigned(self):
        order=self.report(True)
        return self.mutate(order,'assign',{'assigneeId':self.repairer['principal']['userId'],'reason':'当前资格已核验'},Runtime.first)
    def test_01_report_replay_cancel_close_and_closed_inputs(self):
        catalog=Runtime.expect('m1','GET','/api/m1/rooms/catalog?purpose=REPORT&pageSize=100',session=Runtime.student)
        self.assertIn(Runtime.room,[room['id'] for room in catalog['items']])
        seats=Runtime.expect('m1','GET','/api/m1/rooms/'+Runtime.room+'/reportable-seats?pageSize=100',session=Runtime.student)
        self.assertIn(self.seat,[seat['id'] for seat in seats['items']])
        body={'roomId':Runtime.room,'category':'FACILITY','description':'隔离验收窗锁故障','contact':{'name':'合成报修人','value':'qa@example.invalid'}}
        key=base.key()
        first=self.call('POST','/api/m3/work-orders',body,status=201,key=key)
        replay=self.call('POST','/api/m3/work-orders',body,status=201,key=key)
        self.assertEqual(first['id'],replay['id'])
        self.assertEqual('SUBMITTED',first['status'])
        current=Runtime.expect('m1','POST','/internal/claims/query',{'sourceType':'M3','sourceIds':[first['id']]},headers={'Authorization':'Bearer '+Runtime.keys['G4_SERVICE_G3_TOKEN']})
        self.assertIsNone(current['items'][0]['result'])
        changed=dict(body,description='不同正文')
        self.assertEqual('IDEMPOTENCY_CONFLICT',self.call('POST','/api/m3/work-orders',changed,status=409,key=key)['code'])
        self.call('POST','/api/m3/work-orders',dict(body,unknown=True),status=400)
        self.call('GET','/api/m3/work-orders?unknown=1',status=400)
        self.call('GET','/api/m3/work-orders/'+first['id'],actor=self.other,status=404)
        cancelled=self.mutate(first,'cancel',{'reason':'上报人取消'})
        self.assertEqual('CANCELLED',cancelled['status'])
        closed=self.mutate(self.report(),'close',{'reason':'管理员确认误报'},Runtime.first)
        self.assertEqual('CLOSED',closed['status'])
    def test_02_candidates_paging_reassignment_and_current_eligibility(self):
        order=self.report()
        path='/api/m3/work-orders/'+order['id']+'/assignee-candidates'
        first=self.call('GET',path+'?page=1&pageSize=1',actor=Runtime.first)
        second=self.call('GET',path+'?page=2&pageSize=1',actor=Runtime.first)
        self.assertGreaterEqual(first['total'],2)
        self.assertNotEqual(first['items'][0]['userId'],second['items'][0]['userId'])
        self.assertEqual({'userId','displayName','qualificationSummary'},set(first['items'][0]))
        assigned=self.mutate(order,'assign',{'assigneeId':self.repairer['principal']['userId'],'reason':'第一次派单'},Runtime.first)
        reassigned=self.mutate(assigned,'assign',{'assigneeId':self.other['principal']['userId'],'reason':'改派当前合格维修人'},Runtime.first)
        self.assertEqual(self.other['principal']['userId'],reassigned['assigneeId'])
        self.mutate(order,'assign',{'assigneeId':self.repairer['principal']['userId'],'reason':'过期版本'},Runtime.first,status=409)
        self.call('GET','/api/m3/work-orders/'+order['id'],actor=self.repairer) # its independent ROOM_ADMIN permission remains valid
        self.call('GET','/api/m3/work-orders/'+order['id']+'/assignee-candidates',status=403)
        target=Runtime.expect('m2','GET','/api/m2/admin/accounts/'+self.other['principal']['userId'],session=Runtime.admin)
        Runtime.expect('m2','PUT','/api/m2/admin/accounts/'+target['id']+'/roles',{'expectedVersion':target['version'],'roleIds':[]},Runtime.admin)
        self.mutate(self.report(),'assign',{'assigneeId':target['id'],'reason':'资格已经撤销'},Runtime.first,status=400)
        self.mutate(reassigned,'close',{'reason':'隔离验收关闭未开始工单'},Runtime.first)
    def test_03_real_repair_impact_acceptance_evaluation_audit_and_mail(self):
        # G4 repair must invalidate actual G1/G2 bookings, rather than writing their tables from G3.
        application=Runtime('test_02_real_two_level_approval_and_own_withdrawal').application(30)
        helper=Runtime('test_02_real_two_level_approval_and_own_withdrawal')
        helper.approved(application)
        helper.wait_status(application['id'],{'APPROVED'})
        start=dt.datetime.fromisoformat(application['end'])+dt.timedelta(hours=1)
        booking=Runtime.expect('m1','POST','/api/m1/reservations',{'seatId':self.seat,'start':base.clock(start),'end':base.clock(start+dt.timedelta(hours=1))},Runtime.student,status=201)
        order=self.assigned()
        self.mutate(order,'cancel',{'reason':'派单后不能取消'},status=409)
        pending=self.mutate(order,'start',actor=self.repairer,status=202)
        repairing=self.wait(order['id'],'REPAIRING',self.repairer)
        self.assertEqual('ACTIVE',repairing['claim']['state'])
        operation=self.call('GET','/api/m3/operations/'+pending['operation']['id'],actor=self.repairer)
        self.assertEqual('SUCCEEDED',operation['status'])
        helper.wait_status(application['id'],{'CANCELLED_SYSTEM'})
        reservation=Runtime.expect('m1','GET','/api/m1/reservations/'+booking['id'],session=Runtime.student)
        self.assertEqual('CANCELLED_SYSTEM',reservation['status'])
        # Occupancy/repair does not make a valid seat unreportable.
        during=self.report(True)
        self.mutate(during,'cancel',{'reason':'并发报修验收后取消'})
        progress=self.mutate(repairing,'progress',{'note':'隔离验收已更换插座'},self.repairer)
        complete=self.mutate(progress,'complete',{'completionNote':'隔离验收提交完工'},self.repairer)
        self.assertEqual('PENDING_ACCEPTANCE',complete['status'])
        self.assertEqual('SELF_REVIEW_FORBIDDEN',self.mutate(complete,'acceptance',{'passed':True,'reason':'实际维修人不能自验'},self.repairer,status=403)['code'])
        returned=self.mutate(complete,'acceptance',{'passed':False,'reason':'验收退回继续处理'},Runtime.first)
        self.assertEqual('REPAIRING',returned['status'])
        self.assertEqual('ACTIVE',returned['claim']['state'])
        again=self.mutate(returned,'complete',{'completionNote':'退回后补齐维修'},self.repairer)
        accepted=self.mutate(again,'acceptance',{'passed':True,'reason':'复核通过'},Runtime.first,status=202)
        final=self.wait(order['id'],'ACCEPTED')
        self.assertEqual('RELEASED',final['claim']['state'])
        self.assertEqual('SUCCEEDED',self.call('GET','/api/m3/operations/'+accepted['operation']['id'],actor=Runtime.first)['status'])
        # Historical adjudication remains ACTIVE at its original source version after release.
        historic=Runtime.expect('m1','GET','/internal/operations/'+pending['operation']['id'],headers={'Authorization':'Bearer '+Runtime.keys['G4_SERVICE_G3_TOKEN']})
        self.assertEqual('APPLIED',historic['kind'])
        self.assertEqual('ACTIVE',historic['result']['state'])
        self.assertEqual(repairing['sourceVersion'],historic['result']['resultVersion'])
        evaluated=self.call('POST','/api/m3/work-orders/'+order['id']+'/evaluation',{'score':5,'comment':'隔离验收完成'})
        self.assertEqual(5,evaluated['evaluation']['score'])
        self.assertEqual('ALREADY_EVALUATED',self.call('POST','/api/m3/work-orders/'+order['id']+'/evaluation',{'score':4},status=409)['code'])
        history=self.call('GET','/api/m3/work-orders/'+order['id']+'/history?pageSize=100')
        self.assertGreaterEqual(history['total'],11)
        managed=self.call('GET','/api/m3/work-orders?view=MANAGED&pageSize=100',actor=Runtime.first)
        self.assertIn(order['id'],[row['id'] for row in managed['items']])
        assigned=self.call('GET','/api/m3/work-orders?view=ASSIGNED&pageSize=100',actor=self.repairer)
        self.assertIn(order['id'],[row['id'] for row in assigned['items']])
        operations=self.call('GET','/api/m3/admin/operations?ownerGroup=G3&pageSize=100',actor=Runtime.admin)
        self.assertTrue(any(row['id']==pending['operation']['id'] for row in operations['items']))
        metrics=self.call('GET','/api/m3/admin/metrics?roomId='+Runtime.room,actor=Runtime.admin)
        self.assertIsNotNone(metrics['operations'])
        self.call('GET','/api/m3/admin/operations?needsAttention=bad',actor=Runtime.admin,status=400)
        self.call('POST','/api/m3/admin/operations/'+pending['operation']['id']+'/retry',{'expectedVersion':operation['version'],'reason':'完成操作不能重排'},Runtime.admin,status=409)
        query=urllib.parse.urlencode({'sourceId':order['id'],'from':base.clock(dt.datetime.now(base.ZONE)-dt.timedelta(hours=1)),'to':base.clock(dt.datetime.now(base.ZONE)+dt.timedelta(minutes=1)),'pageSize':100})
        deadline=time.monotonic()+90
        while time.monotonic()<deadline:
            audits=Runtime.expect('m3','GET','/api/m3/audit-events?'+query,session=Runtime.admin)
            deliveries=Runtime.expect('m3','GET','/api/m3/admin/notifications?sourceId='+order['id']+'&status=SENT&pageSize=100',session=Runtime.admin)
            event_ids={row['eventId'] for row in deliveries['items'] if row['eventType'].startswith('WorkOrder')}
            delivered=any(('X-Event-ID: '+event).encode('ascii') in message for event in event_ids for message in Runtime.sink.messages)
            if audits['total']>=11 and delivered: break
            time.sleep(.5)
        self.assertGreaterEqual(audits['total'],11)
        self.assertTrue(any(row['producer']=='G3' and row['before'] and row['after'] for row in audits['items']))
        self.assertTrue(event_ids,'Real G6 must mark a notification from this G3 work order SENT')
        self.assertTrue(delivered,'The SMTP sink must accept that exact G3 event, not unrelated bootstrap mail')
        Runtime.save_evidence()

if __name__=='__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    sys.stderr.reconfigure(encoding='utf-8')
    suite=unittest.defaultTestLoader.loadTestsFromTestCase(FullRepair)
    try: result=unittest.TextTestRunner(verbosity=2,failfast=True).run(suite)
    except KeyboardInterrupt:
        Runtime.stop()
        raise SystemExit(130)
    if os.environ.get('G2_FULL_TEST_PREVIEW')=='1':
        try:
            if result.wasSuccessful():
                print('PREVIEW_READY: isolated G3 services available for browser acceptance',flush=True)
                deadline=time.monotonic()+7200
                while time.monotonic()<deadline and not (Runtime.output/'preview.stop').exists(): time.sleep(.5)
        finally: Runtime.stop()
    raise SystemExit(0 if result.wasSuccessful() else 1)
