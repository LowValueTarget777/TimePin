// Run via playwright-cli run-code on a disposable open-registration instance.
async (tab) => {
  const { origin, hostname } = new URL(tab.url());
  if (!["127.0.0.1", "localhost"].includes(hostname)) throw Error("仅允许回环测试实例");
  const context = await tab
    .context()
    .browser()
    .newContext({ timezoneId: "Asia/Shanghai", reducedMotion: "reduce" });
  const page = await context.newPage(),
    panel = page.locator("#dialog"),
    errors = [];
  page.setDefaultTimeout(5000);
  page.on("pageerror", (error) => errors.push(String(error)));
  const click = (name) => panel.getByRole("button", { name, exact: true }).click();
  const check = (ok, msg) => {
    if (!ok) throw Error(msg);
  };
  const post = async (path, data) => {
    const r = await context.request.post(origin + "/api/v1/" + path, { data });
    if (!r.ok()) throw Error(await r.text());
    const res = await r.json();
    if (res.code && res.code !== "ok") throw Error(res.detail || res.code);
    return res;
  };
  try {
    const stamp = Date.now();
    await post("register", { name: "rules-" + stamp, password: "rules-test-" + stamp });
    const state = await (await context.request.get(origin + "/api/v1/state")).json(),
      calendarId = state.calendars[0].id;
    const { id: second } = await post("manage", {
      op: "calendar.create",
      operationId: "second",
      name: "第二本",
      color: "#206050",
    });
    const list = async () => (await post("workspace", { op: "automation.list", calendarId })).items;
    const activity = async () => (await post("workspace", { op: "automation.log", calendarId })).items;
    await page.goto(origin + "/?view=settings");
    await page.getByRole("button", { name: /自动化中心/ }).click();
    await panel.getByLabel("自动化日历").selectOption(calendarId);
    await click("新建规则");
    await panel.getByLabel("规则名称").fill("我的改班通知");
    await panel.getByLabel("日程范围").selectOption("mine");
    await panel.getByLabel("标题关键词").fill("夜班");
    check((await panel.getByLabel("接收位置").inputValue()) === "inbox", "默认投递位置异常");
    await click("保存规则");
    await panel.getByText("我的改班通知", { exact: true }).waitFor();
    const [rule] = await list();
    check(
      rule.enabled && rule.participantOnly && rule.keyword === "夜班" && rule.trigger === "change",
      "未保存筛选条件",
    );
    await click("暂停");
    await panel.getByText("已暂停", { exact: true }).waitFor();
    const event = (title, mine = true) => ({
      title,
      span: { kind: "date", start: "2026-11-17", end: "2026-11-18" },
      ...(mine ? { participants: [state.user.id] } : {}),
    });
    const create = (id, title) =>
      post("commands", {
        v: 1,
        op: "event.create",
        operationId: id,
        eventId: id,
        calendarId,
        event: event(title),
      });
    await create("paused", "暂停夜班");
    check(!(await activity()).length, "暂停规则仍有投递");
    await click("启用");
    await panel.getByText("启用中", { exact: true }).waitFor();
    const batch = {
      v: 1,
      op: "import.commit",
      operationId: "import",
      calendarId,
      batch: {
        source: "rules",
        rows: [
          { event: event("夜班甲") },
          { event: event("夜班乙") },
          { event: event("夜班丙", false) },
          { event: event("白班") },
        ],
      },
    };
    await post("commands", batch);
    await post("commands", batch);
    await click("投递记录");
    const first = panel.locator(".rule-log").first();
    await first.waitFor();
    const text = await first.innerText();
    check(
      (await panel.locator(".rule-log").count()) === 1 &&
        text.includes("夜班甲") &&
        text.includes("夜班乙") &&
        !text.includes("夜班丙") &&
        !text.includes("白班"),
      "筛选、批次归并或重试去重失败",
    );
    for (let i = 0; i < 20; i++) await create("shift-" + i, "夜班编号 " + i);
    await click("刷新");
    await click("更早记录");
    await panel.locator(".rule-log").nth(20).waitFor();
    check((await panel.locator(".rule-log").count()) === 21, "投递记录翻页失败");
    const reader = await tab.context().browser().newContext({ timezoneId: "Asia/Shanghai" });
    try {
      const name = "reader-" + stamp;
      const registration = await reader.request.post(origin + "/api/v1/register", {
        data: { name, password: "rules-reader-" + stamp },
      });
      check(registration.ok(), "只读账号注册失败");
      const grant = role => post("manage", {
        op: "calendar.grant", target: calendarId, subjectKind: "user", subject: name,
        role, operationId: "grant-" + role,
      });
      await grant("reader");
      const other = await reader.newPage();
      other.setDefaultTimeout(5000);
      await other.goto(origin + "/?view=settings");
      await other.getByRole("button", {name:/自动化中心/}).click();
      const dialog = other.locator("#dialog");
      await dialog.getByLabel("自动化日历").selectOption(calendarId);
      await dialog.getByText(/0 \/ 20/).waitFor();
      await dialog.getByRole("button", {name:"投递记录"}).click();
      await dialog.getByText(/还没有投递记录/).waitFor();
      await dialog.getByRole("button", {name:"我的规则"}).click();
      await dialog.getByRole("button", {name:"新建规则"}).click();
      await dialog.getByLabel("规则名称").fill("只读账号的私有规则");
      await dialog.getByRole("button", {name:"保存规则"}).click();
      await dialog.getByText("只读账号的私有规则", {exact:true}).waitFor();
      check((await list()).length === 1, "同日历内规则跨账号泄露");
      await grant("remove");
      await dialog.getByRole("button", {name:"刷新",exact:true}).click();
      await dialog.getByRole("alert").waitFor();
      check(!await dialog.getByText("只读账号的私有规则", {exact:true}).isVisible(), "撤权后仍显示规则");
    } finally {
      await reader.close();
    }
    await panel.getByLabel("自动化日历").selectOption(second);
    await panel.getByText(/还没有投递记录/).waitFor();
    await click("我的规则");
    await panel.getByText(/0 \/ 20/).waitFor();
    await panel.getByLabel("自动化日历").selectOption(calendarId);
    await click("编辑");
    await panel.getByLabel("规则名称").fill("工时摘要");
    for (const trigger of ["tomorrow", "rest", "streak", "weekly"]) {
      await panel.getByLabel("触发条件").selectOption(trigger);
      check(await panel.getByLabel("执行时间").isVisible(), "定时规则无时刻");
    }
    await panel.getByLabel("执行时间").fill("19:15");
    await panel.getByLabel("执行时区").selectOption("Asia/Shanghai");
    await click("保存规则");
    await panel.getByText(/下次执行/).waitFor();
    const [weekly] = await list();
    check(
      weekly.id === rule.id &&
        weekly.version === 4 &&
        weekly.time === "19:15" &&
        weekly.trigger === "weekly",
      "编辑丢失版本",
    );
    await page.goto(origin);
    await page.locator("#planner-tools").click();
    await panel.getByRole("button", { name: /自动化中心/ }).click();
    await panel.getByLabel("自动化日历").selectOption(calendarId);
    await panel.getByText("工时摘要", { exact: true }).waitFor();
    await page.setViewportSize({ width: 360, height: 800 });
    await page.emulateMedia({ colorScheme: "dark" });
    const fits = () => panel.evaluate((el) => el.scrollWidth <= el.clientWidth + 1);
    check(await fits(), "规则列表窄屏溢出");
    await click("编辑");
    check(await fits(), "规则编辑窄屏溢出");
    await click("取消");
    page.once("dialog", (d) => d.accept());
    await click("删除");
    await panel.getByText(/0 \/ 20/).waitFor();
    check(!(await list()).length, "规则未删除");
    await page.locator("#dialog-close").click();
    await page.setViewportSize({width:1100,height:810});
    await page.evaluate(id => localStorage.setItem("timepin.models." + id, JSON.stringify({
      selected:"test", profiles:[{id:"test",name:"qa",label:"规则测试",url:location.origin+"/mock-rules"}],
    })),state.user.id);
    let tool = "automation_save", payload = {
      calendarId,id:"private-rule",baseVersion:0,name:"改班摘要",enabled:true,trigger:"tomorrow",
      time:"18:10",timeZone:"Asia/Shanghai",keyword:"调班",participantOnly:true,destination:"inbox",
    };
    await page.route("**/mock-rules/chat/completions", route => {
      const event = {choices:[{index:0,delta:{role:"assistant",tool_calls:[{
        index:0,type:"function",id:tool,function:{name:tool,arguments:JSON.stringify(payload)},
      }]},finish_reason:"tool_calls"}]};
      return route.fulfill({contentType:"text/event-stream",body:"data: "+JSON.stringify(event)+"\n\ndata: [DONE]\n\n"});
    });
    await page.locator("#chat-open").click();
    const ask = async prompt => {
      await panel.getByLabel("消息").fill(prompt);
      await click("发送");
      await panel.getByRole("button", {name:"确认执行"}).waitFor();
      return panel.locator(".rule-proposal").last().innerText();
    };
    const proposal = await ask("创建明日改班提醒");
    check(["明日日程","18:10","Asia/Shanghai","只看我参与","调班","站内记录"].every(v => proposal.includes(v)), "规则确认摘要缺失");
    check(!(await list()).length,"确认前写入规则");
    await click("确认执行");
    await panel.getByText("已执行",{exact:true}).first().waitFor();
    check((await list()).length===1,"规则确认未生效");
    tool = "automation_delete";
    const original = payload;
    payload = {calendarId,id:original.id,baseVersion:1};
    const deletion = await ask("删除刚才创建的规则");
    check(["取消待发送","只看我参与","调班","改班摘要","站内记录"].every(v => deletion.includes(v)), "删除前未显示真实规则");
    await click("确认执行");
    await panel.getByText("已执行",{exact:true}).nth(1).waitFor();
    check(!(await list()).length,"删除确认未生效");
    // Simulate the administrator's destination catalog only. Never send a webhook.
    await page.route("**/api/v1/workspace", async route => {
      if (route.request().postDataJSON().op !== "automation.list") return route.continue();
      const response = await route.fetch(), json = await response.json();
      json.destinations.push({id:"test-bot",name:"测试接收端"});
      await route.fulfill({response,json});
    });
    tool = "automation_save";
    payload = {...original,id:"external",destination:"test-bot"};
    const external = await ask("把摘要发送到测试接收端");
    check(["外部服务","测试接收端","test-bot","符合条件的日程摘要"].every(v => external.includes(v)), "外发目标未明确");
    check(!(await list()).length,"确认前保存外发规则");
    check(!errors.length, errors.join(", "));
    return "设置与月历双入口、暂停启用、参与与关键词筛选、批次归并、重试去重、跨日历和跨账号隔离、只读与撤权、21 条记录翻页、周报时间、删除和 360px 深色布局通过。";
  } catch (err) {
    throw Error(String(err) + " " + errors.join(", ") + " " + (await panel.innerText()).slice(-520));
  } finally {
    await context.close();
  }
}
