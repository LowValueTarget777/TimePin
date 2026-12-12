import { api, el, field, form, input, modal, pair, plus, select, zone } from "./ui.js";
import { choices, modelSummary, personalScan } from "./models.js";
import { readData } from "./event-collaboration.js";
import { localStamp, toZoned } from "./event.js";
import { batchReview, rosterSource } from "./roster-batch.js";

export function scanEvents(state, refresh, date) {
  const books = state.calendars.filter((c) => c.role !== "reader"),
    body = modal("从图片创建日程");
  if (!books.length) {
    body.append(el("p", "请先取得可写日历权限"));
    return;
  }
  const cal = select(books.map((c) => [c.id, c.name])),
    mode = select([
      ["normal", "普通日程 · 同图去重"],
      ["roster", "班表修订 · 按日期更新"],
    ]),
    roster = rosterSource(),
    photo = input("file"),
    reference = input("date", date);
  photo.accept = "image/png,image/jpeg";
  photo.required = reference.required = true;
  const source = modelSummary(state),
    cfg = choices(state.user.id);
  const output = el("div", undefined, "scan-results"),
    status = el("p", "", "subtle");
  status.setAttribute("role", "status");
  const explain = el(
    "p",
    "开始识别后，图片会发送给" + source + "。请在下方核对识别结果后导入。",
    "subtle",
  );
  let epoch = 0;
  const reset = () => {
    epoch++;
    output.replaceChildren();
    status.textContent = "";
  };
  photo.onchange = cal.onchange = reference.onchange = reset;
  roster.label.hidden = true;
  roster.name.disabled = true;
  mode.onchange = () => {
    reset();
    roster.label.hidden = roster.name.disabled = mode.value !== "roster";
  };
  body.append(
    form(
      "开始识别",
      async () => {
        reset();
        const file = photo.files[0],
          ticket = epoch;
        if (
          !file ||
          !["image/jpeg", "image/png"].includes(file.type) ||
          file.size > 3 * 1024 * 1024 ||
          !file.size
        )
          throw Error("请选择 3 MiB 以内的 JPEG 或 PNG 图片");
        const revising = mode.value === "roster";
        const [image, sourceId] = await Promise.all([
          readData(file),
          revising ? null : import("./scan-source.js").then((m) => m.scanSource(file)),
        ]);
        if (ticket !== epoch || !output.isConnected) return;
        const args = {
          calendarId: cal.value,
          image,
          date: reference.value,
          timeZone: zone,
        };
        status.textContent = "正在识别…";
        let response;
        try {
          response =
            cfg.selected === "server"
              ? await api("ai/scan", args)
              : await personalScan(
                  state.user,
                  cfg.profiles.find((p) => p.id === cfg.selected),
                  image,
                  args.date,
                  zone,
                );
        } finally {
          if (ticket === epoch) status.textContent = "";
        }
        if (ticket !== epoch || !output.isConnected) return;
        if (!Array.isArray(response.events) || response.events.length > 100)
          throw Error("识别结果超出 100 条或格式错误");
        const order = new Map();
        const drafts = response.events.map((event, i) => draftRow(event, i, order));
        if (!drafts.length) {
          status.textContent = "没有识别出带日期的日程";
          return;
        }
        const rows = el("div", undefined, "scan-drafts");
        const review = batchReview(refresh);
        rows.oninput = roster.name.oninput = review.reset;
        rows.append(...drafts.map((d) => d.node));
        const preview = form(
          "预览选中的日程",
          async () => {
            const entries = drafts
              .filter((d) => d.checked())
              .map((d) => {
                const event = d.value();
                if (!revising) return { externalId: d.id, event };
                return rosterEntry(event);
              });
            await review.preview(cal.value, revising ? roster.value() : sourceId, entries);
          },
          rows,
        );
        output.append(preview, review.node);
      },
      field("写入日历", cal),
      field("导入方式", mode),
      roster.label,
      field("图片（可拍照或从相册选择）", photo),
      field("识别参考日期", reference),
      explain,
    ),
    status,
    output,
  );
}
function draftRow(raw, i, order) {
  const span = raw?.span;
  if (typeof raw?.title !== "string" || !["date", "timed"].includes(span?.kind))
    throw Error("第 " + (i + 1) + " 条识别结果缺少有效标题或日期");
  const timed = span.kind === "timed",
    zoneId = timed ? span.zone : zone;
  const title = input("text", raw.title),
    checked = input("checkbox");
  checked.checked = true;
  const start = input(
    timed ? "datetime-local" : "date",
    timed ? localStamp(new Date(span.start), zoneId) : span.start,
  );
  const end = input(
    timed ? "datetime-local" : "date",
    timed ? localStamp(new Date(span.end), zoneId) : plus(span.end, -1),
  );
  if (timed) {
    start.step = end.step = "1";
  }
  const node = el("fieldset", undefined, "scan-draft");
  node.append(
    el("legend", "第 " + (i + 1) + " 条"),
    field("导入此项", checked),
    field("标题", title),
    pair(field("开始", start), field(timed ? "结束" : "结束（含当日）", end)),
  );
  if (timed) node.append(el("small", zoneId));
  const original = span.start.slice(0, 10);
  order.set(original, (order.get(original) || 0) + 1);
  return {
    node,
    id: original + "-" + order.get(original),
    checked: () => checked.checked,
    value: () => {
      if (!title.value.trim() || !start.value || !end.value)
        throw Error("请补全第 " + (i + 1) + " 条日程");
      return {
        title: title.value.trim(),
        span: timed
          ? {
              kind: "timed",
              zone: zoneId,
              start: toZoned(start.value, zoneId, span.start),
              end: toZoned(end.value, zoneId, span.end),
            }
          : { kind: "date", start: start.value, end: plus(end.value, 1) },
      };
    },
  };
}

export function rosterEntry({ title, span }) {
  const timed = span.kind === "timed",
    start = span.start.slice(0, 10),
    dayAfter = plus(start, 1);
  const result = { title, span: { kind: "date", start, end: dayAfter }, shiftVersion: 1 };
  if (timed) {
    const from = span.start.slice(11, 16),
      to = span.end.slice(11, 16);
    if (from === to || span.end.slice(0, 10) !== (to < from ? dayAfter : start))
      throw Error(start + " 班次需在 24 小时内，请核对跨夜日期");
    result.shift = { kind: "work", start: from, end: to, zone: span.zone, breakMinutes: 0 };
  } else if (span.end !== dayAfter) {
    throw Error(start + " 班表修订只接受单日安排，请核对结束日期");
  } else if (/^(休息|休|年假|调休|休假|公休|休息日|OFF)$/i.test(title)) {
    result.shift = { kind: "rest" };
    result.reminderMinutes = [];
  } else {
    const match = title.match(
      /(?:^|\D)([01]?\d|2[0-3])[:：]([0-5]\d)\s*[-~～—–至]\s*([01]?\d|2[0-3])[:：]([0-5]\d)(?!\d)/,
    );
    if (match) {
      const from = match[1].padStart(2, "0") + ":" + match[2],
        to = match[3].padStart(2, "0") + ":" + match[4];
      if (from === to) throw Error(start + " 上下班时间不能相同");
      result.shift = { kind: "work", start: from, end: to, zone, breakMinutes: 0 };
    }
  }
  return { externalId: start, event: result };
}
