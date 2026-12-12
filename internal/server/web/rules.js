import {
  action,
  api,
  el,
  field,
  form,
  input,
  message,
  modal,
  pair,
  row,
  run,
  select,
  uid,
  zone,
} from "./ui.js";
import { timeZoneSelect } from "./event.js";
import { writeWorkspace } from "./workspace.js";

const triggers = new Map([
  ["change", ["日程变化", "新增、修改或删除日程时通知。同一批导入合并为一条。"]],
  ["tomorrow", ["明日日程", "每天按设定的时间汇总明天的日程。"]],
  ["rest", ["明天休息", "明天排了休息班时通知。"]],
  ["streak", ["连续工作提醒", "连续工作达到 6 天时提醒你安排休息。"]],
  ["weekly", ["工时周报", "每周日按设定的时间汇总最近 7 天的工时。"]],
]);
const statuses = { pending: "等待投递", sent: "已送达", failed: "投递失败" };

// Resolve names from the member session, never from the model's explanation.
// A delete proposal carries only an ID and version, so fetch its actual scope.
export async function ruleProposal(state, proposal, signal) {
  const { calendarId, id, baseVersion } = proposal;
  const book = state.calendars.find(c => c.id === calendarId);
  if (!book) throw Error("请重新选择要操作的日历");
  const result = await api("workspace", {op:"automation.list", calendarId}, {signal, expectedUser:state.user.id});
  const previous = result.items.find(r => r.id === id);
  const deleting = proposal.op === "automation.delete";
  if ((previous?.version ?? 0) !== baseVersion || (deleting && !previous))
    throw Error("规则已变化，请重新查询后再操作");
  const value = deleting ? previous : proposal;
  const external = value.destination !== "inbox";
  const destination = result.destinations.find(d => d.id === value.destination);
  if (!destination && !deleting) throw Error("接收位置不可用，请在自动化中心确认");
  const label = triggers.get(value.trigger)?.[0];
  if (!label) throw Error("请核对触发条件");
  const actionName = deleting ? "删除" : previous ? "修改" : "新建";
  const title = actionName + "「" + book.name + "」的自动化规则";
  const detail = el("section",undefined,"planner-entry rule-proposal");
  const content = [
    ["规则", value.name + (value.enabled ? " · 启用" : " · 暂停")],
    ["触发", label + (value.trigger === "change" ? " · 每批合并" : " · " + value.time + " " + value.timeZone)],
    ["范围", (value.participantOnly ? "只看我参与的日程" : "全部日程") +
      (value.keyword ? " · 标题含「" + value.keyword + "」" : " · 不限标题")],
    ["接收", external ? "外部服务 · " + (destination?.name || "已停用") + " (" + value.destination + ")" : "站内记录"],
  ];
  for (const [key, text] of content) detail.append(el("span",key + " · " + text));
  if (deleting) detail.append(el("strong","将删除投递记录并取消待发送的通知。","danger"));
  else if (external) detail.append(el("strong","规则启用时，符合条件的日程摘要会发给该外部服务。","danger"));
  return {title, detail};
}
function timestamp(ts, timeZone = zone) {
  const at = new Date(ts * 1000);
  try {
    return at.toLocaleString("zh-CN", {
      dateStyle: "medium",
      timeStyle: "short",
      timeZone,
      hour12: false,
    });
  } catch {
    return at.toISOString().slice(0, 16).replace("T", " ") + " UTC";
  }
}

function editor(rule, destinations, save, cancel) {
  const trigger = select(
      [...triggers].map(([id, [title]]) => [id, title]),
      rule.trigger,
    ),
    name = input("text", rule.name),
    time = input("time", rule.time),
    tz = timeZoneSelect(rule.timeZone),
    filter = input("text", rule.keyword),
    scope = select(
      [
        ["all", "全部日程"],
        ["mine", "只看我参与的日程"],
      ],
      rule.participantOnly ? "mine" : "all",
    ),
    enabled = select(
      [
        ["on", "启用"],
        ["off", "暂停"],
      ],
      rule.enabled ? "on" : "off",
    ),
    destination = select([...destinations], rule.destination);
  name.required = time.required = destination.required = true;
  name.maxLength = filter.maxLength = 80;
  name.placeholder = "例如 排班变动";
  filter.placeholder = "留空表示不限标题";
  if (!destinations.has(rule.destination)) {
    destination.prepend(new Option("原目标已停用，请重新选择", "", true, true));
    destination.value = "";
  }
  const when = pair(field("执行时间", time), field("执行时区", tz)),
    hint = el("small", "", "subtle"),
    disclosure = el("small", "", "subtle");
  function update() {
    hint.textContent = triggers.get(trigger.value)[1];
    when.hidden = time.disabled = trigger.value === "change";
    disclosure.textContent =
      destination.value === "inbox"
        ? "在「投递记录」里查看通知。服务器自动执行，手机和浏览器可以离线。"
        : "目标由管理员配置。启用后，匹配的日程摘要会发送到所选外部服务。";
  }
  trigger.onchange = destination.onchange = update;
  update();
  const fields = form(
    "保存规则",
    async () => {
      const data = {
        name: name.value.trim(),
        trigger: trigger.value,
        enabled: enabled.value === "on",
        keyword: filter.value.trim(),
        participantOnly: scope.value === "mine",
        time: time.value || "20:00",
        timeZone: tz.value,
        destination: destination.value,
      };
      if (!data.name) throw Error("请填写规则名称");
      await save(data);
    },
    field("规则名称", name),
    pair(field("触发条件", trigger), field("状态", enabled)),
    hint,
    when,
    pair(field("日程范围", scope), field("标题关键词", filter)),
    field("接收位置", destination),
    disclosure,
  );
  fields.append(action("取消", cancel, "link"));
  return fields;
}

// All rules and logs are personal even for shared calendars. Only the server
// supplies destinations and evaluates triggers. Do not expose webhook URLs.
export async function ruleCenter(state) {
  const body = modal("自动化中心");
  if (!state.calendars.length) {
    body.append(el("p", "请先创建或加入一本日历。"));
    return;
  }
  const user = state.user;
  const calendar = select(state.calendars.map((c) => [c.id, c.name])),
    view = el("div", undefined, "rules-view"),
    toolbar = el("div", undefined, "rule-toolbar");
  let log = false,
    revision = 0;
  const rules = action("我的规则", () => load(false)),
    history = action("投递记录", () => load(true)),
    refresh = action("刷新", () => load(log), "link");
  toolbar.append(rules, history, refresh);
  body.append(field("自动化日历", calendar), toolbar, view);
  calendar.onchange = () => run(() => load(log));
  async function load(showLog) {
    log = showLog;
    rules.setAttribute("aria-pressed", String(!log));
    history.setAttribute("aria-pressed", String(log));
    const ticket = ++revision,
      calendarId = calendar.value;
    const current = () => ticket === revision && body.contains(view) && view.isConnected;
    async function read(op, args = {}) {
      try {
        return await api("workspace", { op, calendarId, ...args }, { expectedUser: user.id });
      } catch (error) {
        if (!current()) return;
        if (!args.before || error.status === 403 || error.status === 404)
          view.replaceChildren(el("small", "无法读取。请检查网络及日历权限，再点击刷新。", "subtle"));
        throw error;
      }
    }
    view.replaceChildren(el("small", "正在读取…", "subtle"));
    if (showLog) {
      let before;
      const list = el("div", undefined, "planner-lines");
      const more = action("更早记录", nextPage);
      async function nextPage() {
        const response = await read("automation.log", before ? { before } : {});
        if (!current()) return;
        if (!before) {
          view.replaceChildren(list, more);
          if (!response.items?.length)
            list.append(
              el("p", "还没有投递记录。规则触发后，可以在这里查看摘要和投递结果。", "subtle"),
            );
        }
        for (const item of response.items || []) {
          const card = el("article", undefined, "planner-entry rule-log");
          const status = el("small", statuses[item.status] || item.status, "rule-badge");
          status.dataset.status = item.status;
          card.append(
            row(el("strong", item.name), status),
            el("span", item.summary, "pre-wrap"),
            el("small", timestamp(item.at) + " · 已尝试 " + item.attempts + " 次"),
          );
          list.append(card);
        }
        more.hidden = !response.more;
        if (response.more && (!response.nextBefore || (before && response.nextBefore >= before)))
          throw Error("无法读取下一页，请刷新记录");
        before = response.nextBefore;
      }
      return nextPage();
    }
    const result = await read("automation.list");
    if (!current()) return;
    const destinations = new Map([["inbox", "站内记录"]]);
    for (const d of result.destinations || []) if (d.id !== "inbox") destinations.set(d.id, d.name);
    const items = result.items || [];
    const edit = (
      rule = {
        id: uid(),
        version: 0,
        name: "",
        enabled: true,
        trigger: "change",
        time: "20:00",
        timeZone: zone,
        participantOnly: false,
        keyword: "",
        destination: "inbox",
      },
    ) => {
      const fields = editor(
        rule,
        destinations,
        async (data) => {
          await writeWorkspace(user, "automation.save", {
            calendarId,
            id: rule.id,
            baseVersion: rule.version,
            ...data,
          });
          if (!current()) return;
          message("自动化规则已保存");
          await load(false);
        },
        () => load(false),
      );
      view.replaceChildren(el("h3", rule.version ? "编辑规则" : "新建规则"), fields);
    };
    const add = action("新建规则", () => edit(), "primary");
    add.disabled = items.length >= 20;
    view.replaceChildren(row(add, el("small", items.length + " / 20 · 仅本人可见", "subtle")));
    if (!items.length)
      view.append(el("p", "日程有变动时获取通知，或定时查看明天的安排和本周工时。", "subtle"));
    for (const rule of items) {
      const card = el("article", undefined, "planner-entry rule-card");
      const status = el("small", rule.enabled ? "启用中" : "已暂停", "rule-badge");
      status.dataset.status = rule.enabled ? "sent" : "paused";
      const schedule = rule.trigger === "change" ? "" : " · " + rule.time + " " + rule.timeZone;
      card.append(
        row(el("strong", rule.name), status),
        el("span", (triggers.get(rule.trigger)?.[0] || rule.trigger) + schedule),
        el(
          "small",
          [
            destinations.get(rule.destination) || "目标已停用",
            rule.participantOnly ? "只看我参与的日程" : "全部日程",
            rule.keyword ? "含「" + rule.keyword + "」" : "",
          ]
            .filter(Boolean)
            .join(" · "),
        ),
      );
      if (rule.enabled && rule.nextAt)
        card.append(el("small", "下次执行 · " + timestamp(rule.nextAt, rule.timeZone)));
      card.append(
        row(
          action("编辑", () => edit(rule)),
          action(rule.enabled ? "暂停" : "启用", async () => {
            const {
              id,
              version,
              name,
              trigger,
              time,
              timeZone,
              keyword,
              participantOnly,
              destination,
            } = rule;
            await writeWorkspace(user, "automation.save", {
              calendarId,
              id,
              baseVersion: version,
              name,
              trigger,
              time,
              timeZone,
              keyword,
              participantOnly,
              destination,
              enabled: !rule.enabled,
            });
            if (current()) await load(false);
          }),
          action(
            "删除",
            async () => {
              if (!confirm("删除「" + rule.name + "」及其投递记录？尚未发送的通知也将取消。")) return;
              await writeWorkspace(user, "automation.delete", {
                calendarId,
                id: rule.id,
                baseVersion: rule.version,
              });
              if (current()) await load(false);
            },
            "danger",
          ),
        ),
      );
      view.append(card);
    }
  }
  return load(false);
}
