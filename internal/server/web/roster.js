import {
  action,
  day,
  el,
  field,
  form,
  input,
  local,
  modal,
  monthGrid,
  monthName,
  monthStart,
  pair,
  plus,
  row,
  run,
  select,
  uid,
} from "./ui.js";
import { shiftFields, shiftLabel } from "./shift.js";
import { timeZoneSelect } from "./event.js";
import { readDirectory, workspace, writeWorkspace } from "./workspace.js";
import { batchReview, rosterSource } from "./roster-batch.js";

function number(n, min, max) {
  return Object.assign(input("number", n), { min, max, required: true });
}

function templateEditor(state, calendarId, original, saved) {
  const name = input("text", original?.name || ""),
    color = input("color", original?.color || "#31866b"),
    shift = shiftFields(original?.shift, timeZoneSelect),
    reminders = input("text", (original?.reminderMinutes ?? [30]).join(", ")),
    reminderField = field("提前提醒（分钟）", reminders);
  reminderField.append(el("small", "多个时间用逗号分隔，留空不提醒。", "subtle"));
  const update = () => (reminderField.hidden = shift.kind.value !== "work");
  shift.kind.addEventListener("change", update);
  update();
  name.required = true;
  name.maxLength = 80;
  name.placeholder = "例如 夜班";
  const id = original?.id || uid();
  const editor = form(
    "保存模板",
    async () => {
      const spec = shift.value();
      const marks =
        spec.kind === "rest" || !reminders.value.trim()
          ? []
          : reminders.value
              .trim()
              .split(/[，,]/)
              .map((v) => (/^\d+$/.test(v.trim()) ? Number(v) : NaN));
      if (
        marks.length > 8 ||
        marks.some((m) => !Number.isInteger(m) || m < 0 || m > 40320) ||
        new Set(marks).size !== marks.length
      )
        throw Error("请填写最多 8 个不同的提前分钟数，范围为 0 至 40320");
      const result = await writeWorkspace(state.user, "shift.save", {
        calendarId,
        id,
        baseVersion: original?.version || 0,
        name: name.value.trim(),
        color: color.value,
        shift: spec,
        reminderMinutes: marks,
      });
      if (editor.isConnected) await saved(result.id);
    },
    pair(field("模板名称", name), field("班次颜色", color)),
    shift.fields,
    reminderField,
  );
  return editor;
}

function rangePicker(date) {
  const start = input("date", date);
  const last = local(date);
  last.setMonth(last.getMonth() + 1, 0);
  const end = input("date", day(last));
  start.required = end.required = true;
  return {
    node: pair(field("起始日期", start), field("结束日期（含）", end)),
    value() {
      const first = start.value,
        last = end.value;
      if (!first || !last || first > last || last > plus(first, 365))
        throw Error("请选择 1 至 366 天内的日期范围");
      return { start: first, end: plus(last, 1) };
    },
  };
}

function statsPanel(calendarId, date, holidayDates) {
  const range = rangePicker(monthStart(date)),
    daily = number(480, 1, 1440),
    result = el("div", undefined, "roster-stats");
  const hours = (m) => Math.floor(m / 60) + " 小时" + (m % 60 ? " " + (m % 60) + " 分" : "");
  let epoch = 0;
  const box = form(
    "统计工时",
    async () => {
      const ticket = ++epoch,
        { start, end } = range.value(),
        today = day(new Date());
      const from = today >= start && today < end ? today : start;
      const holidays = Object.keys(holidayDates).filter(
        (d) => d >= start && d < end && !holidayDates[d].includes("调休上班"),
      );
      const stats = await workspace("shift.stats", {
        calendarId,
        start,
        end,
        from,
        standardMinutes: daily.valueAsNumber,
        holidayDates: holidays,
      });
      if (ticket !== epoch || !box.isConnected) return;
      result.replaceChildren();
      for (const [label, value] of [
        ["实际工时", hours(stats.workMinutes)],
        ["加班时长", hours(stats.overtimeMinutes)],
        ["节假日工时", hours(stats.holidayMinutes)],
        ["跨夜班次", stats.nightShifts + " 班"],
        ["工作天数", stats.workDays + " 天"],
        ["休息天数", stats.restDays + " 天"],
        [
          "距下次休息（从 " + from + " 起）",
          stats.daysUntilRest < 0 ? "区间内未排休" : stats.daysUntilRest + " 天",
        ],
      ]) {
        const cell = el("div", undefined, "planner-entry");
        cell.append(el("small", label), el("strong", value));
        result.append(cell);
      }
    },
    range.node,
    field("每日标准工时（分钟）", daily),
    el(
      "small",
      "仅统计已提交的班次。跨夜计入上班日，扣除休息分钟，同日累计超过标准的部分计入加班。节假日沿用月历地区设置。",
      "subtle",
    ),
  );
  box.oninput = () => {
    epoch++;
    result.replaceChildren();
  };
  const wrap = el("div");
  wrap.append(box, result);
  return wrap;
}

export function roster(state, refresh, date, holidayDates) {
  const body = modal("班表与工时");
  if (!state.calendars.length) {
    body.append(el("p", "请先创建或加入日历"));
    return;
  }
  const calendar = select(state.calendars.map((c) => [c.id, c.name])),
    tabs = el("div", undefined, "row roster-tabs"),
    view = el("div", undefined, "roster-body"),
    source = rosterSource(),
    review = batchReview(refresh),
    assignments = new Map();
  let tab = "排班",
    month = monthStart(date),
    selected,
    generation = 0;
  const current = () => state.calendars.find((c) => c.id === calendar.value);
  const canManage = () => ["editor", "manager"].includes(current().role);
  const cycle = [];
  body.append(field("排班日历", calendar), tabs, view);
  calendar.onchange = () =>
    run(async () => {
      assignments.clear();
      cycle.length = 0;
      selected = undefined;
      await render();
    });
  source.name.oninput = review.reset;

  async function render() {
    const ticket = ++generation,
      calendarId = calendar.value;
    review.reset();
    if (current().role === "reader") tab = "统计";
    tabs.replaceChildren();
    for (const key of ["排班", "模板", "统计"]) {
      if (current().role === "reader" && key === "排班") continue;
      const button = action(key, () => {
        tab = key;
        return render();
      });
      button.setAttribute("aria-pressed", String(key === tab));
      tabs.append(button);
    }
    if (tab === "统计") {
      view.replaceChildren(statsPanel(calendarId, date, holidayDates));
      return;
    }
    view.replaceChildren(el("p", "正在读取模板…", "subtle"));
    const templates = await readDirectory("shift.list", calendarId);
    if (!view.isConnected || ticket !== generation) return;
    view.replaceChildren();
    const edit = (original) => {
      view.replaceChildren(
        templateEditor(state, calendarId, original, async (id) => {
          selected = id;
          tab = "排班";
          await render();
        }),
        action("取消", render, "link"),
      );
    };
    if (tab === "模板" || !templates.length) {
      if (!templates.length)
        view.append(
          el(
            "p",
            canManage()
              ? "先建一个工作或休息模板，就可以按日期排班。"
              : "请联系日历管理员或编辑添加班次模板。",
          ),
        );
      if (canManage()) view.append(action("新建模板", () => edit(), "primary"));
      for (const t of templates) {
        const entry = el("div", undefined, "planner-entry");
        entry.append(
          el("strong", t.name),
          el("small", shiftLabel(t.shift) + (t.shift.zone ? " · " + t.shift.zone : "")),
        );
        if (canManage())
          entry.append(
            row(
              action("编辑模板", () => edit(t)),
              action(
                "删除模板",
                async () => {
                  if (!confirm("删除模板「" + t.name + "」？已写入的日程会保留。")) return;
                  await writeWorkspace(state.user, "shift.delete", {
                    calendarId,
                    id: t.id,
                    baseVersion: t.version,
                  });
                  if (entry.isConnected) await render();
                },
                "danger",
              ),
            ),
          );
        view.append(entry);
      }
      return;
    }
    const get = (id) => templates.find((t) => t.id === id);
    if (!get(selected)) selected = templates[0].id;
    for (const [d, id] of assignments) if (!get(id)) assignments.delete(d);
    if (cycle.some((id) => !get(id))) cycle.length = 0;
    const choices = row(),
      grid = el("div", undefined, "picker-grid roster-grid"),
      heading = el("strong"),
      count = el("small", "", "subtle");
    function choose() {
      choices.replaceChildren();
      for (const t of templates) {
        const b = action(
          t.name,
          () => {
            selected = t.id;
            choose();
          },
          "shift-chip",
        );
        b.title = shiftLabel(t.shift);
        b.style.setProperty("--shift", t.color);
        b.setAttribute("aria-pressed", String(selected === t.id));
        choices.append(b);
      }
    }
    function paint() {
      grid.replaceChildren();
      heading.textContent = monthName(month);
      count.textContent = "待排 " + assignments.size + " 天 · 再点同一班次可取消";
      for (const day of state.sundayFirst ? "日一二三四五六" : "一二三四五六日")
        grid.append(el("span", day));
      for (const d of monthGrid(month, state.sundayFirst)) {
        if (monthStart(d) !== month) {
          grid.append(el("span"));
          continue;
        }
        const assigned = get(assignments.get(d));
        const b = action(String(Number(d.slice(-2))), () => {
          if (assigned?.id === selected) assignments.delete(d);
          else assignments.set(d, selected);
          review.reset();
          paint();
          grid.querySelector('[aria-label="' + d + '"]')?.focus({ preventScroll: true });
        });
        b.setAttribute("aria-label", d);
        b.setAttribute("aria-pressed", String(!!assigned));
        b.append(el("small", assigned?.name || "　"));
        if (assigned) {
          b.style.setProperty("--shift", assigned.color);
          b.title = assigned.name + " · " + shiftLabel(assigned.shift);
        }
        grid.append(b);
      }
    }
    function move(offset) {
      const d = local(month);
      d.setMonth(d.getMonth() + offset);
      month = day(d);
      paint();
    }
    const picker = el("section", undefined, "planner-picker");
    picker.append(
      row(
        action("上月", () => move(-1)),
        heading,
        action("下月", () => move(1)),
      ),
      grid,
    );
    const loop = el("details", undefined, "event-details"),
      pattern = el("p", "", "subtle"),
      add = row(),
      range = rangePicker(date);
    const show = () =>
      (pattern.textContent = cycle.length
        ? cycle.map((id) => get(id).name).join(" → ")
        : "按顺序点选班次，重复点击可连续安排相同班次。");
    for (const t of templates)
      add.append(
        action("＋ " + t.name, () => {
          if (cycle.length >= 366) throw Error("一个周期最多 366 天");
          cycle.push(t.id);
          show();
        }),
      );
    add.append(
      action(
        "撤回一步",
        () => {
          cycle.pop();
          show();
        },
        "link",
      ),
    );
    show();
    loop.append(
      el("summary", "循环排班"),
      form(
        "填入待排日期",
        () => {
          if (!cycle.length) throw Error("请先点选循环顺序");
          const { start, end } = range.value();
          let i = 0;
          for (let d = start; d < end; d = plus(d, 1)) assignments.set(d, cycle[i++ % cycle.length]);
          month = monthStart(start);
          review.reset();
          paint();
          loop.open = false;
        },
        add,
        pattern,
        range.node,
      ),
    );
    choose();
    paint();
    view.append(
      el("small", "先选班次，再点日期。不会覆盖手动改过的日程。", "subtle"),
      choices,
      loop,
      picker,
      count,
      source.label,
      row(
        action(
          "预览排班",
          () =>
            review.preview(
              calendarId,
              source.value(),
              [...assignments.keys()].sort().map((d) => {
                const t = get(assignments.get(d));
                return {
                  externalId: d,
                  event: {
                    title: t.name,
                    color: t.color,
                    span: { kind: "date", start: d, end: plus(d, 1) },
                    shift: t.shift,
                    shiftVersion: 1,
                    reminderMinutes: t.reminderMinutes,
                  },
                };
              }),
            ),
          "primary",
        ),
        action(
          "清空待排",
          () => {
            assignments.clear();
            review.reset();
            paint();
          },
          "link",
        ),
      ),
      review.node,
    );
  }
  return render();
}
