"""Exercise every server route and named CLI/MCP tool against fresh loopback instances."""

import argparse
import io
import json
import os
import secrets
import socket
import sqlite3
import subprocess
import tempfile
import threading
import time
from contextlib import closing
from datetime import date, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path
from urllib.request import Request, urlopen
from uuid import uuid4
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
WINDOW = {"start": "2026-11-01", "end": "2026-12-01", "zone": "Asia/Shanghai"}
EVENT = {
    "title": "早班",
    "span": {"kind": "date", "start": "2026-11-19", "end": "2026-11-20"},
}
HIDDEN = getattr(subprocess, "CREATE_NO_WINDOW", 0)


class Model(BaseHTTPRequestHandler):
    def do_POST(self):
        request = json.load(
            io.BytesIO(self.rfile.read(int(self.headers["Content-Length"])))
        )
        if isinstance(request["messages"][0]["content"], list):
            parts = request["messages"][0]["content"]
            assert parts[1]["image_url"]["url"].startswith(("data:image/png;base64,", "data:image/jpeg;base64,"))
            self.reply({"role": "assistant", "content": json.dumps({"events": [EVENT]})})
            return
        names = {tool["function"]["name"] for tool in request["tools"]}
        if "group_create" in names:
            name, args = "group_create", {"name": "测试团组"}
        else:
            name, args = "event_create", {"event": EVENT}
        assert name in names
        call = {
            "id": "test",
            "type": "function",
            "function": {"name": name, "arguments": json.dumps(args)},
        }
        self.reply({"role": "assistant", "tool_calls": [call]})

    def reply(self, message):
        body = json.dumps({"choices": [{"message": message}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        pass


class Suite:
    def __init__(self, cli, directory, url, mcp):
        self.cli, self.dir, self.url, self.mcp = cli, directory, url, mcp
        self.tools, self.routes, self.done = {}, set(), set()
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("TIMEPIN_")}

    def process(self, args, data, actor, token):
        env = dict(
            self.env,
            TIMEPIN_URL=self.url,
            TIMEPIN_SESSION_FILE=str(self.dir / actor),
            TIMEPIN_TOKEN=token,
        )
        return subprocess.run(
            [self.cli, *args],
            check=False,
            input=data,
            capture_output=True,
            env=env,
            timeout=25,
            creationflags=HIDDEN,
        )

    def rpc(self, server, actor, token, method, params):
        messages = [
            {
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {"protocolVersion": "2025-06-18"},
            },
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            {"jsonrpc": "2.0", "id": 2, "method": method, "params": params},
        ]
        p = self.process(
            [server],
            b"".join(json.dumps(m).encode() + b"\n" for m in messages),
            actor,
            token,
        )
        assert p.returncode == 0, (method, p.stderr)
        hello, result = map(json.loads, p.stdout.splitlines())
        assert hello["result"]["protocolVersion"] == "2025-06-18" and result["id"] == 2
        return result

    def call(self, name, args=None, *, actor="owner", token="", code=0):
        args = dict(args or {})
        tool = self.tools.get(name.replace(".", "_"))
        if tool and "operationId" in tool["inputSchema"]["required"]:
            args.setdefault("operationId", uuid4().hex)
        if self.mcp and tool:
            server = "mcp-admin" if name.startswith(("instance.", "model.")) else "mcp"
            reply = self.rpc(
                server,
                actor,
                token,
                "tools/call",
                {"name": tool["name"], "arguments": args},
            )["result"]
            assert reply["isError"] == bool(code), (
                name,
                reply["content"] if not code else "expected denial",
            )
            value = json.loads(reply["content"][0]["text"])
        else:
            p = self.process([name], json.dumps(args).encode(), actor, token)
            assert p.returncode == code, (
                name,
                p.returncode,
                p.stderr.decode(),
            )
            value = json.loads(p.stdout)
        if code == 0:
            self.done.add(name)
        return value


def exercise_workspace(call, cal):
    def run(op, **args):
        return call(op, dict(calendarId=cal, **args))
    assert call("workspace", {"op": "notification.detail"})["digestTime"] == ""
    assert not call("notification.detail")["participantsOnly"]
    assert call("notification.save", {"digestTime": "08:15", "participantsOnly": True})["digestTime"] == "08:15"
    text = "BEGIN:VCALENDAR\nVERSION:2.0\nBEGIN:VEVENT\nUID:cli-test\nDTSTART;VALUE=DATE:20261202\nSUMMARY:夜班\nEND:VEVENT\nEND:VCALENDAR"
    assert run("ics.preview", content=text, timeZone="UTC")["batch"]["rows"][0]["event"]["title"] == "夜班"
    assert "BEGIN:VCALENDAR" in run("ics.export")["content"]
    fid = run("subscription.add", name="测试", url="https://calendar.invalid/cli.ics", timeZone="UTC")["id"]
    assert run("subscription.list")["items"][0]["host"] == "calendar.invalid"
    assert run("subscription.refresh", id=fid, baseVersion=1)["ok"]
    assert run("subscription.delete", id=fid, baseVersion=2)["ok"]
    rules = run("automation.list")
    assert not rules["items"] and rules["destinations"][0]["id"] == "inbox"
    rule = run("automation.save", id="change", name="班表变更", baseVersion=0, enabled=True, trigger="change", time="20:00", timeZone="Asia/Shanghai", keyword="夜班", participantOnly=False, destination="inbox")
    assert rule["version"] == 1
    schedule = {"kind":"work", "zone":"Asia/Shanghai", "start":"22:00", "end":"06:00", "breakMinutes":30}
    template = run("shift.save", name="夜班", id="night", color="#112233", baseVersion=0, shift=schedule, reminderMinutes=[30])
    assert run("shift.list")["items"] == [template]
    run("event.create", eventId="night", event={"title":"夜班", "span":{"kind":"date","start":"2026-11-02","end":"2026-11-03"},"shift":schedule})
    assert "夜班" in run("automation.log")["items"][0]["summary"]
    assert run("automation.delete", id="change", baseVersion=1)["ok"]
    stats = run("shift.stats", start="2026-11-01", end="2026-12-01", holidayDates=["2026-11-02"], standardMinutes=420)
    assert stats["workMinutes"] == stats["holidayMinutes"] == 450 and stats["overtimeMinutes"] == 30
    run("shift.delete", id="night", baseVersion=1)
    assert not run("shift.list")["items"]
    label = run("label.save", name="外勤", color="#115599", baseVersion=0)["id"]
    assert run("label.list")["items"][0]["id"] == label
    memo = run("memo.save", title="未排期", notes="带资料", baseVersion=0)["id"]
    assert run("memo.list")["items"][0]["title"] == "未排期"
    run("memo.delete", id=memo, baseVersion=1)
    memo = run("memo.save", title="转日程", baseVersion=0)["id"]
    record = run("memo.schedule", id=memo, baseVersion=1, span=EVENT["span"])["record"]
    target = {"eventId": record["id"]}
    assert run("event.search", text="转日程")["items"][0]["id"] == target["eventId"]
    copies = run("event.copy", **target, baseVersion=1, dates=["2026-11-23","2026-11-25"])
    assert len(copies["items"]) == 2
    assert run("event.attend", **target, baseVersion=1, joined=True)["record"]["event"]["participants"]
    post = run("thread.post", **target, text="附名单", name="members.txt", mime="text/plain", data="aGVsbG8=")
    assert run("thread.list", **target)["items"][0]["id"] == post["id"]
    assert run("attachment.get", **target, id=post["id"])["data"] == "aGVsbG8="
    assert run("activity.list")["items"][0]["kind"] == "thread.post"
    assert run("thread.delete", **target, id=post["id"])["ok"]
    assert not run("thread.list", **target)["items"]
    run("label.delete", id=label, baseVersion=1)
    run("event.create", eventId="rec", event=dict(EVENT, repeat={"frequency":"daily","interval":1}))
    split = run("event.split", eventId="rec", baseVersion=1, on="2026-11-20", cancel=True)
    assert split["record"]["event"]["repeat"]["until"] == "2026-11-19"
    history = run("event.history", eventId="rec")["items"][0]
    assert history["record"]["version"] == 1 and history["baseVersion"] == 2
    run("event.delete", eventId="rec", baseVersion=2)
    deleted = run("event.trash")["items"][0]
    restored = run("event.restore", eventId="rec", revision=deleted["seq"], baseVersion=3)
    assert restored["record"]["version"] == 4 and not run("event.trash")["items"]


def exercise(s, password, model_url, apk):
    call = s.call
    contract = call("openapi")
    with urlopen(s.url + "/healthz", timeout=5) as reply:
        assert reply.read() == b"ok\n"
    with urlopen(s.url + "/api/v1/openapi.json", timeout=5) as reply:
        assert json.load(reply) == contract
    with urlopen(s.url + "/api/v1/schema.json", timeout=5) as reply:
        assert json.load(reply) == json.loads(
            (ROOT / "contract/v1/schema.json").read_bytes()
        )
    s.routes = {
        op["operationId"]
        for methods in contract["paths"].values()
        for op in methods.values()
    }
    s.tools = {tool["name"]: tool for tool in call("tools")}
    member = s.rpc("mcp", "anon", "", "tools/list", {})["result"]["tools"]
    admin = s.rpc("mcp-admin", "anon", "", "tools/list", {})["result"]["tools"]
    members = {t["name"] for t in member}
    admins = {t["name"] for t in admin}
    assert members.isdisjoint(admins) and members | admins == s.tools.keys()
    assert "error" in s.rpc(
        "mcp", "anon", "", "tools/call", {"name": "instance_overview", "arguments": {}}
    )
    print(
        f"{'MCP' if s.mcp else 'CLI'}: {len(s.routes)} HTTP operations; {len(members)} member + {len(admins)} console tools",
        flush=True,
    )
    call("instance")
    call("admin.login", {"name": "operator", "password": password})
    call("admin.state")
    call("admin.manage", {"op": "instance.detail"})
    call("instance.detail")
    call("instance.registration", {"enabled": True})
    owner = call("register", {"name": "owner", "password": password})["id"]
    call("login", {"name": "owner", "password": password})
    assert call("session.refresh")["expires"] > time.time() + 89 * 86400
    devices = call("session.detail")["devices"]
    assert len(devices) == 2 and devices[0]["current"]
    assert call("session.revoke", {"target": devices[1]["id"]})["revoked"] == 1
    assert len(call("session.detail")["devices"]) == 1
    cal = call("state")["calendars"][0]["id"]
    code = secrets.token_hex(32)
    call("instance.invite", {"token": code})
    guest = call(
        "register",
        {"name": "guest", "password": password, "invite": code},
        actor="guest",
    )["id"]
    exercise_workspace(call, cal)
    call("instance.overview")
    call("changes")
    call("manage", {"op": "display.detail"})
    memory = call("memory.detail")
    assert memory == {"enabled": False, "version": 0, "text": ""}
    assert call("memory.update", dict(enabled=True, text="晚班", baseVersion=0))["version"] == 1
    assert call("memory.detail")["text"] == "晚班"
    assert call("memory.update", dict(enabled=False, text="", baseVersion=1))["ok"]
    assert call("memory.detail")["text"] == ""
    prefs = call("display.detail")
    prefs["weekStart"] = "monday"
    assert call("display.update", {"display": prefs})["weekStart"] == "monday"
    profile = call("profile.detail")
    call(
        "profile.update", {"revision": profile["revision"], "displayName": "值班机器人"}
    )
    group = call("group.create", {"name": "排班组"})["id"]
    call("group.detail", {"target": group})
    invite = call("group.invite", {"target": group, "role": "member"})
    call("group.uninvite", {"target": group, "inviteId": invite["id"]})
    invite = call("group.invite", {"target": group, "role": "member"})
    call("invite.accept", {"token": invite["token"]}, actor="guest")
    call("group.member", {"target": group, "subject": "guest", "role": "admin"})
    call("group.transfer", {"target": group, "subject": "guest"})
    book = call("calendar.create", {"name": "班表", "color": "#118877"})["id"]
    call("calendar.update", {"target": book, "name": "机器人班表", "color": "#116688"})
    call("calendar.detail", {"target": book})
    call("calendar.visible", {"target": book, "enabled": True})
    call(
        "calendar.grant",
        {
            "target": book,
            "subjectKind": "user",
            "subject": "guest",
            "role": "contributor",
        },
    )
    def cooperate(op, actor="owner", **values):
        return call(op, {"calendarId":book, **values}, actor=actor)
    people = cooperate("collab.members")
    assert {p["id"] for p in people["items"]} == {owner, guest}
    assert cooperate("availability.share", calendarIds=[book], baseVersion=0)["version"] == 1
    cooperate("availability.share", "guest", calendarIds=[book], baseVersion=0)
    assert cooperate("availability.query", memberIds=[owner, guest], date="2027-03-10", timeZone="Asia/Shanghai")["slots"]
    choice = cooperate("poll.create", title="一起聚餐", dates=["2027-03-10","2027-03-11"])["id"]
    cooperate("poll.vote", "guest", id=choice, dates=["2027-03-11"])
    result = cooperate("poll.list")["items"][0]
    assert result["votes"][0]["userId"] == guest
    cooperate("poll.close", id=choice, baseVersion=result["version"])
    for actor, participant, ev_id, start, end in [
        ("owner",owner,"morning","2027-03-10","2027-03-11"),
        ("guest",guest,"evening","2027-03-11","2027-03-12"),
    ]:
        cooperate("event.create", actor, eventId=ev_id, event={"title": ev_id,
            "participants":[participant],"span":{"kind":"date","start":start,"end":end},
            "shift":{"kind":"work","zone":"Asia/Shanghai","start":"08:30","end":"17:00","breakMinutes":30}})
    cooperate("event.ack", "guest", eventId="morning",baseVersion=1)
    assert any(p["read"] for p in cooperate("event.readers",eventId="morning")["items"])
    swap = cooperate("swap.request",eventId="morning",otherEventId="evening",baseVersion=1,otherVersion=1,participantId=guest)
    assert cooperate("swap.list","guest")["items"][0]["id"] == swap["id"]
    assert cooperate("swap.respond","guest",id=swap["id"],decision="accept")["ok"]
    assert cooperate("event.get",eventId="morning")["record"]["event"]["participants"] == [guest]
    invite = call("calendar.invite", {"target": book, "role": "reader"})
    call("calendar.uninvite", {"target": book, "inviteId": invite["id"]})
    call(
        "calendar.publish",
        {
            "target": "mobile-" + str(uuid4()),
            "name": "离线副本",
            "color": "#228866",
            "records": [],
        },
    )
    share = call("calendar.share", {"target": book, "enabled": True})["token"]
    call("publicCalendar", dict(WINDOW, token=share), actor="anon")
    shares = call("instance.directory", {"section": "shares"})["items"]
    call(
        "instance.unshare",
        {
            "target": book,
            "revision": next(row["revision"] for row in shares if row["id"] == book),
        },
    )
    call("publicCalendar", dict(WINDOW, token=share), actor="anon", code=3)
    secret = secrets.token_hex(32)
    token_id = call(
        "token.create",
        {"target": book, "name": "机器人", "token": secret, "role": "contributor"},
        actor="guest",
    )["id"]
    call("token.list", actor="guest")

    def bot(name, args, code=0):
        return call(name, args, actor="bot", token=secret, code=code)

    for path, name, params in [
        ("/changes", "changes", {}),
        ("/ai/tools", "ai.tools", {"calendarId": book}),
    ]:
        assert contract["paths"][path]["get"]["security"] == [{"session": []}]
        call(name, params, actor="anon", code=3)
        bot(name, params, 3)
    core = {"calendarId": book, "eventId": "night"}
    call(
        "commands", {"v": 1, "op": "event.query", "calendarId": book, "window": WINDOW}
    )
    bot("event.create", dict(core, event=EVENT))
    record = bot("event.get", core)["record"]
    assert record["creatorId"] == guest
    bot(
        "event.replace",
        dict(core, baseVersion=record["version"], event=dict(EVENT, title="晚班")),
    )
    bot("event.replace", dict(core, baseVersion=record["version"], event=EVENT), 3)
    assert bot("event.query", {"calendarId": book, "window": WINDOW})["occurrences"]
    bot("event.delete", dict(core, baseVersion=2))
    bot("event.query", {"calendarId": cal, "window": WINDOW}, 3)
    rows = []
    for day in range(30):
        start = date(2026, 11, 1) + timedelta(days=day)
        rows.append(
            {
                "externalId": f"slot-{day + 1:03}",
                "event": {
                    "title": f"班次 {day + 1}",
                    "span": {
                        "kind": "date",
                        "start": start.isoformat(),
                        "end": (start + timedelta(days=1)).isoformat(),
                    },
                },
            }
        )
    source = {"source": "astrbot-roster", "rows": rows}
    batch = {"calendarId": book, "operationId": "import-1", "batch": source}

    def preview_commit():
        preview = bot("import.preview", batch)
        for x in preview["rows"]:
            source["rows"][x["index"]]["baseVersion"] = x["baseVersion"]
        result = bot("import.commit", batch)
        assert result == bot("import.commit", batch)
        return result

    assert [r["outcome"] for r in preview_commit()["rows"]].count("created") == 30
    batch["operationId"] = "import-2"
    for row in source["rows"]:
        row.pop("baseVersion")
    source["rows"][0]["event"]["title"] = "调整后的班次"
    receipt = preview_commit()
    assert sorted(r["outcome"] for r in receipt["rows"]) == ["unchanged"] * 29 + [
        "updated"
    ]
    undo = {"calendarId": book, "batchId": receipt["batchId"]}
    assert bot("batches", {"calendarId": book})
    bot("import.undoPreview", undo)
    assert bot("import.undo", undo)["undo"][0]["outcome"] == "restored"
    # Test the actual code that plugin authors copy, with a scoped bot member.
    spec = spec_from_file_location(
        "timepin_roster", ROOT / "examples/astrbot/timepin_roster.py"
    )
    module = module_from_spec(spec)
    spec.loader.exec_module(module)
    plugin = module.TimePin(s.url, secret, book)
    plugin_rows = [{"externalId": "slot-001", "event": rows[0]["event"]}]
    plan, frozen = plugin.prepare_import("tutorial-bot", plugin_rows, "plugin-01")
    assert plan["rows"][0]["outcome"] == "created"
    assert len(plugin.query("2026-11-01", "2026-11-02")) == 1
    submitted = plugin.command("import.commit", **frozen)
    assert submitted == plugin.command("import.commit", **frozen)
    assert len(plugin.query("2026-11-01", "2026-11-02")) == 2
    target = {"batchId": submitted["batchId"]}
    assert (
        plugin.command("import.undoPreview", **target)["undo"][0]["outcome"]
        == "removed"
    )
    assert (
        plugin.command("import.undo", operationId="tutorial-undo", **target)["undo"][0][
            "outcome"
        ]
        == "removed"
    )
    assert call("sync.pull", {"calendarId": book})["changes"]
    call("token.revoke", {"target": token_id}, actor="guest")
    bot("event.query", {"calendarId": book, "window": WINDOW}, 3)
    # A bot plugin can use the same operation with a plain HTTP transport.
    raw = json.dumps(
        {"v": 1, "op": "event.query", "calendarId": book, "window": WINDOW}
    ).encode()
    secret = secrets.token_hex(32)
    token_id = call(
        "token.create",
        {"target": book, "name": "读取", "role": "reader", "token": secret},
        actor="guest",
    )["id"]
    req = Request(
        s.url + "/api/v1/commands",
        data=raw,
        headers={
            "Content-Type": "application/json",
            "Authorization": "Bearer " + secret,
        },
    )
    with urlopen(req, timeout=5) as reply:
        assert len(json.load(reply)["occurrences"]) == 30
    bot("event.create", dict(core, event=EVENT), 3)
    call("instance.revokeToken", {"target": token_id})
    bot("event.query", {"calendarId": book, "window": WINDOW}, 3)
    call(
        "instance.model",
        {
            "enabled": True,
            "baseUrl": model_url,
            "model": "fixture",
            "key": "local-fixture",
        },
    )
    call("model.members")
    call("model.grant", {"subject": "owner", "enabled": True})
    call("ai.tools", {"calendarId": book})
    pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aKrcAAAAASUVORK5CYII="
    draft = call("ai.scan", {"calendarId": book, "image": "data:image/png;base64," + pixel,
                             "date": "2026-11-19", "timeZone": "Asia/Shanghai"})
    assert draft["events"] == [EVENT]
    call("ai.scopeTools", {"calendarIds": [book]})
    call("ai.scopeQuery", {"calendarIds": [book], "window": WINDOW})
    call("ai.actionTools", {"scope": "account"})
    proposal = call(
        "ai.actionPlan", {"scope": "account", "message": "建测试组", "context": {}}
    )["proposal"]
    proposal["operationId"] = "new-group"
    call(
        "ai.accountConfirm", {"userId": owner, "source": "server", "command": proposal}
    )
    call(
        "aiChat",
        {
            "calendarIds": [book],
            "operationId": "assistant-write",
            "message": "加班",
            "zone": "Asia/Shanghai",
        },
    )
    call("aiConfirm", {"operationId": "assistant-write"})
    call("instance.groupCreate", {"name": "管理组", "subject": "owner"})
    call("instance.groupRename", {"target": group, "name": "运维组"})
    call("instance.groupMember", {"target": group, "subject": "owner", "role": "admin"})
    managed = call(
        "instance.calendarCreate",
        {"name": "假期", "subjectKind": "group", "subject": group, "color": "#446644"},
    )["id"]
    call(
        "instance.calendarUpdate",
        {"target": managed, "name": "假日", "color": "#558855"},
    )
    call(
        "instance.calendarGrant",
        {
            "target": managed,
            "subjectKind": "user",
            "subject": "guest",
            "role": "reader",
        },
    )
    invite = call("calendar.invite", {"target": cal, "role": "editor"})
    call("instance.uninvite", {"target": invite["id"]})
    extra = call("instance.accountCreate", {"name": "extra", "password": password})[
        "id"
    ]
    call("instance.accountRename", {"target": extra, "name": "extra2"})
    call("instance.accountPassword", {"target": extra, "password": password + "2"})
    call("instance.account", {"target": extra, "enabled": False})
    call("instance.signout", {"target": guest})
    recovery = secrets.token_hex(32)
    call("instance.recovery", {"target": guest, "token": recovery})
    call("instance.cancelRecovery", {"target": guest})
    call("instance.recovery", {"target": guest, "token": recovery})
    call(
        "recover",
        {"name": "guest", "token": recovery, "password": password + "3"},
        actor="guest",
    )
    call("password", {"old": password, "new": password + "4"})
    assert not call("instance.backupSchedule")["enabled"]
    assert call("instance.backupScheduleSave", {"enabled": True, "time": "02:30", "timeZone": "Asia/Shanghai", "retention": 7})["nextAt"]
    call("instance.backupCreate")
    assert call("instance.backups")["backups"]
    call("instance.history")
    release = call("admin.releasePublish", {"file": str(apk), "notes": "隔离测试"})
    package = release["packageName"]
    assert call("admin.releaseList")["releases"]
    assert (
        call("android.latest", {"package": package})["release"]["sha256"]
        == release["sha256"]
    )
    dest = s.dir / "download.apk"
    call(
        "android.download",
        {"package": package, "code": release["versionCode"], "file": str(dest)},
    )
    assert dest.read_bytes() == apk.read_bytes()
    call("admin.releaseWithdraw", {"package": package, "code": release["versionCode"]})
    assert call("android.latest", {"package": package})["release"] is None
    call("calendar.delete", {"target": book})
    retired = call("calendar.trash")["items"][0]
    assert retired["id"] == book
    assert call("calendar.restore", {"target": book, "revision": retired["revision"]})["id"] == book
    call("logout")
    call("admin.logout")
    assert not s.routes - s.done, s.routes - s.done
    assert not s.tools.keys() - {n.replace(".", "_") for n in s.done}, (
        s.tools.keys() - {n.replace(".", "_") for n in s.done}
    )
    p = s.process(["-f", "-", "state"], b"[1]", "anon", "")
    assert p.returncode == 1 and "error" in json.loads(p.stderr)
    path = s.dir / "input.json"
    path.write_text("{}", encoding="utf-8")
    assert s.process(["-f", str(path), "instance"], b"", "anon", "").returncode == 0
    assert (
        s.process(["-url", s.url, "-f", "-", "instance"], b"{}", "anon", "").returncode
        == 0
    )
    assert s.process(["unknown.command"], b"{}", "anon", "").returncode == 1


def main():
    if not __debug__:
        raise SystemExit("Run without Python -O so receipt assertions execute.")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--apk", type=Path, help="Optional actual TimePin APK for distribution tests"
    )
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="timepin-cli-") as tmp:
        root = Path(tmp)
        suffix = ".exe" if os.name == "nt" else ""
        for name in ("timepin", "timepinctl"):
            subprocess.run(
                ["go", "build", "-o", str(root / (name + suffix)), "./cmd/" + name],
                cwd=ROOT,
                check=True,
            )
        apk = args.apk.resolve() if args.apk else root / "test.apk"
        if not args.apk:
            with ZipFile(apk, "w") as z:
                for n in ["AndroidManifest.xml", "classes.dex"]:
                    z.writestr(n, b"fixture")
                z.writestr(
                    "assets/timepin-release.json",
                    json.dumps(
                        {
                            "packageName": "org.timepin.app.qa",
                            "versionName": "1.0",
                            "versionCode": 1,
                        }
                    ),
                )
        with ThreadingHTTPServer(("127.0.0.1", 0), Model) as model:
            threading.Thread(target=model.serve_forever, daemon=True).start()
            try:
                for mode in ("cli", "mcp"):
                    d = root / mode
                    d.mkdir()
                    pw = secrets.token_hex(24)
                    exe = root / ("timepin" + suffix)
                    db = ["-db", str(d / "test.db")]
                    env = {
                        k: v
                        for k, v in os.environ.items()
                        if not k.startswith("TIMEPIN_")
                    }
                    env["TIMEPIN_REGISTRATION"] = "open"
                    subprocess.run(
                        [exe, *db, "-set-admin", "operator"],
                        input=pw.encode(),
                        env=env,
                        check=True,
                        stdout=subprocess.DEVNULL,
                    )
                    with socket.socket() as sock:
                        sock.bind(("127.0.0.1", 0))
                        port = sock.getsockname()[1]
                    url = f"http://127.0.0.1:{port}"
                    proc = subprocess.Popen(
                        [exe, *db, "-listen", f"127.0.0.1:{port}"],
                        env=env,
                        creationflags=HIDDEN,
                        stderr=subprocess.DEVNULL,
                    )
                    try:
                        for _ in range(100):
                            if proc.poll() is not None:
                                raise RuntimeError("isolated instance did not start")
                            try:
                                with urlopen(url + "/api/v1/instance", timeout=1):
                                    break
                            except OSError:
                                time.sleep(0.05)
                        else:
                            raise RuntimeError("isolated instance readiness timed out")
                        exercise(
                            Suite(
                                root / ("timepinctl" + suffix), d, url, mode == "mcp"
                            ),
                            pw,
                            f"http://127.0.0.1:{model.server_port}",
                            apk,
                        )
                    finally:
                        proc.terminate()
                        proc.wait(timeout=10)
                    # Restore a backup into its own private path and exercise the host CLI.
                    restored = d / "restored.db"
                    with (
                        closing(sqlite3.connect(d / "test.db")) as source,
                        closing(sqlite3.connect(restored)) as dest,
                    ):
                        source.backup(dest)
                        prior = dest.execute(
                            "SELECT secret FROM sync_state WHERE singleton=1"
                        ).fetchone()
                    subprocess.run(
                        [exe, "-db", restored, "-reset-sync"], env=env, check=True
                    )
                    with closing(sqlite3.connect(restored)) as dest:
                        assert dest.execute("PRAGMA quick_check").fetchone() == ("ok",)
                        assert (
                            dest.execute(
                                "SELECT secret FROM sync_state WHERE singleton=1"
                            ).fetchone()
                            != prior
                        )
            finally:
                model.shutdown()
    print("All HTTP routes, CLI operations and MCP tools passed.")


if __name__ == "__main__":
    main()
