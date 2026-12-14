"""Demo webhook receiver: prints each alert once, drops repeats of an Idempotency-Key, and exposes an up/down switch and JSON inbox."""
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading

up = True
seen = set()
inbox = []
duplicates = 0
lock = threading.Lock()


class AlertHandler(BaseHTTPRequestHandler):
    def do_POST(self):
        global up, duplicates
        path = self.path.split("?", 1)[0]
        length = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(length).decode() if length else ""

        if path == "/alerts":
            key = self.headers.get("Idempotency-Key")
            with lock:
                if not up:
                    print(f"webhook down: 503 {key}", flush=True)
                    self._empty(503)
                    return
                first_time = key not in seen
                if first_time:
                    seen.add(key)
                    try:
                        parsed = json.loads(body)
                    except json.JSONDecodeError:
                        parsed = body
                    received_at = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
                    inbox.append({"key": key, "receivedAt": received_at, "body": parsed})
                else:
                    duplicates += 1
            print(f"ALERT {key} {body}" if first_time else f"duplicate ignored {key}", flush=True)
            self._empty(200)
        elif path == "/down":
            with lock:
                up = False
            self._empty(204)
        elif path == "/up":
            with lock:
                up = True
            self._empty(204)
        elif path == "/reset":
            with lock:
                inbox.clear()
                seen.clear()
                duplicates = 0
                up = True
            self._empty(204)
        else:
            self._empty(404)

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path == "/inbox":
            with lock:
                payload = json.dumps({"up": up, "duplicates": duplicates, "alerts": list(inbox)}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        else:
            self._empty(404)

    def _empty(self, status):
        self.send_response(status)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def log_message(self, *args):  # one line per alert, nothing else
        pass


ThreadingHTTPServer(("0.0.0.0", 9000), AlertHandler).serve_forever()
