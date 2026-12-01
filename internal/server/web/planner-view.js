import {
  action,
  day,
  el,
  field,
  input,
  local,
  modal,
  monthGrid,
  monthName,
  monthStart,
  plus,
  row,
  tint,
} from "./ui.js";

function dayOffset(date, months) {
  const value = local(monthStart(date));
  value.setMonth(value.getMonth() + months);
  return day(value);
}

// Both keyboard and pointer users can select arbitrary, non-consecutive dates.
export function datePicker(
  date,
  changed,
  { maximum = Infinity, sunday = false, singleMonth = false } = {},
) {
  const selected = new Set();
  const host = el("section", undefined, "planner-picker");
  let month = monthStart(date);
  const heading = el("strong");
  const grid = el("div", undefined, "picker-grid");
  const changeMonth = (offset) => {
    month = dayOffset(month, offset);
    if (singleMonth) selected.clear();
    render();
    changed([...selected], month);
  };
  const prev = action("‹", () => changeMonth(-1)),
    next = action("›", () => changeMonth(1));
  prev.setAttribute("aria-label", "选择上个月");
  next.setAttribute("aria-label", "选择下个月");
  host.append(row(prev, heading, next), grid);
  function render() {
    heading.textContent = monthName(month);
    grid.replaceChildren();
    for (const weekday of sunday ? "日一二三四五六" : "一二三四五六日")
      grid.append(el("span", weekday));
    for (const d of monthGrid(month, sunday)) {
      if (monthStart(d) !== month) {
        grid.append(el("span"));
        continue;
      }
      const b = action(String(Number(d.slice(-2))), () => {
        if (!selected.delete(d)) {
          if (selected.size >= maximum)
            throw Error("最多选择 " + maximum + " 天");
          selected.add(d);
        }
        b.setAttribute("aria-pressed", String(selected.has(d)));
        changed([...selected].sort(), month);
      });
      b.setAttribute("aria-label", d);
      b.setAttribute("aria-pressed", String(selected.has(d)));
      grid.append(b);
    }
  }
  render();
  return host;
}

export function shareAvailability(date, sunday) {
  const box = modal("分享空闲日期");
  let dates = [],
    month = monthStart(date);
  const title = input("text", "我的空闲日期");
  title.maxLength = 48;
  const status = el("p", "选择要分享的日期", "subtle");
  const filename = () => "TimePin-空闲日期-" + month.slice(0, 7) + ".png";
  function renderImage() {
    const canvas = document.createElement("canvas");
    canvas.width = 840;
    canvas.height = 820;
    const ctx = canvas.getContext("2d");
    ctx.fillStyle = "#f7faf8";
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    ctx.fillStyle = "#163c37";
    ctx.font = "bold 38px system-ui";
    ctx.fillText(title.value.trim() || "我的空闲日期", 50, 76, 740);
    ctx.font = "28px system-ui";
    ctx.fillText(monthName(month), 50, 128);
    ctx.textAlign = "center";
    const weekdays = sunday ? "日一二三四五六" : "一二三四五六日";
    [...weekdays].forEach((d, i) => ctx.fillText(d, 90 + i * 110, 214));
    monthGrid(month, sunday).forEach((d, i) => {
      if (monthStart(d) !== month) return;
      const x = 90 + (i % 7) * 110,
        y = 283 + Math.floor(i / 7) * 90;
      ctx.fillStyle = "#163c37";
      if (dates.includes(d)) {
        ctx.fillStyle = "#266d61";
        ctx.beginPath();
        ctx.arc(x, y - 8, 32, 0, Math.PI * 2);
        ctx.fill();
        ctx.fillStyle = "#fff";
      }
      ctx.fillText(String(Number(d.slice(-2))), x, y);
    });
    return canvas;
  }
  const save = action(
    "保存为图片",
    () => {
      const link = el("a");
      link.download = filename();
      link.href = renderImage().toDataURL("image/png");
      link.click();
    },
    "primary",
  );
  const share = action("分享图片", async () => {
    const blob = await new Promise((resolve) =>
      renderImage().toBlob(resolve, "image/png"),
    );
    if (!blob) throw Error("无法生成图片");
    const data = { files: [new File([blob], filename(), { type: blob.type })] };
    try {
      await navigator.share(data);
    } catch (error) {
      if (error.name !== "AbortError")
        throw Error("此浏览器暂时无法分享，可选择保存图片");
    }
  });
  share.hidden = !navigator.canShare?.({
    files: [new File([""], "calendar.png", { type: "image/png" })],
  });
  save.disabled = share.disabled = true;
  const picker = datePicker(
    date,
    (chosen, visibleMonth) => {
      dates = chosen;
      month = visibleMonth;
      status.textContent = "已选择 " + dates.length + " 天";
      save.disabled = share.disabled = !dates.length;
    },
    { sunday, singleMonth: true },
  );
  box.append(field("图片标题", title), picker, status, row(save, share));
}

function placeOverlaps(events) {
  const result = [];
  let cluster = [],
    ends = [],
    clusterEnd = 0;
  const flush = () => {
    for (const event of cluster)
      result.push({ ...event, columns: ends.length });
    cluster = [];
    ends = [];
  };
  for (const event of events.sort(
    (a, b) => a.start - b.start || b.end - a.end,
  )) {
    if (event.start >= clusterEnd) flush();
    let column = ends.findIndex((end) => end <= event.start);
    if (column < 0) column = ends.length;
    ends[column] = event.end;
    cluster.push({ ...event, column });
    clusterEnd = Math.max(...ends);
  }
  flush();
  return result;
}

export function timeline(date, count, occurrences, edit, labelTime) {
  const box = el("div", undefined, "planner-timeline");
  box.style.setProperty("--days", count);
  box.classList.toggle("timeline-week", count === 7);
  const days = Array.from({ length: count }, (_, i) => {
    const d = plus(date, i);
    const start = new Date(d + "T00:00:00").getTime(),
      end = new Date(plus(d, 1) + "T00:00:00").getTime();
    return { d, start, end, minutes: (end - start) / 60000 };
  });
  const longest = Math.max(...days.map((d) => d.minutes));
  const transition = days.some((d) => d.minutes !== 1440);
  const headers = el("div", undefined, "timeline-row");
  headers.append(el("span", transition ? "距零点" : "日期"));
  const allDay = el("div", undefined, "timeline-row timeline-all-day");
  allDay.append(el("span", "全天"));
  const body = el("div", undefined, "timeline-row timeline-track");
  const hours = el("div", undefined, "hour-labels");
  body.style.height = (longest / 60) * 48 + "px";
  hours.style.gridTemplateRows = "repeat(" + Math.ceil(longest / 60) + ",48px)";
  for (let h = 0; h < longest / 60; h++)
    hours.append(
      el("span", transition ? h + " h" : String(h).padStart(2, "0") + ":00"),
    );
  body.append(hours);
  let firstSlot = Infinity;
  for (const { d, start: midnight, end: nextMidnight, minutes } of days) {
    headers.append(
      el("strong", d.slice(5) + " 周" + "日一二三四五六"[local(d).getDay()]),
    );
    const all = el("div"),
      track = el("div", undefined, "hour-column"),
      slots = [];
    if (transition) {
      for (let hour = 0; hour < minutes / 60; hour++) {
        const tick = new Date(midnight + hour * 3600000);
        const label = el(
          "span",
          tick.toLocaleTimeString("zh-CN", {
            hour: "2-digit",
            minute: "2-digit",
            hourCycle: "h23",
          }),
          "zone-tick",
        );
        label.style.top = hour * 48 + "px";
        track.append(label);
      }
    }
    for (const item of occurrences.filter(
      (i) => i.startDay <= d && d <= i.endDay,
    )) {
      const chip = tint(
        action(item.title, () => edit(item), "time-block"),
        item.color,
      );
      chip.title = item.title + " · " + labelTime(item);
      if (item.conflict) {
        chip.classList.add("conflict-chip");
        chip.title += " · 与我参加的日程时间重叠";
      }
      chip.setAttribute("aria-label", chip.title);
      if (item.span.kind === "date") all.append(chip);
      else {
        const start = Math.max(
          0,
          (Date.parse(item.span.start) - midnight) / 60000,
        );
        firstSlot = Math.min(firstSlot, start);
        const end =
          (Math.min(nextMidnight, Date.parse(item.span.end)) - midnight) /
          60000;
        slots.push({ chip, start, end });
      }
    }
    for (const { chip, start, end, column, columns } of placeOverlaps(slots)) {
      Object.assign(chip.style, {
        top: (100 * start) / longest + "%",
        height: (100 * (end - start)) / longest + "%",
        width: 100 / columns + "%",
        left: (100 * column) / columns + "%",
      });
      track.append(chip);
    }
    allDay.append(all);
    body.append(track);
  }
  box.append(headers, allDay, body);
  box.dataset.initialScroll = String(
    Math.max(0, (Number.isFinite(firstSlot) ? firstSlot / 60 - 1 : 8) * 48),
  );
  return box;
}
