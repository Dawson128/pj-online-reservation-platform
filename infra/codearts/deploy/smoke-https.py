#!/usr/bin/env python3
"""Validate certificate, session and CSRF over the real HTTPS gateway without logging secrets."""
import http.client
import http.cookies
import json
import os
import pathlib
import socket
import ssl
import sys

IP = os.environ.get('PJ_PUBLIC_IP', '139.9.101.3')


class LocalHTTPS(http.client.HTTPSConnection):
    def connect(self):
        connection = socket.create_connection(('127.0.0.1', 443), timeout=15)
        self.sock = self._context.wrap_socket(connection, server_hostname=IP)


def request(method, path, data=None, headers=None):
    connection = LocalHTTPS(IP, context=ssl.create_default_context(), timeout=20)
    actual_headers = {'Host': IP}
    actual_headers.update(headers or {})
    body = None
    if data is not None:
        body = json.dumps(data)
        actual_headers['Content-Type'] = 'application/json'
    connection.request(method, path, body, actual_headers)
    response = connection.getresponse()
    result = response.status, response.getheaders(), response.read(2 * 1024**2)
    connection.close()
    return result


def expect(condition, message):
    if not condition:
        raise RuntimeError(message)


status, _, body = request('GET', '/')
expect(status == 200 and b'<html' in body.lower(), 'HTTPS frontend failed')
for path in ('/internal/auth/introspect', '/actuator/health', '/api/unknown'):
    expect(request('GET', path)[0] == 404, 'Gateway exposed a protected route')
expect(request('GET', '/api/m2/auth/me')[0] == 401, 'Anonymous session was accepted')
if '--health-only' in sys.argv:
    print('PASS trusted HTTPS, frontend, protected routes and anonymous session rejection')
    raise SystemExit(0)
env = pathlib.Path(os.environ.get('PJ_DEPLOY_ROOT', '/opt/pj')) / 'shared/runtime.env'
values = dict(line.split('=', 1) for line in env.read_text().splitlines() if line and not line.startswith('#'))
if values.get('PJ_SMOKE_ACCOUNT'):
    account, password = values['PJ_SMOKE_ACCOUNT'], values.get('PJ_SMOKE_PASSWORD')
    expect(bool(password), 'Configured authentication probe password is missing')
else:
    account, password = values['G5_BOOTSTRAP_ACCOUNT'], values['G5_BOOTSTRAP_PASSWORD']
status, headers, body = request('POST', '/api/m2/auth/login', {
    'account': account, 'password': password})
expect(status == 200, 'HTTPS authentication probe failed')
payload = json.loads(body)
csrf = payload['data']['csrfToken']
cookie = http.cookies.SimpleCookie()
for name, value in headers:
    if name.lower() == 'set-cookie':
        cookie.load(value)
expect('PJ_SESSION' in cookie and bool(cookie['PJ_SESSION']['secure'])
       and bool(cookie['PJ_SESSION']['httponly']), 'Secure session cookie missing')
auth = {'Cookie': 'PJ_SESSION=' + cookie['PJ_SESSION'].value}
expect(request('GET', '/api/m2/auth/me', headers=auth)[0] == 200, 'Authenticated session failed')
expect(request('POST', '/api/m2/auth/logout', {}, auth)[0] == 403, 'Missing CSRF token accepted')
auth['X-CSRF-Token'] = csrf
expect(request('POST', '/api/m2/auth/logout', {}, auth)[0] == 200, 'CSRF-authenticated logout failed')
expect(request('GET', '/api/m2/auth/me', headers=auth)[0] == 401, 'Revoked session accepted')
print('PASS trusted HTTPS, frontend, protected routes, login, secure cookie, session, CSRF and logout')
