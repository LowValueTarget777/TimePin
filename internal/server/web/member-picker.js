import { action, api, el, input, row } from "./ui.js";

// Resolve members only on demand. Keep the ID field for existing participants
// who are no longer in the current directory and for callers pasting IDs.
export function memberPicker(user, books, target, mode) {
  const picks = el("div", undefined, "member-picks");
  const title = { many: "点选参与人", one: "按成员筛选", mention: "提及成员" }[mode];
  const current = () =>
    new Set(
      target.value
        .split(/[,，]/)
        .map((v) => v.trim())
        .filter(Boolean),
    );
  let epoch = 0;
  function clear() {
    epoch++;
    picks.replaceChildren();
    picks.hidden = true;
  }
  clear();
  const show = action(
    title,
    async () => {
      if (!picks.hidden) return clear();
      const ticket = ++epoch;
      const pages = await Promise.all(
        books().map((calendarId) =>
          api("workspace", { op: "collab.members", calendarId }, { expectedUser: user.id }),
        ),
      );
      if (ticket !== epoch || !picks.isConnected) return;
      const members = new Map(pages.flatMap((p) => p.items.map((m) => [m.id, m.name])));
      picks.hidden = false;
      for (const [id, name] of members) {
        if (mode === "many") {
          const label = el("label"),
            check = input("checkbox");
          check.checked = current().has(id);
          check.value = id;
          check.onchange = () => {
            const values = current();
            if (check.checked) values.add(id);
            else values.delete(id);
            target.value = [...values].join(", ");
          };
          label.append(check, el("span", name));
          picks.append(label);
        } else {
          picks.append(
            action(name, () => {
              if (mode === "one") target.value = id;
              else {
                const text = "@" + name + " ";
                if (target.value.length + text.length > target.maxLength) throw Error("留言过长");
                target.setRangeText(text, target.selectionStart, target.selectionEnd, "end");
              }
              clear();
              target.focus();
            }),
          );
        }
      }
      if (mode === "mention") picks.append(el("small", "插入名字，不会单独发送通知。", "subtle"));
    },
    "link",
  );
  target.addEventListener("input", clear);
  const node = el("div", undefined, "member-picker");
  node.append(row(show), picks);
  return { node, clear };
}
