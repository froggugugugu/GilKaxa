// ツールバーのアイコン(かショートカット)で、開いているタブの origin の 1 件を Mac アプリに求めて入力する。
// 鍵も候補の一覧も持たない。受け取った値は保存せず、記録もしない。
import { fillLogin } from "./fill.js";
import { MESSAGES } from "./messages.js";
import { HOST_NAME, fillRequest, originOf, parseResponse } from "./protocol.js";

/** アプリの承認の期限(120 秒)より長くする。 */
export const RESPONSE_TIMEOUT_MS = 150_000;

/** Chrome の切断の理由を、表示の種類に分ける。 */
function disconnectCode(message = "") {
  if (message.includes("host not found")) return "host_not_found";
  if (message.includes("forbidden")) return "host_forbidden";
  return "disconnected";
}

export function createController(chrome, { timeoutMs = RESPONSE_TIMEOUT_MS } = {}) {
  let busy = false;

  /** 1 接続で 1 件。connectNative は応答を待つあいだ service worker を止めない。 */
  function ask(request) {
    return new Promise((resolve) => {
      let port;
      let done = false;
      let timer;
      const finish = (result) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        port?.disconnect();
        resolve(result);
      };
      try {
        port = chrome.runtime.connectNative(HOST_NAME);
        port.onMessage.addListener((message) => finish(parseResponse(message, request) ?? { error: "invalid_response" }));
        port.onDisconnect.addListener(() => finish({ error: disconnectCode(chrome.runtime.lastError?.message) }));
        timer = setTimeout(() => finish({ error: "timeout" }), timeoutMs);
        port.postMessage(request);
      } catch {
        finish({ error: "disconnected" });
      }
    });
  }

  /** 最上位フレームで実行する。実行できなければ fill_failed。 */
  async function inject(tabId, origin, credential) {
    try {
      const [frame] = await chrome.scripting.executeScript({
        target: { tabId, frameIds: [0] },
        func: fillLogin,
        args: [origin, credential],
      });
      return frame?.result?.status ?? "fill_failed";
    } catch {
      return "fill_failed";
    }
  }

  /** 表示の種類を返す。成功は null。 */
  async function fillTab(tab) {
    const origin = originOf(tab.url);
    if (origin === null) return "unsupported_page";

    // 欄が無いページでは、アプリに求めない(承認させない)
    const probe = await inject(tab.id, origin, null);
    if (probe !== "ok") return probe;

    await chrome.action.setBadgeText({ tabId: tab.id, text: "…" });
    await chrome.action.setTitle({ tabId: tab.id, title: "GilKaxa アプリで承認してください" });
    const response = await ask(fillRequest(crypto.randomUUID(), origin));
    if (response.error) return response.error;

    // 待っているあいだの遷移を確かめる。注入した関数もページの中でもう一度確かめる
    const current = await chrome.tabs.get(tab.id).catch(() => null);
    if (originOf(current?.url) !== origin) return "origin_changed";
    const status = await inject(tab.id, origin, { username: response.username, password: response.password });
    return status === "ok" ? null : status;
  }

  // アイコンに付けるのは拡張の中だけの表示にする(ページには何も足さない)
  async function show(tabId, code) {
    if (code === null) {
      await chrome.action.setBadgeText({ tabId, text: "" });
      await chrome.action.setTitle({ tabId, title: "GilKaxa で入力する" });
      return;
    }
    await chrome.action.setPopup({ tabId, popup: `popup.html?code=${encodeURIComponent(code)}&tab=${tabId}` });
    await chrome.action.setBadgeText({ tabId, text: "!" });
    await chrome.action.setTitle({ tabId, title: MESSAGES[code] });
    // 開けなくても(ウインドウが前面でないなど)、次にアイコンを押すと開く
    await chrome.action.openPopup?.().catch(() => {});
  }

  async function onClicked(tab) {
    if (busy || tab?.id === undefined) return;
    busy = true;
    try {
      let code;
      try {
        code = await fillTab(tab);
      } catch {
        code = "fill_failed";
      }
      // タブが閉じられていると表示できない
      await show(tab.id, code).catch(() => {});
    } finally {
      busy = false;
    }
  }

  return { onClicked, register: () => chrome.action.onClicked.addListener(onClicked) };
}

if (globalThis.chrome?.action) createController(globalThis.chrome).register();
