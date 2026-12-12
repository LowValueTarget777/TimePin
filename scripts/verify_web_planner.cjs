// Run through playwright-cli run-code on an isolated, open-registration instance.
async (tab) => {
  const { origin, hostname } = new URL(tab.url());
  if (!["127.0.0.1", "localhost"].includes(hostname))
    throw Error("需要隔离的本机服务");
  const context = await tab.context().browser().newContext({
    timezoneId: "Asia/Shanghai",
    reducedMotion: "reduce",
    acceptDownloads: true,
  });
  const page = await context.newPage();
  const assert = (yes, msg) => {
    if (!yes) throw Error(msg);
  };
  const post = async (path, data) => {
    const res = await context.request.post(origin + "/api/v1/" + path, {
      data,
    });
    if (!res.ok()) throw Error(path + " " + (await res.text()));
    const json = await res.json();
    if (json.code && json.code !== "ok") throw Error(json.detail || json.code);
    return json;
  };
  const dialog = page.locator("#dialog"),
    close = () => page.locator("#dialog-close").click();
  const tool = async (name) => {
    await page.locator("#planner-tools").click();
    await dialog.getByRole("button", { name: new RegExp(name) }).click();
  };
  try {
    const stamp = Date.now();
    await post("register", {
      name: "planner-" + stamp,
      password: "planner-qa-" + stamp,
    });
    const state = await (
        await context.request.get(origin + "/api/v1/state")
      ).json(),
      cal = state.calendars[0].id;
    const d = "2026-11-17";
    await page.clock.install({ time: new Date(d + "T08:59:55+08:00") });
    const create = (id, title, span, extra = {}) =>
      post("commands", {
        v: 1,
        op: "event.create",
        calendarId: cal,
        eventId: id,
        operationId: "create-" + id,
        event: { title, span, ...extra },
      });
    const date = { kind: "date", start: d, end: "2026-11-18" };
    await create("shift", "早班", date);
    await create(
      "other",
      "晨会",
      {
        kind: "timed",
        start: d + "T09:00:00+08:00",
        end: d + "T10:00:00+08:00",
        zone: "Asia/Shanghai",
      },
      { participants: [state.user.id] },
    );
    await page.goto(origin);
    await page.locator(".chip").first().waitFor();
    await tool("日历标签");
    await dialog.getByRole("button", { name: "新建标签" }).click();
    await dialog.getByLabel("标签名称").fill("工作");
    await dialog.getByRole("button", { name: "保存标签" }).click();
    await dialog.getByText("工作", { exact: true }).waitFor();
    await close();
    await page.locator(".chip").filter({ hasText: "早班" }).click();
    await dialog.getByText("标签、提醒与更多详情").click();
    await dialog
      .getByLabel("标签", { exact: true })
      .selectOption({ label: "工作" });
    await dialog.getByLabel("地点").fill("会议室");
    await dialog.getByLabel("网址").fill("https://example.org/agenda");
    await dialog.getByLabel("备注").fill("带门禁卡");
    await dialog.getByLabel("置顶日程").check();
    await dialog.getByLabel("显示倒数").check();
    await dialog.getByLabel("事件提醒").selectOption("custom");
    await dialog.getByLabel("提前分钟数").fill("0, 30");
    await dialog.getByRole("button", { name: "添加清单项" }).click();
    await dialog.getByLabel("清单项目").fill("交接钥匙");
    await dialog.getByLabel("已完成").check();
    await dialog.getByRole("button", { name: "保存修改" }).click();
    await dialog.waitFor({ state: "hidden" });
    const get = () =>
      post("commands", {
        op: "event.get",
        v: 1,
        calendarId: cal,
        eventId: "shift",
      });
    const { record } = await get();
    assert(
      record.event.labelId &&
        record.event.color.toLowerCase() === "#338077" &&
        record.event.detailsVersion === 1 &&
        record.event.notes === "带门禁卡" &&
        record.event.checklist[0].done &&
        record.event.reminderMinutes.join(",") === "0,30",
      "扩展日程保存",
    );
    await page.locator(".pinned-chip").first().click();
    await dialog.getByRole("button", { name: "参加此日程" }).click();
    await dialog.getByRole("button", { name: "退出此日程" }).waitFor();
    await dialog.getByText(/时间重叠：.*晨会/).waitFor();
    assert(
      (await page.locator(".month-grid .conflict-chip").count()) === 2,
      "已参加的日程显示撞期标记",
    );
    await dialog.getByRole("button", { name: "讨论与附件" }).click();
    await dialog.getByLabel("留言").fill("到岗");
    await dialog.getByLabel("照片或文件").setInputFiles({
      name: "班表.txt",
      mimeType: "text/plain",
      buffer: Buffer.from("shift"),
    });
    await dialog.getByRole("button", { name: "发表" }).click();
    const [file] = await Promise.all([
      page.waitForEvent("download"),
      dialog.getByRole("button", { name: "下载 班表.txt" }).click(),
    ]);
    assert(file.suggestedFilename() === "班表.txt", "附件下载");
    const reader = await tab
      .context()
      .browser()
      .newContext({ timezoneId: "Asia/Shanghai" });
    try {
      const name = "reader-" + stamp;
      await reader.request.post(origin + "/api/v1/register", {
        data: { name, password: "reader-qa-" + stamp },
      });
      await post("manage", {
        op: "calendar.grant",
        target: cal,
        role: "reader",
        subjectKind: "user",
        subject: name,
        operationId: "reader-grant",
      });
      const second = await reader.newPage();
      await second.clock.install({ time: new Date(d + "T09:00:00+08:00") });
      await second.goto(origin);
      await second.locator("#planner-tools").click();
      await second.getByRole("button", { name: /搜索日程/ }).click();
      await second
        .locator("dialog .planner-entry")
        .filter({ hasText: "早班" })
        .click();
      await second.getByRole("heading", { name: "日程详情" }).waitFor();
      assert(
        (await second.getByRole("button", { name: "保存修改" }).count()) === 0,
        "只读成员详情",
      );
      await second.getByRole("button", { name: "讨论与附件" }).click();
      await second.getByRole("button", { name: "下载 班表.txt" }).waitFor();
      assert(
        (await second.getByRole("button", { name: "删除这条讨论" }).count()) ===
          0,
        "读者不能删除他人讨论",
      );
      await second.getByLabel("留言").fill("收到");
      await second.getByRole("button", { name: "发表" }).click();
      await second.getByRole("button", { name: "删除这条讨论" }).waitFor();
      second.once("dialog", (d) => d.accept());
      await second.getByRole("button", { name: "删除这条讨论" }).click();
      await second
        .getByText("收到", { exact: true })
        .waitFor({ state: "hidden" });
      await post("manage", {
        op: "calendar.grant",
        target: cal,
        role: "remove",
        subjectKind: "user",
        subject: name,
        operationId: "reader-revoke",
      });
      await second.getByRole("button", { name: "下载 班表.txt" }).click();
      await second.getByRole("alert").waitFor();
    } finally {
      await reader.close();
    }
    await dialog.getByRole("button", { name: "返回日程" }).click();
    await dialog.getByRole("button", { name: "复制到多个日期" }).click();
    for (const day of ["2026-11-19", "2026-11-22"])
      await dialog.getByRole("button", { name: day, exact: true }).click();
    await dialog.getByRole("button", { name: "确认复制" }).click();
    await dialog.waitFor({ state: "hidden" });
    assert(
      (await page.locator(".pinned-chip").count()) === 3,
      "两个不连续日期复制",
    );
    await tool("搜索日程");
    await dialog.getByLabel("标题或关键词").fill("会议室");
    await dialog
      .getByLabel("标签", { exact: true })
      .selectOption({ label: "工作 · " + state.calendars[0].name });
    await dialog.getByRole("button", { name: "搜索", exact: true }).click();
    await dialog.locator(".planner-entry").first().waitFor();
    assert(
      (await dialog.locator(".planner-entry").count()) === 3,
      "关键词和标签搜索",
    );
    // Long terms use the trigram index. The visible results still need an
    // exact substring, and the label filter must survive each new search.
    for (const [text, count] of [
      ["EXAMPLE.ORG/AGENDA", 3],
      ["带门禁卡", 3],
      ["带门禁卡片", 0],
      ["早班", 3],
    ]) {
      await dialog.getByLabel("标题或关键词").fill(text);
      const query = page.waitForResponse((response) => {
        const req = response.request();
        return response.url().endsWith("/workspace") &&
          req.method() === "POST" && req.postDataJSON().op === "event.search" &&
          req.postDataJSON().text === text;
      });
      await dialog.getByRole("button", { name: "搜索", exact: true }).click();
      assert((await query).ok(), "搜索失败 " + text);
      if (count) await dialog.locator(".planner-entry").first().waitFor();
      else await dialog.getByText("没有符合条件的日程").waitFor();
      assert((await dialog.locator(".planner-entry").count()) === count, "索引匹配 " + text);
    }
    await close();
    await tool("最新动态");
    await dialog.locator(".planner-entry").first().waitFor();
    assert((await dialog.locator(".planner-entry").count()) >= 3, "成员活动");
    await close();
    await tool("共享备忘");
    await dialog.getByRole("button", { name: "新建备忘" }).click();
    await dialog.getByLabel("标题", { exact: true }).fill("采购文具");
    await dialog.getByRole("button", { name: "保存备忘" }).click();
    await dialog.getByRole("button", { name: "采购文具" }).click();
    await dialog.getByRole("button", { name: "安排到这一天" }).click();
    await dialog.getByText("尚无待安排的备忘").waitFor();
    await close();
    const cell = (day) =>
      page
        .locator(".cell")
        .filter({ has: page.getByRole("button", { name: day, exact: true }) });
    await cell("2026-11-19").locator(".chip").dragTo(cell("2026-11-24"));
    await dialog.getByRole("button", { name: "移动日程" }).click();
    await dialog.waitFor({ state: "hidden" });
    await cell("2026-11-24").locator(".chip").waitFor();
    await cell("2026-11-25").locator(".day-number").click({ button: "right" });
    await dialog.getByRole("button", { name: /采购文具/ }).click();
    await dialog.waitFor({ state: "hidden" });
    await cell("2026-11-25").getByText("采购文具").waitFor();
    await page.locator("#day-view").click();
    await page
      .locator(".hour-column .time-block")
      .filter({ hasText: "晨会" })
      .first()
      .waitFor();
    await page.locator("#three-view").click();
    await page.waitForFunction(
      () => document.querySelectorAll(".hour-column").length === 3,
    );
    await page.setViewportSize({ width: 375, height: 800 });
    await page.emulateMedia({ colorScheme: "dark" });
    await page.locator("#week-view").click();
    await page.waitForFunction(
      () => document.querySelectorAll(".hour-column").length === 7,
    );
    assert(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
      "窄屏溢出",
    );
    await tool("分享空闲日期");
    await dialog.getByRole("button", { name: d, exact: true }).click();
    const [free] = await Promise.all([
      page.waitForEvent("download"),
      dialog.getByRole("button", { name: "保存为图片" }).click(),
    ]);
    assert(free.suggestedFilename().endsWith(".png"), "空闲图导出");
    await close();
    await page.route("**/api/v1/ai/scan", (r) =>
      r.fulfill({
        json: {
          events: [
            { title: "候选一", span: date },
            { title: "候选二", span: date },
          ],
        },
      }),
    );
    await tool("从图片创建日程");
    await dialog.getByLabel("图片（").setInputFiles({
      name: "sample.png",
      mimeType: "image/png",
      buffer: Buffer.from(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+r6S8AAAAASUVORK5CYII=",
        "base64",
      ),
    });
    await dialog.getByRole("button", { name: "开始识别" }).click();
    await dialog
      .locator(".scan-draft")
      .first()
      .getByLabel("标题")
      .fill("识别后修改");
    await dialog.locator(".scan-draft").last().getByLabel("导入此项").uncheck();
    await dialog.getByRole("button", { name: "预览选中的日程" }).click();
    await dialog.getByText("已预览 1 条").waitFor();
    await dialog.getByRole("button", { name: "确认导入" }).click();
    await dialog.waitFor({ state: "hidden" });
    assert(
      (
        await post("workspace", {
          op: "event.search",
          calendarId: cal,
          text: "识别后修改",
        })
      ).items.length === 1,
      "识别确认导入",
    );
    await page.evaluate(
      (id) =>
        localStorage.setItem(
          "timepin.models." + id,
          JSON.stringify({
            selected: "vision",
            profiles: [
              {
                id: "vision",
                url: location.origin + "/mock-vision",
                name: "test-vision",
                label: "个人识图测试",
              },
            ],
          }),
        ),
      state.user.id,
    );
    let personalRequests = 0;
    await page.route("**/mock-vision/chat/completions", async (route) => {
      const data = route.request().postDataJSON();
      assert(
        data.messages[1].content[1].image_url.url.startsWith(
          "data:image/png;base64,",
        ),
        "个人模型收到所选图片",
      );
      personalRequests++;
      const events = Array.from({ length: 31 }, (_, i) => ({
        title: "个人候选 " + i,
        span: date,
      }));
      await route.fulfill({
        json: {
          choices: [
            {
              message: {
                role: "assistant",
                content: JSON.stringify({ events }),
              },
            },
          ],
        },
      });
    });
    await tool("从图片创建日程");
    await dialog.getByText(/图片会发送给个人模型 · 个人识图测试/).waitFor();
    await dialog.getByLabel("图片（").setInputFiles({
      name: "scan.png",
      mimeType: "image/png",
      buffer: Buffer.from(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+r6S8AAAAASUVORK5CYII=",
        "base64",
      ),
    });
    await dialog.getByRole("button", { name: "开始识别" }).click();
    await dialog.locator(".scan-draft").nth(30).waitFor();
    assert(personalRequests === 1, "个人模型调用次数");
    await close();
    await page.setViewportSize({ width: 1100, height: 800 });
    await page.unroute("**/mock-vision/chat/completions");
    await page.route("**/mock-vision/chat/completions", async (route) => {
      const req = route.request().postDataJSON(),
        last = req.messages.at(-1);
      assert(
        req.tools.some((t) => t.function.name === "event_search"),
        "个人模型可以调用搜索",
      );
      const name = last.role === "tool" ? "memo_save" : "event_search";
      if (last.role === "tool")
        assert(
          JSON.parse(last.content).items.length === 3,
          "搜索回执进入模型上下文",
        );
      const args =
        name === "event_search"
          ? { calendarId: cal, text: "早班" }
          : {
              calendarId: cal,
              title: "助手新备忘",
              notes: "由我确认",
              baseVersion: 0,
            };
      const result = {
        choices: [
          {
            index: 0,
            delta: {
              role: "assistant",
              tool_calls: [
                {
                  index: 0,
                  type: "function",
                  id: name,
                  function: { name, arguments: JSON.stringify(args) },
                },
              ],
            },
            finish_reason: "tool_calls",
          },
        ],
      };
      await route.fulfill({
        contentType: "text/event-stream",
        body: "data: " + JSON.stringify(result) + "\n\ndata: [DONE]\n\n",
      });
    });
    await page.locator("#chat-open").click();
    await dialog.getByLabel("消息").fill("查看早班并新增备忘");
    await dialog.getByRole("button", { name: "发送", exact: true }).click();
    await dialog.getByRole("button", { name: "确认执行" }).waitFor();
    const memos = () => post("workspace", { op: "memo.list", calendarId: cal });
    assert(
      !(await memos()).items.some((m) => m.title === "助手新备忘"),
      "助手写入须先确认",
    );
    await dialog.getByRole("button", { name: "确认执行" }).click();
    await dialog.getByText("已执行", { exact: true }).waitFor();
    assert(
      (await memos()).items.some((m) => m.title === "助手新备忘"),
      "个人模型写入协作 API",
    );
    await close();
    await page.locator("#month-view").click();
    await page.locator("#new-event").click();
    await dialog.getByLabel("日程标题").fill("月度值班");
    await dialog.getByLabel("重复", { exact: true }).selectOption("monthly");
    await dialog.getByLabel("每月重复方式").selectOption("nth");
    await dialog.getByRole("button", { name: "创建日程" }).click();
    await dialog.waitFor({ state: "hidden" });
    await page.locator("#next").click();
    await cell("2026-12-15").getByText("月度值班").click();
    await dialog.getByRole("button", { name: "修改本次及以后" }).click();
    await dialog.getByRole("button", { name: "保存本次及以后" }).waitFor();
    await dialog.getByLabel("日程标题").fill("新版月度值班");
    await dialog.getByRole("button", { name: "保存本次及以后" }).click();
    await dialog.waitFor({ state: "hidden" });
    const future = await post("commands", {
      op: "event.query",
      v: 1,
      calendarId: cal,
      window: { start: "2027-01-01", end: "2027-02-01", zone: "Asia/Shanghai" },
    });
    assert(
      future.occurrences.some(
        (o) => o.on === "2027-01-19" && o.title === "新版月度值班",
      ),
      "月内星期和分段修改",
    );
    await cell("2026-12-15").getByText("新版月度值班").click();
    page.once("dialog", (d) => d.accept());
    await dialog.getByRole("button", { name: "取消本次及以后" }).click();
    await dialog.waitFor({ state: "hidden" });
    await page.locator("#prev").click();
    await cell("2026-11-17").locator(".day-number").click();
    await page.locator("#day-events").getByText("月度值班").waitFor();
    await page.locator("#day-events").getByText("月度值班").click();
    await dialog.getByLabel("每月重复方式").selectOption("date");
    const cleared = page.waitForRequest(
      (req) =>
        req.url().endsWith("/commands") &&
        req.method() === "POST" &&
        req.postDataJSON().op === "event.replace",
    );
    await dialog.getByRole("button", { name: "保存修改" }).click();
    await dialog.waitFor({ state: "hidden" });
    const clearedPayload = (await cleared).postDataJSON();
    assert(clearedPayload.event.repeat.weekOrdinal === 0, "显式清除星期模式");
    const stored = await post("commands", {
      op: "event.get",
      v: 1,
      calendarId: cal,
      eventId: clearedPayload.eventId,
    });
    assert(!stored.record.event.repeat.weekOrdinal, "服务器已保存按日期");
    await create("exception-series", "带例外的重复日程", date, {
      repeat: { frequency: "monthly", interval: 1, weekOrdinal: 3 },
      exceptions: [{ on: "2026-12-15", cancel: true }],
    });
    await page.reload();
    await cell(d).locator(".day-number").click();
    await page
      .locator("#day-events")
      .getByText("带例外的重复日程", { exact: true })
      .click();
    const clearExceptions = dialog.getByLabel("清除已有的 1 个单次例外");
    assert(!(await clearExceptions.isChecked()), "系列编辑默认保留单次例外");
    await dialog.getByLabel("每月重复方式").selectOption("date");
    await clearExceptions.check();
    await dialog.getByRole("button", { name: "保存修改" }).click();
    await dialog.waitFor({ state: "hidden" });
    const exceptionRecord = await post("commands", {
      v: 1,
      op: "event.get",
      calendarId: cal,
      eventId: "exception-series",
    });
    assert(
      !exceptionRecord.record.event.exceptions?.length &&
        !exceptionRecord.record.event.repeat.weekOrdinal,
      "显式清理取消日和周几模式",
    );
    const mutedBook = await post("manage", {
      op: "calendar.create",
      operationId: "calendar-muted",
      name: "静音测试日历",
      color: "#334455",
    });
    await post("commands", {
      v: 1,
      op: "event.create",
      calendarId: mutedBook.id,
      operationId: "silent-entry",
      eventId: "silent",
      event: { title: "静音日程", span: date, participants: [state.user.id] },
    });
    await page.goto(origin + "/?view=settings");
    await page.getByRole("button", { name: /日程提醒/ }).click();
    await dialog.getByLabel("只提醒我参加的日程").check();
    await page.clock.setSystemTime(new Date(d + "T08:59:58+08:00"));
    await dialog.getByLabel("在此浏览器前台显示日程提醒").check();
    await dialog.getByLabel("每日摘要时间").fill("09:00");
    await dialog.getByLabel("浏览器默认提前分钟数").fill("0");
    await dialog.getByLabel("静音测试日历").uncheck();
    const received = page.waitForResponse(
      (r) =>
        r.url().endsWith("/commands") &&
        r.request().postDataJSON()?.window?.participantId === state.user.id,
    );
    await dialog.getByRole("button", { name: "保存提醒设置" }).click();
    const pref = await post("workspace", { op: "notification.detail" });
    assert(pref.participantsOnly && pref.digestTime === "09:00", "提醒设置");
    await received;
    await page.clock.runFor(3500);
    const readSeen = () =>
      Object.keys(
        Object.fromEntries(
          JSON.parse(
            localStorage.getItem(
              Object.keys(localStorage).find((k) =>
                k.startsWith("timepin.reminders.seen."),
              ),
            ) || "[]",
          ),
        ),
      );
    const seen = await page.evaluate(readSeen);
    assert(
      seen.some((k) => k.includes("/other/")) &&
        seen.some((k) => k.includes("/shift/")) &&
        seen.some((k) => k.startsWith("digest/")) &&
        seen.length === 3,
      "仅参加的日程与到点摘要",
    );
    const eastern = await tab
      .context()
      .browser()
      .newContext({ timezoneId: "America/New_York" });
    try {
      const dst = await eastern.newPage();
      await dst.goto(origin + "/login.html");
      const durations = await dst.evaluate(async () => {
        const { timeline } = await import("/planner-view.js");
        return [
          ["2026-11-01", "01:50:00-04:00", "01:10:00-05:00"],
          ["2026-03-08", "01:30:00-05:00", "03:30:00-04:00"],
        ].map(([d, start, end]) => {
          const element = timeline(
            d,
            1,
            [
              {
                title: "夜班",
                startDay: d,
                endDay: d,
                span: {
                  kind: "timed",
                  start: d + "T" + start,
                  end: d + "T" + end,
                },
              },
            ],
            () => {},
            () => "夜班",
          );
          return {
            track: parseFloat(
              element.querySelector(".timeline-track").style.height,
            ),
            percent: parseFloat(
              element.querySelector(".time-block").style.height,
            ),
          };
        });
      });
      assert(
        Math.abs((durations[0].track * durations[0].percent) / 100 - 16) <
          0.01 &&
          Math.abs((durations[1].track * durations[1].percent) / 100 - 48) <
            0.01,
        "小时视图保持夏令时折返和跳过时段的实际时长",
      );
    } finally {
      await eastern.close();
    }
    return "真实账号与 SQLite 上的标签、详情、置顶、多提醒与摘要实际到点、参与与撞期、讨论附件、多日期复制与拖放、历史复用、搜索、动态、备忘、周历与小时视图、空闲图、模拟识别后导入、按周几重复和分段修改取消均通过";
  } finally {
    await context.close();
  }
}
