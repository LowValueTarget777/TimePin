import { action, api, command, el, plus, uid } from "./ui.js";
import { shiftLabel } from "./shift.js";

function description(event) {
  const { span, title, shift } = event;
  const dates =
    span.kind === "date"
      ? span.start +
        (plus(span.end, -1) !== span.start ? " 至 " + plus(span.end, -1) : "") +
        " · " +
        shiftLabel(shift)
      : span.start + " 至 " + span.end + " · " + span.zone;
  return [title, dates, event.location, event.repeat ? "重复日程" : ""].filter(Boolean).join(" · ");
}

export function conversationNote(reply, proposal) {
  const { record, batchId, code } = reply.result || {};
  const pending = reply.status === "confirmation";
  const data = {
    calendarId: proposal?.calendarId || record?.calendarId,
    op: proposal?.op,
    code,
    batchId,
    eventId: record?.id || proposal?.eventId,
    version: record?.version,
    deleted: record?.deleted,
    title: record?.event?.title || proposal?.event?.title,
    span: record?.event?.span || proposal?.event?.span,
  };
  return [pending ? "尚未执行的提案" : "操作回执", JSON.stringify(data), reply.text]
    .join(" ")
    .slice(0, 2000);
}

// Mirror Event.preserveLegacyDetails for the visual comparison only. A
// proposal that changes a title can omit untouched fields on older clients.
function effectiveEvent(old, candidate) {
  if (!old) return candidate;
  const event = { ...candidate };
  const details = [
    "location",
    "url",
    "notes",
    "labelId",
    "checklist",
    "countdown",
    "pinned",
    "reminderMinutes",
  ];
  if (
    !event.detailsVersion &&
    !details.some((key) => (key === "checklist" ? event[key]?.length : !!event[key]))
  )
    for (const key of details) event[key] = old[key];
  if (
    !event.shiftVersion &&
    !event.shift &&
    event.span.kind === "date" &&
    plus(event.span.start, 1) === event.span.end
  )
    event.shift = old.shift;
  if (
    event.repeat?.frequency === "monthly" &&
    old.repeat?.frequency === "monthly" &&
    event.repeat.weekOrdinal == null
  )
    event.repeat = { ...event.repeat, weekOrdinal: old.repeat.weekOrdinal };
  return event;
}

export async function eventProposal(books, user, proposal, signal) {
  const { calendarId, eventId, baseVersion, op } = proposal;
  const book = books.find((c) => c.id === calendarId);
  if (!book) throw Error("请重新选择日历");
  const title = { "event.create": "新增日程", "event.delete": "删除日程", "event.replace": "修改日程" }[
    op
  ];
  const detail = el("section", undefined, "planner-entry event-proposal");
  let old;
  if (op !== "event.create") {
    const { record } = await command(
      { op: "event.get", calendarId, eventId },
      { signal, expectedUser: user.id },
    );
    if (!record || record.deleted || record.version !== baseVersion)
      throw Error("日程已变更，请重新查询后核对");
    old = record.event;
    detail.append(el("small", "原日程 · v" + baseVersion), el("del", description(old)));
  }
  if (op === "event.delete")
    detail.append(el("strong", "将删除该日程，重复日程会一并删除所有日期。", "danger"));
  else {
    if (!proposal.event?.span || !proposal.event?.title) throw Error("提案缺少日程标题或日期");
    const event = effectiveEvent(old, proposal.event);
    detail.append(el("small", old ? "修改后" : "拟新增"), el("strong", description(event)));
    if (old) {
      const fields = {
        color: "颜色",
        countdown: "倒数日",
        notes: "备注",
        participants: "参与人",
        repeat: "重复规则",
        exceptions: "单次例外",
        reminderMinutes: "提醒",
        checklist: "清单",
        pinned: "置顶",
        url: "链接",
        shift: "班次",
        labelId: "标签",
      };
      for (const [key, name] of Object.entries(fields)) {
        const a = JSON.stringify(old[key] ?? null),
          b = JSON.stringify(event[key] ?? null);
        if (a !== b) detail.append(el("span", name + " · " + a + " → " + b));
      }
    }
  }
  return { title: title + " · " + book.name, detail };
}

// Use only the exact revision acknowledged by the server. Never regenerate
// an inverse event from the model's proposal or undo a subsequent edit.
export function addUndo(entry, user, proposal, result, previous, refresh, receipt) {
  if (!proposal || !result || (result.code && result.code !== "ok")) return;
  const { calendarId, op } = proposal;
  const { record, batchId } = result;
  const batch = op === "import.commit" && batchId;
  if (!batch && (!record || !["event.create", "event.replace", "event.delete"].includes(op))) return;
  const box = el("section", undefined, "planner-entry");
  const guard = { expectedUser: user.id };
  const preview = action(
    "预览撤销",
    async () => {
      const operationId = uid();
      let perform;
      if (batch) {
        const inspect = await command({ op: "import.undoPreview", calendarId, batchId }, guard);
        box.replaceChildren(receipt(inspect));
        if (!inspect.undo?.some((row) => ["removed", "restored"].includes(row.outcome))) return;
        perform = () => command({ op: "import.undo", calendarId, batchId, operationId }, guard);
      } else {
        const eventId = record.id,
          baseVersion = record.version;
        const ref = { eventId, baseVersion, calendarId, operationId };
        if (op === "event.create") {
          const current = await command({ op: "event.get", eventId, calendarId }, guard);
          if (current.record.version !== baseVersion) throw Error("这条日程后来已修改，已保留最新版本");
          box.replaceChildren(el("p", "将删除刚创建的日程 · " + description(record.event)));
          perform = () => command({ op: "event.delete", ...ref }, guard);
        } else {
          const history = await api("workspace", { op: "event.history", eventId, calendarId }, guard);
          const original = history.items.find(
            (item) => item.baseVersion === baseVersion && item.record.version === proposal.baseVersion,
          );
          if (!original) throw Error("修改前的版本已过期，或日程后来有变化。请查看历史版本。");
          box.replaceChildren(el("p", "将恢复为 · " + description(original.record.event)));
          perform = () =>
            api("workspace", { op: "event.restore", ...ref, revision: original.seq }, guard);
        }
      }
      box.append(
        action(
          "确认撤销",
          async () => {
            const undone = await perform();
            previous.content = conversationNote(
              { text: "已取得撤销回执", result: undone },
              { calendarId },
            );
            box.replaceChildren(el("b", "撤销结果"), receipt(undone));
            await refresh();
          },
          "danger",
        ),
      );
    },
    "link",
  );
  box.append(preview);
  entry.append(box);
}
