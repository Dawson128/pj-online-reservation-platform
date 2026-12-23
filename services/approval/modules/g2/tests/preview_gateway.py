#!/usr/bin/env python3
"""Loopback-only gateway for the built web artifact and G2's isolated full-test services.

python .../preview_gateway.py --fixture /private/browser-fixture.json [--port 5173]
Use http://localhost:5173. Does not expose fixture credentials, internal routes or source files.
This is a test helper, not a deployment server; production continues to use Nginx/TLS.
"""
import argparse
import http.server
import json
import mimetypes
import pathlib
import re
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT=pathlib.Path(__file__).resolve().parents[5]
parser=argparse.ArgumentParser()
parser.add_argument('--fixture',type=pathlib.Path,required=True)
parser.add_argument('--port',type=int,default=5173)
args=parser.parse_args()
if not 1024<=args.port<=65535:raise SystemExit('An unprivileged loopback port is required')
fixture_path=args.fixture.resolve()
if ROOT==fixture_path or ROOT in fixture_path.parents:raise SystemExit('Private fixture must stay outside Git')
fixture=json.loads(fixture_path.read_text(encoding='utf-8-sig'))
origins=fixture['origins']
if set(origins)!={'m1','m2','m3'} or not all(re.fullmatch(r'http://127\.0\.0\.1:[0-9]{1,5}',v) for v in origins.values()):
    raise SystemExit('Only the three explicit loopback full-test services are allowed')
web=(ROOT/'apps/web/dist').resolve()
if not (web/'index.html').is_file():raise SystemExit('Build the web artifact first')

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args):return None

class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self,*args):pass
    def response(self,status,data,content='application/json',headers=()):
        self.send_response(status)
        self.send_header('Content-Type',content)
        self.send_header('Content-Length',str(len(data)))
        self.send_header('Cache-Control','no-store')
        for name,value in headers:self.send_header(name,value)
        self.end_headers()
        if self.command!='HEAD':self.wfile.write(data)
    def process(self):
        path=urllib.parse.urlsplit(self.path).path
        if self.headers.get('Host') not in ('localhost:'+str(args.port),'127.0.0.1:'+str(args.port)):
            return self.response(400,b'{}')
        if path.startswith('/api/'):
            match=re.match(r'^/api/(m[123])/',path)
            if not match:return self.response(404,b'{}')
            length=int(self.headers.get('Content-Length','0'))
            if length<0 or length>65536:return self.response(400,b'{}')
            body=self.rfile.read(length) if length else None
            headers={name:self.headers[name] for name in ('Accept','Content-Type','Cookie','X-CSRF-Token','Idempotency-Key') if name in self.headers}
            request=urllib.request.Request(origins[match.group(1)]+self.path,method=self.command,data=body,headers=headers)
            try:
                try:upstream=urllib.request.build_opener(NoRedirect()).open(request,timeout=25)
                except urllib.error.HTTPError as error:upstream=error
                with upstream:
                    forwarded=[(name,value) for name,value in upstream.headers.items() if name.lower() in ('set-cookie','idempotency-replayed','retry-after','x-trace-id')]
                    return self.response(upstream.status,upstream.read(),upstream.headers.get('Content-Type','application/json'),forwarded)
            except (OSError,urllib.error.URLError):
                value={'code':'DEPENDENCY_UNAVAILABLE','message':'隔离测试服务暂不可用','traceId':str(uuid.uuid4()),'details':{'fields':[],'conflicts':[],'currentVersion':None,'operationId':None,'retryAfterSeconds':None}}
                return self.response(503,json.dumps(value,ensure_ascii=False).encode())
        if self.command not in ('GET','HEAD') or path.startswith(('/internal','/actuator','/api')):return self.response(404,b'{}')
        target=(web/urllib.parse.unquote(path).lstrip('/')).resolve()
        if web not in target.parents and target!=web:return self.response(404,b'{}')
        if not target.is_file():
            if path.startswith('/assets/'):return self.response(404,b'{}')
            target=web/'index.html'
        content={'.js':'text/javascript','.css':'text/css','.svg':'image/svg+xml','.woff2':'font/woff2'}.get(target.suffix.lower()) or mimetypes.guess_type(str(target))[0] or 'application/octet-stream'
        return self.response(200,target.read_bytes(),content)
    do_GET=process
    do_HEAD=process
    do_POST=process
    do_PATCH=process
    do_PUT=process
    do_DELETE=process

server=http.server.ThreadingHTTPServer(('127.0.0.1',args.port),Handler)
print('Isolated built-web preview: http://localhost:'+str(args.port),flush=True)
try:server.serve_forever()
except KeyboardInterrupt:pass
finally:server.server_close()
