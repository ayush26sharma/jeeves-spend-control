"""Demo webhook receiver: prints each alert once and drops repeats of an Idempotency-Key. Standard library only."""
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

seen = set()
lock = threading.Lock()


class AlertHandler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        key = self.headers.get("Idempotency-Key")
        with lock:
            first_time = key not in seen
            seen.add(key)
        print(f"ALERT {key} {body}" if first_time else f"duplicate ignored {key}", flush=True)
        self.send_response(200)
        self.end_headers()

    def log_message(self, *args):  # one line per alert, nothing else
        pass


ThreadingHTTPServer(("0.0.0.0", 9000), AlertHandler).serve_forever()
