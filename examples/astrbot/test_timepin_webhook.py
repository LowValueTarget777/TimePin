"""Both HTTP servers bind ephemeral loopback ports. No bot credentials or external network."""

import hashlib
import hmac
import json
import secrets
import sqlite3
import tempfile
import threading
import time
import unittest
from contextlib import closing, contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

from timepin_webhook import Handler, Receiver, astrbot_sender


@contextmanager
def running(handler, receiver=None):
    with HTTPServer(("127.0.0.1", 0), handler) as server:
        server.receiver = receiver
        thread = threading.Thread(target=server.serve_forever, args=(0.05,), daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join(2)


class FakeIM(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        content = self.rfile.read(int(self.headers["Content-Length"]))
        self.server.requests.append((self.path, self.headers["Authorization"], json.loads(content)))
        self.send_response(self.server.status)
        if self.server.status == 307:
            self.send_header("Location", "/unexpected")
        self.end_headers()
        self.wfile.write(self.server.reply)


class RelayTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / "dedup.sqlite"
        self.secret = secrets.token_hex(32)
        self.token = secrets.token_hex(16)
        self.event = {
            "id": "delivery-42",
            "calendarId": "cal-A",
            "userId": "member-A",
            "ruleId": "rule-A",
            "name": "明日班表",
            "summary": "明日 · 夜班",
            "count": 2,
            "trigger": "tomorrow",
            "at": 123456,
        }
        self.umo = "mock:GroupMessage:qa"

    def post(self, relay, event=None, age=0, tamper=False, wrong_id=False, path="/timepin"):
        event = event or self.event
        raw = json.dumps(event, ensure_ascii=False, separators=(",", ":")).encode()
        stamp = str(int(time.time()) - age)
        delivery = "other" if wrong_id else event["id"]
        prefix = (stamp + "." + delivery + ".").encode()
        digest = hmac.new(self.secret.encode(), prefix + raw, hashlib.sha256).hexdigest()
        headers = {
            "Content-Type": "application/json",
            "X-TimePin-Delivery": delivery,
            "X-TimePin-Timestamp": stamp,
            "X-TimePin-Signature": "sha256=" + digest,
        }
        with closing(HTTPConnection(*relay.server_address, timeout=3)) as conn:
            conn.request("POST", path, raw + (b" " if tamper else b""), headers)
            with conn.getresponse() as response:
                return response.status

    def receiver(self, fake):
        sender = astrbot_sender(
            f"http://127.0.0.1:{fake.server_port}/api/v1/im/message", self.token, self.umo
        )
        return Receiver(self.secret, "member-A", "cal-A", "rule-A", self.path, sender)

    def test_signed_replay_and_routes(self):
        with running(FakeIM) as fake, running(Handler, self.receiver(fake)) as relay:
            fake.requests = []
            fake.reply = b'{"status":"ok"}'
            fake.status = 200
            self.assertEqual(self.post(relay, path="/other"), 404)
            self.assertEqual(self.post(relay, age=301), 401)
            self.assertEqual(self.post(relay, age=-600), 401)
            self.assertEqual(self.post(relay, tamper=True), 401)
            self.assertEqual(self.post(relay, wrong_id=True), 400)
            for key in ("userId", "calendarId", "ruleId"):
                self.assertEqual(self.post(relay, {**self.event, key: "other"}), 403)
            self.assertEqual(fake.requests, [])
            event = {**self.event, "umo": "ignored"}
            self.assertEqual(self.post(relay, event), 204)
            relay.receiver = self.receiver(fake)
            self.assertEqual(self.post(relay, event, age=5), 204)
            self.assertEqual(self.post(relay, {**event, "summary": "changed"}), 409)
            self.assertEqual(len(fake.requests), 1)
            path, auth, payload = fake.requests[0]
            self.assertEqual(path, "/api/v1/im/message")
            self.assertEqual(auth, "Bearer " + self.token)
            self.assertEqual(payload["umo"], self.umo)
            self.assertEqual(payload["message"], [{"type": "plain", "text": "TimePin · 明日班表\n明日 · 夜班（共 2 条）"}])

    def test_retry_and_delivery_recovery(self):
        with running(FakeIM) as fake, running(Handler, self.receiver(fake)) as relay:
            fake.requests = []
            fake.reply = b'{"status":"error"}'
            fake.status = 200
            self.assertEqual(self.post(relay), 502)
            fake.reply = b'{"status":"ok"}'
            fake.status = 307
            self.assertEqual(self.post(relay), 502)
            self.assertEqual(len(fake.requests), 2)
            fake.status = 200
            self.assertEqual(self.post(relay), 204)
            with closing(sqlite3.connect(self.path)) as db, db:
                db.execute("UPDATE deliveries SET sent=0")
            self.assertEqual(self.post(relay), 503)
            self.assertEqual(len(fake.requests), 3)
            with closing(sqlite3.connect(self.path)) as db, db:
                db.execute("UPDATE deliveries SET updated=updated-60")
            self.assertEqual(self.post(relay), 204)
            self.assertEqual(len(fake.requests), 4)

    def test_fixed_im_address(self):
        for url in ("http://example.invalid/api/v1/im/messages", "https://example.invalid/api/v1/chat"):
            with self.assertRaises(ValueError):
                astrbot_sender(url, self.token, self.umo)


if __name__ == "__main__":
    unittest.main()
