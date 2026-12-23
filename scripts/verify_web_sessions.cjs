async tab => {
  const {origin,hostname}=new URL(tab.url());
  if(!["127.0.0.1","localhost"].includes(hostname)) throw Error("需要回环测试实例");
  const browser=tab.context().browser();
  const one=await browser.newContext({viewport:{width:390,height:780},colorScheme:"dark"});
  const two=await browser.newContext({viewport:{width:1200,height:840}});
  const credentials={name:"sessions"+Date.now(),password:"test"+Date.now()};
  const button=(p,name)=>p.getByRole("button",{name,exact:true});
  const verify=(ok,msg)=>{if(!ok)throw Error(msg)};
  const open=async (context,op)=>{
    const response=await context.request.post(origin+"/api/v1/"+op,{data:credentials});
    verify(response.ok(),op);
    const p=await context.newPage();
    const refreshed=p.waitForResponse(r=>r.url().endsWith("/manage")&&r.request().postDataJSON()?.op==="session.refresh");
    await p.goto(origin+"/?view=settings");
    verify((await refreshed).ok(),"续期失败");
    const cookie=(await context.cookies()).find(c=>c.name==="timepin_session");
    verify(cookie.httpOnly && cookie.expires > Date.now()/1000 + 89*86400,"Cookie 过短");
    await p.getByRole("button",{name:/登录设备/}).click();
    await p.getByText("当前设备",{exact:true}).waitFor();
    verify(await p.locator("#dialog").evaluate(d=>d.scrollWidth<=d.clientWidth+1),"窄屏溢出");
    return p;
  };
  try{
    const b=await open(two,"register");
    const a=await open(one,"login");
    await button(a,"退出").click();
    await button(a,"取消").click();
    verify((await two.request.get(origin+"/api/v1/changes")).ok(),"取消误退出");
    await button(a,"退出").click();
    await button(a,"确认退出").click();
    await a.getByText("没有其他登录设备").waitFor();
    verify((await two.request.get(origin+"/api/v1/changes")).status()===401,"会话仍可用");
    await b.reload();
    await b.waitForURL(/login\.html/);
    const c=await open(two,"login");
    await button(c,"退出其他所有设备").click();
    await button(c,"确认退出").click();
    await c.getByText("没有其他登录设备").waitFor();
    verify((await one.request.get(origin+"/api/v1/changes")).status()===401,"批量退出失败");
    verify((await two.request.get(origin+"/api/v1/changes")).ok(),"当前登录失效");
    return {renewed:true,one:true,others:true};
  }finally{await one.close();await two.close()}
}
