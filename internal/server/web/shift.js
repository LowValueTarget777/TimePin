import { el, field, input, pair, select, zone } from "./ui.js";

export function shiftLabel(shift) {
  if (!shift) return "全天";
  if (shift.kind === "rest") return "休息";
  const night = shift.end < shift.start ? "次日 " : "";
  return shift.start + " – " + night + shift.end;
}

// Shared by template editors and single-day adjustments. Event reminders live
// in the existing details panel so changes there affect this shift only.
export function shiftFields(initial, zonePicker, allowClear = false) {
  const kind = select(
    [["work", "工作"], ["rest", "休息"], ...(allowClear ? [["none", "普通全天日程"]] : [])],
    initial?.kind || "work",
  );
  const start = input("time", initial?.start || "09:00"),
    end = input("time", initial?.end || "18:00"),
    pause = input("number", initial?.breakMinutes ?? 0),
    tz = zonePicker(initial?.zone || zone),
    time = el("div", undefined, "fields"),
    fields = el("div", undefined, "fields");
  start.required = end.required = pause.required = true;
  pause.min = 0;
  pause.max = 1439;
  time.append(
    pair(field("上班时间", start), field("下班时间", end)),
    pair(field("休息分钟", pause), field("班次时区", tz)),
    el("small", "下班早于上班时，按次日下班计算。提醒以班次开始时间为准。", "subtle"),
  );
  fields.append(field("班次类型", kind), time);
  function show() {
    time.hidden = kind.value !== "work";
    for (const n of [start, end, pause, tz]) n.disabled = time.hidden;
  }
  kind.onchange = show;
  show();
  function value() {
    if (kind.value === "none") return undefined;
    if (kind.value === "rest") return { kind: "rest" };
    const minutes = (text) => Number(text.slice(0, 2)) * 60 + Number(text.slice(3));
    const duration = (minutes(end.value) - minutes(start.value) + 1440) % 1440;
    if (!duration || duration <= pause.valueAsNumber)
      throw Error("上下班时间不能相同，休息时长须短于班次");
    return {
      kind: "work",
      start: start.value,
      end: end.value,
      breakMinutes: pause.valueAsNumber,
      zone: tz.value,
    };
  }
  return { fields, kind, value };
}
