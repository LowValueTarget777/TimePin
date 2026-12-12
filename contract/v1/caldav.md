# 通过 CalDAV 同步 TimePin

适用于 0.21.0 起的服务器。CalDAV 客户端可以读写已有日历内的日程。日历的新建、分享和令牌管理仍在 TimePin 完成。需要一次性迁移、整本文件或订阅时，使用 [工作区接口](./openapi.json) 的 `ics.preview`、`ics.export` 和 `subscription.*`。

## 连接客户端

1. 在 Web 个人设置的「接口与令牌」中为设备单独创建一个令牌。建议先选一本测试日历，角色选只读。需要新建或编辑时，可改用相应授权的单独令牌。
2. 添加 CalDAV 账号，服务器地址填 `https://calendar.example.org/dav/`，域名换成自己的实例。用户名固定为 `timepin`，密码栏粘贴日历接口令牌。脚本也能使用 `Authorization: Bearer <接口令牌>`。普通账号密码、浏览器登录 Cookie 和后台身份均不适用。
3. 选择要同步的日历并拉取一次，核对名称和日程。更换设备时撤销旧令牌。令牌有效期 90 天，过期后需重新创建。令牌若选「所有日历」，也会包含以后新建和加入的日历。每次请求取令牌角色与当前账号实际角色中权限较低的一项。投稿者只能修改自己创建的日程。
4. 反向代理分别转发 `/.well-known/caldav` 和 `/dav/`，保留原请求方法、`Authorization`、`Depth`、`If-Match`、`If-None-Match` 和响应的 `ETag`。外部访问使用 HTTPS。请勿在 URL、日志、脚本和截图中放真实令牌。

### 排查连接

在终端运行下列命令，curl 会交互式询问接口令牌。示例 Bash 命令只读，不会改变数据。PowerShell 中可将 curl 换为 curl.exe。

```sh
base=https://calendar.example.org
curl -i -X OPTIONS "$base/dav/"
curl -i -u timepin -X PROPFIND -H 'Depth: 1' "$base/dav/calendars/"
```

预期分别返回 `204` 和 `207 Multi-Status`。第二个响应里每本日历有自己的 `href`，形如 `/dav/calendars/<编号>/`。XML 中某个可选属性的 `404` 只表示该属性不支持。请求整体返回 `401` 时检查令牌与反向代理，`403` 时检查目标日历授权，`405` 时检查代理是否放行对应方法以及地址是否指向正确资源。

## 协议范围

服务遵循 [CalDAV 发现流程](https://www.rfc-editor.org/rfc/rfc6764.html#section-5)，`/.well-known/caldav` 使用 308 跳转到 `/dav/`。对根目录取 `DAV:current-user-principal` 得到 `/dav/principals/timepin/`，再取 `CALDAV:calendar-home-set` 得到 `/dav/calendars/`。令牌代表的用户身份决定返回数据，目录中的 `timepin` 是固定路径。协议独立于 JSON OpenAPI，复用相同的授权、事务、事件版本和同步日志。

| 请求 | 行为 |
|---|---|
| OPTIONS | 查看支持的方法与 `calendar-access`。发现跳转和 OPTIONS 无需令牌，其他操作都需要。 |
| PROPFIND | 支持 [Depth 0 和 1](https://www.rfc-editor.org/rfc/rfc4918.html#section-9.1)，省略按 0。获取目录、日历名、颜色、权限、`getctag` 或资源 `getetag`。 |
| REPORT calendar-query | 针对单本日历查询 VEVENT。可提供 UTC 格式 `time-range`，起始含、结束不含，允许仅给一个边界。返回命中的整个系列，保留重复规则和例外，全天日程和浮动时间采用 UTC。 |
| REPORT calendar-multiget | 按同一集合内的资源 href 读取多项。缺失的资源分别返回 404。可请求 `DAV:getetag` 和 `CALDAV:calendar-data`。 |
| GET / HEAD | 单个 `.ics` 的内容和强 ETag。提供匹配的 `If-None-Match` 时返回 304。 |
| PUT | 新建必须带 `If-None-Match: *`，成功 201。修改必须带当前 `If-Match: "<ETag>"`，成功 204。同一资源只可放一个 UID 的系列，UID 不可修改。 |
| DELETE | 必须带当前 `If-Match`，成功 204。日程进入 TimePin 回收站，原名称和 UID 保留，恢复请用 TimePin。 |

### 条件写入和断网重试

1. 用唯一的文件名（如 UUID 加 `.ics`）和唯一的 UID 新建。文件名和 UID 可以不同。`imp-` 开头的文件名留给导入。原生日程默认文件名为 `<事件编号>.ics`，UID 为 `<事件编号>@timepin`。这种 UID 必须使用对应的原生文件名。写入请求使用 `Content-Type: text/calendar; charset=utf-8`。
2. 写入后的文件可能经过标准化。按 [RFC 4791 第 5.3.4 节](https://www.rfc-editor.org/rfc/rfc4791.html#section-5.3.4)，若字节变化，PUT 不返回强 ETag。重新 GET 并保存服务器给出的含引号标签，修改或删除时原样放进 `If-Match`。
3. 缺少条件返回 428，条件不满足返回 412，UID 冲突返回 409。断网丢失回执后可以重试同一条件。遇到 412，先重新 GET 比对内容，避免用新的标签直接覆盖其他人的改动。删除重试后 GET 为 404 时，资源已不存在。
4. 只改标题等标准字段时，客户端即便去掉 `X-TIMEPIN-*`，也保留参与人、标签、清单、置顶和提醒。单日全天转成定时或多日时按日历规则清除原班次。对多端协作信息的编辑请使用 TimePin。

### 示例查询

```xml
<c:calendar-query xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
  <d:prop><d:getetag/><c:calendar-data/></d:prop>
  <c:filter>
    <c:comp-filter name="VCALENDAR">
      <c:comp-filter name="VEVENT">
        <c:time-range start="20261201T000000Z" end="20270101T000000Z"/>
      </c:comp-filter>
    </c:comp-filter>
  </c:filter>
</c:calendar-query>
```

保存为 `range.xml`，将下方的 `CALENDAR_ID` 替换成发现到的日历编号。

```sh
curl -i -u timepin -X REPORT -H 'Depth: 1' -H 'Content-Type: application/xml' \
  --data-binary @range.xml "$base/dav/calendars/CALENDAR_ID/"
```

单次请求正文上限 1 MiB，单个日历列表或查询最多 5000 项，响应过大时以 507 提示缩小范围。超出范围请分时段查询或按 href 分批读取。当前实现聚焦 VEVENT，客户端需支持上述条件写入。未提供 VTODO、邀请投递、服务端展开、任意属性过滤、在线改权限、创建集合或 sync-collection。客户端可通过日历 `getctag` 和资源 `getetag` 判断变化。

## 回归验收

仓库根目录运行 `go test -count=1 -run TestCalDAV ./internal/server`。用例通过回环 HTTP 覆盖发现、跨夜和取消例外、条件新增与更新、重复请求、跨端冲突、元数据保留、删除与撤销令牌。另可使用 Python `caldav` 客户端的 `principal().calendars()`、`events()` 和 `search()` 对照结果。写入时给 `DAVClient.put` 和 `DAVClient.delete` 显式传递条件头。
