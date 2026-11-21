"""Small synchronous TimePin HTTP client for the AstrBot roster tutorial (Python 3.9+)."""

import json
from copy import deepcopy
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, Request, build_opener


class DirectEndpoint(HTTPRedirectHandler):
    """Keep the bearer credential on the configured server."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class TimePin:
    def __init__(self, url, token, calendar_id, timeout=15):
        self.endpoint = url.rstrip("/") + "/api/v1/commands"
        self.token = token
        self.calendar_id = calendar_id
        self.timeout = timeout
        self.http = build_opener(DirectEndpoint())

    def command(self, op, **fields):
        payload = {**fields, "v": 1, "op": op, "calendarId": self.calendar_id}
        req = Request(
            self.endpoint,
            data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "Authorization": "Bearer " + self.token,
            },
        )
        try:
            with self.http.open(req, timeout=self.timeout) as response:
                reply = json.load(response)
        except HTTPError as error:
            with error:
                body = error.read(4096)
            try:
                detail = json.loads(body).get("error") or "请求被拒绝"
            except (ValueError, AttributeError):
                detail = "服务器未返回 JSON"
            raise RuntimeError(f"TimePin HTTP {error.code}: {detail}") from error
        if reply["code"] != "ok":
            raise RuntimeError(
                f"TimePin {op}: {reply['code']} {reply.get('detail', '')}"
            )
        return reply

    def query(self, start, end, zone="Asia/Shanghai"):
        return self.command(
            "event.query", window={"start": start, "end": end, "zone": zone}
        )["occurrences"]

    def prepare_import(self, source, rows, operation_id):
        """Return the preview and the exact arguments to persist for confirmation."""
        batch = {"source": source, "rows": deepcopy(rows)}
        plan = self.command("import.preview", operationId=operation_id, batch=batch)
        if sorted(item["index"] for item in plan["rows"]) != list(range(len(rows))):
            raise ValueError("预览与识别行数或编号不一致")
        if any(
            item["outcome"] not in ("created", "updated", "unchanged")
            for item in plan["rows"]
        ):
            return plan, None
        for item in plan["rows"]:
            batch["rows"][item["index"]]["baseVersion"] = item["baseVersion"]
        return plan, {"operationId": operation_id, "batch": batch}
