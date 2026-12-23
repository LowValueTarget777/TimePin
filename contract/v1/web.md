# TimePin 服务端 HTTP 契约 v1

首次接入可跟随[HTTP 实操教程](../../docs/http-api-guide.md)。`GET /api/v1/changes` 与 `GET /api/v1/ai/tools` 均要求个人登录会话。机器人查询授权日历的事件使用 `POST /api/v1/commands`，按窗口传 `event.query`。

匿名 `GET /api/v1/instance` 可带 32 个十六进制字符的 `challenge`。服务端追加 64 个十六进制字符的 `proof`，便于确认不同地址指向同一实例。非法校验码返回 400。省略参数时沿用旧响应。校验只用于地址比较，成员调用仍需独立的会话或令牌。

实例可通过 `TIMEPIN_CONSOLE_LAN` 将后台限于局域网。访问 `/admin` 或 `/api/v1/admin` 下的资源时，服务端先检查连接的本地地址和对端地址，再认证后台账号。被网络策略拒绝时统一返回 HTTP 403 及 JSON 的 `error` 字段。个人登录、账号恢复、日历查询与同步、成员下载安卓版本沿用各自的账号和权限契约。

[可下载的 OpenAPI 3.1 契约](./openapi.json) 与 [事件 JSON Schema](./schema.json) 同时通过 `GET /api/v1/openapi.json` 和 `GET /api/v1/schema.json` 提供。接口按客户端会话或 Bearer 令牌执行。令牌仅可读取自己的限权状态、操作目标日历，并在授权范围内管理该日历。`GET batches?calendarId=…&before=…` 列出该日历最近的批次；`before` 可省略。账号会话还可调用 `token.list/create/revoke` 与已授权成员的 `POST ai/chat`、`POST ai/confirm`。[第三阶段操作示例与权限](../../docs/automation.md)

Web、脚本与机器人均可使用下列接口。实例根路径提供网页，API 前缀为 `/api/v1/`。所有 POST 使用 UTF-8 JSON，单次请求体上限为 16 MiB。登录成功后保存响应设置的 `timepin_session` Cookie，后续请求携带同一 Cookie。服务端根据会话解析操作者。

## 账号与查询

个人会话的 `GET /api/v1/state` 返回 `profile{loginName,displayName,avatarVersion,revision}`。昵称用于展示，登录和邀请仍使用账号名。登录成功后，`POST /api/v1/login` 在原有的 `id,name` 之外同时返回本人的 `profile`，如有头像则带图片，供新设备立即显示。后续账号状态及增量检查只传摘要。

| 个人操作（POST /api/v1/manage） | 输入 | 结果 |
|---|---|---|
| `session.detail` | 仅传 `op` | 返回 `devices[]`，当前登录排首位，其他按最近使用倒序。每条有随机 `id`、客户端简称 `name`、`current` 和 Unix 秒 `created,lastUsed,expires` |
| `session.refresh` | 仅传 `op` | 按服务器时间续至 90 天后，返回 `expires` 并刷新同一 Cookie。重复调用只更新该登录的活动时间和期限 |
| `session.revoke` | `operationId,target` | 传另一条登录记录的 `id` 或 `*` 退出其余所有设备。返回 `revoked` 数量。目标无效、本人当前登录或其他用户的记录返回 404。同一编号重试不会撤销之后建立的会话 |
| `profile.detail` | 个人登录会话 | 返回资料摘要；设置了头像时另有 `avatar`，值是 JPEG 的标准 Base64 |
| `profile.update` | `operationId,revision`；传 `displayName` 或 `avatar`，也可同时传 | 返回新摘要。昵称 1–40 个字符。头像要求正方形 JPEG，边长至多 256 像素、文件至多 64 KiB；传空串恢复文字头像。省略字段保留原值。旧版本返回 409，同一操作编号重试复用原回执 |

会话操作要求当前成员 Cookie。后台、日历令牌及内置对话均无权使用。客户端可带 `X-TimePin-User` 校验账号，账号不符返回 409。注册、登录和续期时安卓可发送 `X-TimePin-Android` 机型简称，浏览器由 User-Agent 归类。名称仅作提示，不作为身份依据。每次登录独立计时，多个浏览器标签若共用 Cookie 则共用一条记录。

1.0.3 的个人 `state` 增加 `sessionDays:90`。只在用户实际进入或操作时合并续期。后台同步、`changes`、定时检查和离线操作不延长期限。到期或撤销后续期返回 401，`GET changes` 对无效会话另带 `X-TimePin-Session: invalid`。安卓只在收到该明确失效信号后按退出流程移除共享副本、保留草稿。其他设备可继续使用。原有管理员停用、重置密码及撤销机制不变。

Web、安卓和具有个人会话的 JSON CLI、MCP 可操作本人资料。日历令牌与后台身份不能读取或编辑个人头像。安卓本机保存账号、服务器和最近一次成功读取的资料，离线可查看，重新登录或换号后按当前身份加载。

设备可在选定日历用 `POST /api/v1/sync/pull` 建立副本和续传，命令提交继续使用 `POST /api/v1/commands`。分页、删除标记、撤权和版本冲突的处理见 [同步契约](./sync.md)。

| 方法与相对路径 | 输入 | 成功结果 |
|---|---|---|
| GET `state` | 当前会话 | 登录后返回 `user{id,name}`、`calendars[{id,name,color,ownerKind,ownerId,role,visible}]`、`groups[{id,name,role}]`。匿名返回 `user:null, firstAccount, canRegister`。持邀请的新用户也可注册 |
| POST `register` | `name,password`，可选 `invite` | 返回 `{id,name}` 并登录。账号、个人日历、实例 AI 成员授权、邀请授权和会话按同一事务提交。密码至少 10 个字符、至多 256 字节 |
| POST `login` | `name,password` | 返回 `{id,name}` 并设置 90 天会话 Cookie |
| POST `logout` | `{}` | 撤销本会话，返回 `{ok:true}` |
| POST `password` | `old,new` | 检查原密码，撤销该账号所有旧会话，给当前客户端签发新会话，返回 `{ok:true}` |
| POST `commands` | 一条带 `v:1,calendarId,op` 的日历命令，字段按具体操作填写 | 返回事件契约规定的 `code` 及结果。查询与预览均按本次请求的日历权限执行。[事件命令与错误码](./README.md) |
| GET `public/{token}` | 查询参数 `start,end,zone`，日期范围左闭右开，时区取 IANA 名称 | 返回 `{name,color,result}`，其中 `result` 是一次事件窗口查询回执；关闭或换新后的旧令牌返回 HTTP 404 |

网页邀请地址形如 `/#invite=<token>`，访客入口形如 `/#share=<token>`。日历公开视图只返回该日历名称、颜色和窗口中的日程，包括标题、时间、有效颜色、事件编号、发生日及版本。成员列表和完整事件需相应的会话权限。

安卓的「日历设置 → 分享与成员权限」和「设置 → 我的团组」复用下表的个人会话操作。已同步日历使用服务端日历编号作为 `target`。手机以当前连接地址生成可复制或通过系统分享的链接。已登录成员可在「我的团组 → 接受邀请」粘贴同一服务器的邀请链接或邀请码。访客链接在浏览器打开。

## 共享管理

本节个人与共享操作使用 POST `manage`。请求包含 `op`，写操作另带客户端分配的 `operationId`（1～128 字节）。`target` 表示日历编号或组编号。可见的编号来自 `state`。同一账号重发相同管理编号及内容可取得原回执；重新使用编号发送不同内容返回 HTTP 409。每次重试都会重新检查目标的管理权限，例如，已移交管理权的原管理员再次发起移交会被拒绝。

| op | 其他输入 | 身份和结果 |
|---|---|---|
| `group.create` | `name` | 已登录用户建立团组，成为管理员，返回 `{id}` |
| `group.detail` | `target` | 组管理员读取 `members,invites` |
| `group.member` | `target,subject,role` | 组管理员指定账号名与 `member/admin/remove` 增加、改权或移除成员；须保留至少一位管理员 |
| `group.transfer` | `target,subject` | 组管理员选择现有成员的账号名作为接任者，将自己改为普通成员 |
| `calendar.create` | `name,color`，可选 `team` | 默认归当前个人；指定组编号时要求该组管理员；返回 `{id}` |
| `calendar.publish` | `operationId,target,name,color,records` | 已登录的个人创建新日历。保留本机编号、事件版本与来源基准，返回 `{id,count}`。请求结构和重试见[发布契约](./sync.md#发布本机日历)。 |
| `calendar.delete` | `target,operationId` | 个人所有者或归属团组的管理员将整本日历移入回收站。即刻撤销直接授权、分享链接、单本令牌和邀请，保留内容与导入记录 30 天。返回 `{"ok":true}`。同一账号会话可重试原编号。 |
| `calendar.update` | `target,name,color` | 日历管理者改名称及默认颜色，颜色格式为 `#RRGGBB` |
| `calendar.detail` | `target` | 日历管理者读取单独授权 `members[{id,name,kind,role}]`、待接受邀请 `invites[{id,role,expires}]` 和当前 `shareToken`；到期时间为 Unix 秒 |
| `calendar.grant` | `target,subjectKind,subject,role` | 日历管理者授权或移除指定对象；`user` 对应账号名，`group` 对应团组编号。给组新授权时要求操作者属于该组 |
| `calendar.visible` | `target,enabled` | 任一可读成员设置当前账号的显示偏好，默认显示 |
| `token.create` | `target,name,role,token` | 由账号会话签发。传具体日历编号限定单本，显式传 `*` 授予本人现在及以后可访问的日历。每次请求逐本取实际角色和令牌上限的较低者。 |
| `token.list / token.revoke` | 列举无需参数，撤销传令牌编号 `target` | 会话可查看本人令牌的名称、范围、角色和到期时间。全部日历的 `calendarId` 为 `*`，撤销立即生效。 |
| `calendar.share` | `target,enabled` | 日历管理者传 `true` 签发新的访客令牌，返回 `{token}`；传 `false` 关闭。新令牌会替代旧令牌 |
| `group.invite` / `calendar.invite` | `target,role` | 对应管理者创建指定角色的邀请，返回 `{id,token}`。一次有效，7 天到期 |
| `group.uninvite` / `calendar.uninvite` | `target,inviteId` | 对应管理者撤销该对象上的指定邀请 |
| `invite.accept` | `token` | 登录成员接受邀请，返回 `{kind,id}`；新账号也可在注册请求中传 `invite` 原子完成 |

表中未另列结果的管理写操作返回 `{ok:true}`。日历角色由高至低为 `manager/editor/contributor/reader`，显式移除使用 `remove`。个人所有者与所属组管理员拥有管理权，所属组的普通成员默认只读。个人授权和组授权取当前最高有效权限。移除其中一条授权后，其他有效来源继续生效。投稿者仅能修改或删除本人创建的事件，事件参与人字段不授予编辑权。

## 请求示例与错误处理

已登录的客户端可以向 `/api/v1/manage` 发送以下内容，返回体的 `id` 可用于随后的组日历创建。

```json
{"op":"group.create","operationId":"family-setup-01","name":"家庭"}
```

取得日历编号后，向 `/api/v1/commands` 查询班次。

```json
{"v":1,"op":"event.query","calendarId":"替换为实际编号","window":{"start":"2026-11-01","end":"2026-12-01","zone":"Asia/Shanghai"}}
```

客户端先检查 HTTP 状态。输入错误、会话缺失、目标无权访问、失效令牌及重复编号分别常见于 400、401、403、404 和 409；API 失败体含 `error`。成功进入日历命令后，再检查 JSON 的 `code`。例如，同一事件版本竞争会返回 `code: "conflict"` 与 `current` 供比对。批量导入还要逐行检查 `rows[].outcome`。输入、重试和超时处理可参照 [跨端契约样例](./cases)。

## 月历显示偏好

### 日程列表定位（1.0.2）

Web（含只读分享）和安卓 App 每次点「日程」或在列表点「今天」时，按设备本地日期选择当天并打开当月，将今天的日期标题对齐到列表顶部。今天没有可见日程时显示「今天暂无日程」。跨日事件按显示时区判断，结束时间不含在内。安卓保留原来的起始日条目，跨到今天的事件也列在今天之下，点击任一条均打开同一次事件。

可以向上滚动查看本月更早的日程，也可手动翻月。同月刷新保留阅读位置。定位仅改变当前客户端的视图，沿用原月查询和日历可见范围，安卓离线可用。无需写权限，不保存新偏好、不调用模型、不新增服务端命令。

### 拖选计数（1.0.1）

Web 月历（含只读分享）和安卓 App 月历接受两个当前网格内的公历日期。按先后顺序显示起止日期，天数为两个自然日期之差的绝对值加一，包含两端、周末和节假日。相邻月份露出的日期也可选。用日期序列或本地日期计算，避免用经过的小时数推算天数。

从日号或日期标注起拖时实时预览，松手后保留选区，单日焦点落在松手日期。中断手势恢复上次选区；清除时保留已选的单日。单点日期、返回今天、翻月或切换视图会退出范围。Web 额外支持从空白格开始鼠标拖选、Shift 点选终点或按 Esc 清除。

范围仅属于当前客户端的月历视图。计数无需登录或业务写权限，沿用视图本身的访问范围，不读取更多事件、不修改日程、不同步选区、不触发模型或新增 HTTP 请求。

### 持久化选项

登录会话通过 `POST /api/v1/manage` 读取 `{"op":"display.detail"}`，用 `display.update` 提交 `operationId` 和完整的 `display` 对象。两者返回同一设置结构。每个账号独立保存，日历级令牌无权读写账号设置。公开分享仅在浏览器保存查看者的选择。手机的本机偏好和提醒使用[设备契约](./device.json)。

```json
{"op":"display.update","operationId":"my-month-01","display":{"weekStart":"monday","weekNumbers":true,"lunar":false,"holidayRegion":"system","fontSize":14}}
```

`holidayRegion` 接受 `system`（默认）、`off` 或数据目录中的地区代码。显示端读取自己的地区，显式选择优先。周数取每行周四所属的 ISO 周年和周号。字号可选 12、14、16、18。节假日包收录 2020–2035 年国家级公共假日，后续政策和临时安排随数据版本更新。重建数据用 `uv run --script scripts/build_holidays.py`。整理中国内地公布的假期并标注调休上班日。[数据来源与许可](https://github.com/vacanza/holidays) · [2026 年官方通知](https://www.beijing.gov.cn/zhengce/zhengcefagui/202511/t20251104_4258873.html) · [2027 年官方通知](https://www.kashi.gov.cn/ksdqxzgs/c115966/202611/510945af03af482a8190dda1a63f5603.shtml)

## 账号与服务器管理

Web 助手的回车模式为客户端输入偏好，按当前浏览器和账号保存。快捷键和发送按钮提交相同的 `ai/chat` 请求或个人模型对话。换行与输入法选词在本机完成。个人模型执行 `event.query`、`event.get` 和 `import.undoPreview` 时按只读命令契约省略 `operationId`。

个人 Web 设置中的「模型来源」与助手共用当前浏览器内按用户 ID 隔离的偏好。初次使用、旧版空选择或所选配置已失效时，采用 `server`。已保存的个人配置 ID 仍然有效。服务端来源的可用性取自当前会话 `GET /api/v1/state` 的 `ai.enabled`，可用时显示 `ai.model`，发送至 `POST /api/v1/ai/chat`。不可用时暂停发送，直到成员选用自己的配置或获得授权。切换来源只写本机偏好，个人密钥按账号和接口地址隔离在页面内存中。

`/admin` 是管理员页面，部署者在服务器本机创建后台账号。POST `admin/login` 使用独立账号密码，返回身份并签发有效 12 小时的 `timepin_console` Cookie，路径为 `/api/v1/admin`。GET `admin/state` 读取当前后台身份，匿名返回 401。POST `admin/logout` 撤销当前后台会话。POST `admin/manage` 接受 OpenAPI 的 ConsoleManagement，包括 instance.* 与 model.members/grant。个人会话和日历令牌均无后台权限。账号启停保留其日历和团组，停用会撤销会话和已签发令牌。服务端模型通过实例开关和逐账号授权；这些限制在调用模型及提交工具操作前重新校验。个人模型使用同一日历权限。`GET /api/v1/instance` 返回公共服务标识。`GET /api/v1/changes` 返回当前用户可见日历的摘要；Web 在前台每 30 秒核对一次，有变化时重新加载可见窗口，标签页隐藏时停止。安卓也使用该摘要发现账号变化，通过 `state` 读取获授权日历目录。事件读写沿用逐本游标和 `commands`。

## 实例运维接口

以下只接受后台账号会话。读取和写入统一使用 POST `admin/manage`，命令从 OpenAPI 的 `ConsoleManagement` 获取。所有后台写入携带 operationId，客户端重试时保留同一参数和编号。

| 操作 | 输入与结果 |
|---|---|
| `instance.overview` | 返回账号、日历、团组、有效分享与会话的计数，注册与模型配置、数据库页占用和最近 4 次后台变更。 |
| `instance.directory` | section 选 accounts、calendars、groups、shares、invites、tokens、members 或 grants。后两项需要 target。可按 search 匹配名称或归属，offset 翻页，每页最多 25 项。返回 items 与 more。 |
| `instance.history` | 返回最近 1,000 次成功后台变更中的一页。每页 25 项，before 使用前一页最后的 seq。与业务写入同一事务，重试只记录一次。 |
| `instance.invite / recovery / cancelRecovery` | 客户端用安全随机数生成 32 字节并编码为 64 位小写十六进制 token。注册码有效 7 天，恢复码绑定 target 成员、有效 30 分钟，新码替换旧码。回执为 id 和 expires，数据库只保存码的摘要。 |
| `instance.signout / uninvite / revokeToken / unshare` | target 分别为账号、邀请、接口令牌或日历编号。signout 退出个人会话，保留单独签发的令牌。unshare 还需要列举时的 revision，链接已轮换则返回 409。 |
| `instance.groupCreate / groupRename / groupMember` | 指定首位管理员建组、改组名或维护成员角色。更改保留至少一位团组管理员。 |
| `instance.calendarCreate / calendarUpdate / calendarGrant` | 为个人或团组创建日历、修改名称与颜色、调整直接授权。个人用账号名，团组用编号。继承的角色由账号或团组归属决定。 |
| `instance.backupCreate / backups` | 在服务器数据库旁的 backups 目录按需生成独立 SQLite 文件，通过 quick_check 后登记。返回 file、at、bytes。backups 用 offset 分页读取已创建的记录。文件仅由主机管理员取用，部署者另行保存配置与软件。 |
| `instance.backupSchedule` | 无参数。返回实例自动备份计划及执行状态。时间戳均为 Unix 秒。只有后台会话能查。 |
| `instance.backupScheduleSave` | 提交 `operationId`、布尔值 `enabled`、每天的 `time`（HH:MM）、IANA 时区 `timeZone` 和要保留的自动备份 `retention`（1–365 份）。返回已保存的计划及状态。备份执行中返回 409，稍后可用原编号重试。 |

备份计划的 `nextAt` 是下次执行或重试时间，关闭时为 0。`lastAt` 是上次尝试的时间，首次执行前为 0。`lastError` 是上次失败的摘要，成功时为空。`lastFile` 是最近成功的自动备份文件名。服务器按指定时区执行，失败后 15 分钟重试。详情见[自动备份操作说明](../../docs/backup-schedule.md)。

成员可在个人登录页选择「使用恢复码」，或向 POST `/api/v1/recover` 提交 name、token、password。成功后需要用新密码登录，旧会话和日历令牌失效。停用账号、正常改密与撤销恢复码均使未用的旧码失效。

Web 请求 `POST ai/chat` 时可指定 `Accept: text/event-stream`。每帧包含事件名和 JSON 编码的 data。状态 `status`、文本增量 `delta` 使用字符串。结束帧 `result` 返回完整 ChatReply，或 `error` 返回错误消息。开始传输前的拒绝使用原 HTTP 错误码。原 JSON 调用仍返回完整回执。写入和确认只使用完整的工具参数，重试使用原 operationId。

SQLite v9 记录已删除的日历编号，阻止离线设备用旧编号重新发布。已有合法游标再次同步会收到 revoked。所有日历令牌继续按其他日历的现有权限访问。单本令牌随日历失效。CLI 与 MCP 通过 calendar_delete 调用；助手先展示删除影响并取得确认。

Web 助手默认勾选账号可访问的全部日历，包括在月历上隐藏的日历；可以单独增减或清空。没有勾选时暂停发送。单本仍可传 calendarId，多本传不重复的 calendarIds，二者互斥。查询可省略工具参数 calendarId，按授权范围返回 calendars 分组结果。跨日历对话中的写入指定一本目标并先确认。切换勾选范围会清空旧对话上下文。服务端在读取、工具执行、重试和确认时复核权限。个人模型用 POST ai/tools 取得范围内工具，POST ai/query 批量查询。两者均需本人会话。
## 个人 Web 外观

「设置 → 外观 → 主题与背景」属于当前浏览器里的个人偏好。首次使用为雾光毛玻璃和冰蓝纯色 `#DCE7F4`。其他主题包括跟随系统、浅色和深色。雾光背景可选渐变、本机图片或六位 RGB 纯色。拖动三个 0–255 通道、取色器、预设色和手填颜色编辑同一份草稿。保存应用到当前账号的页面、菜单和弹窗，取消或关闭会放弃草稿。

偏好以用户 ID 分隔在本机浏览器存储。图片在浏览器内缩至长边 1280 像素并编码为 JPEG。登录前及匿名分享采用默认外观，后台延续其独立的系统配色。账号月历的日期、周数和字号仍由 `display.detail/update` 管理。

浏览器自动化可在已登录的日历页导入同源模块 `/appearance.js`。`getAppearance()` 返回 `{theme, mode, color, hasPhoto}`。`updateAppearance({theme, mode, color})` 支持部分更新并返回保存后的同结构结果。主题接受 `frost/glass/light/dark/system`，背景接受 `solid/frost/photo`，选 `photo` 将复用当前账号已在本机选定的图片。新图片通过外观编辑器的文件输入选择。

## 账号与设备助手接口

`GET /api/v1/ai/actions?scope=account|device` 用个人登录会话获取对应的模型工具。账号范围包含 `calendar.create`、`group.create` 和 `invite.accept`。设备范围包含 `widgets.update`、`sync.run` 和 `sync.resolve`。设备状态由本机的 `widgets.detail`、`sync.detail` 提供。

`POST /api/v1/ai/actions` 接收 `scope, message, context` 和可选 `history`。账号上下文使用可见团组的编号、名称和角色。设备上下文使用已选本机日历的同步状态和可配置的组件编号。账号登录、实例模型开关和按人授权同时满足时才请求实例模型。返回 `text` 和可选的 `proposal`；支持既有的 SSE 事件。此步只生成提案。邀请工具无模型参数，客户端保留用户提供的原始邀请，在确认阶段填入 `token`。

`POST /api/v1/ai/account/confirm` 接收 `userId, source, command`。来源为 `personal` 或 `server`。命令需携带稳定的 `operationId`；在一个管理事务中核对当前用户、团组授权及邀请的有效性，实例来源还须复核模型授权。重复的同一命令返回同一管理回执。设备提案通过安卓命令执行。[OpenAPI](./openapi.json) · [设备契约](./device.json)

## 雾光预览的本机背景

预览客户端的设备对话在上下文中附带 `background` 时，实例可以提出 `background.update`。安卓确认时复核账号、当前日历选区和目标组件。省略组件编号时修改本机应用。照片选择和 `background.photo` 导入仅在设备上执行。实例接收模式、颜色和是否有可用照片，图片保存在手机。

## 安卓版本与关于

安卓更新按包名隔离。日常版为 `org.timepin.app`，自签名社区版为 `org.timepin.app.community`，预览版和 QA 分别为 `org.timepin.app.glass`、`org.timepin.app.qa`。管理员上传带版本描述的 APK；成员调用 `GET /api/v1/releases/{package}/latest` 获取该渠道最新版本，经 `GET /api/v1/releases/{package}/{code}/apk` 下载。响应中的 `release.notes` 是该构建实际发布的多行纯文本。发布时优先使用管理员填写的非空说明，省略或留空时读取 `assets/timepin-release-notes.txt`（最多 4096 UTF-8 字节），旧包没有说明则返回空串。已支持的空渠道返回 `{"release":null}`，未知渠道返回 404。手机安装前须校验本机签名。

版本号与作者通过 `GET /api/v1/instance` 的 `version` 和 `author` 返回。后台使用独立会话向 `POST /api/v1/admin/releases` 提交 multipart/form-data 的 `apk` 文件（最多 64 MiB）与可选的 `notes`（4096 UTF-8 字节）。`GET /api/v1/admin/releases?offset=0` 分页列出版本及发布状态。包名与构建号组成发布操作标识，同包同说明重试返回已有记录，冲突返回 409。撤回用 `POST /api/v1/admin/releases/{package}/{code}/withdraw` 提交空 JSON 对象；撤回操作可重试。后续修订须使用新构建号。

成员通过 `GET /api/v1/releases/{package}/latest` 获取最高已发布构建的 release，空目录返回 null；用 `GET /api/v1/releases/{package}/{code}/apk` 下载对应文件。每次请求检查当前会话。安卓在回到前台或登录时检查，成功后同账号 12 小时内自动检查一次；手动检查可随时执行。选择安装后验证大小、SHA-256、包名、实际版本及当前签名，再进入系统安装器。内网服务器可以用 HTTP，公网连接使用 HTTPS。APK 分块随实例数据库备份；已下载并安装的版本可在撤回后继续运行。

月历显示的 `lunar` 控制开关，可选 `lunarFormat` 取 `text`（缺省）或 `numeric`。2026-11-01 的数字标注为 9/23，闰六月初一为闰6/1。安卓该选项作用于本机月历和桌面月历，个人 Web 按账号保存。

## 成员账号与日历目录（0.14.0）

未登录客户端通过 `GET /api/v1/instance` 校验实例标识。成员登录和注册分别调用 `POST /api/v1/login` 和 `POST /api/v1/register`，两者返回个人会话；邀请注册随注册请求提交 `invite`。

以下命令要求独立后台会话，写操作携带 `operationId`。

| 操作 | 参数 | 结果 |
|---|---|---|
| `instance.accountCreate` | `name`、`password` | 创建成员和默认个人日历，返回 `id` 和 `name`。邀请码策略只约束成员自助注册。 |
| `instance.accountRename` | `target` 为用户编号、`name` 为新登录名 | 返回 `ok`。原成员编号、日历、团组及个人会话继续有效。 |
| `instance.accountPassword` | `target`、`password` | 返回 `ok`。事务内撤销该成员的会话、接口令牌及恢复码。相同操作重试返回原回执。 |
| `instance.directory` | `section=calendarOwners`；或 `section=calendars`、`subjectKind=user/group`、`target` | 返回最多 25 条 `items` 及 `more`。归属目录给出 `id/name/kind/calendars`，仅统计实际拥有的日历。普通日历搜索沿用原契约。 |

月历日期格、当天详情、日程列表及只读分享共用事件契约的 `addedAt` 排序。叠加显示多本日历时也按添加顺序合并。

设备助手从安卓对话上下文里的 `background.supportsWidgetEventBackground` 识别组件事件背景功能。支持的手机可确认 `background.update` 提案，设置指定 `widgetId` 的布尔字段 `eventBackground`。写入、回读和组件重绘均在手机执行。

## 日历成员协作

登录成员和日历令牌调用 `POST /api/v1/workspace`。每次传一个 `calendarId`，跨日历检索对各本获选日历分别发起请求。写入另传唯一 `operationId`，重试沿用原值。操作前读取当前成员授权和令牌范围。版本冲突返回 HTTP 409，权限不足返回 403。Web 对话框可附加 `X-TimePin-User` 请求头，将打开时的成员编号与服务端当前身份核对；两者不符时返回 409。公开分享只返回月历发生实例。

| 操作 | 输入 | 回执和权限 |
|---|---|---|
| `activity.list` | 可选 `before` | 最近 14 天的成员动态，含 `seq,kind,actorId,actorName,eventId,title,before,after,at`。事件修改带前后标题与起止时间，`at` 是 Unix 秒。|
| `event.search` | 可选 `text,labelId,participantId,before` | 分页返回匹配的存活事件完整记录。`text` 为标题、备注、网址或地点的子串，条件取交集。省略条件列出最近添加的模板。 |
| `event.copy` | `eventId,baseVersion,dates` | 投稿及以上可将一个单次事件复制到 1～30 个不同日期。沿用原时区的起止钟点和跨日天数，时间不存在则整批回滚。返回 `items` 中的新记录。 |
| `event.attend` | `eventId,baseVersion,joined` | 当前成员自行加入或退出，返回 `record`。普通成员可回应。令牌需要至少投稿额度。 |
| `thread.list` / `thread.post` | `eventId`，列表可传 `before`，写入可传 `text,name,mime,data` | 分页返回讨论文字、作者、时间与附件元数据。成员可发言，令牌发言需要至少投稿额度。附件每个最多 4 MiB，每本日历附件总量为 256 MiB。图片、PDF、表格等文件使用相同渠道，二进制以标准 Base64 放在 `data`。 |
| `thread.delete` | `eventId,id,operationId` | 作者或日历管理者可删除讨论及随附文件，同事务释放存储配额，后续下载返回 404。接收日历令牌时同时核对令牌角色。 |
| `attachment.get` | `eventId,id` | 在当前事件和日历重新校验授权后，按需返回 `{name,mime,data}`。附件随数据库备份。 |
| `label.list` / `label.save` / `label.delete` | 写入带 `id,baseVersion`，保存另传 `name,color` | 编辑者和管理者维护日历标签。新标签可省略 `id`，`baseVersion` 为 0。被存活事件引用时返回 409。 |
| `memo.list` / `memo.save` / `memo.delete` | 写入带 `id,baseVersion`，保存传 `title` 和可选 `notes` | 日历成员可读。投稿者可新建和管理自己的备忘，编辑者及管理者可管理全部。新备忘可省略 `id`。 |
| `memo.schedule` | `id,baseVersion,span` | 将备忘转为带日期的事件并移出备忘列表，在同一事务中提交。返回 `record`。 |
| `notification.detail` / `notification.save` | 个人会话，省略 `calendarId`，保存传 `participantsOnly,digestTime` | `digestTime` 为本地时间 HH:MM 或表示关闭的空串，偏好随成员 `state.notification` 同步。 |

列表每页最多 50 项，按加入顺序从新到旧。使用响应中的 `more` 和 `nextBefore` 翻页，在下一次相同筛选的请求中传 `before`。删除的标签和备忘编号保留作删除标记，同号重建返回 409。跨日历排序由呈现端合并。动态自升级后第一次发生写入时开始积累。提醒由具备通知能力的客户端按设备时区递送。

`event.split` 处理重复日程的「本次及以后」。传 `calendarId,eventId,operationId,baseVersion,on`，其中 `on` 是原规则的发生日，即使该次已改期也使用原日期。修改后段传完整 `event`，取消后段传 `cancel:true`，两者选其一。可用 `followingId` 指定独立后段编号以便离线后继续编辑。修改首个发生日时沿用原编号，否则旧段截止于 `on` 前一天，新段起止与截止日取自提交内容。更早和更晚的例外分别留在对应一段，以相同的原日期标识；新规则无法容纳既有后续例外时整项返回 409。回执包括 `record` 和可选的 `following`。该操作要求具备编辑原系列的权限。

为支持断网复制后继续编辑，`event.copy` 的新编号为 `copy-` 加 SHA-256 前 20 字节的小写十六进制。摘要输入按顺序将日历编号、服务器成员编号、操作编号和目标日期的 UTF-8 字节以单个 NUL 分隔。源事件版本过期、目标日没有对应墙上时刻或任何一项无效时整批回滚。

## 回收站和版本回看

服务端从 SQLite v14 开始记录变更前的内容。所有时间为 Unix 秒，窗口为 30 天。回收站仅提供恢复入口。同步删除标记、操作回执、备份各有独立生命周期。

| 路径 | 操作 | 入参和结果 |
|---|---|---|
| manage | `calendar.trash` | 仅成员会话。可选 `offset` 从 0 开始。返回 `items[{id,name,color,team,deletedAt,revision,events}]` 和 `more`。每页最多 20 本。 |
| manage | `calendar.restore` | 本人所有或当前任团组管理员。传 `target,revision,operationId`。成功返回 `ok,id`。保留原编号和同步位置，原直接授权、邀请、链接和单本令牌不恢复。 |
| workspace | `event.trash` | 传 `calendarId`。返回可恢复日程 `items[{seq,at,actor,record,baseVersion}]`、`more,nextBefore`。每页最多 20 条，续页传 `before`。 |
| workspace | `event.history` | 另传 `eventId`。按变更前版本从新到旧列出。格式同上。 |
| workspace | `event.restore` | 传 `calendarId,eventId,revision,baseVersion,operationId`。revision 取历史条目的整数 seq。恢复生成新版本并返回 `ok,record`。 |

日程三个操作要求投稿者本人创建，或有编辑、管理权限。令牌不能突破当前角色。列表的 baseVersion 是当前版本，取错版本会返回 409。恢复不会更改原创建者和添加顺序，会作为手动改动受后续导入保护。

## 排班

下列操作通过 POST workspace 提交。模板按日历归属，列表和统计要求读取权限，维护模板至少需要编辑权限。日程使用模板内容的快照。删除模板返回 `{"ok":true}`，保留旧日程，旧模板编号不再复用。

- `shift.list` 接受 calendarId 与可选 before，返回 items、more 和 nextBefore，每页至多 50 条，按创建序号倒序。
- `shift.save` 接受 calendarId、id、operationId、baseVersion、name、color、shift 和 reminderMinutes。创建时版本为 0。返回 id、seq、version 与班次内容。休息班使用空提醒数组。
- `shift.delete` 接受 calendarId、id、operationId 和 baseVersion。过期版本返回 409。
- `shift.stats` 接受 calendarId、start、end，可选 from、holidayDates、standardMinutes。区间左闭右开，最多 366 天。from 默认为 start，位于区间内。holidayDates 是调用者按地区解析的节假日日期列表。按上班日合并工时，每天超过标准值的部分计入加班，缺省 480 分钟。返回 workMinutes、overtimeMinutes、holidayMinutes、workDays、restDays、nightShifts 和 daysUntilRest。只统计带班次的事件，同日有工作则不算休息。区间内找不到下次休息时返回 -1。

## 自动化中心

四项命令均由 POST workspace 处理。限登录成员会话，要求当前日历可读，只能管理本人规则。撤权、禁用账号或删除日历会清理对应订阅。每本日历每人最多 20 条规则。API 令牌不能配置对外通知。

- `automation.list` 传 calendarId，返回 items 和 destinations。目标仅含 id 和 name。内建 inbox 只写站内记录。
- `automation.save` 传 calendarId、id、operationId、baseVersion、name、enabled、trigger、time、timeZone、keyword、participantOnly、destination。新建版本为 0，返回完整规则和 nextAt 秒数。修改规则取消之前尚未投递的通知。
- `automation.delete` 传 calendarId、id、operationId、baseVersion。返回 ok，清除该规则的记录与待投递通知。已发送的外部通知无法撤回。
- `automation.log` 传 calendarId 和可选 before，按 seq 降序读取，每页最多 20 条。items 包含 seq、at、ruleId、name、summary、status、attempts。按 more 和 nextBefore 翻页。状态为 pending、sent 或 failed。实例只保留最近约一万条已结束的任务。

change 按操作批次合并，最多展示三项及总数。tomorrow、rest、streak 每天在指定时区和时间执行，分别检查明日日程、明天是否只有休息班及截至当天是否连续六天有工作班。weekly 每周日汇总最近七个自然日的工作天数和实际工时。只看本人参加时，参与人数组必须包含当前用户编号。keyword 留空表示不限标题。

## 0.20 协作中心

以下操作使用 POST /api/v1/workspace。仅限当前成员会话，需实时可读，日历令牌、后台及访客不可代答。写入带 operationId 重试。日期按指定时区的民用日期解释。

0.20 workspace 仅当前登录成员会话+日历可读，公共参数 calendarId，写必填 operationId。collab.members=>{items:[{id,name,sharing}],calendarIds:[我的忙闲来源编号],version:我配置的版本默认0}

availability.share {calendarIds:[来源日历id],baseVersion} => {ok:true,version}，空数组取消

availability.query {date:YYYY-MM-DD,timeZone,memberIds:[成员ID]} => {slots:[{start:"09:00",end:"10:00"}]} 共同空闲合并半小时段，只返回共同空闲，不泄露来源

poll.create {title,dates:[YYYY-MM-DD]}=>{id}，poll.list {before?}=>{items:[{id,seq,title,creatorId,dates,closed,version,votes:[{userId,dates}]}],more,nextBefore}，poll.vote {id,dates:[]}=>{ok:true} 多选，空撤票，poll.close {id,baseVersion}=>{ok:true} 发起人关闭

swap.request {eventId,baseVersion,otherEventId,otherVersion,participantId:对方ID}=>{id}，两条同本、非重复工作班，第一条参与人有自己，第二条有对方，双方都能编辑各自班次且不在对方班次参与人中。swap.list {before?} =>{items:[{id,seq,eventId,otherEventId,requesterId,participantId,title,otherTitle,day,otherDay,status}],more,nextBefore}，swap.respond {id,decision:"accept"/"decline"/"cancel"}=>{ok:true}，status=pending/accepted/declined/canceled。event.ack {eventId,baseVersion}=>{ok:true}

event.readers {eventId}=>{items:[{id,name,read:boolean}],version}。

每次替换忙闲配置前先读取当前版本。失去授权路径会撤销相应来源。非本人只能看到是否已开启。参与人变更与换班均保留原创建人，客户端在接受后重新拉取两个版本，已读只对确认的版本有效。

## 日历文件和个人订阅

0.21 workspace 所有操作带 calendarId，新写操作必传 operationId。
ics.preview {content:ICS原文, timeZone:IANA或UTC} => {batch:{source:"ics",rows:[{event,externalId}]}} 解析后调用现有 import.preview 再预览，确认后复用 import.commit 和撤销，最大 1 MiB 5000 条。externalId 为 "uid-" + UID原始字符串UTF-8的SHA256前16字节小写hex。导出 UID=记录ID+"@timepin"。
ics.export {} => {content:ICS,count:条数} 导出整本含例外最多5000条。两个ICS操作支持日历令牌。
订阅仅成员个人账号，需要能添加事件。subscription.add {name,url,timeZone} => {id} 用户主动输入公开 https:// 地址，禁止私网和重定向，服务器保存后在一分钟内开始拉取且每6小时更新；离线时后台重试，不删除消失的事件；同一日历同一网址同一账号只可订阅一次。
subscription.list {} => {items:[{id,name,host,timeZone,lastAt:unix秒(0未拉取),nextAt:unix秒,error:空成功或提示,version:int}]}，私有 URL 不回显。subscription.refresh / subscription.delete {id,baseVersion} => {ok:true} refresh 只是触发在下次调度时更新。取消保留日程。
CalDAV 地址 /dav/ 建议引导使用系统客户端，Basic 用户名 timepin 密码为日历接口令牌。

`ics.preview` 需要投稿或更高权限。导入支持 UTF-8、折行文本、全天和定时事件、显式时区及 UTC、按天/周/月/年重复、次数或截止日、每月第几个星期、排除日及改期。复杂多日规则和无法表示的例外需拆开。导出省略内部成员、标签、讨论与文件，保留班次和清单等 TimePin 扩展。原 DAV 事件优先使用原 UID。整本导出上限 5000 项和 16 MiB。不能把导出作为完整服务器备份。

订阅以成员和原地址确定来源，最多每人 20 项。仅会话可用。服务端保留地址供定期拉取，建议保护数据库和备份目录。停用账号或失去写权限会清除任务。日历令牌可配合 [CalDAV](./caldav.md) 单独使用。

## 对话偏好和确认

登录成员在 POST /api/v1/manage 调用 `memory.detail`，取得 enabled、text 和 version（初始 false、空串、0）。`memory.update` 提交 enabled、text（最多 1000 字）、baseVersion、operationId，返回 ok 和新 version。版本不符返回 409，关闭时清除文字。管理后台、日历令牌和模型工具没有个人偏好管理权限。

POST /api/v1/ai/chat 可指定 `confirmWrites: true`，单本写入也走 proposal 和 /ai/confirm。新客户端使用此模式，实例偏好已开启时服务端也强制确认。未传此项且未开启偏好的旧调用保留原语义。每轮最多附带八条历史，切换账号、模型或选区要重新开始。个人模型由对应客户端带入本人授权的偏好。命令、对话与确认接口可带 X-TimePin-User 防止跨页换号。
