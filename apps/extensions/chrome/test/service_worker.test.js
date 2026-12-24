import { test } from "node:test";
import assert from "node:assert/strict";
import { createController } from "../service_worker.js";
import { MESSAGES } from "../messages.js";
import { fakeChrome, input } from "./fakes.js";
import { matches } from "./schema.js";

const ORIGIN = "https://example.com";
const SECRET = "synthetic-password";
const TAB = { id: 7, url: `${ORIGIN}/login` };

const credential = (request) => ({
  version: 1, type: "credential", requestId: request.requestId, origin: request.origin, username: "taro", password: SECRET,
});
const answer = (request, port) => port.onMessage.emit(credential(request));
const newPage = () => ({ origin: ORIGIN, inputs: [input("text"), input("password")] });

async function click(options, tab = TAB) {
  const page = options.page ?? newPage();
  const fake = fakeChrome({ reply: answer, ...options, page });
  await createController(fake.chrome, { timeoutMs: options.timeoutMs ?? 1000 }).onClicked(tab);
  const popup = fake.calls.find(([name]) => name === "setPopup")?.[1].popup;
  const code = popup ? new URL(popup, "https://x.invalid/").searchParams.get("code") : null;
  return { ...fake, page, code };
}

test("origin を送り、応答を最上位フレームに入力して切断する", async () => {
  const { sent, calls, page, code, chrome } = await click({});
  assert.equal(code, null);
  assert.equal(sent.length, 1);
  assert.ok(matches(sent[0]));
  assert.equal(sent[0].origin, ORIGIN);
  assert.deepEqual(page.inputs.map((el) => el.value), ["taro", SECRET]);
  assert.ok(calls.filter(([n]) => n === "executeScript").every(([, target]) => target.frameIds.join() === "0" && !target.allFrames));
  assert.ok(chrome.port.disconnected);
});

test("待っているあいだに別の origin へ移ったら入力しない", async () => {
  const page = newPage();
  const { code, calls } = await click({
    page,
    reply: (request, port) => {
      page.tabUrl = "https://evil.example/";
      answer(request, port);
    },
  });
  assert.equal(code, "origin_changed");
  assert.equal(calls.filter(([n]) => n === "executeScript").length, 1); // 欄の有無の確認だけ
  assert.ok(page.inputs.every((el) => el.value === ""));
});

test("タブの URL が読めなくなったら(activeTab の失効)入力しない", async () => {
  const page = newPage();
  const { code } = await click({ page, reply: (request, port) => { page.tabUrl = ""; answer(request, port); } });
  assert.equal(code, "origin_changed");
  assert.ok(page.inputs.every((el) => el.value === ""));
});

test("確認の直後に遷移しても、ページの中の照合で入力しない", async () => {
  const page = newPage();
  const { code } = await click({
    page,
    reply: (request, port) => {
      page.tabUrl = `${ORIGIN}/login`;
      page.origin = "https://evil.example";
      answer(request, port);
    },
  });
  assert.equal(code, "origin_changed");
  assert.ok(page.inputs.every((el) => el.value === ""));
});

test("欄が無いページと対象外のページでは、アプリに求めない", async () => {
  const none = await click({ page: { origin: ORIGIN, inputs: [] } });
  assert.equal(none.code, "no_field");
  assert.equal(none.sent.length, 0);
  const internal = await click({}, { id: 7, url: "chrome://settings" });
  assert.equal(internal.code, "unsupported_page");
  assert.equal(internal.calls.filter(([n]) => n === "connectNative" || n === "executeScript").length, 0);
  const blocked = await click({ page: { ...newPage(), blocked: true } });
  assert.equal(blocked.code, "fill_failed");
  assert.equal(blocked.sent.length, 0);
});

for (const appCode of ["cancelled", "no_match", "not_ready", "busy"]) {
  test(`アプリのエラー ${appCode} を表示し、入力しない`, async () => {
    const { code, page, calls } = await click({
      reply: (request, port) => port.onMessage.emit({ version: 1, type: "error", requestId: request.requestId, code: appCode }),
    });
    assert.equal(code, appCode);
    assert.ok(page.inputs.every((el) => el.value === ""));
    assert.ok(calls.some(([n, a]) => n === "setTitle" && a.title === MESSAGES[appCode]));
  });
}

for (const [reason, expected] of [
  ["Specified native messaging host not found.", "host_not_found"],
  ["Access to the specified native messaging host is forbidden.", "host_forbidden"],
  ["Native host has exited.", "disconnected"],
]) {
  test(`切断の表示: ${expected}`, async () => {
    const { code } = await click({
      reply: (request, port, chrome) => {
        chrome.runtime.lastError = { message: reason };
        port.onDisconnect.emit();
      },
    });
    assert.equal(code, expected);
  });
}

test("アプリ未起動・時間切れ・読めない応答・接続の失敗", async () => {
  const unavailable = await click({ reply: (r, port) => port.onMessage.emit({ version: 1, type: "error", code: "app_unavailable" }) });
  assert.equal(unavailable.code, "app_unavailable");
  const silent = await click({ reply: () => {}, timeoutMs: 5 });
  assert.equal(silent.code, "timeout");
  assert.ok(silent.chrome.port.disconnected);
  const broken = await click({ reply: (request, port) => port.onMessage.emit({ ...credential(request), extra: 1 }) });
  assert.equal(broken.code, "invalid_response");
  assert.ok(broken.page.inputs.every((el) => el.value === ""));
  const thrown = await click({ connectError: "boom" });
  assert.equal(thrown.code, "disconnected");
});

test("承認を待つあいだの 2 回目の操作は何もしない。終われば次を受け付ける", async () => {
  let release;
  const fake = fakeChrome({ page: newPage(), reply: (request, port) => { release = () => answer(request, port); } });
  const controller = createController(fake.chrome);
  const first = controller.onClicked(TAB);
  await new Promise((r) => setImmediate(r));
  await controller.onClicked(TAB);
  assert.equal(fake.sent.length, 1);
  release();
  await first;
  const second = controller.onClicked(TAB);
  await new Promise((r) => setImmediate(r));
  release();
  await second;
  assert.equal(fake.sent.length, 2);
});

test("値は表示にもコンソールにも出ず、保存領域を使わない", async (t) => {
  const output = [];
  for (const name of ["log", "info", "warn", "error", "debug", "trace"]) t.mock.method(console, name, (...a) => output.push(a));
  const ok = await click({});
  const failed = await click({ page: { origin: ORIGIN, inputs: [input("text", { autocomplete: "username" })] }, reply: answer });
  const bad = await click({ reply: (request, port) => port.onMessage.emit({ ...credential(request), origin: "https://evil.example" }) });
  assert.equal(output.length, 0);
  for (const fake of [ok, failed, bad]) {
    const shown = fake.calls.filter(([n]) => n !== "executeScript");
    assert.ok(!JSON.stringify(shown).includes(SECRET));
    assert.equal(fake.chrome.storage, undefined);
  }
});
