import {
  action,
  api,
  command,
  el,
  field,
  form,
  input,
  message,
  modal,
  pair,
  plus,
  row,
  run,
  select,
  zone,
} from "./ui.js";
import { writeWorkspace } from "./workspace.js";
import { datePicker } from "./planner-view.js";
import { timeZoneSelect } from "./event.js";
import { shiftLabel } from "./shift.js";

const hint = (text) => el("small", text, "subtle");
const statusNames = { pending: "待确认", accepted: "已换班", declined: "已拒绝", canceled: "已取消" };
const readAs = (user, calendarId, op, fields = {}) =>
  api("workspace", { op, calendarId, ...fields }, { expectedUser: user.id });

export async function readers(state, book, record, reopen) {
  const body = modal("已读确认");
  const eventId = record.id,
    calendarId = book.id,
    user = state.user;
  const view = el("div", undefined, "collaboration");
  body.append(view, action("返回日程", reopen, "link"));
  async function load() {
    const result = await readAs(user, calendarId, "event.readers", { eventId });
    if (!view.isConnected) return;
    if (result.version !== record.version) {
      view.replaceChildren(el("p", "这条日程有更新，请返回日程核对后再确认。"));
      return;
    }
    const yes = result.items.filter((m) => m.read);
    view.replaceChildren(
      el("h3", record.event.title),
      hint("当前版本 v" + record.version + " · 更新后需要重新确认"),
    );
    if (!yes.some((m) => m.id === user.id))
      view.append(
        action(
          "我已阅读此版本",
          async () => {
            await writeWorkspace(user, "event.ack", { calendarId, eventId, baseVersion: record.version });
            await load();
          },
          "primary",
        ),
      );
    for (const [label, items] of [
      ["已读", yes],
      ["未读", result.items.filter((m) => !m.read)],
    ]) {
      view.append(
        el("strong", label + " · " + items.length),
        el("p", items.map((m) => m.name).join("、") || "无"),
      );
    }
  }
  return load();
}

function choices(title, options, selected = []) {
  const node = el("fieldset", undefined, "member-picks");
  node.append(el("legend", title));
  const controls = options.map(([id, name, note]) => {
    const check = input("checkbox"),
      label = el("label");
    check.checked = selected.includes(id);
    check.value = id;
    label.append(check, el("span", name));
    if (note) label.append(hint(note));
    node.append(label);
    return check;
  });
  return { node, values: () => controls.filter((c) => c.checked).map((c) => c.value) };
}

function availability({ state, date, view, directory, write, read, reload }) {
  const sources = choices(
    "我的忙闲来源",
    state.calendars.map((c) => [c.id, c.name]),
    directory.calendarIds,
  );
  const share = el("details", undefined, "event-details");
  const hasSources = directory.calendarIds?.length;
  share.open = !hasSources;
  async function update(calendarIds) {
    if (calendarIds.length > 20) throw Error("最多选择 20 本来源日历");
    await write("availability.share", { calendarIds, baseVersion: directory.version });
    message(calendarIds.length ? "已更新忙闲共享" : "已停止共享忙闲");
    await reload();
  }
  const actions = row(action("保存忙闲共享", () => update(sources.values()), "primary"));
  if (hasSources) actions.append(action("停止共享", () => update([]), "danger"));
  share.append(
    el("summary", hasSources ? "已共享忙闲 · " + hasSources + " 本来源" : "设置我的忙闲共享"),
    el("p", "当前日历成员只能查询空闲时段，无法看到来源日历名称和日程内容。可随时关闭。", "subtle"),
    sources.node,
    actions,
  );
  view.append(share);
  const shared = directory.items.filter((m) => m.sharing);
  if (!shared.length) {
    view.append(hint("暂时没有成员共享忙闲。"));
    return;
  }
  const members = choices(
    "一起查询的成员",
    shared.map((m) => [m.id, m.name]),
    shared.slice(0, 20).map((m) => m.id),
  );
  const selected = input("date", date),
    tz = timeZoneSelect(zone),
    slots = el("div", undefined, "free-slots");
  selected.required = true;
  let epoch = 0;
  const query = form(
    "查找共同空闲",
    async () => {
      const memberIds = members.values();
      if (!memberIds.length || memberIds.length > 20) throw Error("请选择 1 至 20 位已共享忙闲的成员");
      const ticket = ++epoch;
      const result = await read("availability.query", {
        date: selected.value,
        timeZone: tz.value,
        memberIds,
      });
      if (ticket !== epoch || !slots.isConnected) return;
      slots.replaceChildren(
        ...(result.slots || []).map((slot) => el("span", slot.start + " – " + slot.end)),
      );
      if (!slots.childElementCount) slots.append(hint("这一天没有共同空闲的半小时时段。"));
    },
    members.node,
    pair(field("查询日期", selected), field("查询时区", tz)),
    hint("仅显示所选成员共同空闲的完整半小时时段。"),
  );
  query.oninput = () => {
    epoch++;
    slots.replaceChildren();
  };
  view.append(query, slots);
}

async function pages({ view, read }, op, render, empty) {
  const list = el("div", undefined, "planner-lines");
  let before;
  const more = action("加载更多", load);
  more.hidden = true;
  view.append(list, more);
  async function load() {
    const page = await read(op, before ? { before } : {});
    if (!list.isConnected) return;
    if (!before && !page.items?.length) list.append(hint(empty));
    for (const item of page.items || []) list.append(render(item));
    if (page.more && (!page.nextBefore || (before && page.nextBefore >= before)))
      throw Error("无法继续翻页，请刷新");
    before = page.nextBefore;
    more.hidden = !page.more;
  }
  await load();
}

function polls(ctx) {
  const { state, date, view, write, reload, memberName } = ctx;
  const create = el("details", undefined, "event-details"),
    title = input("text");
  title.required = true;
  title.maxLength = 120;
  const count = hint("请选择 2 至 16 个不同日期");
  let dates = [];
  const picker = datePicker(
    date,
    (values) => {
      dates = values;
      count.textContent = "已选 " + dates.length + " 天 · " + dates.join("、");
    },
    { maximum: 16, sunday: state.sundayFirst },
  );
  create.append(
    el("summary", "新建日期投票"),
    form(
      "发起投票",
      async () => {
        if (dates.length < 2) throw Error("请至少选择两个日期");
        if (!title.value.trim()) throw Error("请填写投票主题");
        await write("poll.create", { title: title.value.trim(), dates });
        await reload();
      },
      field("投票主题", title),
      picker,
      count,
    ),
  );
  view.append(create);
  function render(poll) {
    const card = el("article", undefined, "planner-entry");
    const votes = poll.votes || [],
      mine = votes.find((v) => v.userId === state.user.id)?.dates || [];
    card.append(
      el("strong", poll.title),
      hint(memberName(poll.creatorId) + " 发起 · " + (poll.closed ? "已结束" : "投票中")),
    );
    const dates = choices(
      "可参加的日期（多选）",
      poll.dates.map((d) => {
        const voters = votes.filter((v) => v.dates.includes(d)).map((v) => memberName(v.userId));
        return [d, d, voters.length + " 票" + (voters.length ? " · " + voters.join("、") : "")];
      }),
      mine,
    );
    dates.node.disabled = poll.closed;
    card.append(dates.node);
    if (!poll.closed) {
      async function vote(values) {
        await write("poll.vote", { id: poll.id, dates: values });
        message(values.length ? "已提交投票" : "已撤票");
        await reload();
      }
      const options = row(action("提交投票", () => vote(dates.values()), "primary"));
      if (mine.length) options.append(action("撤票", () => vote([])));
      if (poll.creatorId === state.user.id)
        options.append(
          action(
            "结束投票",
            async () => {
              if (!confirm("结束投票后将不能修改选择，确认结束？")) return;
              await write("poll.close", { id: poll.id, baseVersion: poll.version });
              await reload();
            },
            "danger",
          ),
        );
      card.append(options);
    }
    return card;
  }
  return pages(ctx, "poll.list", render, "还没有投票。可以发起聚会或值班日期投票。");
}

function swapForm(ctx) {
  const { state, date, directory, calendarId, write, reload } = ctx;
  const other = select([
    ["", "请选择成员"],
    ...directory.items.filter((m) => m.id !== state.user.id).map((m) => [m.id, m.name]),
  ]);
  other.required = true;
  const mine = input("date", date),
    theirs = input("date", plus(date, 1)),
    offer = select([]),
    wanted = select([]);
  mine.required = theirs.required = offer.required = wanted.required = true;
  let ticket = 0;
  const schedule = async (day, participantId, exclude, picker, check) => {
    picker.replaceChildren(new Option("读取班次…", ""));
    if (!day || !participantId) return;
    const { occurrences } = await command({
      op: "event.query",
      calendarId,
      window: { start: day, end: plus(day, 1), zone, participantId },
    });
    if (!check()) return;
    const matches = occurrences.filter(
      (e) => e.shift?.kind === "work" && !e.participants?.includes(exclude),
    );
    picker.replaceChildren(
      ...matches.map(
        (e) => new Option(e.title + " · " + shiftLabel(e.shift), JSON.stringify([e.eventId, e.version])),
      ),
    );
    if (!matches.length) picker.append(new Option("没有符合条件的班次", ""));
  };
  function update() {
    const rev = ++ticket,
      check = () => fields.isConnected && rev === ticket;
    if (!other.value) {
      for (const s of [offer, wanted]) s.replaceChildren(new Option("请先选择成员", ""));
      return;
    }
    return Promise.all([
      schedule(mine.value, state.user.id, other.value, offer, check),
      schedule(theirs.value, other.value, state.user.id, wanted, check),
    ]);
  }
  const fields = form(
    "发送换班申请",
    async () => {
      const [eventId, baseVersion] = JSON.parse(offer.value);
      const [otherEventId, otherVersion] = JSON.parse(wanted.value);
      const participantId = other.value,
        rev = ticket;
      const records = await Promise.all(
        [eventId, otherEventId].map((id) => command({ op: "event.get", calendarId, eventId: id })),
      );
      if (!fields.isConnected || rev !== ticket) return;
      for (const [i, { record }] of records.entries()) {
        if (record.deleted || record.version !== [baseVersion, otherVersion][i])
          throw Error("班次已变化，请重新选择日期");
        if (record.event.repeat) throw Error("重复日程不能换班，请选择单次工作班");
      }
      if (
        !confirm(
          "用 " +
            mine.value +
            " 的「" +
            records[0].record.event.title +
            "」换 " +
            theirs.value +
            " 的「" +
            records[1].record.event.title +
            "」？对方同意后只交换参与人。",
        )
      )
        return;
      await write("swap.request", { eventId, baseVersion, otherEventId, otherVersion, participantId });
      await reload();
    },
    field("换班对象", other),
    pair(field("我的日期", mine), field("对方日期", theirs)),
    field("我的工作班", offer),
    field("对方的工作班", wanted),
    hint("先在日程里设置参与人。需要同一本日历内两条非重复工作班，双方须分别有权编辑自己的班次。"),
  );
  for (const control of [mine, theirs, other]) control.onchange = () => run(update);
  update();
  return fields;
}

function swaps(ctx) {
  const { view, book, memberName, state, write, reload, refresh } = ctx;
  if (book.role !== "reader") {
    const start = el("details", undefined, "event-details");
    start.append(el("summary", "新建换班申请"), swapForm(ctx));
    view.append(start);
  }
  function render(item) {
    const card = el("article", undefined, "planner-entry");
    card.append(
      el("strong", statusNames[item.status] || item.status),
      el("span", memberName(item.requesterId) + " · " + item.day + " · " + item.title),
      el("span", memberName(item.participantId) + " · " + item.otherDay + " · " + item.otherTitle),
    );
    async function respond(decision) {
      if (decision === "accept" && !confirm("同意后会同时交换以上两条班次的参与人，确认换班？")) return;
      await write("swap.respond", { id: item.id, decision });
      if (decision === "accept") await refresh();
      await reload();
    }
    if (item.status === "pending") {
      if (item.requesterId === state.user.id) card.append(action("取消申请", () => respond("cancel")));
      else if (item.participantId === state.user.id)
        card.append(
          row(
            action("同意换班", () => respond("accept"), "primary"),
            action("拒绝换班", () => respond("decline")),
          ),
        );
    }
    return card;
  }
  return pages(ctx, "swap.list", render, "暂时没有与你相关的换班申请。");
}

export async function collaboration(state, refresh, date) {
  const body = modal("成员协作");
  if (!state.calendars.length) {
    body.append(el("p", "请先创建或加入一本日历。"));
    return;
  }
  const calendar = select(state.calendars.map((c) => [c.id, c.name]));
  const tabs = el("div", undefined, "roster-tabs");
  const view = el("div", undefined, "collaboration");
  let tab = "共同空闲",
    epoch = 0;
  const panels = { 共同空闲: availability, 日期投票: polls, 换班: swaps };
  body.append(field("协作日历", calendar), tabs, view);
  calendar.onchange = () => run(load);
  async function load() {
    const ticket = ++epoch,
      calendarId = calendar.value,
      user = state.user;
    const read = (op, data) => readAs(user, calendarId, op, data);
    const write = (op, data) => writeWorkspace(user, op, { calendarId, ...data });
    const current = () => view.isConnected && ticket === epoch;
    tabs.replaceChildren();
    for (const label of Object.keys(panels)) {
      const button = action(label, () => {
        tab = label;
        return load();
      });
      button.setAttribute("aria-pressed", String(label === tab));
      tabs.append(button);
    }
    view.replaceChildren();
    const directory = await read("collab.members");
    if (!current()) return;
    view.append(
      row(hint("当前日历 · " + directory.items.length + " 位成员"), action("刷新", load, "link")),
    );
    return panels[tab]({
      calendarId,
      read,
      write,
      view,
      state,
      date,
      directory,
      refresh,
      book: state.calendars.find((c) => c.id === calendarId),
      memberName: (id) => directory.items.find((m) => m.id === id)?.name || "已离开的成员",
      reload: () => current() && load(),
    });
  }
  return load();
}

// Give confirmations readable names from the signed-in account. A model cannot
// silently share availability sourced from a calendar outside the selected set.
export async function collaborationProposal(state, selected, proposal, signal) {
  const { op, calendarId, id, dates } = proposal;
  const options = { signal, expectedUser: state.user.id };
  const read = (op, data) => api("workspace", { op, calendarId, ...data }, options);
  const bookName = (key) => {
    const book = state.calendars.find((c) => c.id === key);
    if (!book || !selected.includes(key)) throw Error("请先选中相关日历再操作");
    return book.name;
  };
  const detail = el("section", undefined, "planner-entry rule-proposal");
  let title;
  async function findItem(op) {
    let before;
    for (;;) {
      const result = await read(op, before ? { before } : {});
      const found = result.items?.find((item) => item.id === id);
      if (found) return found;
      if (!result.more || !result.nextBefore || (before && result.nextBefore >= before))
        throw Error("找不到这项操作，请重新查询");
      before = result.nextBefore;
    }
  }
  async function event(eventId, version) {
    const { record } = await api("commands", { v: 1, op: "event.get", calendarId, eventId }, options);
    if (!record || record.deleted || record.version !== version) throw Error("日程已改变，请重新查询");
    return record.event.span.start + " · " + record.event.title;
  }
  if (op === "availability.share") {
    const sources = proposal.calendarIds.map(bookName);
    title = sources.length ? "共享我的忙闲" : "停止共享我的忙闲";
    if (sources.length)
      detail.append(
        el("strong", "忙闲来源 · " + sources.join("、")),
        el("span", "此日历成员可以查询你的空闲时段，不会看到来源日历名称或日程内容。"),
      );
  } else if (op === "event.ack") {
    title = "确认已读";
    detail.append(
      el("span", await event(proposal.eventId, proposal.baseVersion)),
      hint("只确认当前版本"),
    );
  } else if (op.startsWith("poll.")) {
    title =
      op === "poll.create"
        ? "发起日期投票"
        : op === "poll.close"
          ? "结束日期投票"
          : dates.length
            ? "提交投票"
            : "撤回投票";
    detail.append(
      el("strong", op === "poll.create" ? proposal.title : (await findItem("poll.list")).title),
    );
    if (dates?.length) detail.append(el("span", dates.join("、")));
  } else {
    const directory = await read("collab.members");
    const name = (id) => directory.items.find((m) => m.id === id)?.name || "已离开的成员";
    if (op === "swap.request") {
      title = "发送换班申请";
      detail.append(
        el("span", "我的班次 · " + (await event(proposal.eventId, proposal.baseVersion))),
        el(
          "span",
          name(proposal.participantId) +
            " · " +
            (await event(proposal.otherEventId, proposal.otherVersion)),
        ),
      );
    } else {
      const swap = await findItem("swap.list");
      title = { accept: "同意换班", decline: "拒绝换班", cancel: "取消换班" }[proposal.decision];
      detail.append(
        el("span", name(swap.requesterId) + " · " + swap.day + " · " + swap.title),
        el("span", name(swap.participantId) + " · " + swap.otherDay + " · " + swap.otherTitle),
      );
    }
    if (op === "swap.request" || proposal.decision === "accept")
      detail.append(el("strong", "双方确认后交换上述班次的参与人。"));
  }
  return { title: title + " · " + bookName(calendarId), detail };
}
