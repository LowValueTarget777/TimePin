"""TimePin -> AstrBot IM relay. Standard library, Python 3.9+, one fixed route per process."""

import hashlib
import hmac
import json
import os
import re
import sqlite3
import time
from contextlib import closing
from http.client import HTTPConnection, HTTPException, HTTPSConnection
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import urlsplit


MAX_BODY = 65536
ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
HEADERS = ("X-TimePin-Timestamp", "X-TimePin-Delivery", "X-TimePin-Signature")


def astrbot_sender(endpoint, token, umo):
    """Bind credentials and the receiving conversation outside the webhook body."""
    url = urlsplit(endpoint)
    if (
        not url.hostname
        or url.username is not None
        or url.query
        or url.fragment
        or url.path not in ("/api/v1/im/message", "/api/v1/im/messages")
        or not token.strip()
        or not umo.strip()
    ):
        raise ValueError("请检查 AstrBot IM 地址、密钥和目标会话")
    if url.scheme == "https":
        connection = HTTPSConnection
    elif url.scheme == "http" and url.hostname in ("127.0.0.1", "::1"):
        connection = HTTPConnection
    else:
        raise ValueError("AstrBot IM 请使用 HTTPS 或本机回环地址")
    port = url.port

    def send(text):
        data = json.dumps({"umo": umo, "message": [{"type": "plain", "text": text}]}).encode()
        headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
        with closing(connection(url.hostname, port, timeout=4)) as conn:
            conn.request("POST", url.path, data, headers)
            with conn.getresponse() as response:
                if not 200 <= response.status < 300:
                    return False
                raw = response.read(MAX_BODY + 1)
                if len(raw) > MAX_BODY:
                    return False
                if not raw:
                    return response.status == 204
                result = json.loads(raw)
                return (
                    isinstance(result, dict)
                    and result.get("status") not in ("error", "failed", "failure")
                    and result.get("success") is not False
                    and not result.get("error")
                )

    return send


class Receiver:
    """Use a private, persistent SQLite file. Never store calendar content or secrets."""

    def __init__(self, secret, member_id, calendar_id, rule_id, database, send):
        self.key = secret.encode()
        self.route = (member_id, calendar_id, rule_id)
        if len(self.key) < 32 or not all(ID.fullmatch(i) for i in self.route):
            raise ValueError("请配置至少 32 字节的密钥以及固定成员、日历和规则编号")
        self.database = database
        self.send = send
        with closing(sqlite3.connect(database)) as db, db:
            db.execute("""CREATE TABLE IF NOT EXISTS deliveries(
                id TEXT PRIMARY KEY, digest BLOB NOT NULL, updated INTEGER NOT NULL, sent INTEGER NOT NULL)""")
            db.execute("CREATE INDEX IF NOT EXISTS expiry ON deliveries(updated)")

    def accept(self, timestamp, delivery_id, signature, raw):
        now = int(time.time())
        if (
            len(raw) > MAX_BODY
            or not re.fullmatch(r"[0-9]{1,12}", timestamp)
            or abs(now - int(timestamp)) > 300
            or not ID.fullmatch(delivery_id)
            or not re.fullmatch(r"sha256=[0-9a-f]{64}", signature)
        ):
            return 401
        payload = (timestamp + "." + delivery_id + ".").encode() + raw
        expected = "sha256=" + hmac.new(self.key, payload, hashlib.sha256).hexdigest()
        if not hmac.compare_digest(signature, expected):
            return 401
        try:
            event = json.loads(raw.decode("utf-8"))
        except (ValueError, RecursionError):
            return 400
        if not isinstance(event, dict) or event.get("id") != delivery_id:
            return 400
        if tuple(event.get(k) for k in ("userId", "calendarId", "ruleId")) != self.route:
            return 403
        name, summary, count = event.get("name"), event.get("summary"), event.get("count")
        if not isinstance(name, str) or not isinstance(summary, str) or type(count) is not int or count < 1:
            return 400
        digest = hashlib.sha256(raw).digest()
        with closing(sqlite3.connect(self.database, timeout=1)) as db:
            with db:
                db.execute("DELETE FROM deliveries WHERE updated < ?", (now - 31 * 86400,))
                previous = db.execute(
                    "SELECT digest,updated,sent FROM deliveries WHERE id=?", (delivery_id,)
                ).fetchone()
                if previous:
                    if previous[0] != digest:
                        return 409
                    if previous[2]:
                        return 204
                    if previous[1] > now - 30:
                        return 503
                db.execute(
                    "INSERT OR REPLACE INTO deliveries VALUES(?,?,?,0)", (delivery_id, digest, now)
                )
            # No SQLite lock across the external call. A crashed attempt can be retried.
            text = "TimePin · " + name + "\n" + summary
            if count > 1:
                text += f"（共 {count} 条）"
            try:
                sent = self.send(text)
            except (HTTPException, OSError, ValueError):
                sent = False
            with db:
                if sent:
                    db.execute("UPDATE deliveries SET sent=1 WHERE id=?", (delivery_id,))
                else:
                    db.execute("DELETE FROM deliveries WHERE id=? AND sent=0", (delivery_id,))
        return 204 if sent else 502


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass  # Never log raw request paths, headers or payloads.

    def setup(self):
        super().setup()
        self.connection.settimeout(5)

    def do_POST(self):
        if self.path != "/timepin":
            return self.reply(404)
        if self.headers.get_content_type() != "application/json" or "Transfer-Encoding" in self.headers:
            return self.reply(415)
        if any(len(self.headers.get_all(name, [])) != 1 for name in (*HEADERS, "Content-Length")):
            return self.reply(400)
        length = self.headers["Content-Length"]
        if not re.fullmatch(r"[0-9]{1,6}", length) or not 0 < int(length) <= MAX_BODY:
            return self.reply(413)
        raw = self.rfile.read(int(length))
        if len(raw) != int(length):
            return self.reply(400)
        try:
            status = self.server.receiver.accept(*(self.headers[k] for k in HEADERS), raw)
        except sqlite3.Error:
            status = 503
        self.reply(status)

    def reply(self, status):
        self.send_response(status)
        self.send_header("Content-Length", "0")
        self.end_headers()


def main():
    env = os.environ
    send = astrbot_sender(env["ASTRBOT_MESSAGE_URL"], env["ASTRBOT_IM_KEY"], env["ASTRBOT_UMO"])
    receiver = Receiver(
        env["TIMEPIN_HOOK_SECRET"], env["TIMEPIN_MEMBER_ID"], env["TIMEPIN_CALENDAR_ID"],
        env["TIMEPIN_RULE_ID"], env["TIMEPIN_HOOK_DATABASE"], send,
    )
    bind = (env.get("TIMEPIN_HOOK_BIND", "127.0.0.1"), int(env.get("TIMEPIN_HOOK_PORT", "19101")))
    with HTTPServer(bind, Handler) as server:
        server.receiver = receiver
        server.serve_forever()


if __name__ == "__main__":
    main()
