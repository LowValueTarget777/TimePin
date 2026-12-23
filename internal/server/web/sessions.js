import { $, action, api, el, message, modal, row, uid } from "./ui.js";
import { icon } from "./components.js";

// Passive refreshes, timers and background tabs never count as activity.
export function watchSession(state) {
  let last = -Infinity, busy = false;
  const active = async () => {
    if (busy || document.hidden || !state.user || !state.sessionDays ||
        performance.now() - last < 60000) return;
    busy = true;
    last = performance.now();
    try {
      await api("manage", { op: "session.refresh" }, { expectedUser: state.user.id });
    } catch (e) {
      // A stale tab must not renew another account after an account switch.
      if (e.status === 409) location.reload();
      // Network failures leave the login intact. Retry on later activity.
    } finally {
      busy = false;
    }
  };
  for (const name of ["pointerdown", "keydown", "wheel", "visibilitychange"])
    document.addEventListener(name, active, { passive: true });
  window.addEventListener("pageshow", active);
  active();
}

const format = new Intl.DateTimeFormat("zh-CN", {dateStyle:"medium", timeStyle:"short"});
const stamp = t => format.format(t * 1000);

export async function loginDevices(user) {
  const expectedUser = user.id;
  const call = data => api("manage", data, { expectedUser });
  const body = modal("登录设备");
  const list = el("div", "正在读取登录记录…", "session-list");
  body.append(el("p", "每次登录单独列出。使用时自动续期，连续 90 天未使用需重新登录。", "account-detail"), list);
  function ask(device) {
    const question = el("div", undefined, "session-confirm");
    const target = device?.id ?? "*", operationId = uid();
    const confirm = action("确认退出", async () => {
      const { revoked } = await call({op:"session.revoke", target, operationId});
      message("已退出 " + revoked + " 个登录");
      if (list.isConnected) await load();
    }, "danger");
    const back = action("取消", () => { question.remove(); list.hidden = false; });
    question.append(el("strong", device ? "退出 " + device.name + "？" : "退出全部其他设备？"),
      el("p", device ? "登录时间 " + stamp(device.created) : "仅保留当前登录。"),
      el("p", "退出后需要重新登录。离线设备联网后生效，未提交的草稿会保留。"),
      row(back, confirm));
    list.hidden = true;
    body.append(question);
    back.focus();
  }
  async function load() {
    const { devices } = await call({op:"session.detail"});
    if (!list.isConnected) return;
    body.querySelector(".session-confirm")?.remove();
    list.hidden = false;
    list.replaceChildren();
    for (const d of devices) {
      const tile = el("article", undefined, "session-device");
      const label = el("div");
      label.append(el("strong", d.name), el("small", "最近使用 " + stamp(d.lastUsed)),
        el("small", "登录于 " + stamp(d.created)));
      tile.append(icon(/Android|iPhone|iPad/.test(d.name) ? "phone" : "monitor"), label,
        d.current ? el("span", "当前设备") : action("退出", () => ask(d), "danger"));
      list.append(tile);
    }
    if (devices.length > 1)
      list.append(action("退出其他所有设备", () => ask(null), "danger"));
    else list.append(el("small", "没有其他登录设备"));
  }
  try { await load(); }
  catch (e) {
    list.replaceChildren(action("重新加载", load));
    throw e;
  }
}
