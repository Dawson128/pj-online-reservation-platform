#!/usr/bin/env python3
"""GET existing G6 aggregate and compare four components to an external manifest.
Credentials: G1_OPS_COOKIE environment only. No response body or secret is logged.
"""
import argparse
import json
import os
import sys
import urllib.request
from urllib.parse import urlsplit

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None

parser = argparse.ArgumentParser()
parser.add_argument('--base', required=True)
parser.add_argument('--expected', required=True, help='JSON: components array copied from reviewed deployment manifest')
args = parser.parse_args()
try:
    base = urlsplit(args.base)
    if (base.username or base.password or base.query or base.fragment or base.path not in ('', '/')
        or not base.hostname or not (base.scheme == 'https' or
            base.scheme == 'http' and base.hostname in ('localhost', '127.0.0.1', '::1'))):
        raise ValueError('invalid origin')
    expected = json.load(open(args.expected, encoding='utf-8'))['components']
    names = {'web', 'reservation', 'approval', 'maintenance'}
    if len(expected) != 4 or {x['name'] for x in expected} != names:
        raise ValueError('manifest must cover four components')
    cookie = os.environ['G1_OPS_COOKIE']
    if not cookie or '\n' in cookie or '\r' in cookie:
        raise ValueError('invalid cookie')
    req = urllib.request.Request(args.base.rstrip('/') + '/api/m3/admin/runtime',
        headers={'Cookie': cookie, 'Accept': 'application/json', 'Cache-Control': 'no-cache'}, method='GET')
    with urllib.request.build_opener(NoRedirect).open(req, timeout=15) as response:
        raw = response.read(131073)
    if len(raw) > 131072:
        raise ValueError('response too large')
    actual = json.loads(raw)['data']['components']
    if len(actual) != 4 or {x['name'] for x in actual} != names:
        raise ValueError('unexpected components')
    for wanted in expected:
        item = next(x for x in actual if x['name'] == wanted['name'])
        if item.get('available') is not True or item.get('error') is not None:
            raise ValueError('component unavailable')
        for key in ('commit', 'tag', 'imageDigest'):
            if not wanted.get(key) or item.get(key) != wanted[key]:
                raise ValueError('version mismatch')
        if item['name'] != 'web':
            if not wanted.get('migrationVersions') or item.get('migrationVersions') != wanted['migrationVersions']:
                raise ValueError('migration mismatch')
    print('RUNTIME_MANIFEST_MATCH: four components; independent fault injection still required')
except Exception:
    print('RUNTIME_UNVERIFIED: configuration, authorization, transport, availability or manifest mismatch', file=sys.stderr)
    sys.exit(2)
