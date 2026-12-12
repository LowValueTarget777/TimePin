import {
  $,
  action,
  command,
  day,
  el,
  field,
  form,
  input,
  monthGrid,
  monthName,
  plus,
  row,
  select,
  tint,
  zone,
} from "./ui.js";
import { holidays, lunar, weekNumber } from "./display.js";
import { localStamp } from "./event.js";
import { shiftLabel } from "./shift.js";

export function saveFile(name, blob) {
  const link = el("a");
  link.download = name;
  link.href = URL.createObjectURL(blob);
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 30000);
}

// Quote every field, neutralize spreadsheet formula prefixes even after
// whitespace or control characters, and keep each occurrence on one line.
function csvCell(value) {
  const text = String(value ?? "").replace(/[\t\r\n]+/g, " ");
  const unsafe = /^[\s\p{Cc}\p{Cf}]*[=+@-]/u.test(text.normalize("NFKC"));
  return '"' + (unsafe ? "'" : "") + text.replace(/"/g, '""') + '"';
}
function calendarCSV(entries) {
  const rows = [["日历", "标题", "开始", "结束（不含）", "类型", "时区", "班次", "班次时区", "颜色"]];
  for (const { book, title, span, shift, color } of entries) {
    const timed = span.kind === "timed";
    const stamp = (value) => (timed ? localStamp(new Date(value), span.zone).replace("T", " ") : value);
    rows.push([
      book,
      title,
      stamp(span.start),
      stamp(span.end),
      timed ? "定时" : "全天",
      span.zone,
      shift ? shiftLabel(shift) : "",
      shift?.zone,
      color,
    ]);
  }
  return new Blob(["\uFEFF", rows.map((r) => r.map(csvCell).join(",")).join("\r\n"), "\r\n"], {
    type: "text/csv;charset=utf-8",
  });
}

function monthSheet(start, books, entries, display, notes) {
  const sunday = display.weekStart === "sunday";
  const dates = monthGrid(start, sunday);
  const sheet = el("canvas"),
    ctx = sheet.getContext("2d");
  const width = 1680,
    height = 1160,
    top = 144,
    left = display.weekNumbers ? 76 : 28;
  const dx = (width - left - 28) / 7,
    dy = (height - top - 34) / (dates.length / 7);
  sheet.width = width * 1.5;
  sheet.height = height * 1.5;
  sheet.className = "month-sheet";
  sheet.setAttribute("aria-label", monthName(start) + " · " + entries.length + " 条日程");
  ctx.scale(1.5, 1.5);
  const fill = (color, x, y, w, h) => {
    ctx.fillStyle = color;
    ctx.fillRect(x, y, w, h);
  };
  function text(str, x, y, size, weight, color, available = width) {
    ctx.font = weight + " " + size + "px system-ui, sans-serif";
    ctx.fillStyle = color;
    let value = str;
    if (ctx.measureText(value).width > available) {
      let chars = Array.from(str),
        lo = 0,
        hi = chars.length;
      while (lo + 1 < hi) {
        const mid = Math.floor((lo + hi) / 2);
        if (ctx.measureText(chars.slice(0, mid).join("") + "…").width <= available) lo = mid;
        else hi = mid;
      }
      value = chars.slice(0, lo).join("") + "…";
    }
    ctx.fillText(value, x, y);
  }
  const ink = "#173a3a",
    soft = "#55746f",
    accent = "#176e62";
  fill("#fff", 0, 0, width, height);
  text(monthName(start), left, 56, 41, 700, ink);
  text(books.map((c) => c.name).join("  /  "), left, 89, 20, 500, soft, width - left - 300);
  text("TimePin · " + zone, width - 280, 56, 20, 600, accent, 245);
  fill("#e9f4f0", left, 104, 7 * dx, top - 104);
  if (display.weekNumbers) text("周", 30, 132, 19, 600, soft);
  for (let i = 0; i < 7; i++)
    text("周" + "日一二三四五六"[(i + (sunday ? 0 : 1)) % 7], left + i * dx + 14, 132, 21, 600, accent);
  const cap = Math.floor((dy - 46) / 28);
  const swatch = el("span");
  for (const [i, d] of dates.entries()) {
    const col = i % 7,
      x = left + col * dx,
      y = top + Math.floor(i / 7) * dy;
    if (!col && display.weekNumbers) text(String(weekNumber(d, sunday)), 30, y + 30, 20, 500, soft);
    const outside = d.slice(0, 7) !== start.slice(0, 7);
    if (outside) fill("#f3f6f5", x, y, dx, dy);
    ctx.strokeStyle = "#d1e0dc";
    ctx.strokeRect(x, y, dx, dy);
    text(
      String(Number(d.slice(8))),
      x + 12,
      y + 30,
      24,
      600,
      outside ? "#91a5a4" : col === (sunday ? 0 : 6) ? "#ba5145" : ink,
    );
    if (outside) continue;
    text(
      [notes[d], display.lunar ? lunar(d, display.lunarFormat) : ""].filter(Boolean).join(" · "),
      x + 54,
      y + 28,
      16,
      500,
      soft,
      dx - 66,
    );
    const items = entries
      .filter((e) => e.first <= d && e.last >= d)
      .sort((a, b) => Number(!!b.pinned) - Number(!!a.pinned) || (a.addedAt || 0) - (b.addedAt || 0));
    const count = items.length > cap ? cap - 1 : items.length;
    for (let n = 0; n < count; n++) {
      const { title, color, span, shift } = items[n];
      const label =
        span.kind === "timed"
          ? localStamp(new Date(span.start), zone).slice(11, 16) + " "
          : shift?.kind === "work"
            ? shift.start + " "
            : "";
      const c = tint(swatch, color).style.getPropertyValue("--on-swatch");
      fill(color, x + 7, y + 41 + n * 28, dx - 14, 25);
      text(label + title, x + 12, y + 60 + n * 28, 18, 500, c, dx - 24);
    }
    if (count < items.length)
      text("+" + (items.length - count) + " 项", x + 12, y + 60 + count * 28, 18, 600, soft);
  }
  return sheet;
}

function png(canvas) {
  return new Promise((resolve, reject) =>
    canvas.toBlob((blob) => (blob ? resolve(blob) : reject(Error("无法生成 PNG 图片"))), "image/png"),
  );
}

export function monthExport(panel, calendars, date, display) {
  const month = input("month", date.slice(0, 7)),
    output = el("section", undefined, "fields");
  const scope = select([
    ["", "当前勾选的日历（" + calendars.filter((c) => c.visible).length + " 本）"],
    ...calendars.map((c) => [c.id, c.name]),
  ]);
  month.required = true;
  let revision = 0;
  const reset = () => {
    revision++;
    output.replaceChildren();
  };
  scope.onchange = month.oninput = reset;
  panel.append(
    form(
      "预览月历",
      async () => {
        reset();
        const current = revision;
        const books = calendars.filter((c) => (scope.value ? scope.value === c.id : c.visible));
        if (!books.length) throw Error("请选择至少一本日历");
        if (!/^\d{4}-(0[1-9]|1[0-2])$/.test(month.value)) throw Error("请输入有效月份，例如 2026-11");
        const start = month.value + "-01",
          end = plus(start, 32).slice(0, 7) + "-01",
          windowRange = { start, end, zone };
        const batches = await Promise.all(
          books.map(async (book) => {
            const result = await command({ op: "event.query", calendarId: book.id, window: windowRange });
            return (result.occurrences || []).map((o) => ({
              ...o,
              book: book.name,
              first: o.span.kind === "date" ? o.span.start : day(new Date(o.span.start)),
              last:
                o.span.kind === "date" ? plus(o.span.end, -1) : day(new Date(Date.parse(o.span.end) - 1)),
            }));
          }),
        );
        const entries = batches
          .flat()
          .sort((a, b) => a.first.localeCompare(b.first) || (a.addedAt || 0) - (b.addedAt || 0));
        const notes = await holidays(display.holidayRegion);
        if (revision !== current || !month.isConnected || !$("dialog").open) return;
        const canvas = monthSheet(start, books, entries, display, notes),
          name = "TimePin-" + month.value;
        output.append(
          el("b", monthName(start) + " · " + books.length + " 本日历 · " + entries.length + " 条日程"),
          canvas,
          el(
            "small",
            "图片与打印会缩略长标题，拥挤的日期显示剩余条数。CSV 保留当月全部日程，结束日期不计入全天范围。",
            "subtle",
          ),
          row(
            action("保存 PNG", async () => saveFile(name + ".png", await png(canvas))),
            action("下载 CSV", () => saveFile(name + ".csv", calendarCSV(entries))),
            action("打印 / 另存 PDF", () => window.print(), "primary"),
          ),
        );
        output.scrollIntoView({ block: "nearest" });
      },
      field("导出月份", month),
      field("导出范围", scope),
    ),
    output,
  );
}
