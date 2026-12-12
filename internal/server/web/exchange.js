import {
  $,
  action,
  api,
  block,
  el,
  field,
  form,
  input,
  message,
  modal,
  row,
  run,
  select,
  zone,
} from "./ui.js";
import { card } from "./components.js";
import { accessSettings, undoImports } from "./automation.js";
import { timeZoneSelect } from "./event.js";
import { batchReview } from "./roster-batch.js";
import { writeWorkspace } from "./workspace.js";
import { saveFile, monthExport } from "./month-export.js";

export function exchange(state, refresh, date, display) {
  const back = () => exchange(state, refresh, date, display);
  const enter = (name) => {
    const body = modal(name),
      panel = el("section", undefined, "fields exchange-panel");
    body.append(action("‹ 导入、导出与订阅", back, "link"), panel);
    return panel;
  };
  const list = el("div", undefined, "preference-rows");
  const files = (title, show) => () => {
    const panel = enter(title);
    if (!state.calendars.length) return panel.append(el("p", "请先创建或加入日历。"));
    return show(panel);
  };
  list.append(
    card(
      "calendar",
      "导出月历",
      "保存为图片、Excel 可读 CSV，或打印为 PDF",
      files("导出月历", (panel) => monthExport(panel, state.calendars, date, display)),
    ),
    card(
      "upload",
      "ICS 日历文件",
      "整本导出、导入预览与批次撤销",
      files("ICS 日历文件", (panel) => ics(panel, state, refresh)),
    ),
    card(
      "sync",
      "订阅外部日历",
      "通过 HTTPS 定期读取外部 ICS 日程",
      files("订阅外部日历", (panel) => subscriptions(panel, state)),
    ),
    card("key", "连接 CalDAV", "用系统日历客户端访问 TimePin", () => calDAV(enter("连接 CalDAV"), state)),
  );
  modal("导入、导出与订阅").append(list);
}

function bookPicker(books) {
  return select(
    books.map((c) => [c.id, c.name]),
    (books.find((c) => c.visible) || books[0]).id,
  );
}
const read = (user, op, calendarId, data) =>
  api("workspace", { op, calendarId, ...data }, { expectedUser: user.id });

function ics(panel, state, refresh) {
  const book = bookPicker(state.calendars),
    controls = el("div");
  const download = action("导出整本 ICS", async () => {
    const id = book.value;
    const { content, count } = await read(state.user, "ics.export", id);
    if (!book.isConnected || !$("dialog").open || book.value !== id) return;
    const name = state.calendars
      .find((c) => c.id === id)
      .name.replace(/[\\/:*?"<>|\x00-\x1f]/g, "_")
      .slice(0, 72);
    saveFile("TimePin-" + name + ".ics", new Blob([content], { type: "text/calendar;charset=utf-8" }));
    message("已导出 " + count + " 条日程");
  });
  panel.append(
    field("日历", book),
    download,
    el("small", "最多导出 5,000 条日程（16 MiB），包含重复规则和例外。", "subtle"),
    controls,
  );
  function draw() {
    const id = book.value;
    if (state.calendars.find((c) => c.id === id).role === "reader") {
      controls.replaceChildren(el("p", "你对这本日历只有读取权限，可导出文件。", "subtle"));
      return;
    }
    const file = input("file"),
      tz = timeZoneSelect(zone),
      review = batchReview(refresh);
    file.accept = ".ics,text/calendar";
    file.required = true;
    let revision = 0;
    file.onchange = tz.onchange = () => {
      revision++;
      review.reset();
    };
    const submit = form(
      "预览 ICS 导入",
      async () => {
        const current = ++revision,
          selected = file.files[0];
        review.reset();
        if (!selected || !selected.size || selected.size > 1024 * 1024)
          throw Error("请选择非空且不超过 1 MiB 的 ICS 文件");
        const timeZone = tz.value;
        const content = await selected.text();
        if (current !== revision || !file.isConnected || !$("dialog").open) return;
        const { batch } = await read(state.user, "ics.preview", id, { content, timeZone });
        if (current !== revision || !file.isConnected || !$("dialog").open) return;
        await review.preview(id, batch.source, batch.rows);
      },
      field("选择 ICS 文件", file),
      field("无时区日程使用", tz),
      el(
        "small",
        "UTF-8 文件，最多 1 MiB、5,000 条。相同 UID 对应同一日程，漏掉的日程会保留。预览后再确认写入。",
        "subtle",
      ),
    );
    controls.replaceChildren(
      block("导入此日历", submit, review.node),
      action("查看批次与撤销", () => undoImports(id, refresh), "link"),
    );
  }
  book.onchange = draw;
  draw();
}

export async function subscriptionProposal(state, proposal, signal) {
  const { calendarId, id, baseVersion } = proposal;
  const book = state.calendars.find((c) => c.id === calendarId);
  if (!book) throw Error("请重新选择要操作的日历");
  const result = await api(
    "workspace",
    { op: "subscription.list", calendarId },
    { signal, expectedUser: state.user.id },
  );
  const item = result.items.find((r) => r.id === id);
  if (!item || item.version !== baseVersion) throw Error("订阅已变化，请重新查询后再操作");
  const deleting = proposal.op === "subscription.delete";
  const title = (deleting ? "取消订阅" : "安排刷新订阅") + " · " + book.name;
  const detail = el("section", undefined, "planner-entry subscription-proposal");
  detail.append(
    el("b", item.name),
    el("span", item.host + " · " + item.timeZone),
    el(
      "small",
      deleting
        ? "停止后续读取，保留已导入的日程。"
        : "服务器将在下次调度时读取外部日历，导入的日程对本日历成员可见。",
    ),
  );
  return { title, detail };
}

function subscriptions(panel, state) {
  const writable = state.calendars.filter((c) => c.role !== "reader");
  if (!writable.length) {
    panel.append(el("p", "管理订阅需要新增日程权限。", "subtle"));
    return;
  }
  const book = bookPicker(writable),
    content = el("section");
  let revision = 0;
  async function draw() {
    const id = book.value,
      current = ++revision;
    const active = () => revision === current && book.isConnected && $("dialog").open;
    content.replaceChildren(el("p", "正在读取订阅…", "subtle"));
    const { items } = await read(state.user, "subscription.list", id);
    if (!active()) return;
    const controls = el("div", undefined, "planner-lines");
    content.replaceChildren(controls);
    if (!items.length) controls.append(el("p", "你暂未为这本日历添加订阅。", "subtle"));
    const stamp = (at) => (at ? new Date(at * 1000).toLocaleString() : "等待调度");
    async function write(op, values) {
      if (!active()) return;
      await writeWorkspace(state.user, "subscription." + op, { calendarId: id, ...values });
      if (!active()) return;
      message(
        {
          add: "已添加订阅，等待首次读取",
          refresh: "已安排刷新，请稍后查看状态",
          delete: "已取消订阅，保留已有日程",
        }[op],
      );
      return draw();
    }
    for (const item of items) {
      const card = el("article", undefined, "planner-entry");
      const ref = { id: item.id, baseVersion: item.version };
      card.append(
        el("b", item.name),
        el("small", item.host + " · " + item.timeZone),
        el(
          "span",
          item.error || (item.lastAt ? "上次读取成功" : "等待首次读取"),
          item.error ? "danger" : "",
        ),
        el("small", "上次 " + (item.lastAt ? stamp(item.lastAt) : "—") + " · 下次 " + stamp(item.nextAt)),
        row(
          action("安排刷新", () => write("refresh", ref)),
          action(
            "取消订阅",
            async () => {
              if (confirm("停止订阅「" + item.name + "」？已经导入的日程会保留。"))
                await write("delete", ref);
            },
            "danger",
          ),
        ),
      );
      controls.append(card);
    }
    const name = input("text"),
      url = input("url"),
      tz = timeZoneSelect(zone);
    name.required = url.required = true;
    url.placeholder = "https://…/calendar.ics";
    url.autocomplete = "off";
    content.append(
      block(
        "新增订阅",
        form(
          "添加订阅",
          async () => {
            if (!name.value.trim()) throw Error("请填写订阅名称");
            const address = new URL(url.value);
            if (address.protocol !== "https:" || address.username || address.password || address.hash)
              throw Error("请填写不含账号、密码或片段的 HTTPS 地址");
            await write("add", { name: name.value.trim(), url: url.value.trim(), timeZone: tz.value });
          },
          field("订阅名称", name),
          field("公开 ICS 地址", url),
          field("无时区日程使用", tz),
          el(
            "small",
            "服务器会保存地址并每 6 小时读取一次。只支持公网 HTTPS，不跟随跳转。导入的日程对本日历成员可见，来源移除的日程会保留。",
            "subtle",
          ),
        ),
      ),
    );
  }
  panel.append(field("订阅写入的日历", book), action("重新查看状态", draw, "link"), content);
  book.onchange = () => run(draw);
  return draw();
}

function calDAV(panel, state) {
  const address = input("text", new URL("/dav/", location.origin).href);
  address.readOnly = true;
  address.onclick = () => address.select();
  panel.append(
    el("p", "1. 为这个客户端创建专用接口令牌。只需查看时，选单本日历并设为只读。"),
    action("创建或撤销接口令牌", () => accessSettings(state), "primary"),
    el("p", "2. 在支持 CalDAV 的客户端添加账户，使用基本认证。"),
    field("服务器地址", address),
    el("span", "用户名　timepin"),
    el("span", "密码　使用刚创建的接口令牌"),
    el("small", "令牌只显示一次。请妥善保管，勿填写登录密码。停止使用时可在接口令牌中撤销。", "subtle"),
  );
  if (location.protocol !== "https:")
    panel.append(
      el("small", "当前地址使用 HTTP。请先配置 HTTPS，再通过外网连接，以免泄露令牌。", "danger"),
    );
}
