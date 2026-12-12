"""Upgrade an isolated TimePin SQLite database through two real HTTP servers.

python scripts/verify_upgrade.py --old ./timepin-0.16.0 --new ./timepin
Requires Python 3.9+ (standard library). No deployed instance or keys are used.
"""

import argparse
import http.client
import json
import os
import secrets
import socket
import sqlite3
import subprocess
import tempfile
import time
from contextlib import closing, contextmanager
from http.cookies import SimpleCookie
from pathlib import Path


def check(ok, reason):
    if not ok:
        raise AssertionError(reason)


class Client:
    def __init__(self, port, token=None):
        self.port = port
        self.headers = {"Content-Type": "application/json"}
        if token:
            self.headers["Authorization"] = "Bearer " + token

    def call(self, route, payload=None, status=200):
        body = json.dumps(payload, ensure_ascii=False).encode() if payload is not None else None
        with closing(http.client.HTTPConnection("127.0.0.1", self.port, timeout=15)) as conn:
            conn.request("POST" if body else "GET", "/api/v1/" + route, body, self.headers)
            with conn.getresponse() as response:
                result = json.load(response)
                check(response.status == status, f"{route}: HTTP {response.status} expected {status}")
                cookie = SimpleCookie(response.getheader("Set-Cookie", ""))
                if "timepin_session" in cookie:
                    self.headers["Cookie"] = cookie["timepin_session"].OutputString(attrs=[])
                return result

    def manage(self, op, **kwargs):
        return self.call("manage", dict(kwargs, op=op, operationId=secrets.token_hex(12)))

    def run(self, cmd, expected="ok"):
        result = self.call("commands", cmd)
        check(result["code"] == expected, f"{cmd['op']}: {result['code']} expected {expected}")
        return result


@contextmanager
def server(executable, db, port):
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith("TIMEPIN_")}
    env["TIMEPIN_REGISTRATION"] = "open"
    with subprocess.Popen(
        [str(executable), "-db", str(db), "-listen", f"127.0.0.1:{port}"],
        env=env,
        cwd=db.parent,
        stdin=subprocess.DEVNULL,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    ) as process:
        try:
            deadline = time.monotonic() + 20
            while process.poll() is None and time.monotonic() < deadline:
                try:
                    version = Client(port).call("instance")["version"]
                    break
                except (ConnectionError, http.client.RemoteDisconnected):
                    time.sleep(0.08)
            else:
                raise RuntimeError(f"{executable.name} failed to start")
            yield version
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def verify_file(db):
    with closing(sqlite3.connect(db)) as conn:
        check(conn.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()[0] == 0, "busy WAL")
        check(conn.execute("PRAGMA integrity_check").fetchall() == [("ok",)], "invalid database")
        check(not conn.execute("PRAGMA foreign_key_check").fetchall(), "orphaned rows")
        return conn.execute("PRAGMA user_version").fetchone()[0]


def scenario(old, new, db, port):
    owner, peer = Client(port), Client(port)
    token = secrets.token_hex(32)
    reader = Client(port, token)

    def cmd(op, **kwargs):
        return dict(kwargs, v=1, calendarId=cal, op=op)

    def pull(client, **kwargs):
        return client.call("sync/pull", dict(kwargs, calendarId=cal, sources=True))

    def search(text):
        return owner.call("workspace", {"op": "event.search", "calendarId": cal, "text": text})["items"]

    def event(title, day):
        return {
            "title": title,
            "span": {"kind": "date", "start": f"2026-11-{day:02}", "end": f"2026-11-{day + 1:02}"},
        }

    with server(old, db, port) as previous:
        for client, name in [(owner, "Owner"), (peer, "Peer")]:
            client.call("register", {"name": name, "password": secrets.token_urlsafe(20)})
        team = owner.manage("group.create", name="升级验证")["id"]
        owner.manage("group.member", target=team, subject="Peer", role="member")
        cal = owner.manage("calendar.create", name="工作日历", color="#155544", team=team)["id"]
        grant = {"target": cal, "subjectKind": "user", "subject": "Peer"}
        authorization = dict(grant, op="calendar.grant", operationId="grant", role="editor")
        granted = owner.call("manage", authorization)
        label = {
            "calendarId": cal,
            "op": "label.save",
            "id": "monthly",
            "operationId": "label",
            "baseVersion": 0,
            "name": "月会",
            "color": "#546732",
        }
        saved_label = owner.call("workspace", label)
        token_id = owner.manage("token.create", target=cal, token=token, name="Audit", role="reader")["id"]
        series = dict(
            event("月末例会", 27),
            detailsVersion=1,
            notes="迁移关键词",
            pinned=True,
            labelId="monthly",
            repeat={"frequency": "monthly", "interval": 1, "weekOrdinal": -1},
            exceptions=[
                {"on": "2026-12-25", "cancel": True},
                {"on": "2027-01-29", "move": {"kind": "date", "start": "2027-01-30", "end": "2027-01-31"}},
            ],
        )
        create = cmd("event.create", eventId="legacy", operationId="legacy-create", event=series)
        receipt = owner.run(create)
        query = cmd(
            "event.query", window={"start": "2026-12-01", "end": "2027-02-01", "zone": "Asia/Shanghai"}
        )
        occurrences = peer.run(query)
        dates = [x["span"]["start"] for x in occurrences["occurrences"]]
        check(dates == ["2027-01-30"], "legacy recurrence exceptions")
        hits = search("迁移关键词")
        check(len(hits) == 1, "legacy search")
        batch = {
            "source": "upgrade",
            "rows": [{"externalId": str(i), "event": event(f"导入排班{i}", i)} for i in [1, 2]],
        }
        preview = owner.run(cmd("import.preview", operationId="preview", batch=batch))
        for item in preview["rows"]:
            batch["rows"][item["index"]]["baseVersion"] = item["baseVersion"]
        commit = cmd("import.commit", operationId="commit", batch=batch)
        imported = owner.run(commit)
        first, second = [row["eventId"] for row in imported["rows"]]
        snapshot = pull(peer)
        page = pull(owner, limit=1)
        check(page["more"] and not snapshot["more"] and len(snapshot["changes"]) == 3, "initial pages")
        check(snapshot["calendar"]["role"] == "editor", "combined grants")
        check(reader.run(query) == occurrences, "legacy reader token")

    schema = verify_file(db)
    with server(new, db, port) as current:
        check(previous != current, "use two different server versions")
        check(pull(peer) == snapshot, "snapshot, source versions or cursors changed")
        check(not pull(peer, cursor=snapshot["cursor"])["changes"], "upgrade emitted phantom changes")
        rest = pull(owner, cursor=page["cursor"])
        check(
            not rest["more"] and page["changes"] + rest["changes"] == snapshot["changes"],
            "interrupted snapshot failed to resume",
        )
        check(peer.run(query) == occurrences and reader.run(query) == occurrences, "legacy event query")
        check(search("迁移关键词") == hits, "search results or pagination changed")
        check(owner.call("manage", authorization) == granted, "legacy grant receipt")
        check(owner.call("workspace", label) == saved_label, "legacy workspace receipt")
        check(not owner.call("manage", {"op": "memory.detail"})["enabled"], "memory enabled without consent")
        check(owner.run(create) == receipt and owner.run(commit) == imported, "legacy receipts")
        edit = cmd(
            "event.replace", operationId="offline", baseVersion=1, eventId=first, event=event("同事后改", 3)
        )
        reader.run(edit, "forbidden")
        edited = peer.run(edit)
        delta = pull(owner, cursor=rest["cursor"])
        check(delta["changes"] == [edited["record"]] and "calendar" not in delta, "single-change delta")
        check(peer.run(edit) == edited, "offline retry")
        owner.run(dict(edit, operationId="stale"), "conflict")
        undo = cmd("import.undo", batchId=imported["batchId"], operationId="undo")
        undone = owner.run(undo)
        outcomes = {item["eventId"]: item["outcome"] for item in undone["undo"]}
        check(outcomes == {first: "changed", second: "removed"}, "undo overwrote a later edit")
        removed = pull(owner, cursor=delta["cursor"])
        check(removed["changes"] == [{"id": second, "deleted": True, "version": 2}], "tombstone delta")
        check(not search("导入排班") and len(search("同事后改")) == 1, "search updates")
        owner.manage("calendar.grant", role="remove", **grant)
        reduced = pull(peer, cursor=snapshot["cursor"])
        check(reduced["calendar"]["role"] == "reader", "group fallback")
        peer.run(dict(edit, operationId="denied", baseVersion=2), "forbidden")
        owner.manage("group.member", target=team, subject="Peer", role="remove")
        check(pull(peer, cursor=reduced["cursor"]) == {"status": "revoked"}, "role revocation")
        check(owner.call("manage", authorization) == granted, "lost grant receipt after revocation")
        check(pull(peer, cursor=reduced["cursor"]) == {"status": "revoked"}, "retry reauthorized peer")
        owner.manage("token.revoke", target=token_id)
        reader.call("commands", query, 401)
        # A v0.16 editor still sends an all-day event without the new shift fields.
        shift = {
            "kind": "work",
            "start": "22:00",
            "end": "06:00",
            "zone": "Asia/Shanghai",
            "breakMinutes": 30,
        }
        owner.run(
            cmd(
                "event.create",
                operationId="night",
                eventId="night",
                event=dict(event("夜班", 5), shift=shift),
            )
        )
        old_edit = cmd(
            "event.replace", eventId="night", baseVersion=1, operationId="legacy-edit", event=event("替班", 6)
        )
        check(owner.run(old_edit)["record"]["event"]["shift"] == shift, "legacy writer lost shift")
        final = pull(owner)

    upgraded = verify_file(db)
    check(upgraded > schema, "expected database schema upgrade")
    with server(new, db, port) as reopened:
        check(reopened == current and pull(owner) == final, "reopening changed data or cursor")
        check(owner.run(commit) == imported and owner.run(undo) == undone, "reopened receipts")
        check(not pull(owner, cursor=final["cursor"])["changes"], "receipt replay wrote data")
        check(pull(peer, cursor=reduced["cursor"]) == {"status": "revoked"}, "revocation lost on reopen")
        check(
            owner.run(query) == occurrences and search("迁移关键词") == hits, "reopened recurrence and search"
        )
        reader.call("commands", query, 401)
    check(verify_file(db) == upgraded, "schema changed twice")
    return {"old": previous, "new": current, "schema": [schema, upgraded], "result": "ok"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--old", type=Path, required=True)
    parser.add_argument("--new", type=Path, required=True)
    args = parser.parse_args()
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    with tempfile.TemporaryDirectory(prefix="timepin-upgrade-") as temp:
        result = scenario(
            args.old.resolve(strict=True), args.new.resolve(strict=True), Path(temp) / "upgrade.db", port
        )
        print(json.dumps(result))


if __name__ == "__main__":
    main()
