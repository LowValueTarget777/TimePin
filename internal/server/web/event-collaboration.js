import { memberPicker } from "./member-picker.js";
import {
  $,
  action,
  block,
  command,
  day,
  el,
  field,
  form,
  input,
  modal,
  pair,
  plus,
  row,
  run,
  select,
  zone,
} from "./ui.js";
import {
  copyDates,
  readDirectory,
  workspace,
  writeWorkspace,
} from "./workspace.js";

export function richFields(event, bookId, selectColor) {
  const details = el("details", undefined, "event-details");
  details.append(el("summary", "标签、提醒与更多详情"));
  const fields = el("div", undefined, "fields");
  const location = input("text", event.location || ""),
    url = input("url", event.url || "");
  const notes = Object.assign(el("textarea"), { value: event.notes || "" });
  location.maxLength = 500;
  url.maxLength = 2048;
  notes.maxLength = 8192;
  const tag = select(
    [
      ["", "无标签"],
      ...(event.labelId ? [[event.labelId, event.labelId]] : []),
    ],
    event.labelId || "",
  );
  const pin = input("checkbox"),
    countdown = input("checkbox");
  pin.checked = !!event.pinned;
  countdown.checked = !!event.countdown;
  const reminders = select(
    [
      ["inherit", "跟随默认设置"],
      ["custom", "设置提前时间"],
      ["none", "不提醒"],
    ],
    event.reminderMinutes === undefined
      ? "inherit"
      : event.reminderMinutes.length
        ? "custom"
        : "none",
  );
  const minutes = input("text", (event.reminderMinutes || []).join(", "));
  minutes.placeholder = "例如 10, 30, 1440";
  const schedule = field("提前分钟数（逗号分隔）", minutes);
  function showReminders() {
    schedule.hidden = reminders.value !== "custom";
  }
  reminders.onchange = showReminders;
  showReminders();
  const checklist = el("div", undefined, "check-items");
  function addItem(item = {}) {
    if (checklist.childElementCount >= 64) throw Error("清单最多包含 64 项");
    const check = input("checkbox");
    check.checked = !!item.done;
    check.setAttribute("aria-label", "已完成");
    const name = input("text", item.text || "");
    name.maxLength = 256;
    name.setAttribute("aria-label", "清单项目");
    const line = row(
      check,
      name,
      action("移除", () => line.remove(), "link"),
    );
    checklist.append(line);
  }
  for (const item of event.checklist || []) addItem(item);
  fields.append(
    pair(field("标签", tag), field("地点", location)),
    field("网址", url),
    field("备注", notes),
    pair(field("置顶日程", pin), field("显示倒数", countdown)),
    field("事件提醒", reminders),
    schedule,
    block(
      "待办清单",
      checklist,
      action("添加清单项", () => addItem()),
    ),
  );
  details.append(fields);
  let loaded;
  async function tags(reset = false) {
    if (reset) {
      tag.replaceChildren(new Option("无标签", ""));
      loaded = null;
    }
    const id = bookId();
    if (!details.open || loaded === id) return;
    const labels = await readDirectory("label.list", id);
    if (!tag.isConnected || bookId() !== id) return;
    const selected = tag.value;
    tag.replaceChildren(
      new Option("无标签", ""),
      ...labels.map((t) => new Option(t.name, t.id)),
    );
    tag.value = selected;
    tag.onchange = () => {
      const selectedLabel = labels.find((label) => label.id === tag.value);
      if (selectedLabel) selectColor(selectedLabel.color);
    };
    loaded = id;
  }
  details.ontoggle = () => run(() => tags());
  function values() {
    const data = {};
    if (location.value.trim()) data.location = location.value.trim();
    if (url.value.trim()) {
      const parsed = new URL(url.value);
      if (!["https:", "http:"].includes(parsed.protocol))
        throw Error("网址应使用 https 或 http");
      data.url = parsed.href;
    }
    if (notes.value.trim()) data.notes = notes.value.trim();
    if (tag.value) data.labelId = tag.value;
    if (pin.checked) data.pinned = true;
    if (countdown.checked) data.countdown = true;
    if (reminders.value === "none") data.reminderMinutes = [];
    if (reminders.value === "custom") {
      const chunks = minutes.value.split(/[,，]/).map((v) => v.trim());
      if (chunks.some((v) => !/^\d+$/.test(v)))
        throw Error("请填写整数分钟数，用逗号分隔");
      data.reminderMinutes = [...new Set(chunks.map(Number))];
      if (
        data.reminderMinutes.length > 8 ||
        data.reminderMinutes.some((m) => m > 40320)
      )
        throw Error("最多设置 8 次提醒，每次可提前 0 至 40320 分钟");
    }
    const items = [...checklist.children].map((line) => ({
      text: line.querySelector("[type=text]").value.trim(),
      done: line.querySelector("[type=checkbox]").checked,
    }));
    if (items.some((item) => !item.text))
      throw Error("请填写清单项目或移除空行");
    if (items.length) data.checklist = items;
    return data;
  }
  return { details, values, calendarChanged: () => run(() => tags(true)) };
}

function instants(span) {
  return span.kind === "date"
    ? [span.start, span.end].map((d) => new Date(d + "T00:00:00").getTime())
    : [Date.parse(span.start), Date.parse(span.end)];
}
export function markVisibleConflicts(events, userId) {
  if (!userId) return;
  const attended = events
    .filter((e) => e.participants?.includes(userId))
    .map((event) => {
      const [start, end] = instants(event.span);
      return { event, start, end };
    })
    .sort((a, b) => a.start - b.start || b.end - a.end);
  let longest;
  for (const next of attended) {
    if (longest && next.start < longest.end) {
      next.event.conflict = true;
      longest.event.conflict = true;
    }
    if (!longest || next.end >= longest.end) longest = next;
  }
}
export async function conflicts(state, item, target) {
  const [start, end] = instants(item.span);
  const window = {
    start: day(new Date(start)),
    end: plus(day(new Date(end - 1)), 1),
    zone,
    participantId: state.user.id,
  };
  const lists = await Promise.all(
    state.calendars.map(async (book) =>
      (
        await command({ op: "event.query", calendarId: book.id, window })
      ).occurrences
        .filter(
          (i) =>
            !(
              book.id === item.calendarId &&
              i.eventId === item.eventId &&
              i.on === item.on
            ),
        )
        .filter((i) => {
          const [a, b] = instants(i.span);
          return a < end && start < b;
        })
        .map((i) => book.name + " · " + i.title),
    ),
  );
  if (!target.isConnected) return;
  const overlaps = lists.flat();
  target.textContent = overlaps.length
    ? "时间重叠：" + overlaps.join("、")
    : "与我参加的其他日程没有时间重叠";
}

export function appendActions(
  body,
  state,
  book,
  record,
  item,
  refresh,
  date,
  editable,
  reopen,
) {
  const event = record.event;
  const joined = (event.participants || []).includes(state.user.id);
  const status = el("p", "", "subtle");
  const tools = row(
    action(joined ? "退出此日程" : "参加此日程", async () => {
      await writeWorkspace(state.user, "event.attend", {
        calendarId: book.id,
        eventId: record.id,
        baseVersion: record.version,
        joined: !joined,
      });
      await refresh();
      await reopen();
    }),
    action("查看撞期", () => conflicts(state, item, status)),
    action("已读确认", async () =>
      (await import("./collaboration.js")).readers(state, book, record, reopen)),
    action("讨论与附件", () => threadView(state, book, record, reopen)),
  );
  if (!event.repeat && book.role !== "reader")
    tools.append(
      action("复制到多个日期", () =>
        copyDates(state, book, record, date, refresh, state.sundayFirst),
      ),
    );
  const wrap = block("协作", tools, status);
  body.append(wrap);
  if (joined) run(() => conflicts(state, item, status));
  if (!editable) {
    if (event.labelId) {
      const tag = el("span");
      body.append(tag);
      run(async () => {
        const found = (await readDirectory("label.list", book.id)).find(
          (label) => label.id === event.labelId,
        );
        if (found && tag.isConnected) tag.textContent = "标签 · " + found.name;
      });
    }
    for (const [key, label] of [
      ["location", "地点"],
      ["notes", "备注"],
    ])
      if (event[key])
        body.append(block(label, el("p", event[key], "pre-wrap")));
    if (/^https?:\/\//i.test(event.url || "")) {
      const link = el("a", event.url);
      link.href = event.url;
      link.rel = "noreferrer noopener";
      link.target = "_blank";
      body.append(block("网址", link));
    }
    if (event.checklist?.length)
      body.append(
        block(
          "待办清单",
          ...event.checklist.map((i) =>
            el("p", (i.done ? "☑ " : "☐ ") + i.text),
          ),
        ),
      );
    if (event.countdown) body.append(el("p", countdownText(item.on), "subtle"));
    if (event.pinned) body.append(el("p", "已置顶", "subtle"));
  }
}
export function countdownText(date, today = day(new Date())) {
  const delta =
    (Date.parse(date + "T00:00:00Z") - Date.parse(today + "T00:00:00Z")) /
    86400000;
  return delta === 0
    ? "就在今天"
    : delta > 0
      ? "还有 " + delta + " 天"
      : "已经 " + -delta + " 天";
}

export function readData(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result);
    reader.onerror = () => reject(Error("无法读取所选文件"));
    reader.readAsDataURL(file);
  });
}
function saveFile(file) {
  const raw = atob(file.data),
    bytes = Uint8Array.from(raw, (c) => c.charCodeAt(0));
  const url = URL.createObjectURL(
    new Blob([bytes], { type: "application/octet-stream" }),
  );
  const link = el("a");
  link.href = url;
  link.download = file.name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 30000);
}
function threadView(state, book, record, back) {
  const body = modal("讨论与附件");
  const list = el("div", undefined, "planner-lines"),
    text = el("textarea"),
    file = input("file");
  const auth = { calendarId: book.id, eventId: record.id };
  text.maxLength = 4000;
  let cursor;
  const more = action("更早的讨论", () => load(true));
  async function load(next = false) {
    const result = await workspace("thread.list", {
      ...auth,
      ...(next ? { before: cursor } : {}),
    });
    if (!list.isConnected) return;
    if (!next) list.replaceChildren();
    for (const item of result.items || []) {
      const line = el("article", undefined, "planner-entry");
      line.append(
        el(
          "small",
          (item.actorName || "成员") +
            " · " +
            new Date(item.at * 1000).toLocaleString(),
        ),
      );
      if (item.text) line.append(el("p", item.text, "pre-wrap"));
      if (item.name) {
        line.append(
          action("下载 " + item.name, async () =>
            saveFile(
              await workspace("attachment.get", { ...auth, id: item.id }),
            ),
          ),
        );
        if (
          ["image/png", "image/jpeg", "image/webp", "image/gif"].includes(
            item.mime,
          )
        )
          line.append(
            action(
              "查看图片",
              async () => {
                const image = await workspace("attachment.get", {
                  ...auth,
                  id: item.id,
                });
                if (!line.isConnected) return;
                const node = el("img");
                node.className = "thread-photo";
                node.alt = item.name;
                node.src = "data:" + item.mime + ";base64," + image.data;
                line.append(node);
              },
              "link",
            ),
          );
      }
      if (item.actorId === state.user.id || book.role === "manager") {
        line.append(
          action(
            "删除这条讨论",
            async () => {
              if (!confirm("删除这条讨论和它的附件？")) return;
              await writeWorkspace(state.user, "thread.delete", {
                ...auth,
                id: item.id,
              });
              await load();
            },
            "danger",
          ),
        );
      }
      list.append(line);
    }
    if (!list.childElementCount) list.append(el("p", "尚无讨论", "empty"));
    cursor = result.nextBefore;
    more.hidden = !result.more;
  }
  body.append(
    action("‹ 返回日程", back, "link"),
    el("h3", record.event.title),
    list,
    more,
  );
  const post = form(
    "发表",
    async () => {
      const upload = file.files[0],
        content = text.value.trim();
      if (!upload && !content) throw Error("请输入讨论内容或添加附件");
      if (upload && (upload.size > 4 * 1024 * 1024 || !upload.size))
        throw Error("附件应为 1 字节至 4 MiB");
      const values = upload
        ? {
            name: upload.name,
            mime: upload.type || "application/octet-stream",
            data: (await readData(upload)).split(",")[1],
          }
        : {};
      await writeWorkspace(state.user, "thread.post", {
        ...auth,
        ...values,
        ...(content ? { text: content } : {}),
      });
      text.value = "";
      file.value = "";
      await load();
    },
    field("留言", text),
    memberPicker(state.user, () => [book.id], text, "mention").node,
    field("照片或文件（最多 4 MiB）", file),
  );
  body.append(post);
  return load();
}
