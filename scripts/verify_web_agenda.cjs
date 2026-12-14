// Playwright CLI, isolated loopback instance only.
async (tab) => {
  const { hostname, origin } = new URL(tab.url());
  if (hostname !== "127.0.0.1" && hostname !== "localhost") throw Error("需要隔离实例");
  const context = await tab.context().browser().newContext({
    timezoneId: "Asia/Shanghai", reducedMotion: "reduce",
  });
  const page = await context.newPage();
  page.setDefaultTimeout(5000);
  const post = async (path, data) => {
    const r = await context.request.post(origin + "/api/v1/" + path, { data });
    if (!r.ok()) throw Error(path + " HTTP " + r.status());
    const result = await r.json();
    if (result.code && result.code !== "ok") throw Error(result.code);
  };
  const list = page.locator(".agenda");
  const today = list.locator('h3[aria-current="date"]');
  const enter = () => page.locator("#list-view").click();
  const checkToday = async (date) => {
    await today.filter({ hasText: date }).waitFor();
    const position = await today.evaluate((h) => {
      const top = h.getBoundingClientRect().top;
      return { top, offset: top - h.closest(".agenda").getBoundingClientRect().top };
    });
    if (position.offset < 0 || position.offset > 20 || position.top > 220 ||
        await page.locator("#day-panel").isVisible())
      throw Error("当天未对齐 " + JSON.stringify(position));
  };
  try {
    const stamp = Date.now();
    await post("register", { name: "agenda-" + stamp, password: "agenda-test-" + stamp });
    const state = await (await context.request.get(origin + "/api/v1/state")).json();
    const create = (id, title, start, end) => post("commands", {
      v: 1, op: "event.create", operationId: "add-" + id, eventId: id,
      calendarId: state.calendars[0].id, event: { title, span: { kind: "date", start, end } },
    });
    await create("old", "月初记录", "2026-12-01", "2026-12-31");
    await create("shift", "跨日值班", "2026-12-15", "2026-12-17");
    for (const width of [1366, 390]) {
      await page.setViewportSize({ width, height: 760 });
      // Local midnight is still the previous day in UTC. No upcoming rows on Dec 31.
      await page.clock.setFixedTime(new Date("2026-12-31T00:15:00+08:00"));
      await page.goto(origin);
      await page.locator(".cell .current-day").waitFor();
      await page.locator("#next").click();
      await page.locator('.cell[data-date="2027-01-15"]').waitFor();
      await enter();
      await checkToday("2026-12-31");
      await list.getByText("今天暂无日程").waitFor();
      await list.evaluate((n) => n.scrollTo(0, 0));
      if (!(await list.locator("h3").first().textContent()).includes("2026-12-01"))
        throw Error("月初日程丢失");
      const old = await list.elementHandle();
      await page.evaluate(() => window.dispatchEvent(new Event("languagechange")));
      await old.waitForElementState("hidden");
      if (await list.evaluate((n) => n.scrollTop !== 0)) throw Error("刷新改变了阅读位置");
      const beforeToday = await list.elementHandle();
      await page.locator("#today").click();
      // The old list already contains today's heading while the fresh query is in flight.
      await beforeToday.waitForElementState("hidden");
      await checkToday("2026-12-31");
      await page.locator("#prev").click();
      await list.getByText("本月暂无日程").waitFor();
      await page.clock.setFixedTime(new Date("2026-12-16T00:15:00+08:00"));
      await enter();
      await checkToday("2026-12-16");
      const first = list.locator(".agenda-upcoming .event-line b");
      if ((await first.nth(1).textContent()) !== "跨日值班") throw Error("跨日值班缺失");
      await list.evaluate((n) => n.scrollBy(0, 100));
      await enter();
      await checkToday("2026-12-16");
      await page.locator("#month-view").click();
      await page.locator('.cell[data-date="2026-12-16"].selected').waitFor();
    }
    return "宽窄屏日程定位、空白月底、跨日、翻月和刷新通过";
  } finally { await context.close(); }
}
