# 把 TimePin 接到 AstrBot 或其他聊天机器人

已经有 `guaiguairicheng` 这样的班表识别插件时，建议在插件拿到**结构化识别结果**后调用 TimePin HTTP API。这样拍照识别一次就能预览、修订、撤销，写日历全程不需要再调模型。如果想让用户自由提问“下周我哪天晚班”，可以单独给 AstrBot 配 TimePin 的 MCP 工具。两条线路能使用各自的令牌。

## 1. 为机器人准备日历和身份

1. 创建普通成员，例如 `roster-bot`。在日历所有者的「日历设置 → 日历授权」里将目标日历授予该成员，角色选「仅管理本人创建的事件」（投稿）。读取专用机器人选只读。
2. 用该机器人成员登录个人 Web，从「个人设置 → 接口令牌」选择这一本日历和角色并签发。把实例根地址、令牌、日历 ID 放入插件私有配置。可用 `timepinctl state` 查看令牌实际可见的日历和有效角色。[CLI 连接教程](./cli-guide.md)
3. 群聊按平台、群或会话固定目标日历，写入另行校验允许发送指令的用户。一个服务所有群时，不同群可分别配置凭据。TimePin 看到的创建者是签发令牌的日历成员，群内消息发送者的授权由 AstrBot 插件核对。
4. 在 AstrBot 的实际运行环境测试连接。若 AstrBot 与 TimePin 在同一 Docker 网络，可填写例如 `http://timepin:8080`（假设服务名为 `timepin`）；跨主机填写可达的 HTTPS 地址。`127.0.0.1` 在 AstrBot 容器里指 AstrBot 自身。

## 2. 识别插件调用 HTTP

仓库提供一个仅依赖 Python 标准库的[可复用客户端](../examples/astrbot/timepin_roster.py)。将文件放进已有插件包，用 `from .timepin_roster import TimePin` 导入。插件已有的识别、命令前缀和配置继续沿用。下面展示 TimePin 端所需的数据，不依赖某个版本的识别插件内部方法名。

| 识别插件已有数据 | TimePin 字段 | 示例 |
|---|---|---|
| 固定的上游数据源 | `batch.source` | `astrbot-roster` |
| 班次的稳定身份 | `rows[].externalId` | `staff-17-slot-0001`，重识别或改班沿用 |
| 工作、休息或时间标题 | `event.title` | `12:00–21:00`、`休息` |
| 按日期显示的班次 | `event.span` | `{"kind":"date","start":"2026-11-19","end":"2026-11-20"}` |
| 有具体起止的夜班 | `event.span` | `kind:"timed"`，如 `2026-11-19T22:00:00+08:00` 到次日 `06:00`，另传 `zone:"Asia/Shanghai"` |

如果识别器只产出文字或图片，先将它转换成上表的行。没有上游唯一编号时，可以持久保存班次与自分配编号的映射。仅在“某人每天只有一个固定槽位”成立时使用「员工＋排班日期＋槽位」作身份。标题、更正后的时间、截图文件名容易变化，拿这些作编号会在修订时新增日程。多个员工或同日多班须能区分。

以下是插件的三个接入点。`client` 用群对应的可信配置构造。`asyncio.to_thread` 让网络请求在工作线程执行。复用这些调用即可接到命令处理器，插件持久化和 QQ 消息由已有插件负责。

```python
import asyncio
from uuid import uuid4
from .timepin_roster import TimePin

# 初始化示例：client = TimePin(instance_url, calendar_token, calendar_id)
# 上游首次保存识别任务时生成 operation_id = uuid4().hex，再投递时沿用。
async def preview_roster(client, rows, operation_id):
    return await asyncio.to_thread(client.prepare_import, "astrbot-roster", rows, operation_id)

# 只从群内确认处理器调用。frozen 由插件按会话、发送人、实例和日历从私有存储取回。
async def submit_confirmed_roster(client, frozen):
    return await asyncio.to_thread(client.command, "import.commit", **frozen)

async def query_shifts(client):
    return await asyncio.to_thread(client.query, "2026-11-19", "2026-11-20")
```

**面向群聊的确认流程**

1. 收到识别结果时，先调用 `prepare_import`。把 `preview["rows"]` 的 `index` 对回原始行，显示日期、标题、预计新增或修订，并点明目标日历。`frozen is None` 代表有行需要处理。此时可只展示预览。
2. 对可提交的预览，存储 `(平台及会话、发送者、实例、目标日历、operation_id)`、`frozen` 和状态，向发起者返回一个短确认号，例如 `/确认班表 A7K9`。群友发来的确认号要重新校验。定时过期，重复点击沿用同一份正文。
3. 用户确认后，在持久状态里标记正在提交，将 `frozen` 原样用于 `import.commit`。成功后保存 `batchId`、`rows` 和最终状态。网络超时、重复投递和进程重启均可重放相同请求。若行返回 `conflict` 或 `forbidden`，告诉用户“第几行未写入”，同时汇总已成功行。用户确认修订是下一次操作，分配新操作号。
4. 用户发 `/撤销班表 A7K9` 时，以原会话、身份和日历查到已提交的 `batchId`。先 `client.command("import.undoPreview", batchId=batch_id)`，给出影响，确认后再用 `client.command("import.undo", batchId=batch_id, operationId=undo_id)`。`undo_id` 在发送前生成并保存。`changed` 表示其他人后续编辑被保留。

在 AstrBot 的 `@filter.command(...)` 异步方法中可用 `event.unified_msg_origin` 区分会话，`event.get_sender_id()` 区分发送人，以 `yield event.plain_result(...)` 回复。对于其他 Bot 框架，替换这三个平台接口即可。[AstrBot 插件开发](https://docs.astrbot.app/dev/star/plugin-new.html) · [AstrBot 监听消息事件](https://docs.astrbot.app/dev/star/guides/listen-message-event.html)

## 3. 给 AstrBot 的自然语言助手添加 MCP

TimePin 的 MCP 适配器是 `timepinctl mcp`，由 AstrBot 本地启动，经标准输入输出通信，再由适配器请求 TimePin HTTP 服务。`/api/v1` 是 REST 根路径，不能填进“远程 MCP URL”当作 MCP 服务。首次接入建议使用单日历**只读令牌**验证自然语言查询。需要每次写入都经过群内确认时，把写令牌放在上一节的插件流程；通用 MCP 暴露的 `import_commit` 可直接提交授权范围内的写入。

1. 在 AstrBot 运行环境安装与系统和 CPU 架构匹配的 `timepinctl`，例如将 Linux 构建放到容器的 `/opt/timepin/timepinctl`，授予执行权限并只读挂载。若在宿主机构建，按目标平台选 `GOOS=linux` 和 `GOARCH=amd64` 或 `arm64`。测试要在容器内运行 `/opt/timepin/timepinctl tools`。
2. 部分 AstrBot 版本对 stdio 启动命令使用允许列表。若出现 command not allowed，在 **AstrBot 服务的环境变量** `ASTRBOT_MCP_STDIO_ALLOWED_COMMANDS` 中加入 `timepinctl` 并重新加载服务。当前实现以逗号分隔，显式设置会替换默认集合，列全此实例已有且需要的可信命令。[AstrBot MCP 客户端实现](https://github.com/AstrBotDevs/AstrBot/blob/master/astrbot/core/agent/mcp_client.py)
3. 在 AstrBot 面板打开「插件 → MCP → 新增」。填写下列配置，把示例地址和令牌换成实际值；把已填令牌的配置保存在私有环境中。点击「测试连接」后保存。[AstrBot MCP 配置文档](https://docs.astrbot.app/use/mcp.html)

```json
{
  "mcpServers": {
    "timepin": {
      "command": "/opt/timepin/timepinctl",
      "args": ["mcp"],
      "env": {
        "TIMEPIN_URL": "http://timepin:8080",
        "TIMEPIN_TOKEN": "替换为机器人自己的单日历令牌"
      }
    }
  }
}
```

4. 打开「人格设定」，编辑此群使用的人格，在工具列表找到 TimePin。只读查班时可点齿轮选取 `state`、`event_query`，保存后让该会话使用此人格，并选用支持工具调用的模型。先检查 `tools/list` 里的 `state`、`event_query`。让助手调用 `state` 取得日历编号，再测试“查询 2026 年 11 月 19 日的排班，按上海时区”。工具结果在 `content[0].text`，内容是 TimePin 的 JSON 回执。`isError:true` 表示该工具调用失败。工具可见性与实际访问权分别判断，每次读取都会核对令牌范围。
5. 测试路径可分开定位。插件面板无法启动时检查二进制架构、执行权限和启动允许列表；能列工具却查不到日历时，在相同运行环境、相同 `TIMEPIN_URL/TIMEPIN_TOKEN` 下运行 `timepinctl state`。查得到日历但没有某天的班次时，用明确的 `calendarId`、`window` 和时区运行 `event.query`。MCP 成员入口与 `mcp-admin` 后台入口分别提供 35 和 27 个工具；群助手配置使用前者。

## 4. 接入时的验收顺序

| 操作 | 应观察到的结果 |
|---|---|
| 只读令牌查指定日历的一天 | `occurrences`，该令牌写入和读取其他日历会被拒绝 |
| 识别后仅预览 | 返回每行 `outcome` 和 `baseVersion`，日历尚未写入 |
| 确认导入 30 条，模拟重复消息 | 首次 30 个 `created`，重复确认得到同一 `batchId` 和回执 |
| 相同来源修订一条 | 1 个 `updated`、29 个 `unchanged` |
| 人工改过某行后再撤销 | 逐项区分 `removed/restored/changed/forbidden`，人工后改的内容保留 |
| 从机器人所在群外确认 | 插件拒绝，TimePin 不收到提交 |
| 撤销机器人的接口令牌 | 后续授权查询被拒绝 |

服务器、CLI 和 stdio 工具的隔离实测可从仓库根目录运行 `python scripts/verify_api_cli.py` 重现。要验证真实群聊，再在测试群中走“识别 → 预览 → 确认 → 查班 → 撤销”，同时检查另一个成员和另一个群的确认被拒绝。
