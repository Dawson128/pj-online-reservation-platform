#!/usr/bin/env python3
"""Real packaged G2/G4/G5/G6 + isolated PostgreSQL + loopback SMTP acceptance.

Build all three jars first. No provider doubles, shared business DB, or skipped tests.
The G4-owned, guarded JDBC fixture seeds one synthetic seat and exercises real room-lock waits.
Secrets come from an external private JSON file and are never printed. Uses Python standard library.
"""
import concurrent.futures
import datetime as dt
import http.cookies
import http.server
import json
import os
import pathlib
import re
import secrets
import socket
import subprocess
import sys
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[5]
ZONE = dt.timezone(dt.timedelta(hours=8))


def key():
    return str(uuid.uuid4())


def clock(value):
    return value.astimezone(ZONE).isoformat(timespec='microseconds')


def free_port():
    with socket.socket() as listener:
        listener.bind(('127.0.0.1', 0))
        return listener.getsockname()[1]


class MailSink:
    def __init__(self):
        self.listener = socket.socket()
        self.listener.bind(('127.0.0.1', 0))
        self.listener.listen()
        self.listener.settimeout(0.3)
        self.port = self.listener.getsockname()[1]
        self.running = True
        self.messages = []
        self.thread = threading.Thread(target=self.run, daemon=True)
        self.thread.start()

    def run(self):
        while self.running:
            try:
                connection, _ = self.listener.accept()
            except socket.timeout:
                continue
            except OSError:
                return
            threading.Thread(target=self.client, args=(connection,), daemon=True).start()

    def client(self, connection):
        with connection:
            connection.settimeout(15)
            with connection.makefile('rwb') as stream:
                def reply(value):
                    stream.write(value.encode('ascii') + b'\r\n')
                    stream.flush()
                reply('220 localhost synthetic SMTP sink')
                data = False
                message = []
                while True:
                    line = stream.readline(65537)
                    if not line or len(line) > 65536:
                        break
                    if data:
                        if line in (b'.\r\n', b'.\n'):
                            self.messages.append(b''.join(message))
                            message = []
                            data = False
                            reply('250 accepted for isolated test')
                        else:
                            message.append(line)
                    elif line.upper().startswith(b'DATA'):
                        data = True
                        reply('354 end with period')
                    elif line.upper().startswith(b'QUIT'):
                        reply('221 bye')
                        break
                    else:
                        reply('250 localhost')

    def close(self):
        self.running = False
        self.listener.close()
        self.thread.join(2)


class Relay:
    """Real HTTP forwarder; optional lost acknowledgement after the real receiver commits."""
    def __init__(self, target):
        self.target = target
        self.lock = threading.Lock()
        self.drop_event_source = None
        self.drop_active_source = None
        self.blocked_operations = set()
        self.active_commands = {}
        self.events = {}
        self.duplicates = set()
        relay = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def forward(self):
                raw = self.rfile.read(int(self.headers.get('Content-Length', '0')))
                body = json.loads(raw) if raw else {}
                blocked = self.path.startswith('/internal/operations/') and self.path.rsplit('/', 1)[-1] in relay.blocked_operations
                if blocked:
                    status, payload = 503, b'{"code":"DEPENDENCY_UNAVAILABLE"}'
                else:
                    headers = {name: self.headers[name] for name in ('Authorization', 'X-Actor-Session', 'Accept', 'Content-Type') if name in self.headers}
                    request = urllib.request.Request(relay.target + self.path, method=self.command, headers=headers, data=raw if raw else None)
                    try:
                        upstream = urllib.request.urlopen(request, timeout=20)
                    except urllib.error.HTTPError as failure:
                        upstream = failure
                    with upstream:
                        status, payload = upstream.status, upstream.read()
                    with relay.lock:
                        if self.command == 'PUT' and body.get('desiredState') == 'ACTIVE':
                            operation = body['operationId']
                            relay.active_commands[operation] = relay.active_commands.get(operation, 0) + 1
                            if status == 200 and relay.drop_active_source == self.path.rsplit('/', 1)[-1]:
                                relay.drop_active_source = None
                                relay.blocked_operations.add(operation)
                                status, payload = 503, b'{"code":"DEPENDENCY_UNAVAILABLE"}'
                        if self.path == '/internal/integration-events' and status == 200:
                            relay.events[body['eventId']] = body
                            receipt = json.loads(payload)['data']
                            if receipt['duplicate']:
                                relay.duplicates.add(body['eventId'])
                            if relay.drop_event_source == body['payload']['applicationId']:
                                relay.drop_event_source = None
                                status, payload = 503, b'{"code":"DEPENDENCY_UNAVAILABLE"}'
                self.send_response(status)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(payload)))
                self.end_headers()
                try:
                    self.wfile.write(payload)
                except ConnectionError:
                    pass

            do_GET = forward
            do_POST = forward
            do_PUT = forward

        self.server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.origin = 'http://127.0.0.1:' + str(self.server.server_port)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(2)


class FullApproval(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.processes = []
        cls.logs = []
        cls.responses = {}
        cls.sink = MailSink()
        cls.credentials = json.loads(pathlib.Path(os.environ['G2_FULL_TEST_CREDENTIALS']).read_text(encoding='utf-8-sig'))
        cls.database = os.environ['G2_FULL_TEST_DB_URL']
        if not re.fullmatch(r'jdbc:postgresql://(?:127\.0\.0\.1|localhost):[0-9]+/pj_g2_full_[a-z0-9_]+', cls.database):
            raise ValueError('A separate pj_g2_full_ database on an explicit loopback port is mandatory')
        cls.output = pathlib.Path(os.environ['G2_FULL_TEST_OUTPUT']).resolve()
        cls.output.mkdir(parents=True, mode=0o700, exist_ok=True)
        if cls.output == ROOT or ROOT in cls.output.parents:
            raise ValueError('Private acceptance output must be outside the Git checkout')
        cls.password = secrets.token_urlsafe(18)
        cls.secret_names = '''G5_SERVICE_G1_TOKEN G5_SERVICE_G3_TOKEN G5_SERVICE_G4_TOKEN G5_SERVICE_G6_TOKEN
G4_SERVICE_G3_TOKEN G4_SERVICE_G5_TOKEN G4_SERVICE_G2_TOKEN G6_SERVICE_G1_TOKEN G1_SERVICE_G6_TOKEN
G6_SERVICE_G4_TOKEN G6_SERVICE_G5_TOKEN G6_SERVICE_G2_TOKEN G2_SERVICE_G4_TOKEN
G1_SECRET G4_IDEMPOTENCY_HMAC_KEY G5_IDEMPOTENCY_HMAC_KEY G2_IDEMPOTENCY_HMAC_KEY
G3_IDEMPOTENCY_HMAC_KEY'''.split()
        cls.keys = {name: secrets.token_hex(32) for name in cls.secret_names}
        persistent = cls.output / 'runtime-secrets.json'
        if persistent.exists():
            saved = json.loads(persistent.read_text())
            cls.password = saved['password']
            cls.keys = saved['keys']
            if set(cls.keys) != set(cls.secret_names):
                raise ValueError('Existing private acceptance settings require explicit migration')
        else:
            descriptor = os.open(persistent, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(descriptor, 'w') as stream:
                json.dump({'password': cls.password, 'keys': cls.keys}, stream)
        cls.ports = {module: free_port() for module in ('m1', 'm2', 'm3')}
        cls.management = free_port()
        cls.origins = {module: 'http://127.0.0.1:' + str(port) for module, port in cls.ports.items()}
        cls.resource_relay = Relay(cls.origins['m1'])
        cls.callback_relay = Relay(cls.origins['m2'])
        cls.suffix = secrets.token_hex(4)
        cls.admin_code = 'g2-acceptance-admin'
        # Persist only in the explicitly supplied ignored/private directory for local browser acceptance.
        cls.private = cls.output / 'browser-fixture.json'
        cls.private.write_text(json.dumps({'origins': cls.origins, 'admin': cls.admin_code, 'password': cls.password,
                                           'suffix': cls.suffix}, indent=2), encoding='utf-8')
        try:
            for module, service in (('m1', 'reservation'), ('m2', 'approval'), ('m3', 'maintenance')):
                cls.start(module, service)
            cls.admin = cls.login(cls.admin_code)
            roles = cls.expect('m2', 'GET', '/api/m2/admin/roles?pageSize=100', session=cls.admin)['items']
            cls.roles = {role['key']: role['id'] for role in roles}
            me = cls.expect('m2', 'GET', '/api/m2/auth/me', session=cls.admin)
            cls.admin_id = me['userId']
            cls.expect('m2', 'PUT', '/api/m2/admin/accounts/' + cls.admin_id + '/roles',
                       {'expectedVersion': me['accountVersion'], 'roleIds': [cls.roles[n] for n in ('SYSTEM_ADMIN', 'ROOM_ADMIN', 'APPLICANT', 'OPERATIONS_ADMIN')]}, cls.admin)
            cls.admin = cls.login(cls.admin_code)
            cls.department = cls.expect('m2', 'POST', '/api/m2/admin/departments', {'code': 'QA' + cls.suffix, 'name': 'G2隔离验收院系'}, cls.admin, status=201)['id']
            cls.room = cls.expect('m1', 'POST', '/api/m1/admin/rooms', {'code': 'QA' + cls.suffix, 'name': 'G2隔离验收教室', 'location': '合成测试区', 'area': 'QA', 'type': 'CLASSROOM', 'capacity': 20, 'schoolWide': True, 'deptId': None}, cls.admin, status=201)['id']
            cls.opening = {'weekly': [{'weekday': day, 'start': '00:00', 'end': '24:00'} for day in range(1, 8)], 'exceptions': []}
            room = cls.expect('m1', 'GET', '/api/m1/admin/rooms/' + cls.room, session=cls.admin)
            preview = cls.expect('m1', 'POST', '/api/m1/admin/rooms/' + cls.room + '/impact-preview', {'expectedVersion': room['version'], 'change': {'kind': 'OPENING_REPLACE', 'opening': cls.opening}}, cls.admin)
            cls.expect('m1', 'PUT', '/api/m1/admin/rooms/' + cls.room + '/opening-rules', {'expectedVersion': room['version'], 'opening': cls.opening, 'impactToken': preview['token']}, cls.admin)
            ops = cls.expect('m2', 'POST', '/api/m2/admin/roles', {'key': 'G2_OPS_' + cls.suffix, 'name': '隔离房间运维' + cls.suffix, 'grants': [{'action': action, 'scope': {'kind': 'ROOM', 'roomId': cls.room}} for action in ('operation:read', 'operation:recover', 'audit:read', 'notification:read', 'notification:retry', 'runtime:read')]}, cls.admin, status=201)
            account = cls.expect('m2', 'GET', '/api/m2/admin/accounts/' + cls.admin_id, session=cls.admin)
            cls.expect('m2', 'PUT', '/api/m2/admin/accounts/' + cls.admin_id + '/roles', {'expectedVersion': account['version'], 'roleIds': account['roleIds'] + [ops['id']]}, cls.admin)
            cls.admin = cls.login(cls.admin_code)
            applicant = cls.expect('m2', 'POST', '/api/m2/admin/roles', {'key': 'G2_APPLY_' + cls.suffix, 'name': '无搜索权限的申请人' + cls.suffix, 'grants': [{'action': action, 'scope': {'kind': 'SCHOOL'}} for action in ('room:apply', 'application:read-own', 'application:withdraw')]}, cls.admin, status=201)
            cls.applicant = cls.user('applicant', [applicant['id']])
            cls.first = cls.user('review1', [cls.roles['ROOM_ADMIN'], cls.roles['APPLICANT']])
            cls.second = cls.user('review2', [cls.roles['OPERATIONS_ADMIN']])
            cls.student = cls.user('student', [cls.roles['STUDENT']])
            fixture = json.loads(cls.private.read_text())
            fixture.update(roomId=cls.room, applicant=cls.applicant['code'], first=cls.first['code'], second=cls.second['code'])
            cls.private.write_text(json.dumps(fixture, indent=2), encoding='utf-8')
        except BaseException:
            cls.stop()
            raise

    @classmethod
    def start(cls, module, service):
        jar = ROOT / 'services' / service / 'target' / (service + '-service-0.1.0-SNAPSHOT.jar')
        if not jar.is_file():
            raise ValueError('Build all three service jars before full acceptance')
        environment = os.environ.copy()
        environment.update(cls.keys)
        environment.update(DATABASE_URL=cls.database + '?currentSchema=' + module, DATABASE_USERNAME='app_' + module,
                           DATABASE_PASSWORD=cls.credentials['APP_' + module.upper() + '_PASSWORD'], MIGRATION_USERNAME='migrate_' + module,
                           MIGRATION_PASSWORD=cls.credentials['MIGRATE_' + module.upper() + '_PASSWORD'], SERVER_ADDRESS='127.0.0.1', PORT=str(cls.ports[module]),
                           G2_ENABLED='true', G2_ALLOW_INTERNAL_HTTP='true', G5_AUTH_ALLOW_HTTP='true', G1_ALLOW_HTTP='true',
                           G5_AUTH_BASE_URL=cls.origins['m2'], G2_G4_BASE_URL=cls.resource_relay.origin, G4_BASE_URL=cls.origins['m1'],
                           G1_BASE_URL=cls.origins['m1'], G2_BASE_URL=cls.callback_relay.origin, G6_BASE_URL=cls.origins['m3'],
                           G5_BOOTSTRAP_ENABLED='true', G5_BOOTSTRAP_ACCOUNT=cls.admin_code, G5_BOOTSTRAP_PASSWORD=cls.password,
                           MANAGEMENT_PORT=str(cls.management), G1_JOBS_ENABLED='true', G4_OUTBOX_ENABLED='true',
                           SMTP_HOST='127.0.0.1', SMTP_PORT=str(cls.sink.port), SMTP_FROM='qa@example.invalid', SMTP_STARTTLS='false', PUBLIC_BASE_URL='https://localhost:5173')
        log = (cls.output / (service + '.log')).open('wb')
        cls.logs.append(log)
        java = pathlib.Path(os.environ['JAVA_HOME']) / 'bin' / ('java.exe' if os.name == 'nt' else 'java')
        process = subprocess.Popen([str(java), '-Xmx256m', '-jar', str(jar)], env=environment, stdout=log, stderr=subprocess.STDOUT)
        cls.processes.append(process)
        endpoint = ('http://127.0.0.1:' + str(cls.management) + '/actuator/health/readiness') if module == 'm2' else cls.origins[module] + '/actuator/health/liveness'
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            if process.poll() is not None:
                raise AssertionError(service + ' exited; inspect the private acceptance log')
            try:
                with urllib.request.urlopen(endpoint, timeout=2) as response:
                    if response.status == 200:
                        return
            except (OSError, urllib.error.URLError):
                pass
            time.sleep(0.3)
        raise AssertionError(service + ' readiness timeout')

    @classmethod
    def save_evidence(cls):
        if hasattr(cls, 'output') and cls.responses:
            (cls.output / 'g2-http-evidence.json').write_text(json.dumps(list(cls.responses.values()), ensure_ascii=False, indent=2), encoding='utf-8')

    @classmethod
    def stop(cls):
        cls.save_evidence()
        for process in reversed(cls.processes):
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(5)
        for log in cls.logs:
            log.close()
        cls.sink.close()
        cls.resource_relay.close()
        cls.callback_relay.close()

    @classmethod
    def tearDownClass(cls):
        cls.save_evidence()
        if os.environ.get('G2_FULL_TEST_PREVIEW')!='1':cls.stop()

    @classmethod
    def request(cls, module, method, path, body=None, session=None, headers=None, request_key=None):
        values = {'Accept': 'application/json'}
        if body is not None:
            values['Content-Type'] = 'application/json'
        if session:
            values['Cookie'] = 'PJ_SESSION=' + session['token']
            values['X-CSRF-Token'] = session['csrf']
        if method in ('POST', 'PUT', 'PATCH', 'DELETE'):
            values['Idempotency-Key'] = request_key or key()
        values.update(headers or {})
        request = urllib.request.Request(cls.origins[module] + path, method=method, headers=values,
                                         data=None if body is None else json.dumps(body, ensure_ascii=False).encode('utf-8'))
        try:
            response = urllib.request.urlopen(request, timeout=20)
        except urllib.error.HTTPError as failure:
            response = failure
        with response:
            envelope=json.loads(response.read())
            route=path.split('?')[0]
            if module=='m2' and (route in ('/api/m2/applications','/api/m2/application-rules','/api/m2/admin/operations','/api/m2/admin/metrics','/internal/integration-events')
                                or re.fullmatch(r'/api/m2/(?:applications/[0-9a-f-]+(?:/(?:history|decisions|withdraw|terminate))?|operations/[0-9a-f-]+|admin/operations/[0-9a-f-]+/retry)',route)
                                or re.fullmatch(r'/internal/outbox-references/[0-9a-f-]+',route)):
                template=re.sub(r'/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}(?=/|$)','/{id}',route)
                variant=(method,template,response.status,envelope.get('code'))
                cls.responses[variant]={'method':method.lower(),'path':template,'status':str(response.status),'body':envelope}
            return response.status,envelope,response.headers

    @classmethod
    def expect(cls, module, method, path, body=None, session=None, headers=None, request_key=None, status=200):
        actual, envelope, _ = cls.request(module, method, path, body, session, headers, request_key)
        if actual != status:
            raise AssertionError(f'{method} {path.split("?")[0]} expected {status}, got {actual}: {envelope.get("code")} {envelope.get("message")} trace={envelope.get("traceId")}')
        return envelope['data'] if status < 300 else envelope

    @classmethod
    def login(cls, code):
        status, envelope, headers = cls.request('m2', 'POST', '/api/m2/auth/login', {'account': code, 'password': cls.password})
        if status != 200:
            raise AssertionError('Synthetic login failed: ' + str(envelope.get('code')))
        cookie = http.cookies.SimpleCookie()
        cookie.load(headers['Set-Cookie'])
        return {'token': cookie['PJ_SESSION'].value, 'csrf': envelope['data']['csrfToken'], 'principal': envelope['data']['principal'], 'code': code}

    @classmethod
    def user(cls, label, roles):
        code = 'g2-' + label + '-' + cls.suffix
        cls.expect('m2', 'POST', '/api/m2/admin/accounts', {'userCode': code, 'displayName': '合成' + label, 'departmentId': cls.department, 'email': code + '@example.invalid', 'initialPassword': cls.password, 'roleIds': roles}, cls.admin, status=201)
        return cls.login(code)

    def application(self, hour=0, actor=None):
        start = (dt.datetime.now(ZONE) + dt.timedelta(days=2)).replace(minute=0, second=0, microsecond=0) + dt.timedelta(hours=hour)
        body = {'roomId': self.room, 'start': clock(start), 'end': clock(start + dt.timedelta(hours=1)), 'purpose': '完整链路合成验收', 'attendeeCount': 3, 'contact': {'name': '合成联系人', 'value': 'qa@example.invalid'}}
        return self.expect('m2', 'POST', '/api/m2/applications', body, actor or self.applicant, status=201)

    def approved(self, application):
        first = self.expect('m2', 'POST', '/api/m2/applications/' + application['id'] + '/decisions', {'expectedVersion': application['version'], 'level': 1, 'decision': 'APPROVE', 'reason': '一级核验同意'}, self.first)
        accepted = self.expect('m2', 'POST', '/api/m2/applications/' + application['id'] + '/decisions', {'expectedVersion': first['version'], 'level': 2, 'decision': 'APPROVE', 'reason': '二级核验同意'}, self.second, status=202)
        return accepted

    def wait_status(self, application, statuses, actor=None, required_action=None):
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            record = self.expect('m2', 'GET', '/api/m2/applications/' + application, session=actor or self.applicant)
            # A persisted terminal status and a successful current G4 read are separate facts.
            # A transient provider failure must render unverified, then be observed again using reads only.
            if record['status'] in statuses and record['claim']['verified'] and record['processingPhase']=='NONE' and (required_action is None or required_action in record['allowedActions']):
                return record
            time.sleep(0.3)
        self.fail('Application/current claim did not converge; last status=' + record['status'] + ', phase=' + record['processingPhase']+', verified='+str(record['claim']['verified']))

    def test_01_no_search_permission_required_and_submission_claim_is_absent(self):
        catalog = self.expect('m1', 'GET', '/api/m1/rooms/catalog?purpose=APPLICATION&pageSize=100', session=self.applicant)
        self.assertIn(self.room, [room['id'] for room in catalog['items']])
        self.assertFalse(any(grant['action'] == 'room:read' for grant in self.applicant['principal']['grants']))
        app = self.application(0)
        self.assertEqual('PENDING_L1', app['status'])
        fact = self.expect('m1', 'POST', '/internal/claims/query', {'sourceType': 'M2', 'sourceIds': [app['id']]}, headers={'Authorization': 'Bearer ' + self.keys['G4_SERVICE_G2_TOKEN']})
        self.assertIsNone(fact['items'][0]['result'])

    def test_02_real_two_level_approval_and_own_withdrawal(self):
        app = self.application(2)
        accepted = self.approved(app)
        final = self.wait_status(app['id'], {'APPROVED'})
        self.assertTrue(final['claim']['verified'])
        self.assertEqual('ACTIVE', final['claim']['state'])
        self.assertLess(dt.datetime.fromisoformat(final['claim']['effectiveApprovedAt']), dt.datetime.fromisoformat(final['deadline']))
        operation = self.expect('m2', 'GET', '/api/m2/operations/' + accepted['operation']['id'], session=self.second)
        self.assertEqual('SUCCEEDED', operation['status'])
        withdrawn = self.expect('m2', 'POST', '/api/m2/applications/' + app['id'] + '/withdraw', {'expectedVersion': final['version'], 'reason': '本人取消使用'}, self.applicant, status=202)
        self.expect('m2', 'GET', '/api/m2/operations/' + withdrawn['operation']['id'], session=self.applicant)
        final = self.wait_status(app['id'], {'WITHDRAWN'})
        self.assertEqual('RELEASED', final['claim']['state'])
        self.assertTrue(final['claim']['verified'])
        history = self.expect('m2', 'GET', '/api/m2/applications/' + app['id'] + '/history', session=self.applicant)
        self.assertGreaterEqual(history['total'], 6)

    def test_03_conflict_is_durable_and_does_not_displace_first_approval(self):
        first = self.application(4)
        self.approved(first)
        self.wait_status(first['id'], {'APPROVED'})
        second = self.application(4)
        accepted = self.approved(second)
        final = self.wait_status(second['id'], {'RESOURCE_CONFLICT'})
        self.assertEqual('REJECTED', final['claim']['state'])
        result = self.expect('m1', 'GET', '/internal/operations/' + accepted['operation']['id'], headers={'Authorization': 'Bearer ' + self.keys['G4_SERVICE_G2_TOKEN']})
        self.assertEqual('DECLINED', result['kind'])
        self.assertEqual('RESOURCE_CONFLICT', result['error']['code'])
        self.assertEqual(409, result['httpStatus'])
        self.assertEqual('APPROVED', self.expect('m2', 'GET', '/api/m2/applications/' + first['id'], session=self.applicant)['status'])

    def test_04_rejection_writes_own_release_tombstone(self):
        app = self.application(6)
        self.expect('m2', 'POST', '/api/m2/applications/' + app['id'] + '/decisions', {'expectedVersion': app['version'], 'level': 1, 'decision': 'REJECT', 'reason': '申请材料不符合'}, self.first, status=202)
        final = self.wait_status(app['id'], {'REJECTED'})
        self.assertTrue(final['claim']['verified'])
        self.assertEqual('RELEASED', final['claim']['state'])

    def test_05_system_role_does_not_allow_self_or_same_person_dual_review(self):
        own = self.application(8, self.first)
        self.__class__.self_review_app = own['id']
        error = self.expect('m2', 'POST', '/api/m2/applications/' + own['id'] + '/decisions', {'expectedVersion': own['version'], 'level': 1, 'decision': 'APPROVE', 'reason': '尝试自审'}, self.first, status=403)
        self.assertEqual('SELF_REVIEW_FORBIDDEN', error['code'])
        app = self.application(9)
        stage = self.expect('m2', 'POST', '/api/m2/applications/' + app['id'] + '/decisions', {'expectedVersion': app['version'], 'level': 1, 'decision': 'APPROVE', 'reason': '第一级'}, self.admin)
        error = self.expect('m2', 'POST', '/api/m2/applications/' + app['id'] + '/decisions', {'expectedVersion': stage['version'], 'level': 2, 'decision': 'APPROVE', 'reason': '同人第二级'}, self.admin, status=403)
        self.assertEqual('SELF_REVIEW_FORBIDDEN', error['code'])

    def test_06_manager_termination_and_scoped_aggregate_metrics(self):
        app = self.application(10)
        self.approved(app)
        approved = self.wait_status(app['id'], {'APPROVED'})
        self.expect('m2', 'POST', '/api/m2/applications/' + app['id'] + '/terminate', {'expectedVersion': approved['version'], 'reason': '管理方终止使用'}, self.second, status=202)
        self.assertEqual('RELEASED', self.wait_status(app['id'], {'TERMINATED'})['claim']['state'])
        listing = self.expect('m2', 'GET', '/api/m2/admin/operations?pageSize=100', session=self.admin)
        self.assertIn('G2', {item['ownerGroup'] for item in listing['items']})
        self.assertTrue(all(item['roomId'] in (None, self.room) for item in listing['items']))
        metrics = self.expect('m2', 'GET', '/api/m2/admin/metrics?roomId=' + self.room, session=self.admin)
        self.assertIsNotNone(metrics['operations'])
        self.assertIsNone(metrics['notifications'])
        self.expect('m2', 'GET', '/api/m2/admin/operations', session=self.applicant, status=403)

    def test_07_maintenance_invalidation_and_lost_inbox_acknowledgement(self):
        app = self.application(12)
        self.approved(app)
        self.wait_status(app['id'], {'APPROVED'})
        self.callback_relay.drop_event_source = app['id']
        room = self.expect('m1', 'GET', '/api/m1/admin/rooms/' + self.room, session=self.admin)
        change = {'kind': 'RESTRICT', 'seatId': None, 'start': app['start'], 'end': app['end'], 'reason': '隔离验收维护'}
        preview = self.expect('m1', 'POST', '/api/m1/admin/rooms/' + self.room + '/impact-preview', {'expectedVersion': room['version'], 'change': change}, self.admin)
        self.expect('m1', 'POST', '/api/m1/admin/rooms/' + self.room + '/restrictions', {'expectedVersion': room['version'], 'seatId': None, 'start': app['start'], 'end': app['end'], 'reason': change['reason'], 'impactToken': preview['token']}, self.admin, status=201)
        final = self.wait_status(app['id'], {'CANCELLED_SYSTEM'})
        self.assertEqual('INVALIDATED', final['claim']['state'])
        deadline = time.monotonic() + 65
        while time.monotonic() < deadline:
            matches = [event for event in self.callback_relay.duplicates if self.callback_relay.events[event]['payload']['applicationId'] == app['id']]
            if matches:
                break
            time.sleep(0.5)
        self.assertTrue(matches, 'G4 must retry the exact event after the receiver committed but its acknowledgement was lost')
        event = self.callback_relay.events[matches[0]]
        receipt = self.expect('m2', 'POST', '/internal/integration-events', event, headers={'Authorization': 'Bearer ' + self.keys['G2_SERVICE_G4_TOKEN']})
        self.assertTrue(receipt['duplicate'])
        changed = json.loads(json.dumps(event))
        changed['payload']['reason'] = '同事件篡改正文'
        self.expect('m2', 'POST', '/internal/integration-events', changed, headers={'Authorization': 'Bearer ' + self.keys['G2_SERVICE_G4_TOKEN']}, status=400)
        history = self.expect('m2', 'GET', '/api/m2/applications/' + app['id'] + '/history', session=self.applicant)
        self.assertEqual(1, sum(item['toStatus'] == 'CANCELLED_SYSTEM' for item in history['items']))

    @classmethod
    def fixture(cls, mode, room, extra=None):
        directory = cls.output / 'jdbc'
        directory.mkdir(exist_ok=True)
        artifact = ROOT / 'services/reservation/target/reservation-service-0.1.0-SNAPSHOT.jar'
        with zipfile.ZipFile(artifact) as archive:
            names = [name for name in archive.namelist() if re.fullmatch(r'BOOT-INF/lib/postgresql-[a-zA-Z0-9.\-]+\.jar', name)]
            if len(names) != 1:
                raise ValueError('Expected the established JDBC driver from the actual service artifact')
            driver = directory / pathlib.PurePosixPath(names[0]).name
            if not driver.exists():
                driver.write_bytes(archive.read(names[0]))
        java = pathlib.Path(os.environ['JAVA_HOME']) / 'bin' / ('java.exe' if os.name == 'nt' else 'java')
        source = ROOT / 'services/reservation/modules/g4/tests/G2ResourceFixture.java'
        environment = dict(os.environ, G2_TEST_FIXTURES='1', G2_FIXTURE_DATABASE=cls.database + '?currentSchema=m1', G2_FIXTURE_PASSWORD=cls.credentials['APP_M1_PASSWORD'])
        command = [str(java), '-cp', str(driver), str(source), mode, room]
        if extra is not None:
            command.append(str(extra))
        return subprocess.Popen(command, env=environment, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)

    def test_08_personal_reservation_is_not_displaced_by_whole_approval(self):
        fixture = self.fixture('SEED_SEAT', self.room)
        output, error = fixture.communicate(timeout=20)
        self.assertEqual(0, fixture.returncode, 'G4-owned fixture failed without changing shared data')
        seat = output.strip().split()[-1]
        uuid.UUID(seat)
        app = self.application(14)
        booking = self.expect('m1', 'POST', '/api/m1/reservations', {'seatId': seat, 'start': app['start'], 'end': app['end']}, self.student, status=201)
        self.approved(app)
        final = self.wait_status(app['id'], {'RESOURCE_CONFLICT'})
        self.assertEqual('REJECTED', final['claim']['state'])
        original = self.expect('m1', 'GET', '/api/m1/reservations/' + booking['id'], session=self.student)
        self.assertEqual('RESERVED', original['status'])

    def test_09_current_qualification_is_rechecked_after_l1(self):
        app = self.application(16)
        first = self.expect('m2', 'POST', '/api/m2/applications/' + app['id'] + '/decisions', {'expectedVersion': app['version'], 'level': 1, 'decision': 'APPROVE', 'reason': '一级同意后撤销申请人资格'}, self.first)
        owner = self.applicant['principal']['userId']
        account = self.expect('m2', 'GET', '/api/m2/admin/accounts/' + owner, session=self.admin)
        self.expect('m2', 'PATCH', '/api/m2/admin/accounts/' + owner, {'expectedVersion': account['version'], 'enabled': False}, self.admin)
        try:
            accepted = self.expect('m2', 'POST', '/api/m2/applications/' + app['id'] + '/decisions', {'expectedVersion': first['version'], 'level': 2, 'decision': 'APPROVE', 'reason': '请求最终核验'}, self.second, status=202)
            final = self.wait_status(app['id'], {'REJECTED'}, self.admin)
            self.assertEqual('REJECTED', final['claim']['state'])
            result = self.expect('m1', 'GET', '/internal/operations/' + accepted['operation']['id'], headers={'Authorization': 'Bearer ' + self.keys['G4_SERVICE_G2_TOKEN']})
            self.assertEqual(422, result['httpStatus'])
            self.assertEqual('QUALIFICATION_REVOKED', result['error']['code'])
        finally:
            account = self.expect('m2', 'GET', '/api/m2/admin/accounts/' + owner, session=self.admin)
            self.expect('m2', 'PATCH', '/api/m2/admin/accounts/' + owner, {'expectedVersion': account['version'], 'enabled': True}, self.admin)
            self.__class__.applicant = self.login(self.applicant['code'])

    def test_10_lost_resource_acknowledgement_and_scoped_original_operation_retry(self):
        app = self.application(18)
        self.resource_relay.drop_active_source = app['id']
        accepted = self.approved(app)
        deadline = time.monotonic() + 40
        while time.monotonic() < deadline:
            operation = self.expect('m2', 'GET', '/api/m2/operations/' + accepted['operation']['id'], session=self.admin)
            if operation['status'] == 'RETRY_WAIT':
                break
            time.sleep(0.2)
        self.assertEqual('RETRY_WAIT', operation['status'])
        path = '/api/m2/admin/operations/' + operation['id'] + '/retry'
        refused = self.expect('m2', 'POST', path, {'expectedVersion': '1', 'reason': '核验过期版本不会重排'}, self.admin, status=409)
        self.assertEqual('VERSION_CONFLICT', refused['code'])
        # Background retries may legitimately advance the version between the read and write.
        # Keep the provider unavailable until a manual requeue is actually accepted; never disable its version guard.
        queued = False
        for attempt in range(8):
            operation = self.expect('m2', 'GET', '/api/m2/operations/' + accepted['operation']['id'], session=self.admin)
            if operation['status'] != 'RETRY_WAIT':
                time.sleep(0.3)
                continue
            body = {'expectedVersion': operation['version'], 'reason': '依赖已恢复，继续原已受理操作'}
            request_key = key()
            status, envelope, _ = self.request('m2', 'POST', path, body, self.admin, request_key=request_key)
            if status == 200:
                queued = True
                break
            self.assertEqual(409, status)
            self.assertEqual('VERSION_CONFLICT', envelope['code'])
        self.assertTrue(queued, 'Manual recovery must eventually accept a fresh version of the original operation')
        # Restart the actual approval service after durable acceptance, before the original result is available.
        approval_process=self.processes[1]
        approval_process.terminate()
        approval_process.wait(20)
        self.start('m2','approval')
        self.resource_relay.blocked_operations.discard(operation['id'])
        status, _, headers = self.request('m2', 'POST', '/api/m2/admin/operations/' + operation['id'] + '/retry', body, self.admin, request_key=request_key)
        self.assertEqual(200, status)
        self.assertEqual('true', headers['Idempotency-Replayed'])
        final = self.wait_status(app['id'], {'APPROVED'})
        self.assertTrue(final['claim']['verified'])
        self.assertEqual(1, self.resource_relay.active_commands[operation['id']])

    def test_11_real_g6_audit_and_mail_delivery_remain_separate_from_approval(self):
        app = self.application(20)
        self.approved(app)
        self.wait_status(app['id'], {'APPROVED'})
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            records = self.expect('m3', 'GET', '/api/m3/admin/notifications?sourceId=' + app['id'] + '&status=SENT&pageSize=100', session=self.admin)
            if records['items'] and any(app['id'].encode('ascii') in message for message in self.sink.messages):
                break
            time.sleep(1)
        self.assertTrue(records['items'], 'A real G6 delivery record must be SENT')
        self.assertTrue(any(app['id'].encode('ascii') in message for message in self.sink.messages), 'The controlled SMTP sink must actually accept the message')
        start = clock(dt.datetime.now(ZONE) - dt.timedelta(hours=1))
        end = clock(dt.datetime.now(ZONE) + dt.timedelta(minutes=1))
        audits = self.expect('m3', 'GET', '/api/m3/audit-events?' + urllib.parse.urlencode({'sourceId': app['id'], 'from': start, 'to': end, 'pageSize': 100}), session=self.admin)
        self.assertGreaterEqual(audits['total'], 4)
        serialized = json.dumps(audits, ensure_ascii=False)
        self.assertNotIn('qa@example.invalid', serialized)
        self.assertNotIn(self.password, serialized)

    def test_12_atomic_expiry_preserves_predeadline_approval_and_blocks_late_active(self):
        app = self.application(22)
        snapshot = {name: app[name] for name in ('applicantId', 'start', 'end', 'deadline', 'attendeeCount', 'purpose', 'configVersion')}
        service = {'Authorization': 'Bearer ' + self.keys['G4_SERVICE_G2_TOKEN']}

        def command(source, version, expiry=False):
            body = {'operationId': key(), 'sourceVersion': str(version), 'action': 'EXPIRE_IF_NOT_APPROVED' if expiry else 'SET_STATE', 'roomId': self.room,
                    'application': dict(snapshot), 'actorUserId': None, 'reason': '隔离截止并发验证', 'traceId': key()}
            if not expiry:
                body['desiredState'] = 'ACTIVE'
            return body

        source = key()
        snapshot['deadline'] = clock(dt.datetime.now(ZONE) - dt.timedelta(seconds=1))
        expire = command(source, 2, True)
        result = self.expect('m1', 'POST', '/internal/claims/M2/' + source + '/expire-if-not-approved', expire, headers=service)
        self.assertEqual('EXPIRED', result['outcome'])
        self.assertEqual('EXPIRED', result['result']['state'])
        self.assertEqual('STALE_SOURCE_VERSION', self.expect('m1', 'PUT', '/internal/claims/M2/' + source, command(source, 1), headers=service, status=409)['code'])
        self.assertEqual('SOURCE_TERMINAL', self.expect('m1', 'PUT', '/internal/claims/M2/' + source, command(source, 3), headers=service, status=409)['code'])

        source = key()
        snapshot['deadline'] = clock(dt.datetime.now(ZONE) + dt.timedelta(seconds=30))
        early = command(source, 1, True)
        self.assertEqual('DEADLINE_NOT_REACHED', self.expect('m1', 'POST', '/internal/claims/M2/' + source + '/expire-if-not-approved', early, headers=service, status=409)['code'])
        self.expect('m1', 'GET', '/internal/operations/' + early['operationId'], headers=service, status=404)
        lookup = self.expect('m1', 'POST', '/internal/claims/query', {'sourceType': 'M2', 'sourceIds': [source]}, headers=service)
        self.assertIsNone(lookup['items'][0]['result'])

        # The actual final decision happens after a real PostgreSQL room lock wait, not at request arrival.
        source = key()
        fixture = self.fixture('HOLD_ROOM', self.room, 4000)
        try:
            self.assertEqual('LOCKED', fixture.stdout.readline().strip())
            snapshot['deadline'] = clock(dt.datetime.now(ZONE) + dt.timedelta(seconds=2))
            active = command(source, 1)
            status, error, headers = self.request('m1', 'PUT', '/internal/claims/M2/' + source, active, headers=service)
            self.assertEqual(422, status)
            self.assertEqual('DEADLINE_PASSED', error['code'])
            self.assertEqual('true', headers['Operation-Recorded'])
        finally:
            try:
                fixture.communicate(timeout=15)
            except subprocess.TimeoutExpired:
                fixture.kill()
                fixture.communicate(timeout=5)
        recorded = self.expect('m1', 'GET', '/internal/operations/' + active['operationId'], headers=service)
        self.assertEqual('DECLINED', recorded['kind'])
        self.assertEqual('EXPIRED', recorded['result']['state'])

        source = key()
        deadline = dt.datetime.now(ZONE) + dt.timedelta(seconds=20)
        snapshot['deadline'] = clock(deadline)
        active = command(source, 1)
        applied = self.expect('m1', 'PUT', '/internal/claims/M2/' + source, active, headers=service)
        self.assertEqual('ACTIVE', applied['state'])
        self.assertLess(dt.datetime.fromisoformat(applied['effectiveApprovedAt']), deadline)
        time.sleep(max(0, (deadline - dt.datetime.now(ZONE)).total_seconds()) + 0.2)
        expiry = command(source, 2, True)
        # The DB is on a separate test host: a local sleep does not prove its authoritative deadline passed.
        until=time.monotonic()+10
        while True:
            status,envelope,_=self.request('m1','POST','/internal/claims/M2/'+source+'/expire-if-not-approved',expiry,headers=service)
            if status==200:
                preserved=envelope['data'];break
            self.assertEqual((409,'DEADLINE_NOT_REACHED'),(status,envelope.get('code')))
            if time.monotonic()>=until:self.fail('The database did not reach the accepted deadline within the bounded observation window')
            time.sleep(0.3)
        self.assertEqual('ALREADY_APPROVED', preserved['outcome'])
        self.assertEqual(applied['effectiveApprovedAt'], preserved['result']['effectiveApprovedAt'])
        self.assertEqual('2', preserved['result']['resultVersion'])
        original = self.expect('m1', 'GET', '/internal/operations/' + active['operationId'], headers=service)
        self.assertEqual('1', original['result']['resultVersion'])
        release = command(source, 3)
        release['desiredState'] = 'RELEASED'
        self.assertEqual('RELEASED', self.expect('m1', 'PUT', '/internal/claims/M2/' + source, release, headers=service)['state'])

    def test_13_current_rules_change_new_submissions_without_changing_old_deadlines(self):
        old = self.application(24)
        config = self.expect('m2', 'GET', '/api/m2/admin/config', session=self.admin)
        original = dict(config['values'])
        try:
            changed = dict(original, applicationAdvanceDays=1)
            updated = self.expect('m2', 'PATCH', '/api/m2/admin/config', {'expectedVersion': config['version'], 'values': changed}, self.admin)
            current = self.expect('m2', 'GET', '/api/m2/application-rules', session=self.applicant)
            self.assertEqual(updated['version'], current['configVersion'])
            self.assertEqual(1, current['rules']['advanceDays'])
            self.assertEqual({'minHours': 1, 'maxHours': 8, 'minAdvanceMinutes': 60, 'advanceDays': 1, 'approvalHours': 24, 'approvalLevels': 2}, current['rules'])
            preserved = self.expect('m2', 'GET', '/api/m2/applications/' + old['id'], session=self.applicant)
            self.assertEqual(old['deadline'], preserved['deadline'])
            self.assertEqual(old['configVersion'], preserved['configVersion'])
            body = {name: old[name] for name in ('roomId', 'start', 'end', 'purpose', 'attendeeCount', 'contact')}
            error = self.expect('m2', 'POST', '/api/m2/applications', body, self.applicant, status=422)
            self.assertEqual('TIME_RULE_VIOLATION', error['code'])
        finally:
            current = self.expect('m2', 'GET', '/api/m2/admin/config', session=self.admin)
            self.expect('m2', 'PATCH', '/api/m2/admin/config', {'expectedVersion': current['version'], 'values': original}, self.admin)

    def test_14_auth_csrf_closed_input_and_body_limits_precede_business_writes(self):
        self.assertEqual('UNAUTHENTICATED',self.expect('m2','GET','/api/m2/application-rules',status=401)['code'])
        self.assertEqual('FORBIDDEN',self.expect('m2','POST','/api/m2/applications',{},self.applicant,headers={'X-CSRF-Token':'invalid'},status=403)['code'])
        for path in ('/api/m2/application-rules?unexpected=1','/api/m2/applications?page=1&page=2','/api/m2/applications?view=OWN&level=1'):
            self.assertEqual('VALIDATION_ERROR',self.expect('m2','GET',path,session=self.applicant,status=400)['code'])
        for body,headers in (({'unexpected':True},None),({'padding':'x'*65537},None),({}, {'Content-Type':'text/plain'})):
            self.assertEqual('VALIDATION_ERROR',self.expect('m2','POST','/api/m2/applications',body,self.applicant,headers=headers,status=400)['code'])
        # No forbidden response may expose the requested private body through the centralized audit.
        query=urllib.parse.urlencode({'from':clock(dt.datetime.now(ZONE)-dt.timedelta(hours=1)),'to':clock(dt.datetime.now(ZONE)+dt.timedelta(minutes=1)),'pageSize':100})
        audits=self.expect('m3','GET','/api/m3/audit-events?'+query,session=self.admin)
        serialized=json.dumps(audits,ensure_ascii=False)
        self.assertNotIn('x'*1000,serialized)
        self.assertNotIn(self.applicant['token'],serialized)

    def test_15_real_g6_outbox_reference_uses_g2_owner_port_and_current_user_scope(self):
        app=self.application(26)
        query=urllib.parse.urlencode({'ownerGroup':'G2','sourceId':app['id'],'category':'OTHER','pageSize':100})
        operations=self.expect('m2','GET','/api/m2/admin/operations?'+query,session=self.admin)
        self.assertGreaterEqual(operations['total'],2)
        operation=operations['items'][0]
        path='/api/m3/admin/outbox-references/'+operation['id']+'?module=m2&ownerGroup=G2'
        reference=self.expect('m3','GET',path,session=self.admin)
        self.assertEqual(('G2','G6',app['id']),(reference['ownerGroup'],reference['destination'],reference['source']['id']))
        self.assertNotIn('envelope',reference)
        overview=self.expect('m3','GET','/api/m3/admin/overview?roomId='+self.room,session=self.admin)
        m2=next(domain for domain in overview['domains'] if domain['module']=='m2')
        self.assertTrue(m2['available'],'G6 must consume real m2 metrics with the current user scope')
        self.assertIsNotNone(m2['metrics']['operations'])
        headers={'Authorization':'Bearer '+self.keys['G5_SERVICE_G6_TOKEN'],'X-Actor-Session':self.admin['token']}
        internal='/internal/outbox-references/'+operation['id']+'?ownerGroup=G2&actorUserId='+self.admin['principal']['userId']
        direct=self.expect('m2','GET',internal,headers=headers)
        self.assertEqual(reference['eventId'],direct['eventId'])
        denied=internal.replace(self.admin['principal']['userId'],self.applicant['principal']['userId'])
        self.assertEqual('FORBIDDEN',self.expect('m2','GET',denied,headers=headers,status=403)['code'])
        other=self.expect('m1','POST','/api/m1/admin/rooms',{'code':'QA'+secrets.token_hex(4),'name':'隔离范围外教室','location':'合成测试区','area':'QA','type':'CLASSROOM','capacity':20,'schoolWide':True,'deptId':None},self.admin,status=201)
        self.assertEqual('FORBIDDEN',self.expect('m2','GET','/api/m2/admin/operations?roomId='+other['id'],session=self.admin,status=403)['code'])

    def test_16_applicant_with_current_manager_permission_can_terminate_own_approved_application(self):
        app=self.application(28,self.admin)
        self.approved(app)
        approved=self.wait_status(app['id'],{'APPROVED'},self.admin,required_action='application:terminate')
        self.assertIn('application:terminate',approved['allowedActions'])
        pending=self.expect('m2','POST','/api/m2/applications/'+app['id']+'/terminate',{'expectedVersion':approved['version'],'reason':'申请人同时具有管理权限，终止自己的已批准申请'},self.admin,status=202)
        self.assertEqual('G2',pending['operation']['ownerGroup'])
        final=self.wait_status(app['id'],{'TERMINATED'},self.admin)
        self.assertEqual('RELEASED',final['claim']['state'])

    def test_17_real_g5_outbox_accepts_the_g6_receipt_and_converges(self):
        department=self.expect('m2','POST','/api/m2/admin/departments',{'code':'ACK'+secrets.token_hex(4),'name':'合成回执协议验收'},self.admin,status=201)
        query=urllib.parse.urlencode({'ownerGroup':'G5','sourceId':department['id'],'pageSize':100})
        deadline=time.monotonic()+90
        while True:
            records=self.expect('m2','GET','/api/m2/admin/operations?'+query,session=self.admin)
            if records['items'] and all(row['status']=='SUCCEEDED' for row in records['items']):break
            if time.monotonic()>=deadline:self.fail('Real G5 sender must accept G6-I01 accepted/duplicate receipt without an invented acceptedAt field')
            time.sleep(1)
        self.assertTrue(all(row['ownerGroup']=='G5' and row['result'] is not None for row in records['items']))
        query=urllib.parse.urlencode({'sourceId':department['id'],'from':clock(dt.datetime.now(ZONE)-dt.timedelta(hours=1)),'to':clock(dt.datetime.now(ZONE)+dt.timedelta(minutes=1)),'pageSize':100})
        audits=self.expect('m3','GET','/api/m3/audit-events?'+query,session=self.admin)
        self.assertGreaterEqual(audits['total'],1,'The real G6 inbox and central audit must contain the original G5 event')
        self.assertTrue(all(row['producer']=='G5' for row in audits['items']))


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    sys.stderr.reconfigure(encoding='utf-8')
    preview=os.environ.get('G2_FULL_TEST_PREVIEW')=='1'
    try:
        program=unittest.main(verbosity=2,exit=False,failfast=True)
    except KeyboardInterrupt:
        FullApproval.stop()
        raise SystemExit(130)
    if preview:
        try:
            if program.result.wasSuccessful():
                stop_file=FullApproval.output/'preview.stop'
                if stop_file.exists():stop_file.unlink()
                # Explicit local-only option; CI never leaves processes running or exposes credentials.
                print('PREVIEW_READY: isolated services remain available for browser acceptance; write preview.stop or interrupt to stop.',flush=True)
                deadline=time.monotonic()+7200
                while time.monotonic()<deadline and not stop_file.exists():time.sleep(0.5)
        except KeyboardInterrupt:
            pass
        finally:
            FullApproval.stop()
    raise SystemExit(0 if program.result.wasSuccessful() else 1)
