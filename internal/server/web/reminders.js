import { command, day, message, plus, zone } from "./ui.js";
import { browserReminderOptions, workspace } from "./workspace.js";
import { toZoned } from "./event.js";

export function reminderStart(event) {
  const { span, shift } = event;
  if (span.kind !== "date") return Date.parse(span.start);
  if (shift?.kind === "rest") return NaN;
  if (shift?.kind === "work") {
    try {
      return Date.parse(toZoned(span.start + "T" + shift.start, shift.zone));
    } catch {
      // A non-existent local time must not suppress reminders for other events.
      return NaN;
    }
  }
  return new Date(span.start + "T09:00:00").getTime();
}

// Schedule just the next due notification. A visible, already-open client refreshes
// the queue on account revision changes and at the next midnight.
export function browserReminders() {
  let timer,
    generation = 0,
    currentUser = "",
    seen = new Map();
  const key = (id) => "timepin.reminders.seen." + id;
  function stop() {
    generation++;
    clearTimeout(timer);
  }
  async function refresh(state) {
    stop();
    const ticket = generation,
      id = state.user?.id,
      mode = localStorage.getItem("timepin.notifications." + id);
    if (
      !id ||
      state.public ||
      document.hidden ||
      !["yes", "page"].includes(mode)
    )
      return;
    if (id !== currentUser) {
      currentUser = id;
      try {
        seen = new Map(JSON.parse(localStorage.getItem(key(id)) || "[]"));
      } catch {
        seen = new Map();
      }
    }
    const pref = await workspace("notification.detail");
    const device = browserReminderOptions(id);
    const now = new Date(),
      today = day(now),
      tomorrow = plus(today, 1);
    const queryWindow = {
      start: plus(today, -2),
      end: plus(today, 30),
      zone,
      ...(pref.participantsOnly ? { participantId: id } : {}),
    };
    const batches = await Promise.all(
      state.calendars
        .filter((c) => !device.muted.includes(c.id))
        .map(async (c) => ({
          id: c.id,
          events: (
            await command({
              op: "event.query",
              calendarId: c.id,
              window: queryWindow,
            })
          ).occurrences,
        })),
    );
    if (ticket !== generation) return;
    const midnight = new Date(tomorrow + "T00:00:00").getTime();
    const entries = [];
    let todayCount = 0;
    for (const batch of batches)
      for (const event of batch.events) {
        const s = event.span,
          all = s.kind === "date",
          start = reminderStart(event);
        const startDay = all ? s.start : day(new Date(s.start)),
          endDay = all ? plus(s.end, -1) : day(new Date(Date.parse(s.end) - 1));
        if (startDay <= today && today <= endDay) todayCount++;
        for (const m of event.reminderMinutes ?? [device.minutes]) {
          const when = start - m * 60000,
            stamp = [batch.id, event.eventId, event.on, when].join("/");
          if (when >= now.getTime() - 60000 && when < midnight)
            entries.push({
              when,
              stamp,
              title: event.title,
              body: m ? "将在 " + m + " 分钟后开始" : "日程即将开始",
            });
        }
      }
    if (pref.digestTime) {
      const when = new Date(today + "T" + pref.digestTime + ":00").getTime();
      if (when >= now.getTime() - 60000)
        entries.push({
          when,
          stamp: "digest/" + today,
          title: "今天的日程",
          body: "今天共有 " + todayCount + " 条日程",
        });
    }
    entries.sort((a, b) => a.when - b.when);
    function deliver() {
      if (ticket !== generation) return;
      const time = Date.now();
      for (const [s, v] of seen) if (v < time - 86400000) seen.delete(s);
      const due = [];
      while (entries.length && entries[0].when <= time) {
        const entry = entries.shift();
        if (seen.has(entry.stamp) || entry.when < time - 60000) continue;
        due.push(entry);
        seen.set(entry.stamp, time);
      }
      if (due.length) {
        const title =
          due.length === 1 ? due[0].title : due.length + " 条日历提醒";
        const body =
          due.length === 1
            ? due[0].body
            : due.map((entry) => entry.title + " · " + entry.body).join("；");
        message(title + " · " + body);
        if (
          mode === "yes" &&
          "Notification" in window &&
          Notification.permission === "granted"
        ) {
          try {
            const note = new Notification(title, {
              body,
              tag: "timepin/" + id + "/" + due[0].stamp,
            });
            note.onclick = () => window.focus();
          } catch {
            /* Some mobile browsers only support the in-page notification. */
          }
        }
        localStorage.setItem(key(id), JSON.stringify([...seen]));
      }
      const next = entries[0]?.when;
      timer = setTimeout(
        next ? deliver : () => refresh(state).catch(() => {}),
        Math.max(25, (next || midnight) - time),
      );
    }
    deliver();
  }
  return { refresh, stop };
}
