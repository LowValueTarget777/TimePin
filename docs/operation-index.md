# HTTP、CLI、MCP 与安卓设备操作索引

接口字段来自当前版本契约。所有 HTTP 路径以 `/api/v1` 开头。先完成[HTTP 实操](./http-api-guide.md)或[CLI 实操](./cli-guide.md)，再按任务查表。示例中的日历、用户和团组编号来自 `state` 或相应的创建回执。

## HTTP 路由

CLI 直接接受第三列的命令名。GET 的路径和查询参数放入同一个 CLI JSON 对象。通过 HTTP 上传 APK 用 multipart 的 `apk` 字段，CLI 用本机路径 `file`；通过 HTTP 下载返回二进制，CLI 另需指定新文件路径 `file`。HTTP 管理路由根据正文 `op` 再校验角色。

参数带问号表示可选，问号用于阅读。日历对话的 `calendarId` 与 `calendarIds` 二选一。标记匿名的登录、注册和恢复入口仍会验证请求内的凭据。访客日历须持链接中的分享码。

| 方法 | 路径 | CLI 命令 | 身份 | HTTP 参数 | 用途 |
|---|---|---|---|---|---|
| POST | `/admin/login` | `admin.login` | 匿名 | `name`, `password` | 独立后台账号登录 |
| POST | `/admin/logout` | `admin.logout` | 后台会话 | — | 退出后台会话 |
| POST | `/admin/manage` | `admin.manage` | 后台会话 | 按下表具体操作 | 使用后台会话管理实例与成员授权 |
| GET | `/admin/releases` | `admin.releaseList` | 后台会话 | `offset?` | 分页读取安卓版本记录 |
| POST | `/admin/releases` | `admin.releasePublish` | 后台会话 | `apk`, `notes?` | 发布安卓安装包 |
| POST | `/admin/releases/{package}/{code}/withdraw` | `admin.releaseWithdraw` | 后台会话 | `package`, `code` | 撤回指定安卓版本 |
| GET | `/admin/state` | `admin.state` | 后台会话 | — | 当前后台身份 |
| POST | `/ai/account/confirm` | `ai.accountConfirm` | 成员会话 | `userId`, `source`, `command` | 以当前账号确认账号操作 |
| GET | `/ai/actions` | `ai.actionTools` | 成员会话 | `scope` | 查询账号或设备对话工具 |
| POST | `/ai/actions` | `ai.actionPlan` | 成员会话 | `scope`, `message`, `context`, `history?` | 使用已授权实例模型生成账号或设备提案 |
| POST | `/ai/chat` | `aiChat` | 成员会话 | `X-TimePin-User?`, `operationId`, `calendarId?`, `message`, `zone`, `history?`, `calendarIds?`, `confirmWrites?` | 按成员授权调用实例模型 |
| POST | `/ai/confirm` | `aiConfirm` | 成员会话 | `X-TimePin-User?`, `operationId` | 确认已有对话的批量提案 |
| POST | `/ai/query` | `ai.scopeQuery` | 成员会话 | `calendarIds`, `window` | 按所选日历分组查询日程，不调用模型 |
| POST | `/ai/scan` | `ai.scan` | 成员会话 | `calendarId`, `date`, `timeZone`, `image` | 用成员获准使用的实例视觉模型生成图片日程草稿 |
| GET | `/ai/tools` | `ai.tools` | 成员会话 | `calendarId` | 读取所选日历授权的个人模型工具 |
| POST | `/ai/tools` | `ai.scopeTools` | 成员会话 | `calendarIds` | 读取所选日历可用工具和目标编号 |
| GET | `/batches` | `batches` | 成员会话 / 日历令牌 | `calendarId`, `before?` | 按倒序查询最多 50 个导入批次 |
| GET | `/changes` | `changes` | 成员会话 | — | 获取当前账号可见日历的变更摘要 |
| POST | `/commands` | `commands` | 成员会话 / 日历令牌 | 按下表具体操作 | 执行版本化日历命令 |
| GET | `/instance` | `instance` | 匿名 | `challenge?` | 验证日历服务器标识 |
| POST | `/login` | `login` | 匿名 | `name`, `password` | 登录并建立会话 |
| POST | `/logout` | `logout` | 成员会话 | — | 退出会话 |
| POST | `/manage` | `manage` | 成员会话 / 日历令牌 | 按下表具体操作 | 执行共享、令牌或模型授权操作 |
| POST | `/password` | `password` | 成员会话 | `old`, `new` | 修改密码并轮换会话 |
| GET | `/public/{token}` | `publicCalendar` | 匿名 | `token`, `start`, `end`, `zone` | 读取访客日历窗口 |
| POST | `/recover` | `recover` | 匿名 | `name`, `token`, `password` | 用账号及一次性恢复码重设密码，撤销旧会话和日历令牌 |
| POST | `/register` | `register` | 匿名 | `name`, `password`, `invite?` | 注册并建立会话 |
| GET | `/releases/{package}/latest` | `android.latest` | 成员会话 | `package` | 查询此包的最新已发布版本 |
| GET | `/releases/{package}/{code}/apk` | `android.download` | 成员会话 | `package`, `code` | 下载已发布的 APK |
| GET | `/state` | `state` | 成员会话 / 日历令牌 / 匿名 | — | 账号、可见日历、组与模型授权 |
| POST | `/sync/pull` | `sync.pull` | 成员会话 / 日历令牌 | `calendarId`, `cursor?`, `limit?`, `sources?` | 按日历建立副本、续传变更或接收撤权通知 |
| POST | `/workspace` | `workspace` | 成员会话 / 日历令牌 | 按下表具体操作 | 成员协作、检索与个人通知设置 |

另有两份可直接 GET 下载的机器契约，`/api/v1/openapi.json` 和 `/api/v1/schema.json`。本机 `timepinctl openapi` 输出当前 CLI 编译时的 OpenAPI；部署版本不同，优先对照目标服务器返回的契约。

## 命名业务操作

每个点号命令都可交给 CLI。MCP 工具名将点号换为下划线、保留大小写，例如 `import.undoPreview` 对应 `import_undoPreview`。输入为 JSON 对象。任选字段、嵌套对象、枚举和格式可通过 `timepinctl tools` 的 `inputSchema` 查询。个人资料、令牌签发和建组等账号级操作使用成员会话，即使出现在成员 MCP 工具列表中，也要验证实际凭据。组和日历管理操作还要检查归属与角色。

### 账号状态、事件和导入批次

| 命令 | 必填输入 | 用途 |
|---|---|---|
| `batches` | `calendarId` | 列出日历最近的导入批次，可用 before 游标翻页 |
| `event.ack` | `calendarId`, `operationId`, `eventId`, `baseVersion` | 本人确认已读日程的指定版本。 |
| `event.attend` | `calendarId`, `operationId`, `eventId`, `baseVersion`, `joined` | 当前成员加入或退出事件参与人名单。 |
| `event.copy` | `calendarId`, `operationId`, `eventId`, `baseVersion`, `dates` | 将单次事件复制到最多三十个不连续日期。 |
| `event.create` | `calendarId`, `operationId`, `eventId`, `event` | 在当前日历中新建事件，创建者来自调用身份。用户只指定日期时默认创建全天事件（span.kind=date，end 为最后一天的次日）；用户指定具体时刻时使用 timed。 |
| `event.delete` | `calendarId`, `operationId`, `eventId`, `baseVersion` | 按基准版本删除事件并保留带版本的标记。 |
| `event.get` | `calendarId`, `eventId` | 按稳定编号获取事件和当前版本，包括删除标记。 |
| `event.history` | `calendarId`, `eventId` | 查看日程 30 天内的历史版本，投稿者仅限本人创建。按 seq 倒序分页。 |
| `event.query` | `calendarId`, `window` | 展开时间窗口内的日程，可按参与人筛选。 |
| `event.readers` | `calendarId`, `eventId` | 查看本日历成员对当前日程版本的确认情况。 |
| `event.replace` | `calendarId`, `operationId`, `eventId`, `baseVersion`, `event` | 按基准版本替换完整的事件内容。 |
| `event.restore` | `calendarId`, `eventId`, `operationId`, `baseVersion`, `revision` | 将选中的历史版本恢复为新版本。revision 是历史 seq，baseVersion 是当前版本。需要本人确认。 |
| `event.search` | `calendarId` | 按标题、备注、地点、标签或参与人搜索。省略条件可检索历史日程。 |
| `event.split` | `calendarId`, `operationId`, `eventId`, `baseVersion`, `on` | 按原发生日期修改或取消本次及以后的重复日程，保留已有例外。 |
| `event.trash` | `calendarId` | 列出 30 天内可恢复的已删除日程，投稿者仅限本人创建。按 seq 倒序分页。 |
| `import.commit` | `calendarId`, `operationId`, `batch` | 提交导入并返回批次编号与逐行结果。 |
| `import.preview` | `calendarId`, `operationId`, `batch` | 预览导入的逐行结果和基准版本。 |
| `import.undo` | `calendarId`, `operationId`, `batchId` | 在当前权限与版本下撤销一批导入，保护后来的修改。 |
| `import.undoPreview` | `calendarId`, `batchId` | 预览可撤销的变更、后续改动与权限不足的事件。 |
| `state` | — | 读取当前身份与已授权的日历 |

### 日历、团组、邀请和访问令牌

| 命令 | 必填输入 | 用途 |
|---|---|---|
| `calendar.create` | `operationId`, `name`, `color` | 创建个人日历，或指定团组归属 |
| `calendar.delete` | `operationId`, `target` | 删除个人所有或本人任管理员的团组日历及其全部日程，共享与单日历令牌同时失效 |
| `calendar.detail` | `target` | 读取日历授权及分享详情 |
| `calendar.grant` | `operationId`, `target`, `subjectKind`, `subject`, `role` | 给账号或团组授权，也可移除授权 |
| `calendar.invite` | `operationId`, `target`, `role` | 创建指定角色的一次性邀请 |
| `calendar.publish` | `operationId`, `target`, `name`, `color`, `records` | 将本机日历的现存事件发布为本账号的新日历，保留日历编号和事件版本 |
| `calendar.restore` | `operationId`, `target`, `revision` | 恢复指定删除批次的日历，原来的直接授权、令牌、邀请和链接保持失效。仅本人或团组管理员。 |
| `calendar.share` | `operationId`, `target`, `enabled` | 开启、轮换或关闭访客链接 |
| `calendar.trash` | — | 查看本人或所管理团组 30 天内删除的日历。仅成员会话，每页 20 本。 |
| `calendar.uninvite` | `operationId`, `target`, `inviteId` | 撤销邀请 |
| `calendar.update` | `operationId`, `target`, `name`, `color` | 更新名称和日历颜色 |
| `calendar.visible` | `operationId`, `target`, `enabled` | 设置本人显示的日历 |
| `group.create` | `operationId`, `name` | 创建团组 |
| `group.detail` | `target` | 读取组成员和邀请 |
| `group.invite` | `operationId`, `target`, `role` | 创建指定角色的一次性邀请 |
| `group.member` | `operationId`, `target`, `subject`, `role` | 添加成员、改权或移除 |
| `group.transfer` | `operationId`, `target`, `subject` | 移交组管理权 |
| `group.uninvite` | `operationId`, `target`, `inviteId` | 撤销邀请 |
| `invite.accept` | `operationId`, `token` | 使用一次性邀请加入 |
| `token.create` | `operationId`, `target`, `name`, `role`, `token` | 登记客户端生成的 64 位小写十六进制随机令牌 |
| `token.list` | — | 列出本人的自动化令牌 |
| `token.revoke` | `operationId`, `target` | 撤销本人的令牌 |

### 文件与个人订阅

| 命令 | 必填输入 | 用途 |
|---|---|---|
| `ics.export` | `calendarId` | 读取整本日历（不含参与人及私有附件），返回 content 和 count。 |
| `ics.preview` | `calendarId`, `content`, `timeZone` | 将 ICS 解析为 batch，确认前仍需调用 import.preview。 |
| `subscription.add` | `calendarId`, `operationId`, `name`, `url`, `timeZone` | 授权服务器周期性导入指定公网 HTTPS 订阅源。网址仅通过成员会话提交。 |
| `subscription.delete` | `calendarId`, `operationId`, `id`, `baseVersion` | 取消订阅，保留已导入日程。 |
| `subscription.list` | `calendarId` | 本人订阅的状态，不返回原始网址。 |
| `subscription.refresh` | `calendarId`, `operationId`, `id`, `baseVersion` | 请求尽快刷新订阅。 |

### 成员动态、标签、共享备忘与事件讨论

| 命令 | 必填输入 | 用途 |
|---|---|---|
| `activity.list` | `calendarId` | 查看本日历最近十四天的成员动态。 |
| `attachment.get` | `calendarId`, `eventId`, `id` | 按事件和讨论编号下载拥有读取权限的附件。 |
| `automation.delete` | `calendarId`, `operationId`, `id`, `baseVersion` | 移除本人在当前日历的规则并取消待发送通知。 |
| `automation.list` | `calendarId` | 查看本人在这本日历上的自动化规则和可选通知目标。仅成员会话。 |
| `automation.log` | `calendarId` | 查询本人自动化记录，按 seq 倒序分页。仅成员会话。 |
| `automation.save` | `calendarId`, `operationId`, `id`, `baseVersion`, `name`, `trigger`, `enabled`, `time`, `timeZone`, `keyword`, `participantOnly`, `destination` | 在当前日历创建或修改本人的通知规则。change 聚合改班，tomorrow 明日日程，rest 明日休息，streak 连续上班，weekly 每周摘要。先确认通知范围和目的地。 |
| `availability.query` | `calendarId`, `memberIds`, `date`, `timeZone` | 查看已授权成员在指定日期和时区的共同空闲。仅返回时段。 |
| `availability.share` | `calendarId`, `operationId`, `calendarIds`, `baseVersion` | 选择参与忙闲查询的来源日历，空数组撤销。仅本人会话。 |
| `collab.members` | `calendarId` | 查看本日历当前成员和本人授权的忙闲来源。 |
| `label.delete` | `calendarId`, `operationId`, `id`, `baseVersion` | 删除没有日程引用的标签。 |
| `label.list` | `calendarId` | 读取日历的命名颜色标签。 |
| `label.save` | `calendarId`, `operationId`, `baseVersion`, `name`, `color` | 创建或更新命名颜色标签。 |
| `memo.delete` | `calendarId`, `operationId`, `id`, `baseVersion` | 删除共享备忘。 |
| `memo.list` | `calendarId` | 读取未排期的共享备忘。 |
| `memo.save` | `calendarId`, `operationId`, `baseVersion`, `title` | 创建或更新共享备忘。 |
| `memo.schedule` | `calendarId`, `operationId`, `id`, `baseVersion`, `span` | 在一个事务内把未排期备忘转为有日期的事件。 |
| `poll.close` | `calendarId`, `operationId`, `id`, `baseVersion` | 由本人结束自己发起的投票。 |
| `poll.create` | `calendarId`, `operationId`, `title`, `dates` | 发起 2 到 16 个候选日期的投票。 |
| `poll.list` | `calendarId` | 分页查询本日历的投票。 |
| `poll.vote` | `calendarId`, `operationId`, `id`, `dates` | 用所选日期替换本人选票。空列表撤票。 |
| `shift.delete` | `calendarId`, `operationId`, `id`, `baseVersion` | 删除班次模板，保留现有排班。 |
| `shift.list` | `calendarId` | 按建立顺序从新到旧读取本日历的共享班次模板。 |
| `shift.save` | `calendarId`, `operationId`, `id`, `baseVersion`, `name`, `color`, `shift`, `reminderMinutes` | 编辑或管理角色创建及修订班次模板，创建时 baseVersion 为零。模板修改不影响已排班次。 |
| `shift.stats` | `calendarId`, `start`, `end` | 按开始日统计工时、超出每日标准的分钟、节假日工时、跨夜和休息。结束日期不含。 |
| `swap.list` | `calendarId` | 分页查询本人参与的换班申请。 |
| `swap.request` | `calendarId`, `operationId`, `eventId`, `baseVersion`, `otherEventId`, `otherVersion`, `participantId` | 向指定成员提议交换两条工作班的参与人。两条需分别有本人和对方参与且双方能编辑各自的班次。 |
| `swap.respond` | `calendarId`, `operationId`, `id`, `decision` | 对方确认或拒绝换班，申请人可撤销。确认时重新验证两条日程。 |
| `thread.delete` | `calendarId`, `eventId`, `id`, `operationId` | 作者或日历管理者删除指定讨论及附件，立即解除下载并释放配额。 |
| `thread.list` | `calendarId`, `eventId` | 分页查看事件讨论和附件元数据。 |
| `thread.post` | `calendarId`, `operationId`, `eventId` | 发布文字、图片或不超过 4 MiB 的文件。 |

### 个人设置

| 命令 | 必填输入 | 用途 |
|---|---|---|
| `display.detail` | — | 读取本人月历显示设置 |
| `display.update` | `operationId`, `display` | 保存本人月历显示设置，system 表示使用查看设备的地区 |
| `memory.detail` | — | 仅成员本人读取偏好及版本，默认不启用。 |
| `memory.update` | `operationId`, `baseVersion`, `enabled`, `text` | 由本人设置助手偏好，关闭时删除文字，返回新版本。 |
| `notification.detail` | — | 查看当前账号的参与人过滤及每日摘要时间。 |
| `notification.save` | `operationId`, `participantsOnly`, `digestTime` | 设置当前账号的参与人过滤及每日摘要时间，空时间表示关闭。 |
| `profile.detail` | — | 获取本人昵称、登录名及已设置的头像 |
| `profile.update` | `operationId`, `revision` | 更新本人昵称或头像，返回最新资料摘要 |
| `session.detail` | — | 列出本人有效的登录设备，当前会话排在第一位。仅成员会话。 |
| `session.refresh` | — | 续期当前有效成员会话至 90 天后，同时刷新 Cookie。仅在前台使用时调用。 |
| `session.revoke` | `operationId`, `target` | 退出本人其他登录。target 为设备记录编号，或 * 退出除当前会话外的所有设备。仅成员会话。 |

### 实例后台

| 命令 | 必填输入 | 用途 |
|---|---|---|
| `instance.account` | `operationId`, `target`, `enabled` | 启用或停用实例账号 |
| `instance.accountCreate` | `operationId`, `name`, `password` | 创建成员账号与默认个人日历，并授予实例共用模型的成员权限 |
| `instance.accountPassword` | `operationId`, `target`, `password` | 重设成员密码并撤销会话、令牌与恢复码 |
| `instance.accountRename` | `operationId`, `target`, `name` | 按成员编号修改登录名 |
| `instance.backupCreate` | `operationId` | 在服务器数据目录创建并校验 SQLite 快照 |
| `instance.backupSchedule` | — | 查看实例每日备份计划、下次执行时间与上次结果 |
| `instance.backupScheduleSave` | `operationId`, `enabled`, `time`, `timeZone`, `retention` | 保存实例每日备份计划，保留份数只适用于自动备份 |
| `instance.backups` | — | 查询后台备份记录，按时间倒序分页 |
| `instance.calendarCreate` | `operationId`, `subject`, `subjectKind`, `name`, `color` | 为个人账号名或团组编号建日历 |
| `instance.calendarGrant` | `operationId`, `target`, `subject`, `subjectKind`, `role` | 管理单本日历的直接授权，个人使用账号名，团组使用编号 |
| `instance.calendarUpdate` | `operationId`, `target`, `name`, `color` | 修改日历名称和默认颜色 |
| `instance.cancelRecovery` | `operationId`, `target` | 撤销账号恢复码 |
| `instance.detail` | — | 读取实例设置和成员 |
| `instance.directory` | `section` | calendarOwners 按实际所有者返回账号、团组及各自的日历数；calendars 支持按 subjectKind 与 target 所有者编号筛选。每页最多 25 行。 |
| `instance.groupCreate` | `operationId`, `name`, `subject` | 建组并指定首位团组管理员的账号名 |
| `instance.groupMember` | `operationId`, `target`, `subject`, `role` | 添加、调整或移除团组成员，保留最后一位管理员 |
| `instance.groupRename` | `operationId`, `target`, `name` | 更改团组名称 |
| `instance.history` | — | 查询最近成功的管理变更，可用 before 序号向前翻页 |
| `instance.invite` | `operationId`, `token` | 签发七天内有效、仅可使用一次的实例注册码。客户端生成 32 字节随机码并进行十六进制编码。 |
| `instance.model` | `operationId`, `enabled`, `baseUrl`, `model` | 配置实例共用模型 |
| `instance.overview` | — | 读取实例计数、运行配置、存储指标和最近四条管理记录 |
| `instance.recovery` | `operationId`, `token`, `target` | 签发账号 30 分钟有效的一次性密码恢复码，更新时旧码失效 |
| `instance.registration` | `operationId`, `enabled` | 设置开放注册 |
| `instance.revokeToken` | `operationId`, `target` | 撤销指定接口令牌 |
| `instance.signout` | `operationId`, `target` | 撤销账号现有登录会话 |
| `instance.uninvite` | `operationId`, `target` | 撤销一份邀请 |
| `instance.unshare` | `operationId`, `target`, `revision` | 关闭列出的只读链接，若链接已更换则返回冲突 |
| `model.grant` | `operationId`, `subject`, `enabled` | 给指定账号启用或关闭共用模型 |
| `model.members` | — | 列出可调用实例模型的成员 |

## 安卓本机命令

这些命令在手机本地执行。通过已获授权的 ADB 可读目录，例如 `adb shell content call --uri content://org.timepin.app.device --method tools`；查本机设置传 `--method display.detail`。带参数使用 `--arg` 传一个 JSON 对象，结果在 Bundle 的 `json` 字段。正式版与 QA 版的 authority 分别以 `org.timepin.app` 和 `org.timepin.app.qa` 开头。NAS 机器人的 HTTP 令牌仅用于服务器数据。手机本地的读取权限、组件编号和账号作用域见[设备契约](../contract/v1/device.json)。

### 设备操作和必填参数

| 命令 | 必填输入 | 用途 |
|---|---|---|
| `memory.detail` | — | 本人查看偏好记忆，登录时读取服务器账号，未登录时读取本机。返回 enabled、text、version。不可交给模型调用。 |
| `memory.update` | `operationId`, `baseVersion`, `enabled`, `text` | 本人明确保存偏好记忆。关闭时传空文本并清除旧内容。成功返回 ok、version。不可交给模型调用。 |
| `updates.detail` | `versionCode` | 读取当前手机、已登录实例和账号是否跳过指定安卓构建的自动更新提示。返回 versionCode 和 skipped，离线可读。 |
| `updates.skip` | `versionCode` | 跳过当前账号在本机的指定新构建提示。versionCode 为高于已安装版本的整数构建号，重复操作返回相同结果。手动检查仍可安装。 |
| `drafts.list` | — | 分页读取当前手机、登录账号与实例的待处理草稿目录，含已撤权日历。每页最多 30 条，next 用作下一页的 after。离线可用。 |
| `drafts.detail` | `seq` | 按 seq 取回本人保存在手机的命令文本 input。使用返回的 nextOffset 原样续读并拼接。已撤权的日历只返回本机输入。 |
| `server.detail` | — | 读取本机选择的服务器与账号登录状态。 |
| `server.connect` | `url` | 匿名验证并保存手机选定的 TimePin 地址，可显式输入公网 HTTP。已登录时先比对同一实例的随机校验值，再切换传输地址，保留账号、本地日历和组件。 |
| `background.detail` | — | 读取安卓设备的背景。省略 widgetId 表示应用，返回 mode、color 和 hasPhoto，应用还返回 theme，组件还返回事件彩色背景开关 eventBackground。 |
| `background.update` | — | 设置安卓应用或指定组件外观。frost 为雾光，solid 为纯色，photo 重用照片，follow 跟随应用、system 跟随系统亮暗、glass 为透明玻璃。应用可单独更新 theme。指定 widgetId 时可独立设置 eventBackground，控制日程是否使用事件色作底色，默认开启。 |
| `background.photo` | `image` | 导入设备私有照片并设为背景。image 为长边不超过 1280 像素的图片 Base64。 |
| `display.detail` | — | 读取手机月历设置 |
| `display.update` | — | 修改指定的手机月历设置，holidayRegion 为 system、off 或国家地区代码 |
| `reminders.detail` | — | 读取本机通知设置和可选日历 |
| `reminders.update` | — | 修改本机日程提醒；muted 是关闭提醒的日历编号列表 |
| `system.list` | — | 发现安卓系统日历，需用户先授予读取权限 |
| `system.import` | `sourceId`, `from`, `until` | 复制指定系统日历的日程到本机，起始日期包含，截止日期不包含 |
| `calendar.delete` | `calendarId`, `operationId` | 将日历移入回收站，30 天内可恢复。服务器日历删除时会撤销共享授权、邀请和只读链接。 |
| `system.autoImport.detail` | — | 读取本机自动导入开关和系统读取权限 |
| `system.autoImport.update` | `enabled` | 设置本机自动导入系统日历的开关。系统读取权限由用户在手机上授予。 |
| `widgets.detail` | — | 列出本机已添加的月历、近期日程和日程卡片组件，以及各自视图和选中的日历 |
| `widgets.update` | `widgetId`, `calendarIds` | 设置组件日历和视图。月历接受 month/week，近期日程接受 agenda/day，日程卡片 focus 接受 shift 今日班次、hours 本月工时、countdown 倒计时、quick 快速添加。仅周或日可定位日期，选择今天恢复自动换日。 |
| `sync.detail` | `calendarId` | 读取一本本机日历的上次同步成功时间、失败原因和待提交数量。传 seq 查看单条草稿的冲突和 revision，省略时查看队首和整队版本。 |
| `sync.run` | `calendarId` | 立即同步指定日历及待提交队列 |
| `sync.resolve` | `calendarId`, `revision`, `choice`, `operationId` | 按 seq 和对应 revision 处理一条冲突。remote 仅放弃该草稿，local 重试该条改班。务必指定 seq，旧调用省略 seq 时 remote 会放弃整队，local 仅限唯一草稿。 |
| `calendar.update` | `calendarId`, `operationId`, `name`, `color` | 修改指定日历的名称与默认颜色。已连接日历由实例复核管理权限。 |
| `calendar.visibility` | `calendarId`, `operationId`, `enabled` | 设置指定日历在本机月视图和日程中的显示状态。 |
| `calendar.trash` | `scope` | 按来源查看 30 天内可恢复的日历，local 为本机，server 为当前登录账号。每页 20 条，more 为真时 offset 增加 20。 |
| `calendar.restore` | `scope`, `target`, `revision`, `operationId` | 用 calendar.trash 返回的 id 作为 target，并提供对应 revision，恢复日历和日程。共享授权、邀请和链接需重新设置。 |

运行 `python scripts/build_operation_index.py` 可从当前工作树重新生成本页。事件和导入命令的成功回执见[事件契约](../contract/v1/README.md)。其他 HTTP 请求的字段及回执见[服务契约](../contract/v1/web.md)和[OpenAPI](../contract/v1/openapi.json)。
