// Run with playwright-cli against an isolated open-registration instance.
async (tab) => {
  const { origin, hostname } = new URL(tab.url());
  if (!["127.0.0.1", "localhost"].includes(hostname)) throw Error("仅限本机测试实例");
  for (const width of [1280, 390]) {
    const ctx = await tab.context().browser().newContext({
      viewport:{width,height:844}, timezoneId:"Asia/Shanghai",
      colorScheme:width<500?"dark":"light", reducedMotion:"reduce"
    });
    try {
      const page = await ctx.newPage();
      page.setDefaultTimeout(5500);
      page.on("dialog", d=>d.accept());
      const post = async (path,data)=>{
        const r=await ctx.request.post(origin+"/api/v1/"+path,{data});
        if(!r.ok()) throw Error(path+" "+await r.text());
        return r.json();
      };
      const stamp=Date.now();
      await post("register",{name:"recovery-"+stamp,password:"isolated-"+stamp});
      const state=async()=> (await ctx.request.get(origin+"/api/v1/state")).json();
      const cal=(await state()).calendars[0].id;
      const event = title => ({title,span:{kind:"date",start:"2026-11-17",end:"2026-11-18"}});
      const write=(op,extra)=>post("commands",{v:1,op,operationId:op,calendarId:cal,eventId:"shift",...extra});
      await write("event.create",{event:event("早班")});
      await write("event.replace",{baseVersion:1,event:event("晚班")});
      await page.clock.install({time:new Date("2026-11-17T08:00:00+08:00")});
      await page.goto(origin);
      const chip=t=>page.locator(".chip").filter({hasText:t}).first();
      const dlg=page.locator("#dialog");
      const click=name=>dlg.getByRole("button",{name,exact:true}).click();
      const bin=async()=>{
        await page.locator("#workspace").waitFor();
        await page.locator("#planner-tools").click();
        await dlg.getByRole("button",{name:/回收站/}).click();
      };
      await chip("晚班").click();
      await click("历史版本");
      await dlg.getByText("早班",{exact:true}).waitFor();
      await click("恢复此版本");
      await chip("早班").click();
      await click("删除日程");
      await chip("早班").waitFor({state:"hidden"});
      await bin();
      await dlg.getByLabel("找回内容").selectOption(cal);
      await click("恢复此版本");
      await chip("早班").waitFor();
      await post("manage",{op:"calendar.delete",operationId:"delete-all",target:cal});
      await page.reload();
      await bin();
      await click("恢复日历");
      await chip("早班").waitFor();
      if ((await state()).calendars[0].id!==cal) throw Error("日历标识改变");
      if(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth+1)) throw Error("宽度溢出");
    } finally {await ctx.close();}
  }
  return "通过 1280px 浅色与 390px 深色的版本回看、日程及最后一本日历恢复";
}
