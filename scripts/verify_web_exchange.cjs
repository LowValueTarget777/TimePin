// Run against a disposable, open-registration loopback instance only.
// ICS, export and subscriptions use real service requests. No external ICS
// provider is contacted. Assistant proposals use an intercepted SSE response.
async (tab) => {
  const { origin, hostname } = new URL(tab.url())
  if (!["127.0.0.1", "localhost"].includes(hostname)) throw Error("仅使用回环测试实例")
  const browser = tab.context().browser(),
    stamp = Date.now(),
    errors = []
  const context = await browser.newContext({
    timezoneId: "Asia/Shanghai",
    reducedMotion: "reduce",
    acceptDownloads: true,
  })
  const page = await context.newPage(),
    dialog = page.locator("#dialog")
  page.setDefaultTimeout(5000)
  page.on("pageerror", (e) => errors.push(String(e)))
  const check = (ok, msg) => {
    if (!ok) throw Error(msg)
  }
  const post = async (path, data) => {
    const r = await context.request.post(origin + "/api/v1/" + path, { data })
    if (!r.ok()) throw Error(await r.text())
    const j = await r.json()
    if (j.code && j.code !== "ok") throw Error(j.detail || j.code)
    return j
  }
  const click = (name) => dialog.getByRole("button", { name, exact: true }).click()
  const close = () => page.locator("#dialog-close").click()
  const open = async (name) => {
    await page.locator("#planner-tools").click()
    await dialog.getByRole("button", { name: /导入、导出与订阅/ }).click()
    await dialog.getByRole("button", { name: new RegExp(name) }).click()
  }
  const all = async (button, ext) => {
    const [d] = await Promise.all([page.waitForEvent("download"), click(button)])
    check(d.suggestedFilename().endsWith(ext), "下载名称")
    const chunks = []
    for await (const chunk of await d.createReadStream()) chunks.push(chunk)
    return Buffer.concat(chunks)
  }
  const fits = () => dialog.evaluate((d) => d.scrollWidth <= d.clientWidth + 1)
  await post("register", { name: "export" + stamp, password: "qa-calendar-" + stamp })
  const state = await (await context.request.get(origin + "/api/v1/state")).json(),
    calendarId = state.calendars[0].id
  const feeds = async () => (await post("workspace", { op: "subscription.list", calendarId })).items
  try {
    await post("manage", {
      op: "calendar.update",
      operationId: "rename",
      target: calendarId,
      name: "@汇总",
      color: "#147664",
    })
    await page.clock.install({ time: new Date("2026-11-17T08:00:00+08:00") })
    await page.goto(origin)
    const source = [
      "BEGIN:VCALENDAR",
      "VERSION:2.0",
      "BEGIN:VEVENT",
      "UID:shift001",
      "DTSTART;VALUE=DATE:20261117",
      "DTEND;VALUE=DATE:20261118",
      "SUMMARY:培训",
      "RRULE:FREQ=DAILY;UNTIL=20261119",
      "EXDATE;VALUE=DATE:20261118",
      "END:VEVENT",
      "BEGIN:VEVENT",
      "UID:shift002",
      "DTSTART:20261117T220000",
      "DTEND:20261118T060000",
      "SUMMARY:跨夜",
      "END:VEVENT",
      "END:VCALENDAR",
      "",
    ].join("\r\n")
    const choose = async (text) => {
      await dialog
        .getByLabel("选择 ICS 文件")
        .setInputFiles({ name: "event.ics", mimeType: "text/calendar", buffer: Buffer.from(text) })
      await click("预览 ICS 导入")
    }
    await open("ICS 日历文件")
    await choose("broken")
    await dialog.getByRole("alert").waitFor()
    await choose(source.replace("DTEND;VALUE=DATE:20261118\r\n", ""))
    await dialog.getByText("新增 2", { exact: true }).waitFor()
    await dialog.getByLabel("无时区日程使用").selectOption("UTC")
    check((await dialog.getByRole("button", { name: "确认导入" }).count()) === 0, "时区变化未失效")
    await dialog.getByLabel("无时区日程使用").selectOption("Asia/Shanghai")
    await click("预览 ICS 导入")
    await click("确认导入")
    await dialog.waitFor({ state: "hidden" })
    const exported = async () => (await all("导出整本 ICS", ".ics")).toString()
    await open("ICS 日历文件")
    const output = await exported()
    check(
      output.includes("UID:") &&
        output.includes("RRULE:FREQ=DAILY") &&
        output.includes("EXDATE") &&
        output.includes("DTSTART;TZID=Asia/Shanghai:20261117T220000"),
      "ICS 例外或时区缺失",
    )
    await choose(source)
    await dialog.getByText("跳过 2", { exact: true }).waitFor()
    await choose(source.replace("培训", "修改培训"))
    await dialog.getByText(/更新 1/).waitFor()
    await click("查看原日程")
    await dialog.getByText(/原日程 · 培训/).waitFor()
    await click("确认导入")
    await dialog.waitFor({ state: "hidden" })
    await open("ICS 日历文件")
    check((await exported()).includes("SUMMARY:修改培训"), "按 UID 更新失败")
    await click("查看批次与撤销")
    await dialog.locator(".batch-choice").first().click()
    await click("确认撤销此批次")
    await dialog.getByText("撤销结果").waitFor()
    await close()
    await open("ICS 日历文件")
    check((await exported()).includes("SUMMARY:培训"), "撤销未恢复")
    await close()
    const add = (id, title, date = "17") =>
      post("commands", {
        v: 1,
        op: "event.create",
        calendarId,
        eventId: id,
        operationId: "event-" + id,
        event: {
          title,
          span: { kind: "date", start: "2026-11-" + date, end: "2026-11-" + (Number(date) + 1) },
        },
      })
    await add("e1", '=1+2,"引号"')
    await add("e2", "＋23")
    await add("e3", "-42")
    await add("e4", "普通")
    await open("导出月历")
    await click("预览月历")
    await dialog.getByText(/7 条日程/).waitFor()
    const csv = await all("下载 CSV", ".csv")
    check(csv.slice(0, 3).toString("hex") === "efbbbf", "CSV BOM")
    const table = csv.toString()
    check(
      table.split("\r\n").length === 9 &&
        ["'@汇总", '\'=1+2,""引号""', "'＋23", "'-42", "2026-11-17 22:00:00"].every((x) =>
          table.includes(x),
        ),
      "CSV 公式防护、范围或字段转义",
    )
    const png = await all("保存 PNG", ".png")
    check(
      png.slice(1, 4).toString() === "PNG" && png.readUInt32BE(16) >= 2000 && png.length > 15000,
      "PNG 数据",
    )
    await page.evaluate(() => {
      window.print = () => {
        window.printRequested = true
      }
    })
    await click("打印 / 另存 PDF")
    check(await page.evaluate(() => window.printRequested), "未调用系统打印")
    await page.emulateMedia({ media: "print" })
    check(
      (await page.locator("#workspace").isHidden()) &&
        (await dialog.locator("canvas").isVisible()) &&
        (await dialog.locator("form").isHidden()),
      "打印包含应用控件",
    )
    const pdf = await page.pdf({ preferCSSPageSize: true })
    const pages = pdf.toString("latin1").match(/\/Type\s*\/Page\b/g) || []
    check(
      pdf.length > 12000 && pages.length === 1,
      "未得到一页月历 PDF " +
        pdf.length +
        " " +
        pages.length +
        " " +
        JSON.stringify(pdf.toString("latin1").match(/MediaBox[^\]]+/g)),
    )
    await page.emulateMedia({ media: "screen", colorScheme: "dark" })
    await page.setViewportSize({ width: 360, height: 790 })
    check(await fits(), "窄屏月历预览溢出")
    await dialog.getByLabel("导出月份").fill("2026-12")
    check(!(await dialog.locator("canvas").count()), "月份变化未废弃旧预览")
    await click("预览月历")
    await dialog.getByText(/0 条日程/).waitFor()
    await close()
    await page.goto(origin + "?view=settings")
    await page.getByRole("button", { name: /导入、导出与订阅/ }).click()
    await dialog.getByRole("button", { name: /连接 CalDAV/ }).click()
    check(
      (await dialog.getByLabel("服务器地址").inputValue()) === origin + "/dav/" && (await fits()),
      "CalDAV 地址或布局",
    )
    await click("创建或撤销接口令牌")
    await dialog.getByText("创建令牌").waitFor()
    await close()
    await page.setViewportSize({ width: 1100, height: 800 })
    await page.goto(origin)
    await open("订阅外部日历")
    const addFeed = async (url) => {
      await dialog.getByLabel("订阅名称").fill("示例订阅")
      await dialog.getByLabel("公开 ICS 地址").fill(url)
      await click("添加订阅")
    }
    await addFeed("http://feed.invalid/ical")
    await dialog.getByRole("alert").waitFor()
    await addFeed("https://127.0.0.1/ical")
    await dialog.getByText("不允许访问非公网地址").waitFor()
    await addFeed("https://feed.invalid/test.ics?private=qa")
    await dialog.getByText("示例订阅", { exact: true }).waitFor()
    const feed = (await feeds())[0]
    check(
      !JSON.stringify(feed).includes("private") && !(await dialog.getByText(/private/).count()),
      "订阅地址回显",
    )
    await click("安排刷新")
    await dialog.getByText("示例订阅", { exact: true }).waitFor()
    check((await feeds())[0].version > feed.version, "刷新未安排")
    page.once("dialog", (d) => d.accept())
    await click("取消订阅")
    await dialog.getByText(/暂未为这本日历添加订阅/).waitFor()
    check(!(await feeds()).length, "取消订阅失败")
    await addFeed("https://feed.invalid/second.ics")
    await dialog.getByText("示例订阅", { exact: true }).waitFor()
    const saved = (await feeds())[0]
    await close()
    await page.evaluate(
      (id) =>
        localStorage.setItem(
          "timepin.models." + id,
          JSON.stringify({
            selected: "test",
            profiles: [{ id: "test", name: "qa", label: "测试", url: location.origin + "/mock-feeds" }],
          }),
        ),
      state.user.id,
    )
    await page.route("**/mock-feeds/chat/completions", (route) => {
      const request = { calendarId, id: saved.id, baseVersion: saved.version }
      const event = {
        choices: [
          {
            index: 0,
            delta: {
              role: "assistant",
              tool_calls: [
                {
                  index: 0,
                  type: "function",
                  id: "feed",
                  function: { name: "subscription_delete", arguments: JSON.stringify(request) },
                },
              ],
            },
            finish_reason: "tool_calls",
          },
        ],
      }
      return route.fulfill({
        contentType: "text/event-stream",
        body: "data: " + JSON.stringify(event) + "\n\ndata: [DONE]\n\n",
      })
    })
    await page.locator("#chat-open").click()
    await dialog.getByLabel("消息").fill("取消示例订阅")
    await click("发送")
    const proposal = await dialog.locator(".subscription-proposal").innerText()
    check(
      ["示例订阅", "feed.invalid", "保留已导入的日程"].every((s) => proposal.includes(s)) &&
        (await feeds()).length === 1,
      "订阅确认不完整",
    )
    await click("确认执行")
    await dialog.getByText("已执行", { exact: true }).waitFor()
    check(!(await feeds()).length, "AI 取消订阅失败")
    check(!errors.length, errors.join(" "))
    return "ICS 验证、例外时区、重复与更新撤销、CSV 防护、PNG 下载、Chrome 一页 PDF、360px 深色、CalDAV 指引、订阅与模拟模型确认均通过。"
  } catch (e) {
    throw Error(String(e) + " " + errors.join(" ") + " " + (await dialog.textContent()).slice(-350))
  } finally {
    await context.close()
  }
}
