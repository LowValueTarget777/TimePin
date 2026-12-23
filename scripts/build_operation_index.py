"""Regenerate the Chinese API reference from the embedded TimePin contracts."""

import json
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CONTRACT = ROOT / "contract/v1"


def names(keys):
    return ", ".join(f"`{key}`" for key in keys) or "—"


def route_inputs(api, op):
    fields = [
        p["name"] + ("" if p.get("required") else "?") for p in op.get("parameters", [])
    ]
    content = op.get("requestBody", {}).get("content", {})
    if content:
        schema = next(iter(content.values()))["schema"]
        ref = schema.get("$ref", "")
        if ref.startswith("#/components/schemas/"):
            schema = api["components"]["schemas"][ref.rsplit("/", 1)[1]]
        if (
            ref.startswith("schema.json")
            or "oneOf" in schema
            and "properties" not in schema
        ):
            return "按下表具体操作"
        fields.extend(
            k + ("" if k in schema.get("required", []) else "?")
            for k in schema.get("properties", {})
        )
    return names(fields)


def render(api, tools, device):
    rows = [
        "# HTTP、CLI、MCP 与安卓设备操作索引",
        "",
        "接口字段来自当前版本契约。所有 HTTP 路径以 `/api/v1` 开头。先完成[HTTP 实操](./http-api-guide.md)或[CLI 实操](./cli-guide.md)，再按任务查表。示例中的日历、用户和团组编号来自 `state` 或相应的创建回执。",
        "",
        "## HTTP 路由",
        "",
        "CLI 直接接受第三列的命令名。GET 的路径和查询参数放入同一个 CLI JSON 对象。通过 HTTP 上传 APK 用 multipart 的 `apk` 字段，CLI 用本机路径 `file`；通过 HTTP 下载返回二进制，CLI 另需指定新文件路径 `file`。HTTP 管理路由根据正文 `op` 再校验角色。",
        "",
        "参数带问号表示可选，问号用于阅读。日历对话的 `calendarId` 与 `calendarIds` 二选一。标记匿名的登录、注册和恢复入口仍会验证请求内的凭据。访客日历须持链接中的分享码。",
        "",
        "| 方法 | 路径 | CLI 命令 | 身份 | HTTP 参数 | 用途 |",
        "|---|---|---|---|---|---|",
    ]
    labels = {"session": "成员会话", "console": "后台会话", "bearer": "日历令牌"}
    for path, methods in sorted(api["paths"].items()):
        for method, op in methods.items():
            auth = []
            for alternative in op.get("security", []):
                auth.append("、".join(labels[key] for key in alternative) or "匿名")
            identity = " / ".join(auth) or "匿名"
            rows.append(
                f"| {method.upper()} | `{path}` | `{op['operationId']}` | {identity} | {route_inputs(api, op)} | {op['summary']} |"
            )
    rows.extend(
        [
            "",
            "另有两份可直接 GET 下载的机器契约，`/api/v1/openapi.json` 和 `/api/v1/schema.json`。本机 `timepinctl openapi` 输出当前 CLI 编译时的 OpenAPI；部署版本不同，优先对照目标服务器返回的契约。",
            "",
            "## 命名业务操作",
            "",
            "每个点号命令都可交给 CLI。MCP 工具名将点号换为下划线、保留大小写，例如 `import.undoPreview` 对应 `import_undoPreview`。输入为 JSON 对象。任选字段、嵌套对象、枚举和格式可通过 `timepinctl tools` 的 `inputSchema` 查询。个人资料、令牌签发和建组等账号级操作使用成员会话，即使出现在成员 MCP 工具列表中，也要验证实际凭据。组和日历管理操作还要检查归属与角色。",
        ]
    )

    def names_table(title, entries):
        rows.extend(
            ["", "### " + title, "", "| 命令 | 必填输入 | 用途 |", "|---|---|---|"]
        )
        for name, schema, summary in entries:
            rows.append(f"| `{name}` | {names(schema['required'])} | {summary} |")

    sections = [
        ("账号状态、事件和导入批次", ("state", "batches", "event_", "import_")),
        ("日历、团组、邀请和访问令牌", ("calendar_", "group_", "invite_", "token_")),
        ("文件与个人订阅", ("ics_", "subscription_")),
        ("成员动态、标签、共享备忘与事件讨论", ("collab_", "poll_", "availability_", "swap_", "automation_", "shift_", "activity_", "label_", "memo_", "thread_", "attachment_")),
        ("个人设置", ("memory_", "display_", "profile_", "session_", "notification_")),
        ("实例后台", ("instance_", "model_")),
    ]
    emitted = set()
    for title, prefixes in sections:
        matching = [t for t in tools if t["name"].startswith(prefixes)]
        emitted.update(t["name"] for t in matching)
        names_table(
            title,
            (
                (t["name"].replace("_", "."), t["inputSchema"], t["description"])
                for t in matching
            ),
        )
    if len(emitted) != len(tools):
        raise ValueError("请将新增工具归入用途索引")
    rows.extend(
        [
            "",
            "## 安卓本机命令",
            "",
            "这些命令在手机本地执行。通过已获授权的 ADB 可读目录，例如 `adb shell content call --uri content://org.timepin.app.device --method tools`；查本机设置传 `--method display.detail`。带参数使用 `--arg` 传一个 JSON 对象，结果在 Bundle 的 `json` 字段。正式版与 QA 版的 authority 分别以 `org.timepin.app` 和 `org.timepin.app.qa` 开头。NAS 机器人的 HTTP 令牌仅用于服务器数据。手机本地的读取权限、组件编号和账号作用域见[设备契约](../contract/v1/device.json)。",
        ]
    )
    names_table(
        "设备操作和必填参数",
        ((name, s, s["description"]) for name, s in device.items()),
    )
    rows.extend(
        [
            "",
            "运行 `python scripts/build_operation_index.py` 可从当前工作树重新生成本页。事件和导入命令的成功回执见[事件契约](../contract/v1/README.md)。其他 HTTP 请求的字段及回执见[服务契约](../contract/v1/web.md)和[OpenAPI](../contract/v1/openapi.json)。",
            "",
        ]
    )
    return "\n".join(rows)


if __name__ == "__main__":
    catalog = subprocess.check_output(
        ["go", "run", "./cmd/timepinctl", "tools"], cwd=ROOT
    )
    text = render(
        json.loads((CONTRACT / "openapi.json").read_bytes()),
        json.loads(catalog),
        json.loads((CONTRACT / "device.json").read_bytes()),
    )
    with (ROOT / "docs/operation-index.md").open(
        "w", encoding="utf-8", newline="\n"
    ) as out:
        out.write(text)
