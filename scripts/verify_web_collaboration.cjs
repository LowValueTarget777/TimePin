// Real calendar sessions on a local open-registration instance. The assistant
// transport is intercepted only for the final calendar-scope check.
async (tab) => {
  const { origin, hostname } = new URL(tab.url())
  if (!["127.0.0.1", "localhost"].includes(hostname)) throw Error("仅使用回环测试实例")
  const browser = tab.context().browser(),
    stamp = Date.now(),
    contexts = [],
    errors = []
  const today = "2026-11-17",
    tomorrow = "2026-11-18"
  const check = (ok, m) => {
    if (!ok) throw Error(m)
  }
  async function person(prefix) {
    const context = await browser.newContext({ timezoneId: "Asia/Shanghai", reducedMotion: "reduce" })
    contexts.push(context)
    const page = await context.newPage(),
      name = prefix + stamp
    page.setDefaultTimeout(5000)
    page.on("pageerror", (e) => errors.push(String(e)))
    const post = async (path, data) => {
      const res = await context.request.post(origin + "/api/v1/" + path, { data })
      if (!res.ok()) throw Error(await res.text())
      const j = await res.json()
      if (j.code && j.code !== "ok") throw Error(j.detail || j.code)
      return j
    }
    await post("register", { name, password: "qa-collab-" + stamp })
    const state = await (await context.request.get(origin + "/api/v1/state")).json()
    await page.clock.install({ time: new Date(today + "T08:00:00+08:00") })
    const dialog = page.locator("#dialog")
    const click = (name) => dialog.getByRole("button", { name, exact: true }).click()
    const close = () => page.locator("#dialog-close").click()
    const tool = async (title) => {
      await page.locator("#planner-tools").click()
      await dialog.getByRole("button", { name: new RegExp(title) }).click()
    }
    const enter = async (calendar) => {
      await tool("成员协作")
      await dialog.getByLabel("协作日历").selectOption(calendar)
      await dialog.getByText(/当前日历 · 2 位成员/).waitFor()
    }
    return {
      context,
      page,
      post,
      name,
      id: state.user.id,
      book: state.calendars[0].id,
      dialog,
      click,
      close,
      tool,
      enter,
    }
  }
  let a, b
  try {
    a = await person("a")
    b = await person("b")
    const calendarId = a.book
    await a.post("manage", {
      op: "calendar.grant",
      operationId: "give",
      target: calendarId,
      role: "editor",
      subjectKind: "user",
      subject: b.name,
    })
    await a.post("manage", {
      op: "calendar.update",
      operationId: "rename",
      target: calendarId,
      name: "共同班表",
      color: "#28715C",
    })
    const make = async (owner, book, eventId, event) =>
      owner.post("commands", {
        v: 1,
        op: "event.create",
        calendarId: book,
        eventId,
        event,
        operationId: "add-" + eventId,
      })
    const shift = (title, d, end, who) => ({
      title,
      span: { kind: "date", start: d, end },
      shift: { kind: "work", start: "09:00", end: "17:00", zone: "Asia/Shanghai", breakMinutes: 0 },
      participants: [who],
    })
    await make(a, calendarId, "left", shift("一号工作班", today, tomorrow, a.id))
    await make(a, calendarId, "right", shift("二号工作班", tomorrow, "2026-11-19", b.id))
    await make(b, b.book, "secret", {
      title: "私有安排",
      span: {
        kind: "timed",
        start: today + "T20:00:00+08:00",
        end: today + "T21:30:00+08:00",
        zone: "Asia/Shanghai",
      },
    })
    const event = async (id) =>
      (await a.post("commands", { v: 1, op: "event.get", calendarId, eventId: id })).record
    await Promise.all([a.page.goto(origin), b.page.goto(origin)])
    for (const p of [a, b]) {
      await p.enter(calendarId)
      const field = p.dialog.getByRole("group", { name: "我的忙闲来源" })
      await field.getByLabel(p === a ? "共同班表" : "个人日历").check()
      await p.click("保存忙闲共享")
      await p.dialog.getByText(/已共享忙闲/).waitFor()
    }
    await a.click("刷新")
    await a.dialog.getByRole("group", { name: "一起查询的成员" }).getByLabel(b.name).waitFor()
    await a.click("查找共同空闲")
    await a.dialog.getByText("17:00 – 20:00", { exact: true }).waitFor()
    check(!(await a.dialog.innerText()).includes("私有安排"), "暴露私有日程标题")
    await a.click("日期投票")
    await a.dialog.getByText("新建日期投票").click()
    await a.dialog.getByLabel("投票主题").fill("聚会日期")
    await a.click(today)
    await a.click(tomorrow)
    await a.click("发起投票")
    await a.dialog.getByText("聚会日期", { exact: true }).waitFor()
    await b.click("日期投票")
    await b.dialog.getByRole("group", { name: "可参加的日期" }).getByLabel(new RegExp(today)).check()
    await b.click("提交投票")
    await b.dialog.getByText(/1 票/).waitFor()
    await b.click("撤票")
    await b.dialog.getByText(/1 票/).waitFor({ state: "hidden" })
    await b.dialog.getByRole("group", { name: "可参加的日期" }).getByLabel(new RegExp(tomorrow)).check()
    await b.click("提交投票")
    await b.dialog.getByText(/1 票/).waitFor()
    await a.click("刷新")
    await a.dialog.getByText(/1 票/).waitFor()
    a.page.once("dialog", (d) => d.accept())
    await a.click("结束投票")
    await a.dialog.getByText(/已结束/).waitFor()
    await b.click("换班")
    await a.click("换班")
    async function request() {
      await a.dialog.getByText("新建换班申请").click()
      await a.dialog.getByLabel("换班对象").selectOption(b.id)
      await a.dialog
        .getByLabel("对方的工作班")
        .locator("option")
        .filter({ hasText: "二号工作班" })
        .waitFor({ state: "attached" })
      await a.dialog
        .getByLabel("我的工作班")
        .locator("option")
        .filter({ hasText: "一号工作班" })
        .waitFor({ state: "attached" })
      a.page.once("dialog", (d) => d.accept())
      await a.click("发送换班申请")
      await a.dialog.getByText("待确认", { exact: true }).waitFor()
      await b.click("刷新")
      await b.dialog.getByText("待确认", { exact: true }).waitFor()
    }
    await request()
    check((await event("left")).event.participants[0] === a.id, "申请时提前交换")
    const old = await event("left")
    await a.post("commands", {
      v: 1,
      op: "event.replace",
      calendarId,
      eventId: "left",
      event: { ...old.event, notes: "变更版本" },
      operationId: "edit",
      baseVersion: old.version,
    })
    b.page.once("dialog", (d) => d.accept())
    await b.click("同意换班")
    await b.dialog.getByRole("alert").waitFor()
    check(
      (await event("left")).event.participants[0] === a.id &&
        (await event("right")).event.participants[0] === b.id,
      "过期申请部分交换",
    )
    await a.click("取消申请")
    await a.dialog.getByText("已取消", { exact: true }).waitFor()
    await request()
    b.page.once("dialog", (d) => d.accept())
    await b.click("同意换班")
    await b.dialog.getByText("已换班", { exact: true }).waitFor()
    check(
      (await event("left")).event.participants[0] === b.id &&
        (await event("right")).event.participants[0] === a.id,
      "换班后参与人",
    )
    await a.close()
    await a.page.reload()
    await a.page.locator("#day-events .event-line").filter({ hasText: "一号工作班" }).click()
    await a.click("已读确认")
    await a.click("我已阅读此版本")
    await a.dialog.getByText("已读 · 1", { exact: true }).waitFor()
    await a.click("返回日程")
    await a.click("点选参与人")
    await a.dialog.getByRole("checkbox", { name: a.name }).check()
    await a.click("保存修改")
    await a.dialog.waitFor({ state: "hidden" })
    check((await event("left")).event.participants.length === 2, "点选成员未保存")
    await a.page.locator("#day-events .event-line").filter({ hasText: "一号工作班" }).click()
    await a.click("已读确认")
    await a.dialog.getByText("已读 · 0", { exact: true }).waitFor()
    await a.click("返回日程")
    await a.click("讨论与附件")
    await a.click("提及成员")
    await a.click(b.name)
    check((await a.dialog.getByLabel("留言").inputValue()).includes("@" + b.name), "提及成员失败")
    await a.close()
    await a.tool("搜索日程")
    await a.click("按成员筛选")
    await a.click(b.name)
    await a.click("搜索")
    await a.dialog.locator(".planner-entry").filter({ hasText: "一号工作班" }).waitFor()
    await a.close()
    await b.close()
    await b.page.evaluate(
      (id) =>
        localStorage.setItem(
          "timepin.models." + id,
          JSON.stringify({
            selected: "collab",
            profiles: [
              { id: "collab", name: "fixture", label: "协作测试", url: location.origin + "/mock-collab" },
            ],
          }),
        ),
      b.id,
    )
    let directory,
      proposalTarget = b.book
    await b.page.route("**/mock-collab/chat/completions", async (route) => {
      const req = route.request().postDataJSON(),
        last = req.messages.at(-1)
      const querying = last.role !== "tool"
      if (!querying) directory = JSON.parse(last.content)
      const fn = querying ? "collab_members" : "availability_share"
      const params = querying ? { calendarId } : { calendarId, calendarIds: [proposalTarget], baseVersion: directory.version }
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
                  id: fn,
                  function: { name: fn, arguments: JSON.stringify(params) },
                },
              ],
            },
            finish_reason: "tool_calls",
          },
        ],
      }
      await route.fulfill({
        contentType: "text/event-stream",
        body: "data: " + JSON.stringify(event) + "\n\ndata: [DONE]\n\n",
      })
    })
    await b.page.locator("#chat-open").click()
    await b.dialog.locator(".scope-books").getByLabel("个人日历").uncheck()
    await b.dialog.getByLabel("消息").fill("仅在当前范围共享忙闲")
    await b.click("发送")
    await b.dialog.getByText(/忙闲来源超出所选日历范围/).waitFor()
    check(
      !directory.calendarIds.length && !JSON.stringify(directory).includes(b.book),
      "选区外来源泄露给个人模型",
    )
    check(!(await b.dialog.getByText("确认执行").isVisible()), "越界规则仍可确认")
    proposalTarget = calendarId
    await b.dialog.getByLabel("消息").fill("设置当前日历为来源")
    await b.click("发送")
    await b.dialog.getByText(/请重新选择全部忙闲来源日历再修改/).waitFor()
    check(!(await b.dialog.getByText("确认执行").isVisible()), "越界移除仍可确认")
    await b.dialog.locator(".scope-books").getByLabel("个人日历").check()
    await b.dialog.getByLabel("消息").fill("将忙闲来源切换到共同班表")
    await b.click("发送")
    await b.dialog.getByText("忙闲来源 · 共同班表", { exact: true }).waitFor()
    check(await b.dialog.getByText("确认执行").isVisible(), "合法忙闲提案未显示确认")
    await b.close()
    await b.enter(calendarId)
    await b.page.setViewportSize({ width: 360, height: 820 })
    await b.page.emulateMedia({ colorScheme: "dark" })
    await b.click("共同空闲")
    await b.dialog.getByText(/已共享忙闲/).waitFor()
    check(await b.dialog.evaluate((n) => n.scrollWidth <= n.clientWidth + 1), "窄屏超宽")
    await b.dialog.getByText(/已共享忙闲/).click()
    await b.click("停止共享")
    await b.dialog.getByText("设置我的忙闲共享").waitFor()
    check(!errors.length, errors.join(", "))
    return "双账号忙闲隐私、投票及撤票、过期申请原子拒绝、换班成功、按版本已读、参与人选择、提及、成员筛选、个人模型来源选区与中文确认、360px 深色通过"
  } catch (err) {
    throw Error(
      String(err) +
        " " +
        errors.join(", ") +
        " " +
        (a ? await a.dialog.innerText() : "").slice(-320) +
        " " +
        (b ? await b.dialog.innerText() : "").slice(-320),
    )
  } finally {
    for (const c of contexts) await c.close()
  }
}
