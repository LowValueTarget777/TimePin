# timepinctl 命令行教程

`timepinctl` 输出 JSON，适合在终端查班，也适合在定时任务或 CI 中调用。下面先在 Windows PowerShell 完成一次建日程和修改，再用同一工具导入班表。Linux、macOS 和容器用法在第 5 节。[HTTP 教程](./http-api-guide.md) · [按用途查全部命令与参数](./operation-index.md)

## 1. 构建和连接

从项目根目录运行。使用项目发布工具链时按仓库的[构建说明](../README.md)安装 Go。容器镜像自带 `/timepinctl`。

```powershell
go build -o timepinctl.exe ./cmd/timepinctl
$ctl = (Resolve-Path ./timepinctl.exe).Path
$env:TIMEPIN_URL = 'http://127.0.0.1:8080'
& $ctl instance
$catalog = & $ctl tools | ConvertFrom-Json
$catalog | Where-Object name -eq 'event_replace' | ConvertTo-Json -Depth 20
```

`instance` 请求服务器，能核对版本。`tools` 和 `openapi` 在本机读取内嵌的命令和路由契约。`-url` 可单次覆盖服务器地址。所有选项写在命令名前，例如 `timepinctl -url http://127.0.0.1:8080 -f query.json event.query`。

## 2. 为脚本选择身份

- **机器人或只操作指定日历的脚本**在机器人自己的 Web 账号生成接口令牌，注入 `TIMEPIN_TOKEN`。有效期 90 天，可单独撤销。只查询选只读，机器人写自己的班表选投稿。特意选择「所有日历」会覆盖该成员以后获得的日历。
- **管理本人的资料、日历和团组**用成员会话。先清除当前终端的 `TIMEPIN_TOKEN`，再执行 `login`。CLI 将会话写到系统用户配置目录；可以用 `TIMEPIN_SESSION_FILE` 指定所在目录已存在的私有文件。文件绑定服务器地址。
- **运维**在允许访问后台的网络上使用 `admin.login`，会话文件为成员会话路径加 `.console`。后台和成员可以分别退出。`TIMEPIN_TOKEN` 优先于会话，进行后台操作前应清除它。

PowerShell 7 可通过 `$env:TIMEPIN_TOKEN = Read-Host 'TimePin 令牌' -MaskInput` 输入令牌。下面这个函数兼容 Windows PowerShell 5.1 和 PowerShell 7。它通过 UTF-8 文件传递中文，从 stdout 读取 JSON，遇到非零退出码停止。临时 JSON 会在调用后移除。

```powershell
function Invoke-TimePin([string]$Operation, [hashtable]$Data = @{}) {
    $file = [IO.Path]::GetTempFileName()
    try {
        $json = ConvertTo-Json -InputObject $Data -Depth 40 -Compress
        [IO.File]::WriteAllText($file, $json, [Text.UTF8Encoding]::new($false))
        $output = & $ctl -f $file $Operation
        if ($LASTEXITCODE -ne 0) { throw "TimePin $Operation ($LASTEXITCODE) $output" }
        $output | ConvertFrom-Json
    } finally {
        [IO.File]::Delete($file)
    }
}
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$state = Invoke-TimePin state
$state.calendars | Format-Table id,name,role
$cal = Read-Host '要练习的日历 id'
```

若需要成员登录，在运行上例最后三行之前执行下面几行。`Get-Credential` 在本机提示输入，避免密码出现在命令历史。专用会话也方便切换实例和账号。

```powershell
Remove-Item Env:TIMEPIN_TOKEN -ErrorAction SilentlyContinue
$env:TIMEPIN_SESSION_FILE = Join-Path ([Environment]::GetFolderPath('LocalApplicationData')) 'timepin-tutorial.session'
$credential = Get-Credential -Message '输入 TimePin 成员账号和密码'
Invoke-TimePin login @{name=$credential.UserName; password=$credential.GetNetworkCredential().Password} | Out-Null
```

## 3. 查班、加班、改班

下面各段共用上面的 `$cal`。`event.query` 用当地日期定义范围，`event.get` 返回完整记录。`eventId` 标识事件一生；`operationId` 标识一次写入。准备要重试的命令时，把完整参数和操作号一起保存。

```powershell
$window = @{start='2026-11-01'; end='2026-12-01'; zone='Asia/Shanghai'}
(Invoke-TimePin event.query @{calendarId=$cal; window=$window}).occurrences
$eventId = 'shift-' + [guid]::NewGuid().ToString('N')
$add = @{
    calendarId=$cal; eventId=$eventId; operationId=[guid]::NewGuid().ToString('N')
    event=@{title='早班'; span=@{kind='date'; start='2026-11-19'; end='2026-11-20'}}
}
$created = Invoke-TimePin event.create $add
$record = (Invoke-TimePin event.get @{calendarId=$cal; eventId=$eventId}).record
$record.event.title = '改为晚班'
$edit = @{
    calendarId=$cal; eventId=$eventId; event=$record.event
    baseVersion=$record.version; operationId=[guid]::NewGuid().ToString('N')
}
$edited = Invoke-TimePin event.replace $edit
$edited.record | Select-Object id,version
```

删除这次练习事件使用 `Invoke-TimePin event.delete @{calendarId=$cal; eventId=$eventId; baseVersion=$edited.record.version; operationId=[guid]::NewGuid().ToString('N')}`。并发修改时先读返回的 `current`，保留用户原稿，经核对后用新版本生成新操作。传原 `$edit` 重试已成功的修改会得到原回执。

## 4. 导入班表并撤销

使用两个对象，第一份是识别结果，第二份是确认提交时保存的正文。下例选择一行全天班次；多行可向 `rows` 添加同样形状的对象。确认前会展示班次标题、逐行结果和基准版本。

```powershell
$import = @{
    calendarId=$cal; operationId=[guid]::NewGuid().ToString('N')
    batch=@{source='astrbot-roster'; rows=@(
        @{externalId='slot-101'; event=@{title='12:00–21:00'; span=@{
            kind='date'; start='2026-11-19'; end='2026-11-20'
        }}}
    )}
}
$preview = Invoke-TimePin import.preview $import
foreach ($row in $preview.rows) {
    $line = $import.batch.rows[$row.index]
    Write-Host $line.event.span.start $line.event.title $row.outcome
    if ($row.outcome -notin @('created','updated','unchanged')) { throw "请先处理行 $($row.index)" }
    $line.baseVersion = $row.baseVersion
}
if ((Read-Host '确认导入？输入 YES') -eq 'YES') {
    $commitFile = Join-Path (Get-Location) ("commit-" + $import.operationId + ".json")
    [IO.File]::WriteAllText($commitFile, ($import | ConvertTo-Json -Depth 40), [Text.UTF8Encoding]::new($false))
    $raw = & $ctl -f $commitFile import.commit
    if ($LASTEXITCODE -ne 0) { throw "提交失败 $raw" }
    $receipt = $raw | ConvertFrom-Json
    $receipt.rows | Group-Object outcome | Select-Object Name,Count
    $receipt.batchId
}
```

遇到超时，用同一个 `$commitFile` 执行 `& $ctl -f $commitFile import.commit`。下一次修订重新生成操作号，沿用原 `source` 和 `externalId`。每次写入都检查 `rows`，即使 CLI 退出码为 0，部分行仍可能因并发或权限保留原状。

```powershell
Invoke-TimePin batches @{calendarId=$cal}
$undo = @{calendarId=$cal; batchId=$receipt.batchId}
(Invoke-TimePin import.undoPreview $undo).undo | Format-Table eventId,outcome
if ((Read-Host '撤销这一批？输入 YES') -eq 'YES') {
    $undo.operationId = [guid]::NewGuid().ToString('N')
    (Invoke-TimePin import.undo $undo).undo | Format-Table eventId,outcome
}
```

## 5. Linux、定时任务和其他入口

```sh
go build -o ./timepinctl ./cmd/timepinctl
export TIMEPIN_URL='http://127.0.0.1:8080'
# 由任务运行环境提供 TIMEPIN_TOKEN
./timepinctl state
./timepinctl -f query.json event.query
cat query.json | ./timepinctl -f - event.query
```

`query.json` 内容如下。把 `calendarId` 换成实际编号。命名命令会补入 `v:1` 和 `op`。向原始路由 `commands` 发送相同查询时，要自行填写这两个字段。对 `manage`、`admin.manage` 同样要明确 `op`。已知 CLI 命令名可以在索引中查，MCP 工具名将点号替换成下划线，例如 `event_query`。

```json
{"calendarId":"替换成实际编号","window":{"start":"2026-11-01","end":"2026-12-01","zone":"Asia/Shanghai"}}
```

| 任务 | 命令 | 需要的参数或结果 |
|---|---|---|
| 建个人日历 | `calendar.create` | 成员会话，传 `name,color,operationId`，返回 `id`；建组日历再传 `team` |
| 分享给同事 | `calendar.invite` → `invite.accept` | 管理者传 `target,role,operationId`；另一成员传收到的 `token` 和自己生成的 `operationId` |
| 查看登录设备 | `session.detail` | 成员会话。查看 `devices` 中的 `name`、`current` 和时间 |
| 退出其他登录 | `session.revoke` | 传 `target` 为其他登录的 `id` 或 `*`，并提供唯一 `operationId` |
| 续期当前登录 | `session.refresh` | 成员会话。收到新期限后沿用原会话 |
| 查询成员资料与版本 | `profile.detail` | 本人的成员会话，读取 `revision` 后可用 `profile.update` |
| 建本地副本 | `sync.pull` | `calendarId`；后续附 `cursor`，一页数据与游标一同持久化 |
| 查运维目录 | `instance.overview`、`instance.directory` | 后台会话，后者传 `{"section":"calendarOwners","offset":0}` |
| 分发 APK | `admin.releasePublish`、`android.latest`、`android.download` | 后台上传 `{"file":"TimePin.apk"}` 可沿用包内说明，也可传入 `notes` 多行字符串。成员查询传 `package`，在 `release.notes` 读取实际发布的说明。下载传 `package,code,file`，目标为新文件 |
| 给模型提供工具 | `mcp`、`mcp-admin` | 标准输入输出上的 JSON-RPC。日历机器人启动 `mcp`。[AstrBot 设置](./astrbot.md) |

## 6. 脚本如何判定成功

| 退出码 | 输出 | 脚本动作 |
|---|---|---|
| 0 | stdout 返回 JSON | 单项操作读取结果字段；批次逐项处理 `rows` 或 `undo` |
| 1 | stderr 的 `error`，部分参数错误还会打印用法 | 检查 JSON 格式、操作名、参数位置、文件路径和网络 |
| 3 | stdout 保留服务器返回的 JSON | 分辨权限拒绝、版本冲突等错误，按业务处理 |

用只读令牌在隔离测试日历尝试 `event.create` 可检验退出码 3；传 `[]` 作为输入会触发退出码 1。在 Bash 管道里启用 `set -o pipefail`，PowerShell 在调用后立即读 `$LASTEXITCODE`。换服务器时须使用对应会话文件，容器里 `127.0.0.1` 指容器自身。`logout` 撤销当前成员会话，`admin.logout` 退出后台，令牌通过个人设置或 `token.revoke` 撤销。

## 7. 主机上的 timepin 服务命令

`timepinctl` 使用 HTTP。部署者还可以在数据库所在主机运行 `timepin`，从源码构建用 `go build -o timepin ./cmd/timepin`（Windows 的文件名用 `timepin.exe`）。

| 场景 | 示例 | 结果 |
|---|---|---|
| 启动隔离实例 | `./timepin -db ./demo/timepin.db -listen 127.0.0.1:8080` | 监听本机 HTTP，数据库和账号存于指定文件；`curl -fsS http://127.0.0.1:8080/healthz` 返回 `ok` |
| 初始化或轮换后台登录 | 在 Bash 中运行 `read -rsp '后台新密码: ' pw; echo; printf '%s' "$pw" \| ./timepin -db ./demo/timepin.db -set-admin operator; unset pw` | 从 stdin 读取新密码，设置该实例的独立后台凭据并退出 |
| 备份接替原实例 | 在恢复出来的数据库上运行 `./timepin -db ./restored/timepin.db -reset-sync` | 轮换同步密钥并退出，客户端下次连接须重建游标。仅在恢复流程执行，完整顺序见[备份、升级与恢复](../README.md) |
