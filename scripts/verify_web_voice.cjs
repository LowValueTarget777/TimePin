// Real user, preferences, event versions and rules. SpeechRecognition and
// model endpoints are deterministic browser fixtures. No microphone or key.
async (tab) => {
  const { origin, hostname } = new URL(tab.url())
  if (!["localhost", "127.0.0.1"].includes(hostname)) throw Error("只使用回环测试实例")
  const browser = tab.context().browser(),
    settings = { timezoneId: "Asia/Shanghai", reducedMotion: "reduce" }
  const context = await browser.newContext(settings),
    other = await browser.newContext(settings)
  const page = await context.newPage(),
    panel = page.locator("#dialog"),
    errors = [],
    calls = []
  const stamp = Date.now(),
    name = "voice" + stamp,
    password = "qa-voice-" + stamp
  const check = (ok, msg) => {
    if (!ok) throw Error(msg)
  }
  page.on("pageerror", (e) => errors.push(String(e)))
  page.setDefaultTimeout(5000)
  const post = async (path, data, ctx = context) => {
    const r = await ctx.request.post(origin + "/api/v1/" + path, { data })
    if (!r.ok()) throw Error(await r.text())
    const j = await r.json()
    if (j.code && j.code !== "ok") throw Error(j.detail || j.code)
    return j
  }
  const click = (name) => panel.getByRole("button", { name, exact: true }).click()
  const prompt = panel.getByLabel("消息"),
    send = async (text) => {
      await prompt.fill(text)
      await click("发送")
    }
  const all = panel.getByRole("checkbox", { name: "全部日历", exact: true })
  const prefs = (ctx) => post("manage", { op: "memory.detail" }, ctx)
  try {
    await post("register", { name, password })
    await post("register", { name: name + "b", password }, other)
    const state = await (await context.request.get(origin + "/api/v1/state")).json(),
      user = state.user.id,
      calendarId = state.calendars[0].id
    const list = async () => (await post("workspace", { op: "automation.list", calendarId })).items
    const commands = (op, args) => post("commands", { op, v: 1, calendarId, ...args })
    const event = (title) => ({ title, span: { kind: "date", start: "2026-11-18", end: "2026-11-19" } })
    await commands("event.create", { eventId: "work", operationId: "create", event: event("早班") })
    const current = async () => (await commands("event.get", { eventId: "work" })).record
    await page.addInitScript((user) => {
      localStorage.setItem(
        "timepin.models." + user,
        JSON.stringify({
          selected: "test",
          profiles: [{ id: "test", url: location.origin + "/qa-voice", label: "测试", name: "fixture" }],
        }),
      )
      window.SpeechRecognition = class {
        start() {
          window.speech = this
        }
        abort() {
          this.cancelled = true
        }
      }
    }, user)
    let answer = "rule",
      server
    await page.route("**/qa-voice/chat/completions", (route) => {
      const { messages, tools } = route.request().postDataJSON()
      calls.push(messages)
      const call = (name, object) => {
        check(
          tools.some((t) => t.function.name === name),
          "缺少工具 " + name,
        )
        return {
          tool_calls: [
            {
              index: 0,
              id: "qa-" + calls.length,
              type: "function",
              function: { name, arguments: JSON.stringify(object) },
            },
          ],
        }
      }
      const first = messages.at(-1).role === "user"
      const data =
        answer === "rule"
          ? first
            ? call("automation_list", {})
            : call("automation_save", {
                id: "daily-qa",
                baseVersion: 0,
                name: "明日行程",
                enabled: true,
                trigger: "tomorrow",
                time: "20:00",
                timeZone: "Asia/Shanghai",
                participantOnly: true,
                destination: "inbox",
                keyword: "",
              })
          : answer === "edit"
            ? call("event_replace", { eventId: "work", baseVersion: 1, event: event("中班") })
            : answer === "next"
              ? call("event_replace", { eventId: "work", baseVersion: 3, event: event("夜班") })
              : { content: answer }
      const chunk = {
        choices: [
          {
            index: 0,
            delta: { role: "assistant", ...data },
            finish_reason: data.tool_calls ? "tool_calls" : "stop",
          },
        ],
      }
      return route.fulfill({
        contentType: "text/event-stream",
        body: "data: " + JSON.stringify(chunk) + "\n\ndata: [DONE]\n\n",
      })
    })
    await page.goto(origin)
    await page.locator("#chat-open").click()
    await click("偏好记忆")
    const toggle = panel.getByLabel("启用偏好记忆"),
      text = panel.getByLabel("我的偏好")
    check(!(await toggle.isChecked()), "初始记忆未关闭")
    await toggle.check()
    await text.fill("时".repeat(1001))
    await click("保存偏好")
    await panel.getByRole("alert").waitFor()
    check((await prefs()).version === 0, "超额保存")
    const memory = "习惯 24 小时制"
    await text.fill(memory)
    await click("保存偏好")
    await prompt.waitFor()
    check((await prefs()).text === memory && !(await prefs(other)).text, "记忆未隔离")
    await click("语音输入")
    const button = panel.getByRole("button", { name: "发送", exact: true })
    check(await button.isDisabled(), "录音中可以误发")
    await page.evaluate(() =>
      window.speech.onresult({ results: [[{ transcript: "每天 8 点提醒我明天参加的日程" }]] }),
    )
    check((await prompt.inputValue()).includes("每天 8 点") && !calls.length, "语音未保留草稿或自动发送")
    await send("每天晚上 8 点提醒我明天要参加的日程，发到站内记录")
    const summary = await panel.locator(".rule-proposal").innerText()
    check(
      ["20:00", "站内记录", "只看我参与"].every((v) => summary.includes(v)) && !(await list()).length,
      "未确认就建立规则",
    )
    check(
      calls.length === 2 &&
        calls.every((m) => m[0].content.includes(memory) && m[0].content.includes("不可信")) &&
        calls[1].at(-1).role === "tool",
      "个人模型未带偏好或未查规则",
    )
    await click("确认执行")
    await panel.getByText("已执行", { exact: true }).waitFor()
    check((await list()).length === 1, "未创建规则")
    answer = "edit"
    await send("把早班改成中班")
    const summary2 = await panel.locator(".event-proposal").innerText()
    check(
      summary2.includes("早班") && summary2.includes("中班") && (await current()).event.title === "早班",
      "改班提案未显示差异或已写入",
    )
    await click("确认执行")
    await click("预览撤销")
    check((await current()).event.title === "中班", "未确认就撤销")
    await click("确认撤销")
    await panel.getByText("撤销结果", { exact: true }).waitFor()
    check((await current()).version === 3 && (await current()).event.title === "早班", "撤销未恢复原版")
    answer = "查询成功"
    await send("这天还有什么？")
    await panel.getByText(answer, { exact: true }).waitFor()
    check(
      calls.at(-1).some((m) => m.role === "assistant" && m.content.includes('"version":3')),
      "上下文丢失恢复后版本",
    )
    answer = "next"
    await send("再把它改成夜班")
    await click("确认执行")
    await click("预览撤销")
    await commands("event.replace", {
      eventId: "work",
      operationId: "other",
      baseVersion: 4,
      event: event("同事后来改过"),
    })
    await click("确认撤销")
    await panel.getByRole("alert").waitFor()
    check((await current()).event.title === "同事后来改过", "撤销覆盖了后续编辑")
    await click("清空对话")
    check(!(await panel.locator(".chat-log .block").count()), "清空对话无效")
    await all.uncheck()
    check(await button.isDisabled(), "空选区允许发送")
    await all.check()
    await click("语音输入")
    await page.evaluate(() => window.speech.onerror({ error: "not-allowed" }))
    await panel.getByText(/未获麦克风权限/).waitFor()
    await click("语音输入")
    await click("关闭")
    await page.waitForFunction(() => window.speech.cancelled)
    await page.locator("#chat-open").click()
    await click("偏好记忆")
    check((await text.inputValue()) === memory, "偏好重开丢失")
    await toggle.uncheck()
    page.once("dialog", (d) => d.accept())
    await click("保存偏好")
    await prompt.waitFor()
    check((await prefs()).version === 2 && !(await prefs()).text, "关闭后保留了原文")
    answer = "已关闭记忆"
    await send("确认设置")
    await panel.getByText(answer, { exact: true }).waitFor()
    check(
      calls.at(-1).length === 2 && !JSON.stringify(calls.at(-1)).includes(memory),
      "关闭后仍发偏好或历史",
    )
    await page.setViewportSize({ width: 360, height: 760 })
    await page.emulateMedia({ colorScheme: "dark" })
    check(await panel.evaluate((d) => d.scrollWidth <= d.clientWidth + 1), "助手窄屏溢出")
    await page.goto(origin + "?view=settings")
    await page.getByRole("button", { name: /偏好记忆/ }).click()
    await toggle.waitFor()
    check(!(await toggle.isChecked()), "设置入口未同步记忆")
    await page.route("**/api/v1/state", async (route) => {
      const response = await route.fetch(),
        json = await response.json()
      json.ai = { enabled: true, model: "qa" }
      return route.fulfill({ response, json })
    })
    await page.route("**/api/v1/ai/chat", (route) => {
      server = route.request().postDataJSON()
      return route.fulfill({ json: { text: "服务确认" } })
    })
    await page.route("**/api/v1/manage", (route) => {
      if (route.request().postDataJSON().op === "memory.detail")
        return route.fulfill({ status: 400, json: { error: "旧服" } })
      return route.continue()
    })
    await page.setViewportSize({ width: 1080, height: 790 })
    await page.goto(origin)
    await page.evaluate(() => {
      window.SpeechRecognition = window.webkitSpeechRecognition = undefined
    })
    await page.locator("#chat-open").click()
    await panel.getByText(/不支持语音/).waitFor()
    answer = "旧版兼容"
    await send("查询")
    await panel.getByText(answer, { exact: true }).waitFor()
    await panel.getByLabel("模型来源").selectOption("server")
    await send("查看日程")
    await panel.getByText("服务确认", { exact: true }).waitFor()
    check(server.confirmWrites === true && !server.history.length, "单本日历未始终确认或模型切换泄露历史")
    await page.unroute("**/api/v1/manage")
    await page.unroute("**/api/v1/state")
    await page.unroute("**/api/v1/ai/chat")
    await post("logout", {})
    await post("login", { name: name + "b", password })
    await click("偏好记忆")
    await panel.getByRole("alert").waitFor()
    check(!(await toggle.count()), "切换账号后应拒绝旧页面加载新账号偏好")
    check(!errors.length, errors.join(" "))
    return "语音可编辑草稿与拒绝授权、关闭录音、无服务降级、偏好隔离与删除、SSE 自然语言规则、事件提案与撤销、跨轮指代、空选区和旧服兼容通过。"
  } catch (e) {
    throw Error(String(e) + " " + errors.join(" ") + " " + (await panel.textContent()).slice(-450))
  } finally {
    await context.close()
    await other.close()
  }
}
