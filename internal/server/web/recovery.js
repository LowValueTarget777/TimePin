import { $, action, api, block, el, field, modal, message, row, run, select, uid } from "./ui.js";
import { writeWorkspace } from "./workspace.js";

const when = (at) => new Date(at * 1000).toLocaleString();
function summary(event) {
  return [
    event.title,
    event.span.start + " — " + event.span.end,
    event.location, event.notes, event.repeat ? "重复日程（包含例外）" : "",
  ].filter(Boolean).join("\n");
}

export function recovery(state, refresh, current) {
  const user = state.user, body = modal(current ? "历史版本" : "回收站");
  const calendars = state.calendars.filter(c => c.role !== "reader");
  const scope = select([["", "已删除的日历"], ...calendars.map(c => [c.id, "日程 · " + c.name])]);
  if (current) body.append(block("当前版本 · v" + current.version, el("p", summary(current.event), "version-summary")));
  else body.append(field("找回内容", scope));
  body.append(el("p", current ? "还原将生成新版本。当前内容也会保留在历史中。" :
    "保留 30 天。恢复整本日历后，需重新设置直接授权、邀请和链接。", "subtle"));
  const list = el("div", undefined, "recovery-list");
  body.append(list);
  let request = 0;
  const load = async (offset = 0, before = undefined) => {
    const generation = ++request;
    const calendarId = current?.calendarId || scope.value;
    const op = current ? "event.history" : calendarId ? "event.trash" : "calendar.trash";
    if (!offset) list.replaceChildren(el("p", "正在查找…", "subtle"));
    const page = await api(calendarId ? "workspace" : "manage",
      calendarId ? {op, calendarId, eventId: current?.id, before} : {op, offset},
      {expectedUser: user.id});
    if (!list.isConnected || generation !== request) return;
    if (!offset) list.replaceChildren();
    list.querySelector(".older")?.remove();
    if (!page.items.length && !offset)
      list.append(el("p", current ? "还没有历史版本" : "这里没有可恢复的内容", "subtle"));
    for (const item of page.items) {
      const r = item.record;
      const operationId = uid();
      const title = r ? r.event.title : item.name;
      const confirmRestore = async () => {
        if (!confirm("确认恢复「" + title + "」" + (r ? "的 v" + r.version : "") + "？")) return;
        if (r) await writeWorkspace(user, "event.restore", {
          calendarId, eventId: r.id, baseVersion: item.baseVersion, revision: item.seq,
        });
        else await api("manage", {op:"calendar.restore", target:item.id, revision:item.revision, operationId}, {expectedUser:user.id});
        $("dialog").close();
        await refresh();
        message("已恢复「" + title + "」");
      };
      const button = action(r ? "恢复此版本" : "恢复日历", confirmRestore);
      if (current && current.version !== item.baseVersion) {
        button.disabled = true;
        button.textContent = "有更新，请重新打开";
      }
      const detail = r ? summary(r.event).slice(title.length + 1) :
        (item.team ? "团组日历" : "个人日历") + " · " + item.events + " 条日程";
      const section = block(title, el("p", detail, "version-summary"),
        row(el("span", (r ? "v" + r.version + " · " : "") + when(item.at ?? item.deletedAt), "subtle"), button));
      if (r) {
        const details = el("details");
        details.append(el("summary", "完整内容"), el("pre", JSON.stringify(r.event, null, 2), "version-summary"));
        section.append(details);
      }
      list.append(section);
    }
    if (page.more) list.append(action("查看更多", () => load(offset + page.items.length, page.nextBefore), "older"));
  };
  scope.onchange = () => run(() => load());
  return load();
}
