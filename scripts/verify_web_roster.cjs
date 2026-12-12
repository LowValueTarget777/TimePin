// playwright-cli run-code on a disposable loopback instance with open registration.
async (tab) => {
  const { origin, hostname } = new URL(tab.url());
  if (!["127.0.0.1", "localhost"].includes(hostname)) throw Error("仅使用回环测试实例");
  const context = await tab
    .context()
    .browser()
    .newContext({ timezoneId: "Asia/Shanghai", reducedMotion: "reduce" });
  const page = await context.newPage(),
    dialog = page.locator("#dialog");
  page.setDefaultTimeout(4500);
  const check = (v, why) => {
    if (!v) throw Error(why);
  };
  const post = async (path, data) => {
    const r = await context.request.post(origin + "/api/v1/" + path, { data });
    if (!r.ok()) throw Error(await r.text());
    const value = await r.json();
    if (value.code && value.code !== "ok") throw Error(value.detail || value.code);
    return value;
  };
  const click = (name) => dialog.getByRole("button", { name, exact: true }).click();
  const open = async (name = "班表与工时") => {
    await page.locator("#workspace").waitFor();
    if (!(await page.locator("#planner-tools").isVisible()))
      await page.locator("#mobile-tools").click();
    await page.locator("#planner-tools").click();
    await dialog.getByRole("button", { name: new RegExp(name) }).click();
  };
  const close = () => page.locator("#dialog-close").click();
  const commit = async () => {
    await click("确认导入");
    await dialog.waitFor({ state: "hidden" });
    await page.locator("#calendar-body .cell").first().waitFor();
  };
  const errors = [];
  page.on("pageerror", (err) => errors.push(String(err)));
  page.on("response", (res) => {
    if (res.status() >= 400) errors.push(res.url() + " " + res.status());
  });
  try {
    const now = Date.now();
    await post("register", { name: "shift-" + now, password: "test-local-" + now });
    const state = await (await context.request.get(origin + "/api/v1/state")).json();
    const calendarId = state.calendars[0].id;
    const query = async () =>
      (
        await post("commands", {
          v: 1,
          op: "event.query",
          calendarId,
          window: { start: "2026-11-01", end: "2026-12-01", zone: "Asia/Shanghai" },
        })
      ).occurrences;
    await page.clock.install({ time: new Date("2026-11-17T21:00:00+08:00") });
    await page.goto(origin);
    await open();
    await click("新建模板");
    await dialog.getByLabel("模板名称").fill("夜班");
    await dialog.getByLabel("上班时间").fill("22:00");
    await dialog.getByLabel("下班时间").fill("06:00");
    await dialog.getByLabel("休息分钟").fill("30");
    await click("保存模板");
    await click("夜班");
    await click("模板");
    await click("新建模板");
    await dialog.getByLabel("模板名称").fill("休息");
    await dialog.getByLabel("班次类型").selectOption("rest");
    await click("保存模板");
    await click("休息");
    await dialog.getByText("循环排班", { exact: true }).click();
    await click("＋ 夜班");
    await click("＋ 休息");
    await dialog.getByLabel("结束日期（含）").fill("2026-11-19");
    await click("填入待排日期");
    await click("2026-11-20");
    await click("预览排班");
    await dialog.getByText("新增 4", { exact: true }).waitFor();
    check((await query()).length === 0, "预览产生写入");
    await commit();
    const saved = await query();
    check(
      saved.length === 4 && saved.filter((e) => e.shift.kind === "rest").length === 2,
      "休息班或跨夜班丢失",
    );
    const first = saved.find((e) => e.span.start === "2026-11-17");
    check(first.reminderMinutes[0] === 30 && first.shift.zone === "Asia/Shanghai", "模板提醒与时区");
    await page.evaluate(
      (id) => localStorage.setItem("timepin.notifications." + id, "page"),
      state.user.id,
    );
    await page.clock.setSystemTime(new Date("2026-11-17T21:29:58+08:00"));
    const scheduled = page.waitForResponse(
      (r) =>
        r.url().endsWith("/commands") && r.request().postDataJSON()?.window?.end === "2026-12-17",
    );
    await page.reload();
    await scheduled;
    await page.clock.runFor(3300);
    check(
      await page.evaluate(
        (id) => localStorage.getItem("timepin.reminders.seen." + id)?.includes("1794922200000"),
        state.user.id,
      ),
      "未按 22 点上班提前半小时触发",
    );
    await open();
    await click("统计");
    await dialog.getByLabel("每日标准工时").fill("400");
    await click("统计工时");
    await dialog.getByText("15 小时", { exact: true }).waitFor();
    await dialog.getByText("1 小时 40 分", { exact: true }).waitFor();
    await dialog.getByText("2 班", { exact: true }).waitFor();
    await click("模板");
    page.once("dialog", (d) => d.accept());
    await dialog.getByRole("button", { name: "删除模板" }).first().click();
    await dialog.getByRole("button", { name: "删除模板" }).nth(1).waitFor({ state: "detached" });
    check((await query()).length === 4, "删除模板修改了历史排班");
    await close();

    const png = Buffer.from(
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+r6S8AAAAASUVORK5CYII=",
      "base64",
    );
    const entry = (title, d) => ({
      title,
      span: { kind: "date", start: "2026-11-" + d, end: "2026-11-" + (d + 1) },
    });
    let candidates = [entry("排班外的普通日程", 25)];
    await page.route("**/api/v1/ai/scan", (r) => r.fulfill({ json: { events: candidates } }));
    const previews = [];
    page.on("request", (r) => {
      if (r.url().endsWith("/commands") && r.postDataJSON().op === "import.preview")
        previews.push(r.postDataJSON().batch);
    });
    const scan = async (revising) => {
      await open("从图片创建日程");
      if (revising) await dialog.getByLabel("导入方式").selectOption("roster");
      await dialog
        .getByLabel("图片（")
        .setInputFiles({ name: "roster.png", mimeType: "image/png", buffer: png });
      await click("开始识别");
      await click("预览选中的日程");
      await dialog.locator(".roster-review strong").first().waitFor();
    };
    await scan(false);
    await commit();
    await scan(false);
    await dialog.getByText("跳过 1", { exact: true }).waitFor();
    check(
      previews[0].source === previews[1].source && /^scan-[0-9a-f]{64}$/.test(previews[0].source),
      "同图来源键不稳定",
    );
    check(previews[0].rows[0].externalId === "2026-11-25-1", "跨端来源编号");
    check(!(await dialog.getByText("确认导入").isVisible()), "重复图无变更不应写入");
    await close();
    await page.locator("#day-events .event-line").filter({hasText:"夜班"}).click();
    await dialog.getByLabel("日程标题").fill("手动调整");
    await dialog.getByLabel("上班时间").fill("21:45");
    await click("保存修改");
    await dialog.waitFor({state:"hidden"});
    check((await query()).find(e => e.eventId === first.eventId).shift.start === "21:45", "日程编辑器未保存班次");
    candidates = [entry("年假", 17), entry("9:30~18:30", 18), entry("休息", 20)];
    await scan(true);
    await dialog
      .getByText(/已被修改/)
      .first()
      .waitFor();
    await dialog.getByRole("button", { name: "查看原日程" }).first().click();
    await dialog.getByText(/原日程 · 手动调整/).waitFor();
    await commit();
    const after = await query();
    check(after.length === 5 && after.some((x) => x.title === "手动调整"), "手改被覆盖或有重复创建");
    check(after.find((x) => x.span.start === "2026-11-18").shift.start === "09:30", "班表修订时段");
    check(after.find((x) => x.span.start === "2026-11-19").title === "夜班", "漏识别删除了旧班次");

    await page.emulateMedia({ colorScheme: "dark" });
    await page.setViewportSize({ width: 375, height: 820 });
    await open();
    await dialog.locator(".roster-grid").waitFor();
    await dialog.getByText("循环排班", { exact: true }).click();
    check(await dialog.evaluate((n) => n.scrollWidth <= n.clientWidth + 1), "窄屏排班溢出");
    await click("模板");
    await click("编辑模板");
    check(await dialog.evaluate((n) => n.scrollWidth <= n.clientWidth + 1), "窄屏模板溢出");
    await dialog.getByLabel("模板名称").fill("新版夜班");
    await click("保存模板");
    await dialog.getByText("新版夜班", { exact: true }).first().waitFor();
    check(
      await page.evaluate(async () => {
        const { scanSource } = await import("/scan-source.js");
        const blob = new Blob(["abc"]);
        return (await scanSource(blob, null)) === (await scanSource(blob));
      }),
      "局域网 HTTP 来源键",
    );
    check(!errors.length, errors.join(", "));
    return "跨夜班次与休息模板、点选与循环排班、提前提醒到点、工时统计、同图去重和修订保护、窄屏深色布局通过。图片识别为模拟候选。";
  } catch (err) {
    throw Error(String(err) + " " + errors.join(", ") + " " + (await dialog.innerText()).slice(-550));
  } finally {
    await context.close();
  }
}
