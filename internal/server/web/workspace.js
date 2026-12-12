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
  pair,
  plus,
  run,
  select,
  uid,
} from "./ui.js";
import { datePicker } from "./planner-view.js";
import { memberPicker } from "./member-picker.js";

const pending = new Map();
export const workspace = (op, values = {}) =>
  api("workspace", { op, ...values });
export async function readDirectory(op, calendarId) {
  const items = [];
  let before;
  do {
    const page = await workspace(op, {
      calendarId,
      ...(before ? { before } : {}),
    });
    items.push(...(page.items || []));
    const next = page.more ? page.nextBefore : undefined;
    if (next && before && next >= before) throw Error("无法读取下一页");
    before = next;
  } while (before);
  return items;
}
export async function writeWorkspace(user, op, values) {
  const key = JSON.stringify([user.id, op, values]);
  if (!pending.has(key)) pending.set(key, uid());
  try {
    const result = await api(
      "workspace",
      { op, ...values, operationId: pending.get(key) },
      { expectedUser: user.id },
    );
    pending.delete(key);
    return result;
  } catch (err) {
    if (err.status && err.status < 500) pending.delete(key);
    throw err;
  }
}
const readable = (state, id) =>
  state.calendars.filter((c) => !id || c.id === id);
const scopeSelect = (state, single = false) =>
  select([
    ...(single ? [] : [["", "全部可访问的日历"]]),
    ...state.calendars.map((c) => [c.id, c.name]),
  ]);
const lines = () => el("div", undefined, "planner-lines");
const textArea = (value = "") => Object.assign(el("textarea"), { value });
const noItems = (target, text) => target.append(el("p", text, "empty"));

// Each calendar has its own permission boundary and cursor. A new search invalidates an in-flight page.
function pages(results, more, fetchPage, compare, renderItem, empty) {
  let cursors = [],
    rows = [],
    sequence = 0;
  async function load(first, books) {
    const ticket = first ? ++sequence : sequence;
    if (first) {
      cursors = books.map((book) => ({ book }));
      rows = [];
      results.replaceChildren();
    }
    const page = await Promise.all(
      cursors.map(async (entry) => ({
        ...entry,
        result: await fetchPage(entry.book, entry.before),
      })),
    );
    if (ticket !== sequence || !results.isConnected) return;
    const next = [];
    for (const { book, result } of page) {
      for (const item of result.items || []) rows.push({ book, item });
      if (result.more && result.nextBefore)
        next.push({ book, before: result.nextBefore });
    }
    cursors = next;
    rows.sort(compare);
    results.replaceChildren(
      ...rows.map(({ book, item }) => renderItem(book, item)),
    );
    if (!rows.length) noItems(results, empty);
    more.hidden = !cursors.length;
  }
  more.hidden = true;
  more.onclick = () => run(() => load(false), more);
  return (books) => {
    more.hidden = true;
    return load(true, books);
  };
}

function fromRecord(book, record) {
  const event = record.event;
  return {
    eventId: record.id,
    calendarId: book.id,
    title: event.title,
    on: event.span.start.slice(0, 10),
    span: event.span,
  };
}
export function searchEvents(state, edit, { targetDate, copied } = {}) {
  const body = modal(targetDate ? "从历史日程复制" : "搜索日程");
  const cal = scopeSelect(state),
    text = input("search"),
    participant = input("text");
  const people = memberPicker(state.user, () => readable(state, cal.value).map(c => c.id), participant, "one");
  cal.addEventListener("change", people.clear);
  const labels = select([["", "全部标签"]]);
  const output = lines(),
    next = action("加载更多", () => {});
  let filter = {};
  const load = pages(
    output,
    next,
    async (book, before) => {
      const page = await workspace("event.search", {
        calendarId: book.id,
        ...filter,
        ...(before ? { before } : {}),
      });
      return targetDate
        ? {
            ...page,
            items: page.items.filter((record) => !record.event.repeat),
          }
        : page;
    },
    (a, b) => (b.item.addedAt || 0) - (a.item.addedAt || 0),
    (book, item) => {
      const result = action(
        "",
        async () => {
          if (!targetDate) return edit(fromRecord(book, item));
          await writeWorkspace(state.user, "event.copy", {
            calendarId: book.id,
            eventId: item.id,
            baseVersion: item.version,
            dates: [targetDate],
          });
          $("dialog").close();
          await copied();
          message("已复制到 " + targetDate);
        },
        "planner-entry",
      );
      result.append(
        el("b", item.event.title),
        el("small", book.name + " · " + item.event.span.start),
      );
      return result;
    },
    "没有符合条件的日程",
  );
  let labelQuery = 0;
  const updateLabels = async () => {
    const ticket = ++labelQuery;
    const entries = await Promise.all(
      readable(state, cal.value).map(async (c) => [
        c,
        await readDirectory("label.list", c.id),
      ]),
    );
    if (ticket !== labelQuery || !labels.isConnected) return;
    labels.replaceChildren(new Option("全部标签", ""));
    for (const [book, tags] of entries)
      for (const tag of tags)
        labels.add(
          new Option(
            tag.name + (cal.value ? "" : " · " + book.name),
            JSON.stringify([book.id, tag.id]),
          ),
        );
  };
  function search() {
    const [bookId, labelId] = labels.value ? JSON.parse(labels.value) : [];
    filter = {
      ...(text.value.trim() ? { text: text.value.trim() } : {}),
      ...(labelId ? { labelId } : {}),
      ...(participant.value.trim()
        ? { participantId: participant.value.trim() }
        : {}),
    };
    return load(
      readable(state, bookId || cal.value).filter(
        (book) => !targetDate || book.role !== "reader",
      ),
    );
  }
  cal.onchange = () =>
    run(async () => {
      await updateLabels();
      await search();
    });
  body.append(
    form(
      "搜索",
      search,
      field("标题或关键词", text),
      pair(field("搜索日历", cal), field("标签", labels)),
      field("参与人编号", participant),
      people.node,
    ),
    output,
    next,
  );
  return Promise.all([updateLabels(), search()]);
}

function brief(event) {
  if (!event) return "";
  const span = event.span;
  return [event.title, span?.start, span?.end].filter(Boolean).join(" · ");
}
const activityKinds = {
  "event.create": "创建日程",
  "event.replace": "修改日程",
  "event.delete": "删除日程",
  "event.restore": "恢复日程",
  "event.attend": "更新参与状态",
  "event.copy": "复制日程",
  "memo.save": "保存备忘",
  "memo.delete": "删除备忘",
  "memo.schedule": "安排备忘",
  "thread.post": "发表讨论",
  "thread.delete": "删除讨论",
  "event.split": "修改重复日程",
  "label.save": "保存标签",
  "label.delete": "删除标签",
  "import.commit": "导入日程",
  "import.undo": "撤销导入",
};
export function activity(state) {
  const body = modal("最新动态"),
    cal = scopeSelect(state),
    output = lines(),
    more = action("更早动态", () => {});
  const load = pages(
    output,
    more,
    (book, before) =>
      workspace("activity.list", {
        calendarId: book.id,
        ...(before ? { before } : {}),
      }),
    (a, b) => b.item.seq - a.item.seq,
    (book, item) => {
      const line = el("article", undefined, "planner-entry");
      line.append(
        el(
          "b",
          (item.actorName || item.actorId || "成员") +
            " · " +
            (activityKinds[item.kind] || item.kind),
        ),
        el(
          "small",
          book.name + " · " + new Date(item.at * 1000).toLocaleString(),
        ),
      );
      if (
        item.before &&
        item.after &&
        brief(item.before) !== brief(item.after)
      ) {
        line.append(
          el("del", brief(item.before)),
          el("span", brief(item.after)),
        );
      } else if (item.title || item.after || item.before)
        line.append(el("span", item.title || brief(item.after || item.before)));
      return line;
    },
    "最近没有日历动态",
  );
  cal.onchange = () => run(() => load(readable(state, cal.value)));
  body.append(field("活动日历", cal), output, more);
  return load(readable(state, ""));
}

export function manageLabels(state) {
  const body = modal("日历标签"),
    cal = scopeSelect(state, true),
    list = lines(),
    controls = el("div");
  body.append(field("日历", cal), list, controls);
  async function draw() {
    const id = cal.value;
    list.replaceChildren();
    controls.replaceChildren();
    if (!id) {
      noItems(list, "尚无可访问的日历");
      return;
    }
    const tags = await readDirectory("label.list", id);
    if (cal.value !== id || !list.isConnected) return;
    const manager = ["manager", "editor"].includes(
      state.calendars.find((c) => c.id === id)?.role,
    );
    const edit = (tag = {}) => {
      const name = input("text", tag.name || ""),
        color = input("color", tag.color || "#338077");
      name.required = true;
      controls.replaceChildren(
        form(
          "保存标签",
          async () => {
            await writeWorkspace(state.user, "label.save", {
              calendarId: id,
              ...(tag.id ? { id: tag.id } : {}),
              baseVersion: tag.version || 0,
              name: name.value.trim(),
              color: color.value,
            });
            await draw();
          },
          pair(field("标签名称", name), field("标签颜色", color)),
        ),
      );
      if (tag.id)
        controls.append(
          action(
            "删除标签",
            async () => {
              if (!confirm("删除标签「" + tag.name + "」？")) return;
              await writeWorkspace(state.user, "label.delete", {
                calendarId: id,
                id: tag.id,
                baseVersion: tag.version,
              });
              await draw();
            },
            "danger",
          ),
        );
    };
    for (const tag of tags) {
      const entry = el("div", undefined, "planner-tag"),
        swatch = el("span");
      if (/^#[0-9a-f]{6}$/i.test(tag.color))
        swatch.style.backgroundColor = tag.color;
      entry.append(swatch, el("strong", tag.name));
      if (manager) entry.append(action("编辑", () => edit(tag), "link"));
      list.append(entry);
    }
    if (!tags.length) noItems(list, "这本日历还没有标签");
    if (manager) controls.append(action("新建标签", () => edit(), "primary"));
  }
  cal.onchange = () => run(draw);
  return draw();
}

export function memoList(state, refresh, date, selectedCalendar) {
  const body = modal("共享备忘"),
    cal = scopeSelect(state, true),
    list = lines(),
    controls = el("div");
  if (selectedCalendar) cal.value = selectedCalendar;
  const more = action("更早的备忘", () => draw(cursor));
  let cursor;
  more.hidden = true;
  body.append(field("日历", cal), list, more, controls);
  async function draw(before) {
    const id = cal.value;
    if (!before) list.replaceChildren();
    controls.replaceChildren();
    more.hidden = true;
    if (!id) {
      noItems(list, "尚无可访问的日历");
      return;
    }
    const page = await workspace("memo.list", {
      calendarId: id,
      ...(before ? { before } : {}),
    });
    if (cal.value !== id || !list.isConnected) return;
    const items = page.items || [];
    cursor = page.nextBefore;
    more.hidden = !page.more;
    const role = state.calendars.find((c) => c.id === id)?.role;
    function open(memo = {}) {
      const name = input("text", memo.title || ""),
        notes = textArea(memo.notes || "");
      name.required = true;
      const auth = {
        calendarId: id,
        ...(memo.id ? { id: memo.id } : {}),
        baseVersion: memo.version || 0,
      };
      const canWrite =
        role === "manager" ||
        role === "editor" ||
        (role === "contributor" &&
          (!memo.id || memo.creatorId === state.user.id));
      const box = modal(memo.id ? "备忘详情" : "新建备忘");
      const back = () => memoList(state, refresh, date, id);
      box.append(action("‹ 共享备忘", back, "link"));
      if (!canWrite) {
        box.append(el("h3", memo.title), el("p", memo.notes, "pre-wrap"));
        return;
      }
      box.append(
        form(
          "保存备忘",
          async () => {
            await writeWorkspace(state.user, "memo.save", {
              ...auth,
              title: name.value.trim(),
              notes: notes.value.trim(),
            });
            await back();
          },
          field("标题", name),
          field("备注", notes),
        ),
      );
      if (memo.id) {
        const target = input("date", date);
        target.required = true;
        box.append(
          block(
            "安排为日程",
            form(
              "安排到这一天",
              async () => {
                await writeWorkspace(state.user, "memo.schedule", {
                  ...auth,
                  span: {
                    kind: "date",
                    start: target.value,
                    end: plus(target.value, 1),
                  },
                });
                await refresh();
                await back();
              },
              field("安排日期", target),
            ),
          ),
          action(
            "删除备忘",
            async () => {
              if (confirm("删除这条备忘？")) {
                await writeWorkspace(state.user, "memo.delete", auth);
                await back();
              }
            },
            "danger",
          ),
        );
      }
    }
    for (const memo of items) {
      const button = action("", () => open(memo), "planner-entry");
      button.append(el("b", memo.title), el("small", memo.notes));
      list.append(button);
    }
    if (!list.childElementCount) noItems(list, "尚无待安排的备忘");
    if (role !== "reader")
      controls.append(action("新建备忘", () => open(), "primary"));
  }
  cal.onchange = () => run(draw);
  return draw();
}

export function copyDates(state, book, record, date, refresh, sunday) {
  const body = modal("复制到多个日期");
  let dates = [];
  const summary = el("p", "选择目标日期，最多 30 天", "subtle");
  const save = action(
    "确认复制",
    async () => {
      if (!dates.length) throw Error("请选择目标日期");
      await writeWorkspace(state.user, "event.copy", {
        calendarId: book.id,
        eventId: record.id,
        baseVersion: record.version,
        dates,
      });
      $("dialog").close();
      await refresh();
      message("已复制到 " + dates.length + " 个日期");
    },
    "primary",
  );
  save.disabled = true;
  body.append(
    el("strong", record.event.title),
    datePicker(
      date,
      (next) => {
        dates = next;
        save.disabled = !dates.length;
        summary.textContent = "已选择 " + dates.length + " 天";
      },
      { maximum: 30, sunday },
    ),
    summary,
    save,
  );
}

export function browserReminderOptions(id) {
  let saved;
  try {
    saved = JSON.parse(localStorage.getItem("timepin.reminderOptions." + id));
  } catch {}
  return {
    minutes:
      Number.isInteger(saved?.minutes) &&
      saved.minutes >= 0 &&
      saved.minutes <= 10080
        ? saved.minutes
        : 15,
    muted: Array.isArray(saved?.muted) ? saved.muted : [],
  };
}
export async function notificationSettings(state) {
  const values = await workspace("notification.detail"),
    body = modal("日程提醒");
  const involved = input("checkbox");
  involved.checked = values.participantsOnly;
  const digest = input("time", values.digestTime || "");
  const device = browserReminderOptions(state.user.id);
  const minutes = input("number", device.minutes);
  Object.assign(minutes, { min: "0", max: "10080", step: "1", required: true });
  const books = el("fieldset", undefined, "chat-scope");
  books.append(el("legend", "在此浏览器提醒的日历"));
  const choices = el("div", undefined, "scope-books"),
    checks = [];
  for (const book of state.calendars) {
    const check = input("checkbox");
    check.checked = !device.muted.includes(book.id);
    checks.push([book.id, check]);
    const label = el("label");
    label.append(check, el("span", book.name));
    choices.append(label);
  }
  books.append(choices);
  const localKey = "timepin.notifications." + state.user.id,
    desktop = input("checkbox"),
    enabled = input("checkbox");
  const previous = localStorage.getItem(localKey);
  enabled.checked = ["page", "yes"].includes(previous);
  desktop.checked = previous === "yes";
  desktop.disabled = !("Notification" in window);
  enabled.onchange = () => {
    desktop.disabled = !enabled.checked || !("Notification" in window);
  };
  enabled.onchange();
  body.append(
    form(
      "保存提醒设置",
      async () => {
        if (
          enabled.checked &&
          desktop.checked &&
          !desktop.disabled &&
          Notification.permission !== "granted" &&
          (await Notification.requestPermission()) !== "granted"
        )
          throw Error("浏览器尚未允许桌面通知");
        await writeWorkspace(state.user, "notification.save", {
          participantsOnly: involved.checked,
          digestTime: digest.value,
        });
        localStorage.setItem(
          localKey,
          !enabled.checked
            ? "no"
            : desktop.checked && !desktop.disabled
              ? "yes"
              : "page",
        );
        localStorage.setItem(
          "timepin.reminderOptions." + state.user.id,
          JSON.stringify({
            minutes: Number(minutes.value),
            muted: checks.filter(([, box]) => !box.checked).map(([id]) => id),
          }),
        );
        window.dispatchEvent(new Event("timepin-notifications"));
        $("dialog").close();
        message("提醒设置已保存");
      },
      field("只提醒我参加的日程", involved),
      field("每日摘要时间（留空关闭）", digest),
      field("在此浏览器前台显示日程提醒", enabled),
      field("同时显示系统桌面通知", desktop),
      field("浏览器默认提前分钟数（全天日程按 09:00 提醒）", minutes),
      books,
    ),
  );
}
