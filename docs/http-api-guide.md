# 从第一个请求到导入整月班表

这份教程使用 TimePin v0.15.4 的 HTTP v1。示例以 Bash、curl 和 jq 编写。可以在一台电脑的测试实例里跑完整个流程。Windows PowerShell 示例见 [CLI 教程](./cli-guide.md)。所有路径、身份和命令字段见[操作索引](./operation-index.md)。

## 1. 找到服务器和身份

在个人 Web 的「个人设置 → 接口令牌」为测试日历签发一个投稿令牌。测试时用一本空日历，记下它的名称。脚本可以读写这个日历里由该成员创建的事件。只查班次时选只读。需要编辑同事创建的事件时，由日历管理员给机器人账号编辑权，并签发编辑令牌。每次调用都取成员当前角色与令牌上限的交集。

```bash
export TIMEPIN_URL='http://127.0.0.1:8080'    # 远程改成自己的 HTTPS 实例根地址
read -rsp 'TimePin 日历令牌: ' TIMEPIN_TOKEN; echo
export TIMEPIN_TOKEN
API="$TIMEPIN_URL/api/v1"
auth=(-H "Authorization: Bearer $TIMEPIN_TOKEN")
curl -fsS "$API/instance" | jq '{version,author}'
curl -fsS "$API/state" "${auth[@]}" | jq '.calendars[] | {id,name,role}'
```

从列表复制目标日历的 `id`。以下变量和函数在同一个 Bash 窗口使用。`command_api` 从标准输入读 JSON，检查传输、HTTP 状态和日历业务回执；后续步骤只处理成功回执。批量操作还要检查每一行。

```bash
read -rp '测试日历 id: ' CAL
export CAL
set -o pipefail
command_api() {
  curl --silent --show-error --fail-with-body "${auth[@]}" \
    -H 'Content-Type: application/json' --data-binary @- "$API/commands" |
    jq -e 'if .code == "ok" then . else error(tostring) end'
}
```

| 要做的事 | 凭据 | 发往哪里 |
|---|---|---|
| 机器人查班、写班表 | 限定日历的 Bearer 令牌 | `/commands`、`/batches` 等日历接口 |
| 登录、创建团组、管理个人资料、签发令牌 | `POST /login` 返回的 `timepin_session` Cookie | 以 `/manage` 为主 |
| 修改账号及实例策略、发布 APK | `POST /admin/login` 返回的 `timepin_console` Cookie | `/admin/*`，受部署者的后台网络策略约束 |
| 给访客展示月历 | 日历管理员创建的分享码 | `GET /public/{token}?start=…&end=…&zone=…` |

交互程序可用 JSON `{"name":"成员账号","password":"成员密码"}` 登录，将响应的 Cookie 保存在私有 Cookie jar。curl 写入用 `-c "$jar"`，后续读取用 `-b "$jar"`。调用管理账号时用另一份 jar。示例里的 Bearer 属于签发它的成员；两个群共用同一套凭据会共享这套权限。

## 2. 创建、查询、改期和删除

给这次练习创建独立的事件编号。全天事件的结束日期是次日。标题可以是 `12:00–21:00`；若需要定时提醒或跨午夜夜班，则用 `kind:"timed"` 加带偏移的起止时刻及 IANA 时区。

```bash
work=$(mktemp -d)
cd "$work"
id=$(jq -nr 'now | floor | tostring')
EVENT="shift-$id"
jq -n --arg c "$CAL" --arg id "$EVENT" '{
  v:1,op:"event.create",calendarId:$c,eventId:$id,operationId:("add-"+$id),
  event:{title:"早班",span:{kind:"date",start:"2026-11-19",end:"2026-11-20"}}
}' > create.json
command_api < create.json | jq '.record | {id,version,creatorId}'

jq -n --arg c "$CAL" '{v:1,op:"event.query",calendarId:$c,
  window:{start:"2026-11-01",end:"2026-12-01",zone:"Asia/Shanghai"}}' |
  command_api | jq '.occurrences'

jq -n --arg c "$CAL" --arg id "$EVENT" \
  '{v:1,op:"event.get",calendarId:$c,eventId:$id}' | command_api > current.json
jq --arg c "$CAL" '.record | {v:1,op:"event.replace",calendarId:$c,eventId:.id,
  operationId:("edit-"+.id),baseVersion:.version,event:(.event + {title:"晚班"})}' \
  current.json > edit.json
command_api < edit.json > edited.json
jq '.record | {id,version,event}' edited.json
```

`event.replace` 完整替换事件。先取当前 `record.event` 再改目标字段，可以保留旧颜色、参与人和重复例外。若另一位成员抢先编辑，会返回 `conflict` 和 `current`。给用户看两份内容，核对后用当前版本、新操作号重提。删除刚才的练习事件可执行下面的命令。

```bash
jq --arg c "$CAL" '.record | {v:1,op:"event.delete",calendarId:$c,eventId:.id,
  operationId:("delete-"+.id),baseVersion:.version}' edited.json |
  command_api | jq '.record | {id,version,deleted}'
```

## 3. 预览、提交、重试、修订

以下例子可以独立于第 2 节运行。在一个私有工作目录中操作。保存好识别结果、提交 JSON 和回执，断线或进程重启时可以继续。`source` 代表稳定来源，`externalId` 代表此来源中的同一个班次。排班日期或标题可能修订时，尽量使用上游稳定编号。一次新识别分配新的 `operationId`；同一次确认重试复用原编号及完整内容。

```bash
jq -n --arg c "$CAL" --arg op "roster-$(date +%s)" '{
  v:1,op:"import.preview",calendarId:$c,operationId:$op,
  batch:{source:"astrbot-roster",rows:[
    {externalId:"slot-001",event:{title:"12:00–21:00",span:{
      kind:"date",start:"2026-11-19",end:"2026-11-20"}}},
    {externalId:"slot-002",event:{title:"夜班",span:{kind:"timed",
      start:"2026-11-20T22:00:00+08:00",end:"2026-11-21T06:00:00+08:00",
      zone:"Asia/Shanghai"}}}
  ]}}' > preview.json
command_api < preview.json > plan.json
jq '.rows[] | {index,eventId,baseVersion,outcome}' plan.json
```

展示每一行，请用户核对目标日历、班次和日期。下例仅在预览的所有行均可提交时生成提交文件，并按服务端的 `index` 回填所见版本。`created`、`updated`、`unchanged` 分别表示新增、修改和内容相同。

```bash
jq -e --slurpfile p plan.json '
  if all($p[0].rows[]; .outcome == "created" or .outcome == "updated" or .outcome == "unchanged")
  then .op="import.commit" | reduce $p[0].rows[] as $r (.;
    .batch.rows[$r.index].baseVersion=$r.baseVersion)
  else error("预览有冲突或权限不足，请逐条核对") end' preview.json > commit.json &&
  command_api < commit.json > receipt.json
jq '{batchId,rows:[.rows[] | {index,outcome,version}]}' receipt.json
```

若发送时超时，直接执行 `command_api < commit.json` 即可取回原回执。正式回执中可能同时有成功行和 `conflict/forbidden`，须逐条告知用户。修订时用新的操作号再预览，保留同一来源与同一班次编号，省略的旧行会保留。对应的 30 行复测中，首次返回 30 个 `created`，改一个标题后返回 1 个 `updated` 和 29 个 `unchanged`。

## 4. 找回批次并撤销

```bash
curl -fsS "${auth[@]}" -G "$API/batches" --data-urlencode "calendarId=$CAL" | jq .
jq --arg c "$CAL" '{v:1,op:"import.undoPreview",calendarId:$c,batchId:.batchId}' \
  receipt.json > undo-preview.json
command_api < undo-preview.json | jq '.undo'
# 用户确认后，为这一次撤销生成并保存独立的写入编号
jq --arg op "undo-$(date +%s)" '.op="import.undo" | .operationId=$op' \
  undo-preview.json > undo.json
command_api < undo.json | jq '{batchId,undo}'
```

`removed` 表示移除了本批新增的事件，`restored` 表示恢复修订前的内容，`changed` 表示有人后来改过而得到保留，`forbidden` 表示当前身份无权撤销该项。批次列表按倒序返回，下一页使用末项 `seq` 作 `before`；撤销结果只列这个批次实际改变过的事件。

## 5. 同步、自助管理与排错

- **每次查班**用 `event.query`，例如查 11 月传 `[2026-11-01,2026-12-01)`，返回跨午夜、重复和例外展开后的 `occurrences`。
- **维护副本**用 `POST /sync/pull`，首次发送 `{"calendarId":"实际编号","limit":128}`。同一本日历每页将 `changes` 和 `cursor` 在同一事务落库，`more:true` 时继续拉；增量原样带回该日历的游标。`status:"revoked"` 时停止读取、清理共享副本，保留自己的待处理草稿。[同步协议](../contract/v1/sync.md)
- **管理日历或团组**用成员会话。给 `POST /manage` 发送 `{"op":"group.create","operationId":"team-01","name":"轮班组"}`。拿到 `id` 后可用 `calendar.create`，把组编号传入 `team`，并传 `name,color,operationId`。[共享、资料、令牌和后台管理的逐项回执](../contract/v1/web.md)
- **调试失败**先看 HTTP 状态（认证失效、权限拒绝、参数错误等），再看 JSON。日历命令即使返回 HTTP 200 也须判断 `code`。请求超时用保存的原正文重试；`operation_reused` 表示同一编号已被用于不同正文。`window_too_dense` 时缩小查询窗口。批次的 `rows` 或 `undo` 仍需逐项检查。[错误码、重复与导入规则](../contract/v1/README.md)

## 6. 接入个人助手、共享和版本服务

| 场景 | 请求顺序 | 客户端应读取什么 |
|---|---|---|
| 获取个人模型可用工具 | 成员会话发 `GET /ai/tools?calendarId=日历编号`；选多本则 `POST /ai/tools`，正文 `{"calendarIds":["日历编号"]}` | 以服务器返回的工具和目标为准。个人模型的密钥由客户端保管 |
| 使用实例共用模型 | 成员会话发 `POST /ai/chat`，传 `operationId,calendarIds,message,zone`；账号需获实例模型授权 | 普通 JSON 读 `text,status` 和可能的 `proposal`。流式接收传 `Accept: text/event-stream`，展示 `delta`，以最终 `result` 或 `error` 结束 |
| 确认日历对话提案 | 本人确认后 `POST /ai/confirm`，正文 `{"operationId":"对应的对话编号"}` | 读取实际操作回执。账号建组等账号范围的提案走 `/ai/actions` 和 `/ai/account/confirm` |
| 创建团组共享日历 | 用成员 Cookie 向 `/manage` 提交 `group.create`，再提交 `calendar.create`，用返回的组编号填 `team` | 两次写入分别用新的 `operationId`；后续用日历编号授权或邀请。访客分享使用 `calendar.share` |
| 获取更新包 | 成员会话发 `GET /releases/org.timepin.app/latest`，取 `release.versionCode`；随后下载 `GET /releases/org.timepin.app/{code}/apk` | `release:null` 表示该渠道暂无发布。下载体是 APK 字节，按元数据比对 SHA-256 |
| 检查实例运行 | `GET /healthz` 使用实例根地址，位于 `/api/v1` 之外 | SQLite 可访问时返回 HTTP 200 和文本 `ok`。需核对软件版本时用 `GET /api/v1/instance` |

例如，让已授权的成员在一本已选日历内查询班次，可以向 `POST /api/v1/ai/chat` 发送下面的正文。生成下一次对话时分配新的编号；网络重试沿用原编号。仅做结构化班表导入时可直接完成第 3 节的调用。

```json
{"operationId":"ask-20261119-01","calendarIds":["替换成实际编号"],"message":"11 月 19 日我有什么班次？","zone":"Asia/Shanghai"}
```
