import { $, action, command, el, field, input, message, row, uid } from "./ui.js";
import { shiftLabel } from "./shift.js";

export function rosterSource() {
  const name = input("text", "default");
  name.maxLength = 64;
  name.required = true;
  name.pattern = "[A-Za-z0-9]{1,64}";
  const label = field("班表编号", name);
  label.append(
    el(
      "small",
      "同一日历、编号和日期只保留一个班次。不同人的班表请用不同编号（英文字母或数字）。",
      "subtle",
    ),
  );
  return {
    label,
    name,
    value() {
      if (!name.checkValidity()) throw Error("班表编号请填写 1 至 64 个英文字母或数字");
      return "roster-" + name.value;
    },
  };
}

const outcomeNames = {
  created: "新增",
  updated: "更新",
  unchanged: "跳过",
  forbidden: "权限不足，保留原日程",
  conflict: "已被修改，保留原日程",
};
function description(event) {
  const clock = event.shift
    ? shiftLabel(event.shift)
    : event.span.kind === "timed"
      ? event.span.start.slice(11, 16) + " – " + event.span.end.slice(11, 16)
      : "全天";
  const extra = event.shift?.breakMinutes ? " · 休息 " + event.shift.breakMinutes + " 分" : "";
  const reminders = event.reminderMinutes?.length
    ? " · 提前 " + event.reminderMinutes.join("/") + " 分"
    : "";
  return event.title + " · " + clock + extra + reminders;
}
function counts(rows) {
  const totals = new Map();
  for (const r of rows) totals.set(r.outcome, (totals.get(r.outcome) || 0) + 1);
  return [...totals].map(([k, n]) => (outcomeNames[k] || k) + " " + n).join(" · ");
}

// Shared by manual scheduling and both image recognition modes. Changing any
// input invalidates both the preview and its write operation.
export function batchReview(refresh) {
  const node = el("div", undefined, "roster-review");
  let epoch = 0;
  function reset() {
    epoch++;
    node.replaceChildren();
  }
  async function preview(calendarId, source, entries) {
    reset();
    if (!entries.length) throw Error("请至少选择一条日程");
    if (new Set(entries.map((e) => e.externalId)).size !== entries.length)
      throw Error("同一天有多个班次，请取消重复勾选或修改日期");
    const ticket = epoch;
    const payload = {
      calendarId,
      operationId: uid(),
      batch: { source, rows: entries },
    };
    const result = await command({ ...payload, op: "import.preview" });
    if (!node.isConnected || ticket !== epoch) return;
    const list = el("div", undefined, "planner-lines roster-diffs");
    const rows = [];
    let skipped = 0;
    for (const r of result.rows) {
      const entry = entries[r.index],
        event = entry.event;
      const allowed = ["created", "updated", "unchanged"].includes(r.outcome);
      if (allowed) rows.push({ ...entry, baseVersion: r.baseVersion });
      else skipped++;
      const item = el("div", undefined, "planner-entry");
      item.append(
        el(
          "strong",
          event.span.start.slice(0, 10) + " · " + (outcomeNames[r.outcome] || r.outcome),
          allowed ? "" : "danger",
        ),
        el("span", description(event)),
      );
      if (r.outcome === "updated" || r.outcome === "conflict") {
        const compare = action(
          "查看原日程",
          async () => {
            const { record } = await command({ op: "event.get", calendarId, eventId: r.eventId });
            compare.replaceWith(
              el("small", record.deleted ? "原日程已删除" : "原日程 · " + description(record.event)),
            );
          },
          "link",
        );
        item.append(compare);
      }
      list.append(item);
    }
    const info = el("small", counts(result.rows), "subtle");
    node.append(el("strong", "已预览 " + entries.length + " 条"), info, list);
    if (!rows.length || result.rows.every((r) => !["created", "updated"].includes(r.outcome))) {
      node.scrollIntoView({ block: "nearest" });
      return;
    }
    const commit = action(
      "确认导入",
      async () => {
        if (ticket !== epoch) return;
        const result = await command({ ...payload, op: "import.commit", batch: { source, rows } });
        commit.remove();
        const summary = counts(result.rows) + (skipped ? " · 保留 " + skipped : "");
        if (node.isConnected && ticket === epoch) {
          if (result.rows.some((r) => r.outcome === "conflict" || r.outcome === "forbidden")) {
            node.replaceChildren(
              el("p", summary),
              el("small", "确认前有变化的日期已保留原日程，请重新预览。"),
            );
          } else $("dialog").close();
        }
        await refresh();
        message(summary);
      },
      "primary",
    );
    node.append(row(commit));
    node.scrollIntoView({ block: "nearest" });
  }
  return { node, preview, reset };
}
