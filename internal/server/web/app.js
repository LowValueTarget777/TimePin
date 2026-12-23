import {
  pickCollection,
  showSettings,
} from "./settings.js";
import { card, icon } from "./components.js";
import { useAppearance, appearanceName, editAppearance } from "./appearance.js";
import { editProfile, renderAccount } from "./profile.js";
import { loginDevices, watchSession } from "./sessions.js";
import { modelSettings, modelSummary } from "./models.js";
import { accessSettings } from "./automation.js";
import {
  $,
  el,
  action,
  api,
  command,
  manage,
  day,
  local,
  plus,
  monthStart,
  monthGrid,
  monthName,
  zone,
  tint,
  reveal,
  run,
  message,
  modal,
} from "./ui.js";
import {
  newCalendar,
  newTeam,
  settings,
  account,
  importEvents,
} from "./manage.js";
import { eventEditor, dropEvent } from "./event.js";
import { activity, manageLabels, memoList, notificationSettings, searchEvents } from "./workspace.js";
import { countdownText, markVisibleConflicts } from "./event-collaboration.js";
import { shareAvailability, timeline } from "./planner-view.js";
import { dateRange } from "./date-range.js";
import { scanEvents } from "./scan.js";
import { shiftLabel } from "./shift.js";
import { browserReminders } from "./reminders.js";
import { openChat } from "./automation.js";
import {
  defaults,
  holidays,
  lunar,
  weekNumber,
  editDisplay,
} from "./display.js";
let display = { ...defaults },
  holidayDates = {};
const initialHash = location.hash,
  params = new URLSearchParams(initialHash.slice(1)),
  share = params.get("share"),
  invite = params.get("invite");
const state = {
  user: null,
  calendars: [],
  groups: [],
  public: !!share,
  events: [],
};
let selected = day(new Date()),
  month = monthStart(selected),
  mode = "month",
  revision = 0;
const weekdays = ["一", "二", "三", "四", "五", "六", "日"];
const phone = matchMedia("(max-width: 620px)");
const timedDays = () => ({ day: 1, three: 3, week: 7 })[mode] || 0;
function firstViewDay() {
  if (mode !== "week") return selected;
  const dayOfWeek = local(selected).getDay();
  return plus(
    selected,
    -((dayOfWeek + (display.weekStart === "sunday" ? 0 : 6)) % 7),
  );
}
const viewDates = () =>
  timedDays()
    ? Array.from({ length: timedDays() }, (_, i) => plus(firstViewDay(), i))
    : monthGrid(month, display.weekStart === "sunday");
const notifications = browserReminders();
let dragged;
const clock = new Intl.DateTimeFormat("zh-CN", {
  timeZone: zone,
  hour: "2-digit",
  minute: "2-digit",
  hourCycle: "h23",
});
function labelTime(i) {
  return i.span.kind === "date"
    ? shiftLabel(i.shift)
    : clock.format(new Date(i.span.start)) +
        " – " +
        clock.format(new Date(i.span.end));
}
function occurs(i, d) {
  return i.startDay <= d && i.endDay >= d;
}
function compareId(a, b) { return a < b ? -1 : a > b ? 1 : 0; }
function stamp(i) {
  if (i.span.kind === "date") {
    i.startDay = i.span.start;
    i.endDay = plus(i.span.end, -1);
  } else {
    i.startDay = day(new Date(i.span.start));
    i.endDay = day(new Date(Date.parse(i.span.end) - 1));
  }
  return i;
}
function edit(item) {
  return eventEditor(state, refresh, selected, item);
}
function eventLine(i) {
  const n = action("", () => edit(i), "event-line");
  n.append(
    tint(el("span", undefined, "dot"), i.color),
    el("span", labelTime(i), "time"),
    el("b", i.title),
  );
  if (i.countdown) n.append(el("small", countdownText(i.on), "subtle"));
  if(i.conflict)n.append(el("small","时间重叠","conflict-note"));
  return n;
}
function pick(d) {
  range.clear();
  if (selected === d) return;
  selected = d;
  renderCalendar();
  reveal($("day-panel"));
}
const range = dateRange(
  $("calendar-body"),
  (date) => {
    selected = date;
    renderDay();
  },
  share ? null : (date) => run(() =>
    searchEvents(state, edit, { targetDate: date, copied: refresh })),
);
let lastRenderView;
function renderAgenda(box, dates, savedScroll) {
  const list = el("div", undefined, "agenda");
  const today = day(new Date());
  let section = list;
  for (const d of dates) {
    if (monthStart(d) !== month) continue;
    const events = state.events.filter((i) => occurs(i, d));
    if (!events.length && d !== today) continue;
    const heading = el("h3", d);
    heading.dataset.date = d;
    if (d === today) {
      // Keep enough room after today to align it even on the last day of the month.
      section = el("div", undefined, "agenda-upcoming");
      list.append(section);
      heading.setAttribute("aria-current", "date");
      heading.append(el("span", "今天"));
    }
    section.append(heading);
    if (!events.length) section.append(el("p", "今天暂无日程", "empty"));
    for (const event of events) section.append(eventLine(event));
  }
  if (!list.childElementCount) list.append(el("p", "本月暂无日程", "empty"));
  box.append(list);
  list.scrollTop = savedScroll ?? (section === list ? 0 : section.offsetTop);
}
function renderCalendar({ focusToday = false } = {}) {
  $("month-title").textContent = timedDays()
    ? firstViewDay() +
      (timedDays() > 1
        ? " — " + plus(firstViewDay(), timedDays() - 1).slice(5)
        : "")
    : monthName(month);
  for (const name of ["month", "list", "day", "three", "week"]) {
    const control = $(name + "-view");
    control.classList.toggle("active", mode === name);
    control.setAttribute("aria-pressed", String(mode === name));
  }
  const unit = { day: "一天", three: "三天", week: "一周" }[mode] || "个月";
  $("prev").setAttribute("aria-label", "上" + unit);$("next").setAttribute("aria-label","下"+unit);
  const box = $("calendar-body");
  const viewKey = (timedDays() ? firstViewDay() : month) + "/" + mode;
  const previousTrack = box.querySelector(".planner-timeline");
  const previousAgenda = !focusToday && lastRenderView === viewKey && box.querySelector(".agenda");
  // Keep a reader's scroll position. If today was at the top, follow that heading
  // when a sync changes the number of earlier rows.
  const agendaScroll = previousAgenda &&
    previousAgenda.scrollTop !== previousAgenda.querySelector(".agenda-upcoming")?.offsetTop
    ? previousAgenda.scrollTop : null;
  const previousScroll =
    lastRenderView === viewKey && previousTrack
      ? [previousTrack.scrollLeft, previousTrack.scrollTop]
      : null;
  if (lastRenderView && lastRenderView !== viewKey) {
    range.clear();
    reveal(box);
  }
  lastRenderView = viewKey;
  box.replaceChildren();
  const dates = viewDates();
  if (mode === "month") {
    const grid = el("div", undefined, "month-grid");
    grid.classList.toggle("with-weeks", display.weekNumbers);
    grid.style.setProperty("--month-size", display.fontSize + "px");
    if (display.weekNumbers) {
      const heading = el("span", "周", "week-heading");
      heading.title = "周数";
      grid.append(heading);
    }
    const sunday = display.weekStart === "sunday";
    const headers = sunday ? ["日", ...weekdays.slice(0, 6)] : weekdays;
    headers.forEach((w) => grid.append(el("div", "周" + w, "weekday")));
    for (const d of dates) {
      if (display.weekNumbers && local(d).getDay() === (sunday ? 0 : 1)) {
        const number = weekNumber(d, sunday);
        const label = el("div", undefined, "week-label");
        label.append(el("span", String(number)));
        label.title = "第 " + number + " 周";
        label.setAttribute("aria-label", label.title);
        const today = day(new Date());
        label.classList.toggle("this-week", d <= today && today <= plus(d, 6));
        grid.append(label);
      }
      const cell = el(
        "div",
        undefined,
        "cell" +
          (d.slice(0, 7) !== month.slice(0, 7) ? " outside" : "") +
          (d === selected ? " selected" : ""),
      );
      const num = action(
        String(Number(d.slice(8))),
        () => pick(d),
        "day-number" + (d === day(new Date()) ? " current-day" : ""),
      );
      num.setAttribute("aria-label", d);
      num.setAttribute("aria-pressed", String(d === selected));
      num.title = "拖选日期计算天数" + (state.public ? "" : "，右键或长按复用日程");
      cell.dataset.date = d;
      if (!state.public) {
        cell.ondragover = (e) => {
          if (dragged) {
            e.preventDefault();
            e.dataTransfer.dropEffect = "copy";
          }
        };
        cell.ondrop = (e) => {
          e.preventDefault();
          const source = dragged;
          dragged = null;
          if (source) run(() => dropEvent(state, source, d, refresh));
        };
      }
      cell.onclick = (e) => {
        if (e.target === cell) pick(d);
      };
      cell.classList.toggle("sunday", local(d).getDay() === 0);
      cell.append(num);
      const note = [
        holidayDates[d],
        display.lunar ? lunar(d, display.lunarFormat) : "",
      ]
        .filter(Boolean)
        .join(" · ");
      if (note) {
        const caption = el("span", note, "date-note");
        caption.title = note;
        caption.onclick = () => pick(d);
        cell.append(caption);
      }
      const matches = state.events
        .filter((i) => occurs(i, d))
        .sort((a, b) => Number(!!b.pinned) - Number(!!a.pinned));
      for (const i of matches.slice(0, 3)) {
        const when = labelTime(i);
        const n = tint(
          action(i.title, () => edit(i), "chip"),
          i.color,
        );
        if (phone.matches && i.span.kind === "timed") {
          const [start, end] = when
            .split(" – ")
            .map((t) => t.replace(/^0/, "").replace(/:00$/, ""));
          n.classList.add("shift-time");
          n.replaceChildren(el("span", start), el("span", "–" + end));
        }
        n.title = [
          i.pinned ? "置顶" : "",
          i.title,
          when,
          i.countdown ? countdownText(i.on) : "",
        ]
          .filter(Boolean)
          .join(" · ");
        if (i.pinned) n.classList.add("pinned-chip");
        if(i.conflict){n.classList.add("conflict-chip");n.title+=" · 与我参加的日程时间重叠";}
        if (
          !state.public &&
          state.calendars.some(
            (c) => c.id === i.calendarId && c.role !== "reader",
          )
        ) {
          n.draggable = true;
          n.ondragstart = (e) => {
            dragged = i;
            e.dataTransfer.setData("text/plain", i.title);
            e.dataTransfer.effectAllowed = "copyMove";
          };
          n.ondragend = () => {
            dragged = null;
          };
        }
        n.setAttribute("aria-label", n.title);
        cell.append(n);
      }
      if (matches.length > 3)
        cell.append(
          action("+" + (matches.length - 3) + " 项", () => pick(d), "more"),
        );
      grid.append(cell);
    }
    box.append(grid);
    range.mount(grid, dates, selected);
  } else if (timedDays()) {
    const track = timeline(
      firstViewDay(),
      timedDays(),
      state.events,
      edit,
      labelTime,
    );
    box.append(track);
    if (previousScroll) track.scrollTo(...previousScroll);
    else track.scrollTop = Number(track.dataset.initialScroll);
  } else {
    renderAgenda(box, dates, agendaScroll);
  }
  $("day-panel").hidden = mode === "list";
  if (mode !== "list") renderDay();
}
function renderDay() {
  $("day-title").textContent = [
    selected + " · 周" + weekdays[(local(selected).getDay() + 6) % 7],
    holidayDates[selected],
    display.lunar ? lunar(selected, display.lunarFormat) : "",
  ]
    .filter(Boolean)
    .join(" · ");
  const section = $("day-events");
  section.replaceChildren();
  const items = state.events.filter((i) => occurs(i, selected));
  if (!items.length) section.append(el("p", "这一天暂无日程", "empty"));
  items.forEach((i) => section.append(eventLine(i)));
}
async function loadEvents(options) {
  const rev = ++revision,
    dates = viewDates(),
    window = { start: dates[0], end: plus(dates.at(-1), 1), zone };
  let values = [];
  if (share) {
    const p = await api(
      "public/" + encodeURIComponent(share) + "?" + new URLSearchParams(window),
    );
    if (p.result.code !== "ok") throw Error(p.result.detail);
    state.publicName = p.name;
    $("calendar-list").textContent = p.name;
    values = p.result.occurrences;
  } else {
    const visible = state.calendars.filter((c) => c.visible);
    const batches = await Promise.all(
      visible.map(async (c) =>
        (
          await command({ op: "event.query", calendarId: c.id, window })
        ).occurrences.map((i) => ({ ...i, calendarId: c.id })),
      ),
    );
    values = batches.flat();
  }
  const notes = await holidays(display.holidayRegion);
  if (rev !== revision) return;
  holidayDates = notes;
  // Every view groups by its displayed day, including occurrences continuing from yesterday.
  state.events = values.map(stamp).sort((a, b) =>
    (a.addedAt ?? 0) - (b.addedAt ?? 0) ||
    compareId(a.eventId, b.eventId) || compareId(a.calendarId, b.calendarId) || compareId(a.on, b.on)
  );
  markVisibleConflicts(state.events,state.user?.id);
  renderCalendar(options);
}
function rail() {
  const list = $("calendar-list");
  list.replaceChildren();
  for (const c of state.calendars) {
    const n = el("div", undefined, "rail-item"),
      l = el("label"),
      check = document.createElement("input");
    check.type = "checkbox";
    check.checked = c.visible;
    tint(check, c.color);
    check.onchange = () =>
      run(async () => {
        try {
          check.disabled = true;
          await manage("calendar.visible", {
            target: c.id,
            enabled: check.checked,
          });
          c.visible = check.checked;
          await loadEvents();
          reveal($("calendar-body"));
        } catch (e) {
          await refresh();
          throw e;
        } finally {
          check.disabled = false;
        }
      });
    const name = el("span", c.name, "calendar-name");
    name.title = c.name;
    l.append(check, name);
    n.append(l);
    if (c.role === "manager") {
      const b = action(
        "···",
        () => settings("calendar", c, state, refresh),
        "manage-icon",
      );
      b.setAttribute("aria-label", "管理日历 " + c.name);
      n.append(b);
    }
    list.append(n);
  }
  const teams = $("team-list");
  teams.replaceChildren();
  for (const g of state.groups) {
    const n =
      g.role === "admin"
        ? action(g.name, () => settings("group", g, state, refresh), "team-btn")
        : el("span", g.name, "team-btn");
    teams.append(n);
  }
  $("new-event").disabled =
    $("day-add").disabled =
      !state.calendars.some((c) => c.role !== "reader");
  renderAccount(state);
}
async function refresh(initialState) {
  if (!share) {
    const data = initialState ?? (await api("state"));
    if (!data.user) {
      location.replace("/login.html" + location.search + location.hash);
      return;
    }
    display = await manage("display.detail");
    Object.assign(state, data);
    state.sundayFirst = display.weekStart === "sunday";
    useAppearance(state.user.id);
    rail();
    notifications.refresh(state).catch((error) => message(error.message));
  }
  $("workspace").hidden = false;
  if (!share) startUpdates();
  if (!share && settingsRoute()) renderSettings();
  else {
    closeSettings();
    await loadEvents();
  }
}
function finishInvite() {
  history.replaceState(null, "", location.pathname);
  location.reload();
}
window.addEventListener("hashchange", () => location.reload());
function bind(id, fn) {
  $(id).onclick = () => run(fn);
}
bind("prev", () => move(-1));
bind("next", () => move(1));
function move(n) {
  if (timedDays()) {
    selected = plus(selected, n * timedDays());
    month = monthStart(selected);
    return loadEvents();
  }
  const d = local(month);
  d.setMonth(d.getMonth() + n);
  month = day(d);
  selected = month;
  return loadEvents();
}
function todayView(name, reuseMonth = false) {
  range.clear();
  const oldMonth = month;
  const sameWindow = reuseMonth && !timedDays();
  selected = day(new Date());
  month = monthStart(selected);
  mode = name;
  if (mode === "list") window.scrollTo(0, 0);
  if (sameWindow && oldMonth === month) return renderCalendar({ focusToday: true });
  return loadEvents({ focusToday: true });
}
bind("today", () => todayView(mode));
for (const name of ["month", "list", "day", "three", "week"])
  bind(name + "-view", () => {
    setMobileTools(false);
    if (name === "list") return todayView(name, true);
    const previous = timedDays();
    mode = name;
    if (previous !== timedDays()) return loadEvents();
    renderCalendar();
  });
import { recovery } from "./recovery.js";
const showRules = async () => (await import("./rules.js")).ruleCenter(state);
const openExchange = async () =>
  (await import("./exchange.js")).exchange(state, refresh, timedDays() ? selected : month, display);
function plannerTools() {
  const body = modal("日历工具"),
    list = el("div", undefined, "preference-rows planner-menu");
  const tools = [
    [
      "search",
      "搜索日程",
      "按关键词、标签或参与人搜索",
      () => searchEvents(state, edit),
    ],
    ["history", "回收站", "恢复 30 天内删除的日历和日程", () => recovery(state, refresh)],
    [
      "calendar",
      "班表与工时",
      "点选日期、循环排班、维护模板与统计工时",
      async () => (await import("./roster.js")).roster(state, refresh, selected, holidayDates),
    ],
    ["history", "最新动态", "查看共享成员最近的修改", () => activity(state)],
    ["sync", "自动化中心", "订阅改班通知、定时摘要与工时周报", showRules],
    [
      "people",
      "成员协作",
      "查共同空闲、发起日期投票与申请换班",
      async () => (await import("./collaboration.js")).collaboration(state, refresh, selected),
    ],
    [
      "memo",
      "共享备忘",
      "记录并安排还未定日期的事情",
      () => memoList(state, refresh, selected),
    ],
    [
      "copy",
      "从历史日程复制",
      "复用班次到 " + selected,
      () =>
        searchEvents(state, edit, { targetDate: selected, copied: refresh }),
    ],
    [
      "settings",
      "日历标签",
      "管理日历的标签名称与颜色",
      () => manageLabels(state),
    ],
    [
      "upload",
      "从图片创建日程",
      "识别图片，逐条核对后导入",
      () => scanEvents(state, refresh, selected),
    ],
    [
      "share",
      "分享空闲日期",
      "圈选日期并生成图片",
      () => shareAvailability(selected, state.sundayFirst),
    ],
    ["upload", "导入、导出与订阅", "月历打印、PNG、CSV、ICS 和 CalDAV", openExchange],
  ];
  for (const [symbol, title, subtitle, open] of tools)
    list.append(card(symbol, title, subtitle, open));
  body.append(list);
}
$("planner-tools").append(icon("overview"));bind("planner-tools",plannerTools);
window.addEventListener("timepin-notifications", () =>
  run(() => notifications.refresh(state)),
);
function setMobileTools(open) {
  setAccountMenu(false);
  $("workspace").classList.toggle("tools-open", open);
  $("mobile-tools").setAttribute("aria-expanded", String(open));
}
bind("mobile-tools", () =>
  setMobileTools(!$("workspace").classList.contains("tools-open")),
);
phone.addEventListener("change", () => {
  setMobileTools(false);
  if (!$("workspace").hidden) run(loadEvents);
});
bind("new-calendar", () => newCalendar(state, refresh));
bind("new-group", () => newTeam(refresh));
bind("new-event", () => edit());
bind("day-add", () => edit());
const calendarDisplay = () =>
  editDisplay(display, async (value) => {
    if (share)
      localStorage.setItem("timepin.public.month", JSON.stringify(value));
    else await manage("display.update", { display: value });
    display = value;
    if (settingsRoute() && !share) renderSettings();
    else await loadEvents();
  });
let observed = "",
  timer,
  checking = false;
function startUpdates() {
  if (!timer && !document.hidden)
    timer = setInterval(() => run(checkChanges), 30000);
}
async function checkChanges() {
  if (checking || document.hidden || share || !state.user)
    return;
  checking = true;
  try {
    const actual = await api("changes");
    if (!$("dialog").open && actual.revision !== observed) {
      observed = actual.revision;
      await refresh();
    }
  } finally {
    checking = false;
  }
}
function settingsRoute() {
  return new URLSearchParams(location.search).get("view") === "settings";
}
function closeSettings() {
  if (!$("settings-page").hidden) reveal($("calendar-body"));
  $("settings-page").hidden = true;
  $("workspace").classList.remove("in-settings");
}
async function aboutTimePin() {
  // Older instances only distribute the official daily package.
  const communityLatest = api("releases/org.timepin.app.community/latest").catch(error => {
    if (error.status === 404) return { release: null };
    throw error;
  });
  const [instance, official, community] = await Promise.all([api("instance"), api("releases/org.timepin.app/latest"), communityLatest]);
  const body = modal("关于 TimePin");
  body.append(el("p", "服务器版本 " + instance.version), el("p", "作者  " + instance.author));
  if (!official.release && !community.release) body.append(el("p", "服务器尚未发布安卓安装包。"));
  for (const [result, title, prefix] of [[official, "下载安卓 ", "TimePin-"], [community, "下载安卓社区版 ", "TimePin-community-"]]) {
    const release = result.release;
    if (!release) continue;
    const link = el("a", title + release.versionName + "（" + (release.bytes / 1048576).toFixed(1) + " MiB）");
    link.href = "/api/v1/releases/" + release.packageName + "/" + release.versionCode + "/apk";
    link.download = prefix + release.versionName + ".apk";
    if (release.notes) body.append(el("p", release.notes));
    const row = el("p");
    row.append(link);
    body.append(row);
  }
}
function renderSettings() {
  $("settings-page").hidden = false;
  $("workspace").classList.add("in-settings");
  const sourceCard = card("model", "模型来源", modelSummary(state), () =>
    modelSettings(state, () => {
      sourceCard.querySelector("small").textContent = modelSummary(state);
    }));
  const themeCard = card("sun", "主题与背景", appearanceName(), () => editAppearance(() => themeCard.focus()));
  themeCard.id = "theme-settings";
  const groups = [
    [
      "外观",
      themeCard,
      card(
        "calendar",
        "月历显示",
        (display.weekStart === "sunday" ? "周日" : "周一") +
          "起始 · " +
          (display.weekNumbers ? "显示周数" : "隐藏周数") +
          " · " +
          display.fontSize +
          " px",
        calendarDisplay,
      ),
    ],
    [
      "日历与协作",
      card("history", "日程提醒", "参与筛选、每日摘要与浏览器通知", () =>
        notificationSettings(state),
      ),
      card("sync", "自动化中心", "按日历配置通知规则，查看投递记录", showRules),
      card(
        "people",
        "日历与团组",
        state.calendars.length + " 本日历 · " + state.groups.length + " 个团组",
        () =>
          pickCollection(
            state,
            (k, i) => settings(k, i, state, refresh),
            () => newCalendar(state, refresh),
            () => newTeam(refresh),
            () => recovery(state, refresh),
          ),
      ),
    ],
    [
      "助手与导入",
      sourceCard,
      card("memo", "偏好记忆", "手动填写或清空助手在日历对话中使用的偏好",
        async () => (await import("./chat-personal.js")).memorySettings(state.user)),
      card("sync", "批量导入", "预览并导入 JSON 日程", () =>
        importEvents(state, refresh),
      ),
      card("upload", "导入、导出与订阅", "月历打印、PNG、CSV、ICS 和 CalDAV", openExchange),
    ],
    [
      "应用信息",
      card("info", "关于 TimePin", "版本、作者与安卓下载", aboutTimePin),
    ],
    [
      "账号与访问",
      card(
        "account",
        "账号资料",
        state.profile?.displayName || state.user.name,
        () => editProfile(refresh),
      ),
      card("key", "账号与安全", state.user.name, () => account(state, refresh)),
      ...(state.sessionDays ? [card("monitor", "登录设备", "查看登录记录或远程退出", () => loginDevices(state.user))] : []),
      card("key", "接口令牌", "管理 CLI、机器人和外部工具的访问", () =>
        accessSettings(state),
      ),
    ],
  ];
  showSettings(groups);
}
window.addEventListener("timepin-appearance", () => {
  const summary = document.querySelector("#theme-settings small");
  if (summary) summary.textContent = appearanceName();
});
function openSettings() {
  range.clear();
  if (share) return calendarDisplay();
  if (!settingsRoute())
    history.pushState({ settings: true }, "", "?view=settings");
  renderSettings();
  $("settings-page").querySelector("h1").focus();
}
$("display-open").append(icon("settings"));
$("display-open").setAttribute("aria-label", share ? "月历显示设置" : "设置");
$("display-open").title = share ? "月历显示设置" : "设置";
bind("display-open", openSettings);
window.addEventListener("popstate", () => {
  // Hash changes reload into a different sharing or invitation context.
  if (state.user && location.hash === initialHash) run(refresh);
});
document.addEventListener("visibilitychange", () => {
  if (document.hidden) {
    notifications.stop();
    clearInterval(timer);
    timer = null;
  } else if (!share) {
    startUpdates();
    run($("dialog").open ? checkChanges : refresh);
  }
});
window.addEventListener("languagechange", () => {
  if (!$("workspace").hidden) run(loadEvents);
});
function setAccountMenu(open) {
  $("account-menu").hidden = !open;
  $("account").setAttribute("aria-expanded", String(open));
}
bind("account", () => setAccountMenu($("account-menu").hidden));
bind("account-profile", () => { setAccountMenu(false); return editProfile(refresh); });
bind("account-settings", () => { setAccountMenu(false); openSettings(); });
bind("account-logout", async () => {
  notifications.stop();
  await api("logout", {});
  location.replace("/login.html");
});
document.addEventListener("click", (event) => {
  if (!event.target.closest(".rail-bottom")) setAccountMenu(false);
});
document.addEventListener("keydown", (event) => {
  if (event.key === "Escape" && !$("account-menu").hidden) {
    setAccountMenu(false);
    $("account").focus();
  }
});
for (const id of ["chat-open", "mobile-chat"]) {
  $(id).prepend(icon("model"));
  bind(id, () => { setAccountMenu(false); openChat(state, refresh); });
}

const dialog = $("dialog");
$("dialog-close").onclick = () => dialog.close();
function onDrawerBackdrop(event) {
  if (event.target !== dialog || !dialog.classList.contains("assistant-drawer")) return false;
  const rect = dialog.getBoundingClientRect();
  return event.clientX < rect.left || event.clientX >= rect.right ||
    event.clientY < rect.top || event.clientY >= rect.bottom;
}
let backdropPointer = null;
dialog.addEventListener("pointerdown", event => {
  backdropPointer = event.isPrimary && event.button === 0 && onDrawerBackdrop(event) ? event.pointerId : null;
});
dialog.addEventListener("click", event => {
  if (backdropPointer !== null && onDrawerBackdrop(event)) dialog.close();
  backdropPointer = null;
});
dialog.addEventListener("pointercancel", () => { backdropPointer = null; });
run(async () => {
  if (share) {
    try {
      Object.assign(
        display,
        JSON.parse(localStorage.getItem("timepin.public.month")),
      );
    } catch {}
    document.body.classList.add("public");
    $("view-label").textContent = "只读共享日历";
    $("view-label").hidden = false;
    try {
      await refresh();
    } catch (e) {
      $("workspace").hidden = true;
      const error = el("main", undefined, "preferences");
      error.append(el("h1", "共享链接无法打开"), el("p", e.message));
      document.body.prepend(error);
    }
    return;
  }
  const data = await api("state");
  if (data.user && invite) {
    await manage("invite.accept", { token: invite });
    finishInvite();
    return;
  }
  await refresh(data);
  if (data.user && data.sessionDays) watchSession(state);
});
