"""Exercise Maven's real HTTP resolver against a local 429 fixture, without contacting Central."""
from hashlib import sha1
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from shutil import copytree, which
from subprocess import run
from tempfile import TemporaryDirectory
from threading import Thread

PARENT = b'''<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>
<groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version><packaging>pom</packaging></project>'''
ROOT = Path(__file__).resolve().parents[1]


def verify(permanent):
    attempts = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            is_pom = self.path.endswith("/parent-1.pom")
            if is_pom:
                attempts.append(self.path)
            if is_pom and (permanent or len(attempts) <= 2):
                self.send_response(429)
                self.send_header("Retry-After", "1")
                payload = b"fixture rate limit"
            elif is_pom or self.path.endswith("/parent-1.pom.sha1"):
                self.send_response(200)
                payload = PARENT if is_pom else sha1(PARENT).hexdigest().encode()
            else:
                self.send_response(404)
                payload = b"fixture artifact missing"
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *args):
            pass

    with TemporaryDirectory(prefix="campus-maven-retry-") as folder:
        folder = Path(folder)
        copytree(ROOT / ".mvn", folder / ".mvn")
        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            thread = Thread(target=server.serve_forever, daemon=True)
            thread.start()
            (folder / "settings.xml").write_text(f'''<settings><mirrors><mirror><id>local-fixture</id>
                <mirrorOf>*</mirrorOf><url>http://127.0.0.1:{server.server_port}/repo</url>
                </mirror></mirrors></settings>''', encoding="utf-8")
            (folder / "global-settings.xml").write_text("<settings/>", encoding="utf-8")
            (folder / "pom.xml").write_text('''<project><modelVersion>4.0.0</modelVersion>
                <parent><groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version><relativePath/></parent>
                <artifactId>child</artifactId></project>''', encoding="utf-8")
            try:
                result = run([which("mvn"), "-B", "-ntp", "-gs", "global-settings.xml", "-s", "settings.xml",
                              "-Dmaven.repo.local=" + str(folder / "repository"), "validate"],
                             cwd=folder, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60)
            finally:
                server.shutdown()
                thread.join()
            if permanent:
                assert result.returncode != 0 and 3 <= len(attempts) <= 6, result.stdout + result.stderr
            else:
                assert result.returncode == 0 and len(attempts) == 3, result.stdout + result.stderr
            print(f"Maven real HTTP resolver: {'persistent 429 fails within limit' if permanent else 'two 429s recover'}; requests={len(attempts)}")


if __name__ == "__main__":
    verify(False)
    verify(True)
