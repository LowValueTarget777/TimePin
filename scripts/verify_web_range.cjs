// Playwright CLI, using a disposable account on the loopback test instance.
async (tab) => {
  const { origin, hostname } = new URL(tab.url());
  if (hostname !== "127.0.0.1" && hostname !== "localhost") throw Error("需要隔离实例");
  const context = await tab.context().browser().newContext({
    timezoneId: "America/New_York", hasTouch: true, reducedMotion: "reduce",
    viewport: { width: 1366, height: 940 },
  });
  const page = await context.newPage();
  page.setDefaultTimeout(5000);
  const post = async (path, data) => {
    const response = await context.request.post(origin + "/api/v1/" + path, { data });
    if (!response.ok()) throw Error(path + " " + (await response.text()));
    return response.json();
  };
  const cell = (date) => page.locator('.cell[data-date="' + date + '"]');
  const num = (date) => cell(date).locator(".day-number");
  const point = async (node) => {
    const r = await node.boundingBox();
    return { x: r.x + r.width / 2, y: r.y + r.height / 2 };
  };
  const move = async (node) => {
    const { x, y } = await point(node);
    await page.mouse.move(x, y, { steps: 5 });
  };
  const summary = page.locator(".range-summary");
  const check = async (days, label) => {
    const actual = await page.locator(".cell.in-range").count();
    if (actual !== days || (await summary.isVisible()) !== !!days)
      throw Error("选区天数应为 " + days + "，实际为 " + actual);
    if (!days) return;
    const text = await summary.locator("strong").textContent();
    if (text !== "共 " + days + " 天" || (label && await summary.locator("span").textContent() !== label))
      throw Error("计数提示有误 " + await summary.textContent());
    if (await page.locator(".range-edge").count() !== Math.min(days, 2))
      throw Error("端点样式错误");
    if (await page.locator(".day-number[aria-pressed=true]").count() !== days)
      throw Error("日号选中状态错误");
  };
  const close = () => page.locator("#dialog-close").click();
  try {
    const stamp = Date.now();
    await post("register", { name: "range-" + stamp, password: "range-test-" + stamp });
    const state = await (await context.request.get(origin + "/api/v1/state")).json();
    const cal = state.calendars[0].id;
    const display = { weekStart: "sunday", weekNumbers: true, lunar: true,
      lunarFormat: "numeric", holidayRegion: "off", fontSize: 14 };
    await post("manage", { op: "display.update", display, operationId: "range-display" });
    await post("commands", {
      v: 1, op: "event.create", operationId: "range-create", calendarId: cal, eventId: "shift",
      event: { title: "早班", span: { kind: "date", start: "2026-03-09", end: "2026-03-10" } },
    });
    await page.clock.install({ time: new Date("2026-03-12T12:00:00-04:00") });
    await page.goto(origin);
    const chip = page.locator(".chip").filter({ hasText: "早班" });
    await chip.waitFor();
    const writes = [];
    page.on("request", (r) => {
      if (r.method() === "POST") writes.push(r.url());
    });
    // Cross a Sunday and the 23-hour DST day, ending over an event.
    await move(num("2026-03-07"));
    await page.mouse.down();
    await move(chip);
    await check(3, "3月7日 – 3月9日");
    await move(num("2026-03-07"));
    await check(1, "3月7日");
    await move(num("2026-03-03"));
    await check(5, "3月3日 – 3月7日");
    await page.mouse.up();
    await check(5);
    if (await page.locator("dialog[open]").count() || !(await page.locator("#day-title").textContent()).includes("2026-03-03"))
      throw Error("松手后不应弹窗，单日详情应切换到终点");
    await num("2026-03-03").click();
    await check(0);
    await move(cell("2026-03-30"));
    await page.mouse.down();
    await move(num("2026-04-02"));
    await page.mouse.up();
    await check(4, "3月30日 – 4月2日");
    await page.keyboard.press("Escape");
    await check(0);
    await num("2026-03-30").click({ modifiers: ["Shift"] });
    await check(4);
    await summary.locator("button").click();
    await check(0);
    if (writes.length) throw Error("拖选触发额外请求 " + writes);
    await chip.click();
    await page.locator("dialog[open]").waitFor();
    await close();
    await chip.dragTo(num("2026-03-13"));
    await page.getByText("将日程放到 2026-03-13", { exact: true }).waitFor();
    await close();
    await check(0);
    await num("2026-03-13").click({ button: "right" });
    await page.locator("dialog[open]").waitFor();
    await close();

    await post("manage", { op: "display.update", operationId: "range-compact",
      display: { ...display, weekStart: "monday", weekNumbers: false } });
    await page.setViewportSize({ width: 360, height: 740 });
    await page.emulateMedia({ colorScheme: "dark" });
    await page.evaluate((user) => {
      localStorage.setItem("timepin.appearance.v1." + user, JSON.stringify({
        theme: "system", mode: "solid", color: "#DCE7F4",
      }));
    }, state.user.id);
    await page.reload();
    await page.locator(".month-grid:not(.with-weeks)").waitFor();
    const before = await point(num("2026-03-02"));
    const touch = await context.newCDPSession(page);
    const send = async (type, node) => touch.send("Input.dispatchTouchEvent", {
      type, touchPoints: node ? [await point(node)] : [],
    });
    await send("touchStart", cell("2026-03-12").locator(".date-note"));
    await send("touchMove", num("2026-03-02"));
    await send("touchEnd");
    await check(11, "3月2日 – 3月12日");
    const bounds = await summary.boundingBox();
    if (bounds.x < 0 || bounds.x + bounds.width > 360 ||
        bounds.y + bounds.height > (await page.locator(".month-grid").boundingBox()).y)
      throw Error("窄屏天数提示被遮挡");
    const after = await point(num("2026-03-02"));
    if (before.x !== after.x || before.y !== after.y || await page.locator("#new-event").isVisible())
      throw Error("拖动期间月历移位或加号遮挡");
    await send("touchStart", num("2026-03-03"));
    await send("touchMove", num("2026-03-05"));
    await check(3);
    await send("touchCancel");
    await check(11);
    await num("2026-03-06").tap();
    await check(0);
    if (!(await page.locator("#new-event").isVisible())) throw Error("退出范围后应恢复新增日程");
    await num("2026-03-11").click({ modifiers: ["Shift"] });
    await check(6);
    await page.locator("#next").click();
    await num("2026-04-15").waitFor();
    await check(0);
    return "月历拖选、跨周跨月、夏令时、日程操作、窄屏触控和取消均通过";
  } finally {
    await context.close();
  }
}
