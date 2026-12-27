// テスト用の手書きの偽の DOM と chrome。
import vm from "node:vm";
import { fillLogin } from "../fill.js";

export function input(type, { autocomplete, form = null, value = "", hidden = false, disabled = false, readOnly = false, rect } = {}) {
  return {
    type, form, value, disabled, readOnly, events: [],
    getAttribute: (name) => (name === "autocomplete" ? autocomplete ?? null : null),
    getClientRects: () => (hidden ? [] : [1]),
    getBoundingClientRect: () => rect ?? { width: 200, height: 24, right: 300, bottom: 100 },
    checkVisibility: () => !hidden,
    focus() {},
    dispatchEvent(event) { this.events.push(`${event.type}:${event.bubbles}`); },
  };
}

/** 注入と同じく、関数の文字列だけを別の文脈で評価する(外の名前を参照していれば失敗する)。 */
export function runInPage(inputs, args, { origin = "https://example.com", active = null, documentOrigin = origin } = {}) {
  const context = {
    location: { origin },
    origin: documentOrigin,
    scrollX: 0,
    scrollY: 0,
    document: { activeElement: active, querySelectorAll: () => inputs },
    Event: class { constructor(type, init) { this.type = type; this.bubbles = init.bubbles; } },
    args,
  };
  return vm.runInNewContext(`(${fillLogin.toString()})(...args)`, context);
}

function listeners() {
  const all = [];
  return { addListener: (f) => all.push(f), emit: (...a) => all.forEach((f) => f(...a)) };
}

/**
 * [reply](request, port) がアプリの応答を作る。[page] は { inputs, origin }。
 * calls には chrome の呼び出しを残す。
 */
export function fakeChrome({ reply, page, connectError }) {
  const calls = [];
  const sent = [];
  const chrome = {
    runtime: {
      lastError: undefined,
      connectNative(name) {
        calls.push(["connectNative", name]);
        if (connectError) throw new Error(connectError);
        const port = {
          disconnected: false,
          onMessage: listeners(),
          onDisconnect: listeners(),
          disconnect() { this.disconnected = true; },
          postMessage(message) {
            sent.push(message);
            queueMicrotask(() => reply?.(message, port, chrome));
          },
        };
        chrome.port = port;
        return port;
      },
    },
    scripting: {
      async executeScript({ target, func, args }) {
        calls.push(["executeScript", target, args]);
        if (page.blocked) throw new Error("Cannot access contents of the page");
        if (func !== fillLogin) throw new Error("unexpected func");
        const result = runInPage(page.inputs, structuredClone(args), { origin: page.origin, documentOrigin: page.origin });
        return [{ frameId: 0, result: { ...result } }];
      },
    },
    tabs: { async get(id) { return { id, url: page.tabUrl ?? `${page.origin}/login` }; } },
    action: { onClicked: listeners() },
  };
  for (const name of ["setPopup", "setBadgeText", "setTitle"]) chrome.action[name] = async (a) => { calls.push([name, a]); };
  chrome.action.openPopup = async () => { calls.push(["openPopup"]); };
  return { chrome, calls, sent };
}
