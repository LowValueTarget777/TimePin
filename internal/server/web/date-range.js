import { icon } from "./components.js";
import { el } from "./ui.js";

function label(date) {
  const [, month, day] = date.split("-");
  return Number(month) + "月" + Number(day) + "日";
}

// Only the visible month grid participates. Its ordered dates count civil days
// without measuring elapsed hours across a daylight-saving transition.
export function dateRange(body, selectDay, openHistory) {
  const bar = el("div", undefined, "range-summary");
  const result = el("output"), span = el("span"), count = el("strong");
  const close = el("button", "×");
  close.type = "button";
  close.setAttribute("aria-label", "清除日期范围");
  result.append(span, count);
  bar.append(icon("calendar"), result, close);
  bar.hidden = true;
  body.after(bar);
  let dates = [], cells = [], single, saved, drag, hold, skipClick = false;

  function paint(range) {
    const first = range && Math.min(range.anchor, range.end);
    const last = range && Math.max(range.anchor, range.end);
    bar.hidden = !range;
    if (range) {
      span.textContent = first === last ? label(dates[first])
        : label(dates[first]) + " – " + label(dates[last]);
      count.textContent = "共 " + (last - first + 1) + " 天";
    }
    cells.forEach((cell, i) => {
      const inside = !!range && i >= first && i <= last;
      const picked = !range && dates[i] === single;
      const edge = i === first || i === last;
      if (cell.classList.contains("selected") === picked &&
          cell.classList.contains("in-range") === inside &&
          cell.classList.contains("range-edge") === edge) return;
      cell.classList.toggle("selected", picked);
      cell.classList.toggle("in-range", inside);
      cell.classList.toggle("range-edge", edge);
      cell.querySelector(".day-number").setAttribute("aria-pressed", String(inside || picked));
    });
  }
  function commit(anchor, end) {
    saved = { anchor, end };
    single = dates[end];
    paint(saved);
    selectDay(single);
  }
  function stop(accept = false) {
    clearTimeout(hold);
    if (!drag) return;
    const { target, id, anchor, end } = drag;
    drag = null;
    body.classList.remove("range-dragging");
    if (target.hasPointerCapture(id)) target.releasePointerCapture(id);
    if (end == null) return;
    if (accept) commit(anchor, end);
    else paint(saved);
  }
  function clear() {
    stop();
    if (!saved) return;
    saved = null;
    paint(null);
  }
  close.onclick = () => {
    clear();
    cells[dates.indexOf(single)]?.querySelector(".day-number").focus({ preventScroll: true });
  };
  function index(target) {
    return cells.indexOf(target?.closest(".cell"));
  }
  function history() {
    const date = dates[drag.anchor];
    skipClick = true;
    stop();
    openHistory(date);
  }
  body.addEventListener("contextmenu", (e) => {
    if (!openHistory || !e.target.closest(".day-number")) return;
    e.preventDefault();
    if (drag) {
      if (drag.end == null) history();
    } else if (e.pointerType !== "touch" || !skipClick) {
      openHistory(dates[index(e.target)]);
    }
  });
  body.addEventListener("pointerdown", (e) => {
    stop();
    if (!e.isPrimary || e.button !== 0) return;
    skipClick = false;
    const target = e.target, anchor = index(target);
    if (anchor < 0 || target.closest(".chip, .more")) return;
    // Leave touch scrolling available on the empty part of a day.
    if (e.pointerType === "touch" && !target.closest(".day-number, .date-note")) return;
    drag = { target, anchor, id: e.pointerId, x: e.clientX, y: e.clientY };
    target.setPointerCapture(e.pointerId);
    if (openHistory && e.pointerType === "touch" && target.matches(".day-number"))
      hold = setTimeout(history, 550);
  });
  function track(e) {
    if (drag.end == null && Math.hypot(e.clientX - drag.x, e.clientY - drag.y) < 6) return;
    clearTimeout(hold);
    const end = index(document.elementFromPoint(e.clientX, e.clientY));
    if (end < 0 || end === drag.end) return;
    skipClick = true;
    drag.end = end;
    body.classList.add("range-dragging");
    paint(drag);
  }
  body.addEventListener("pointermove", (e) => {
    if (drag?.id === e.pointerId) track(e);
  });
  body.addEventListener("pointerup", (e) => {
    if (drag?.id !== e.pointerId) return;
    track(e);
    stop(true);
  });
  for (const name of ["lostpointercapture", "pointercancel"])
    body.addEventListener(name, (e) => {
      if (drag?.id === e.pointerId) stop();
    });
  window.addEventListener("blur", () => stop());
  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape" && !document.querySelector("dialog[open]")) clear();
  });
  body.addEventListener("click", (e) => {
    // A captured drag generates a click on its starting element on release.
    const end = index(e.target);
    if (end < 0 || e.target.closest(".chip, .more")) return;
    if (e.detail && skipClick) {
      skipClick = false;
    } else if (e.shiftKey && dates.includes(single)) {
      commit(saved?.anchor ?? dates.indexOf(single), end);
    } else return;
    e.preventDefault();
    e.stopPropagation();
  }, true);
  return {
    clear,
    mount(grid, days, selected) {
      stop();
      if (days[0] !== dates[0] || days.length !== dates.length) saved = null;
      dates = days;
      single = selected;
      cells = [...grid.querySelectorAll(".cell")];
      bar.hidden = !saved;
      if (saved) paint(saved);
    },
  };
}
