import http.server
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import threading
import unittest


class SourceHttpBudgetTest(unittest.TestCase):
    def test_a_completed_response_cancels_its_absolute_deadline(self):
        class CompleteBody(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"ok")

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), CompleteBody)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            with tempfile.TemporaryDirectory() as directory:
                script = "import time; from http_budget import BoundedYoutubeDL; y=BoundedYoutubeDL({'quiet':True,'proxy':''}, http_seconds=0.3); assert y.urlopen('http://127.0.0.1:%d/').read()==b'ok'; time.sleep(0.5)" % server.server_port
                result = subprocess.run([sys.executable, "-c", script], cwd=directory,
                                        env={**os.environ, "PYTHONPATH": str(pathlib.Path(__file__).parent)},
                                        capture_output=True, timeout=4)
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                self.assertFalse((pathlib.Path(directory) / "worker-result.json").exists())
        finally:
            server.shutdown()
            server.server_close()

    def test_slow_but_continuous_body_cannot_extend_one_http_request(self):
        class SlowBody(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Length", "100")
                self.end_headers()
                try:
                    for _ in range(100):
                        self.wfile.write(b"x")
                        self.wfile.flush()
                        threading.Event().wait(0.05)
                except (BrokenPipeError, ConnectionResetError):
                    pass

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), SlowBody)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with tempfile.TemporaryDirectory() as directory:
                script = "from http_budget import BoundedYoutubeDL; y=BoundedYoutubeDL({'quiet':True,'proxy':''}, http_seconds=0.3); y.urlopen('http://127.0.0.1:%d/').read()" % server.server_port
                result = subprocess.run([sys.executable, "-c", script], cwd=directory,
                                        env={**os.environ, "PYTHONPATH": str(pathlib.Path(__file__).parent)},
                                        capture_output=True, timeout=4)
                self.assertEqual(result.returncode, 124, result.stderr.decode())
                outcome = json.loads((pathlib.Path(directory) / "worker-result.json").read_text())
                self.assertEqual(outcome["reason"], "SOURCE_TIMEOUT")
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
