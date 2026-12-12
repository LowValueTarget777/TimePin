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
5. 测试路径可分开定位。插件面板无法启动时检查二进制架构、执行权限和启动允许列表；能列工具却查不到日历时，在相同运行环境、相同 `TIMEPIN_URL/TIMEPIN_TOKEN` 下运行 `timepinctl state`。查得到日历但没有某天的班次时，用明确的 `calendarId`、`window` 和时区运行 `event.query`。MCP 成员入口与 `mcp-admin` 后台入口的[工具清单](./operation-index.md)分别列出。群助手只使用成员入口。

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

## 5. 把 TimePin 的变更和提醒发给 AstrBot

0.19.0 起，服务器可把一条自动化规则的结果签名投递给预先登记的地址。仓库中的 [Python 接收脚本](../examples/astrbot/timepin_webhook.py) 将一位成员、一本日历和一条规则固定到一个 AstrBot 会话。默认部署无须启动该脚本。只想在 TimePin 中查看执行记录时，选择「站内记录」即可。

### 5.1 确认身份并配置目标

1. 用本人**成员会话**登录 [CLI](./cli-guide.md)，清除当前进程中的 `TIMEPIN_TOKEN`。执行 `timepinctl state`，从 `user.id` 和 `calendars[].id` 取得成员和日历编号。普通日历令牌无权配置自动化。
2. 为每个接收端生成独立随机密钥。例如在受信任的本机终端运行 `python -c "import secrets; print(secrets.token_hex(32))"`，将生成的整串字符同时保存到部署者的私有配置和接收端的密钥变量中。密钥按 UTF-8 文本使用。不要将配置、聊天凭据或投递记录放进仓库。
3. 在服务器上创建仅 TimePin 服务身份可读的配置文件，例如 `/run/secrets/timepin-hooks.json`。示例中的密钥和成员编号必须替换。编号 `inbox` 保留给站内记录。

```json
[
  {
    "id": "roster-bot",
    "name": "测试群班表通知",
    "url": "http://127.0.0.1:19101/timepin",
    "secret": "<替换为随机密钥>",
    "members": ["<成员编号>"]
  }
]
```

4. 设置服务器环境变量 `TIMEPIN_WEBHOOKS_FILE=/run/secrets/timepin-hooks.json`，重启 TimePin。Docker 部署时只读挂载该文件，并确保容器内运行用户可读。列表中每项的 `members` 必须非空，成员只能选择授权给自己的目标名。URL 和密钥由部署者管理。
5. 在个人自动化界面先创建**停用**的规则，选择该目标。用下列命令查询规则编号。将示例中的日历编号换成实际值，找到规则名称对应的 `items[].id`。

```sh
printf '%s\n' '{"calendarId":"your-calendar-id"}' | timepinctl automation.list
```

URL 使用 HTTPS，或限回环和私网 IP 的 HTTP。HTTP 连接实际拨号时会再次检查解析结果，支持指向私网的容器服务名。HTTP 中的摘要为明文，网络不可信时请在接收端前配置 HTTPS 反向代理。跨容器部署时，回环地址只指当前容器。可用同一私有网络中的接收端服务名，在接收端调整监听地址，不要直接将接收端端口发布到公网。

### 5.2 设置接收脚本

接收脚本需要 Python 3.9 或更高版本，仅使用标准库。AstrBot 在支持 HTTP API 的版本中可按 UMO 主动发送纯文本消息。在 WebUI 「设置 → OpenAPI」为接收脚本创建单独的密钥，只授予 `im`。从已确认的目标会话取得 UMO，例如从你已有插件的事件中读取 `event.unified_msg_origin`。请先确认发送目标有权看到日历摘要，尤其是群聊。参见 [AstrBot HTTP API](https://docs.astrbot.app/dev/openapi.html) 和 [权限对照](https://docs.astrbot.app/dev/openapi-scopes.html)。

在运行接收脚本的环境中注入以下变量。建议用服务管理器的私有环境文件注入两项密钥。

| 变量 | 设置 |
|---|---|
| `TIMEPIN_HOOK_SECRET` | 与配置中 `secret` 完全相同的文本，至少 32 字节 |
| `TIMEPIN_MEMBER_ID`、`TIMEPIN_CALENDAR_ID`、`TIMEPIN_RULE_ID` | 上面核对过的三个编号 |
| `TIMEPIN_HOOK_DATABASE` | 可写的私有持久路径，例如 `/data/timepin-relay.sqlite`，父目录须已存在 |
| `TIMEPIN_HOOK_BIND`、`TIMEPIN_HOOK_PORT` | 默认 `127.0.0.1`、`19101`，接收路径固定为 `/timepin` |
| `ASTRBOT_MESSAGE_URL` | 例如 `http://127.0.0.1:6185/api/v1/im/message`。与 AstrBot 不在同一主机时使用 HTTPS |
| `ASTRBOT_IM_KEY` | AstrBot 的 IM 密钥，脚本自行添加 Bearer 前缀 |
| `ASTRBOT_UMO` | 唯一接收会话，Webhook 内容不能更改此值 |

官方 API 教程和权限页分别列出 `/api/v1/im/message` 与 `/api/v1/im/messages`。请先查当前 AstrBot 实例的 `/api/v1/openapi.json`，将实际支持的路径填入完整 URL。脚本只调用已配置的路径，不会自动更换路径重发。

从仓库根目录运行 `python examples/astrbot/timepin_webhook.py`。仅在准备好向指定会话发送实际消息后启用规则。停用规则即可停止后续投递。撤销成员的出站权限时从配置中移除该成员并重启服务。更换群聊时应重新建立独立目标、密钥和规则。

### 5.3 自己接收 Webhook

服务端向登记的 URL 发送 JSON POST，正文包含 `id`、`calendarId`、`userId`、`ruleId`、`name`、`at`、`trigger`、`summary` 和 `count`。其中 `at` 是发生时间，签名时间取自请求头，两者均为 Unix 秒。验证顺序如下。

1. 检查 `X-TimePin-Timestamp` 与接收机的时差不超过 300 秒，读取投递编号 `X-TimePin-Delivery`。
2. 用时间戳、英文句点、投递编号、英文句点和**原始请求正文字节**依次拼接，以共享密钥计算 HMAC-SHA256。将 `sha256=` 与小写十六进制摘要拼接，用恒定时间比较校验 `X-TimePin-Signature`。不要先格式化或重新编码 JSON。
3. 核对正文 `id` 等于投递编号，再按本地配置核对成员、日历与规则。示例按编号和正文摘要去重，已完成的重复请求返回 204，同编号不同正文返回 409。SQLite 记录仅含编号、摘要、时间和发送状态，处理新消息时清理超过 31 天的记录。
4. 返回简短 2xx 回执。TimePin 超时为 8 秒，回执正文最多 8 KiB，不跟随重定向。失败会以同一编号重试。若消息平台已经处理，但响应在途中丢失或接收进程在写回执前退出，仍可能重复送达。可在规则执行记录中核对状态。

### 5.4 零外发测试

以下用例只使用回环地址和模拟的 IM 端点，无需登录 AstrBot 或配置真实密钥。第二条命令设置本机 Python 的绝对路径，启用 Go 发送端到 Python 接收脚本的互操作测试。

```sh
python3 -m unittest discover -s examples/astrbot -p test_timepin_webhook.py -v
TIMEPIN_TEST_PYTHON="$(command -v python3)" go test -count=1 -run 'TestWebhook|TestAutomationDelivery' ./internal/server
```

检查有效签名、正文被修改、请求过期、跨账号路由、重复回执、进程重开后去重、下游错误与重试。模拟端点通过后，真实会话的送达和平台限制仍须独立验证。
