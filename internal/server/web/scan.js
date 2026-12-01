import {
  $,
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
  select,
  uid,
  zone,
} from "./ui.js";
import { choices, modelSummary, personalScan } from "./models.js";
import { readData } from "./event-collaboration.js";
import { localStamp, toZoned } from "./event.js";

export function scanEvents(state, refresh, date) {
  const books = state.calendars.filter((c) => c.role !== "reader"),
    body = modal("从图片创建日程");
  if (!books.length) {
    body.append(el("p", "请先取得可写日历权限"));
    return;
  }
  const cal = select(books.map((c) => [c.id, c.name])),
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
        const image = await readData(file);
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
        const drafts = response.events.map((event, i) => draftRow(event, i));
        if (!drafts.length) {
          status.textContent = "没有识别出带日期的日程";
          return;
        }
        const rows = el("div", undefined, "scan-drafts");
        const receipt = el("p", "", "subtle");
        const sourceId = "scan-" + uid();
        let prepared,
          draftRevision = 0;
        const commit = action(
          "确认导入",
          async () => {
            if (!prepared) return;
            const result = await command(prepared);
            await refresh();
            $("dialog").close();
            message(
              "已导入 " +
                result.rows.filter(
                  (r) => r.outcome === "created" || r.outcome === "updated",
                ).length +
                " 条日程",
            );
          },
          "primary",
        );
        commit.hidden = true;
        rows.oninput = () => {
          draftRevision++;
          prepared = null;
          commit.hidden = true;
          receipt.textContent = "";
        };
        rows.append(...drafts.map((d) => d.node));
        const preview = form(
          "预览选中的日程",
          async () => {
            const entries = drafts
              .filter((d) => d.checked())
              .map((d) => ({ externalId: d.id, event: d.value() }));
            if (!entries.length) throw Error("请至少选择一条日程");
            const revision = draftRevision,
              operationId = uid(),
              batch = { source: sourceId, rows: entries },
              calendarId = cal.value;
            const result = await command({
              op: "import.preview",
              calendarId,
              batch,
              operationId,
            });
            if (
              ticket !== epoch ||
              revision !== draftRevision ||
              !receipt.isConnected
            )
              return;
            const bad = result.rows.filter(
              (r) => !["created", "updated", "unchanged"].includes(r.outcome),
            );
            if (bad.length)
              throw Error(
                "请核对第 " +
                  bad.map((x) => x.index + 1).join("、") +
                  " 条日程",
              );
            prepared = {
              op: "import.commit",
              calendarId,
              operationId,
              batch: {
                ...batch,
                rows: entries.map((entry, i) => ({
                  ...entry,
                  baseVersion: result.rows[i].baseVersion,
                })),
              },
            };
            receipt.textContent = "已预览 " + entries.length + " 条";
            commit.hidden = false;
          },
          rows,
        );
        output.append(preview, receipt, commit);
      },
      field("写入日历", cal),
      field("图片（可拍照或从相册选择）", photo),
      field("识别参考日期", reference),
      explain,
    ),
    status,
    output,
  );
}
function draftRow(raw, i) {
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
  return {
    node,
    id: "row-" + (i + 1),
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
