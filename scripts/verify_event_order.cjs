// Use a disposable instance with open registration.
async (tab) => {
  const { origin, hostname } = new URL(tab.url());
  if (hostname !== "127.0.0.1" && hostname !== "localhost") throw Error("需要本机验收实例");
  const context = await tab.context().browser().newContext({ timezoneId: "Asia/Shanghai" });
  const page = await context.newPage();
  const post = async (path, data) => {
    const response = await context.request.post(origin + "/api/v1/" + path, { data });
    if (!response.ok()) throw Error(path + " HTTP " + response.status());
    const result = await response.json();
    if (result.code && result.code !== "ok") throw Error(JSON.stringify(result));
    return result;
  };
  try {
    const stamp = Date.now();
    await post("register", { name: "order-" + stamp, password: "order-test-" + stamp });
    const state = await (await context.request.get(origin + "/api/v1/state")).json();
    const a = state.calendars[0].id;
    const b = (await post("manage", {op:"calendar.create", operationId:"calendar", name:"第二本", color:"#118844"})).id;
    const target = (await page.evaluate(() => {
      const d = new Date(); d.setDate(15);
      return [d.getFullYear(),String(d.getMonth()+1).padStart(2,"0"),"15"].join("-");
    }));
    const prefix = target.slice(0,8);
    const one = {kind:"date",start:target,end:prefix+"16"};
    const cross = {kind:"date",start:prefix+"14",end:prefix+"16"};
    const create = (calendarId,eventId,title,span) => post("commands", {v:1,op:"event.create",operationId:"create-"+eventId,calendarId,eventId,event:{title,span}});
    await create(b,"z","晚班",{kind:"timed",start:target+"T20:00:00+08:00",end:target+"T21:00:00+08:00",zone:"Asia/Shanghai"});
    await create(a,"a","体检",one);
    await create(a,"carry","值班",cross);
    await post("commands",{v:1,op:"event.replace",operationId:"edit",calendarId:a,eventId:"a",baseVersion:1,event:{title:"复查",span:one}});
    await page.goto(origin+"/");
    const cell = page.locator(".cell").filter({has:page.getByRole("button",{name:target,exact:true})});
    await cell.getByText("复查",{exact:true}).waitFor();
    const check = (actual) => {
      if (actual.join("|") !== "晚班|复查|值班") throw Error("意外顺序 " + actual.join("|"));
    };
    check(await cell.locator(".chip").allTextContents());
    await cell.locator(".day-number").click();
    check(await page.locator("#day-events .event-line b").allTextContents());
    await page.locator("#list-view").click();
    const entries = await page.locator(".agenda").evaluate((list,day) => {
      const titles=[]; let selected=false;
      for (const n of list.querySelectorAll("h3, .event-line")) {
        if (n.tagName==="H3") selected=n.dataset.date===day;
        else if (selected) titles.push(n.querySelector("b").textContent);
      }
      return titles;
    },target);
    check(entries);
    return "月历、当天详情与日程列表通过跨日历和跨日排序验收";
  } finally { await context.close(); }
}
