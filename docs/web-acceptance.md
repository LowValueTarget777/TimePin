# Web 浏览器验收

从仓库根目录运行 [verify_web.py](../scripts/verify_web.py)。脚本把当前工作区构建成独立的 Go 服务，在临时目录新建 SQLite 数据库和 Chrome 会话，仅监听 `127.0.0.1` 的临时端口。它从子进程环境移除 `TIMEPIN_*` 配置，只为测试服务开启注册。用例会创建账号、共享日历、修改和删除测试日程。无需提供现有服务器地址、账号或模型密钥。

## 安装与运行

准备 Go（版本见 [go.mod](../go.mod)）、Python 3、Node.js 和本机 Chrome。验收使用 `@playwright/cli` 0.1.26。工具可装在独立目录，保留给后续复测。以下命令在 PowerShell 中运行。

```powershell
$tools = Join-Path ([System.IO.Path]::GetTempPath()) "timepin-web-tools"
npm install --prefix "$tools" --no-save --no-package-lock @playwright/cli@0.1.26
$cli = Join-Path $tools "node_modules/.bin/playwright-cli.cmd"
python scripts/verify_web.py --playwright-cli "$cli"
```

Linux 或 macOS 使用同一 Python 脚本，将 CLI 路径换成 `node_modules/.bin/playwright-cli`。如果 `playwright-cli` 已在 PATH，可省略路径。脚本只调用已安装的工具。离线复测需事先缓存 Go 依赖，安装 Chrome 和 CLI。

```sh
python3 scripts/verify_web.py
python3 scripts/verify_web.py --case verify_web_planner --case verify_web_voice
```

支持重复传入 `--case`，参数为不含扩展名的脚本名。默认按文件名顺序运行 `scripts/verify_*.cjs`，全程共用该轮的空库实例。每个用例使用独立账号或拦截的测试会话。示例头像来自 [桌面组件示例图](./android-month-widget.png)。

## 如何判断结果

正常完成时，1.0.3 的全量运行打印 `Passed 15 browser suites.` 并返回零。遇到失败会显示具体脚本和错误，随后关闭该轮浏览器会话、停止测试实例并清理临时目录。先单独复跑失败用例，修复后重新跑全量。CLI 返回非零、输出 `### Error` 或缺少 `### Result` 均算失败。

| 脚本名 | 重点检查 |
|---|---|
| `verify_assistant_actions` | 批次翻页、逐条确认、并发保护、撤销、账号操作和空选区 |
| `verify_event_order` | 跨日与跨日历事件在月历、详情和列表中的顺序 |
| `verify_recovery` | 历史版本、回收站、最后一本日历的恢复与标识 |
| `verify_web_agenda` | 宽窄屏从异月进入日程、月末无事件、跨日延续、手动翻月、回到今天及刷新保留阅读位置 |
| `verify_web_appearance` | 浅深色、透明玻璃、调色与取消、图片背景、按账号隔离 |
| `verify_web_collaboration` | 共同空闲隐私、日期投票、原子换班、已读、参与人和提及 |
| `verify_web_exchange` | ICS 时区与例外、按 UID 修订、撤销、CSV 公式防护、PNG 与单页 PDF、订阅管理、CalDAV 入口 |
| `verify_web_planner` | 提醒、历史复制、附件、日程拖放、重复例外、标签与关键词搜索，包括长词、大小写和空结果 |
| `verify_web_profile` | 头像上传、昵称保存、刷新后持久化和恢复文字头像 |
| `verify_web_range` | 拖选实时天数、反向、同日、跨周跨月、夏令时、触控取消、Shift 与 Esc、事件点击及原生拖放 |
| `verify_web_roster` | 模板、循环排班、工时、实际提醒、同图去重与修订保护 |
| `verify_web_rules` | 参与与关键词过滤、权限变化、日志翻页、规则提案与接收位置 |
| `verify_web_sessions` | 两个独立浏览器会话、续期与 Cookie 时限、退出确认与取消、单台和全部其他设备退出、窄屏列表 |
| `verify_web_settings` | 多宽度、主题、减少动画、回车菜单、流式中止重试、邀请间距与删除交互 |
| `verify_web_voice` | 可编辑语音草稿、拒绝授权、记忆隔离和清除、模型工具确认、版本冲突与撤销 |

浏览器测试直接使用本机 Chrome。模型、语音识别和部分账号场景按用例模拟。ICS 订阅使用测试域名，Webhook 使用测试接收位置。PDF 通过 Chrome 打印引擎生成并检查页数。需要另外验证的项目包括真实语音识别效果、外部模型、实际订阅内容、Webhook 接收服务、系统 CalDAV 客户端和物理打印机。安卓与 NAS 验收分别记录。

## 离线图示检查

禁用网络，在浏览器中分别打开 [应用关系图](../TimePin-应用关系图.svg) 和 [技术架构图](../TimePin-技术架构图.svg)。在 1200 × 735 视口检查六行连线、箭头方向、中文字体和页脚。可在 SVG 页面的浏览器控制台运行以下检查。两张图各有 33 段文字、6 条连线，预期 `overflow` 和 `overlap` 均为空。字体替换可能改变边距，仍应目视核对中文和标记。

```js
await document.fonts.ready
const labels = [...document.querySelectorAll("text")]
const boxes = [...document.querySelectorAll("rect")].map(node => node.getBBox())
const lines = [...document.querySelectorAll("path[marker-end]")].map(node => node.getBBox())
const overflow = labels.filter(node => {
  const b = node.getBBox()
  const panel = boxes.slice(1).find(r => b.x >= r.x && b.x <= r.x + r.width &&
    b.y >= r.y && b.y <= r.y + r.height) || boxes[0]
  return b.x < panel.x || b.y < panel.y || b.x + b.width > panel.x + panel.width ||
    b.y + b.height > panel.y + panel.height
})
const overlap = labels.filter(node => {
  const b = node.getBBox()
  return lines.some(r => r.x < b.x + b.width && r.x + r.width > b.x &&
    r.y < b.y + b.height + 3 && r.y > b.y - 3)
})
console.log(labels.length, lines.length, overflow, overlap)
```
