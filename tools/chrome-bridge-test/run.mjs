// 拡張からアプリまでの結合(T215。ADR-023)。`make mac-bridge-test` の中で、Mac のテスト(ChromeBridgeIntegrationTests)が起動する。
//
//   拡張の service_worker.js(この node のプロセス。chrome は偽物)
//     → 実物の中継ヘルパー(GilKaxaNativeHost。Chrome と同じく stdin / stdout でつなぐ)
//     → テストのホストのアプリの受け口(一時ディレクトリのソケット。生体はモック、保管庫は合成のデータ)
//
// 出力するのは結果の種類だけ。受け取った値(ユーザー名・パスワード)は出さない。期待する値との比較もこの中で行い、真偽だけを出す。
import { spawn } from "node:child_process";
import { createController } from "../../apps/extensions/chrome/service_worker.js";
import { HOST_NAME } from "../../apps/extensions/chrome/protocol.js";
import { fakeChrome, input } from "../../apps/extensions/chrome/test/fakes.js";

const env = (name) => {
  const value = process.env[name];
  if (!value) throw new Error(`${name} が無い`);
  return value;
};
const HELPER = env("GKX_BRIDGE_HELPER");
const EXTENSION_ID = env("GKX_BRIDGE_EXTENSION_ID");
const SOCKET = env("GKX_BRIDGE_SOCKET");
const EXPECT_USER = env("GKX_BRIDGE_EXPECT_USER");
const EXPECT_PASSWORD = env("GKX_BRIDGE_EXPECT_PASSWORD");

function listeners() {
  const all = [];
  return { addListener: (f) => all.push(f), emit: (...a) => all.forEach((f) => f(...a)) };
}

/** Chrome の connectNative の代わり: ヘルパーを起動し、長さ 4 バイト(リトルエンディアン)+ JSON の枠でやり取りする。 */
function connectNative(chrome, callerOrigin, exits) {
  return (name) => {
    if (name !== HOST_NAME) throw new Error("unexpected host");
    const child = spawn(HELPER, [callerOrigin], {
      // ヘルパーに渡すのはテスト用の上書きだけ(DEBUG のビルドだけが読む)
      env: { GKX_NATIVE_HOST_TEST_EXTENSION_ID: EXTENSION_ID, GKX_NATIVE_HOST_TEST_SOCKET: SOCKET },
      stdio: ["pipe", "pipe", "pipe"],
    });
    const port = { onMessage: listeners(), onDisconnect: listeners(), disconnected: false };
    let buffer = Buffer.alloc(0);
    let stderrBytes = 0;
    child.stdout.on("data", (chunk) => {
      buffer = Buffer.concat([buffer, chunk]);
      while (buffer.length >= 4) {
        const length = buffer.readUInt32LE(0);
        if (buffer.length < 4 + length) break;
        const body = buffer.subarray(4, 4 + length);
        buffer = buffer.subarray(4 + length);
        port.onMessage.emit(JSON.parse(body.toString("utf8")));
      }
    });
    child.stderr.on("data", (chunk) => { stderrBytes += chunk.length; });
    child.stdin.on("error", () => {});
    child.on("close", (code) => {
      exits.push({ code, stderrBytes });
      if (!port.disconnected) {
        chrome.runtime.lastError = { message: "Native host has exited." };
        port.onDisconnect.emit();
      }
    });
    port.postMessage = (message) => {
      const body = Buffer.from(JSON.stringify(message), "utf8");
      const head = Buffer.alloc(4);
      head.writeUInt32LE(body.length, 0);
      child.stdin.write(Buffer.concat([head, body]));
    };
    port.disconnect = () => { port.disconnected = true; child.stdin.end(); };
    return port;
  };
}

/** アイコンを 1 回押す。返すのは表示の種類(成功は null)と、欄に入った値が期待どおりかだけ。 */
async function click(pageOrigin, { callerOrigin = `chrome-extension://${EXTENSION_ID}/` } = {}) {
  const page = { origin: pageOrigin, inputs: [input("text"), input("password")] };
  const fake = fakeChrome({ page });
  const exits = [];
  fake.chrome.runtime.connectNative = connectNative(fake.chrome, callerOrigin, exits);
  await createController(fake.chrome, { timeoutMs: 20_000 }).onClicked({ id: 1, url: `${pageOrigin}/login` });
  await new Promise((resolve) => setTimeout(resolve, 300)); // ヘルパーの終了を待つ
  const popup = fake.calls.find(([name]) => name === "setPopup")?.[1].popup;
  return {
    code: popup ? new URL(popup, "https://x.invalid/").searchParams.get("code") : null,
    filledAsExpected: page.inputs[0].value === EXPECT_USER && page.inputs[1].value === EXPECT_PASSWORD,
    untouched: page.inputs.every((el) => el.value === ""),
    helperExit: exits[0]?.code ?? null,
    helperStderrBytes: exits[0]?.stderrBytes ?? null,
  };
}

const results = {
  // 保存した URL の下位ドメインのページ: 承認された 1 件が入る
  match: await click(env("GKX_BRIDGE_MATCH_ORIGIN")),
  // 合うログインが無いページ: 何も入らない
  noMatch: await click(env("GKX_BRIDGE_NOMATCH_ORIGIN")),
  // ほかの拡張からの呼び出し: ヘルパーが断る(アプリには届かない)
  otherExtension: await click(env("GKX_BRIDGE_MATCH_ORIGIN"), { callerOrigin: "chrome-extension://ponmlkjihgfedcbaponmlkjihgfedcba/" }),
};
console.log(JSON.stringify(results));

const ok =
  results.match.code === null && results.match.filledAsExpected && results.match.helperExit === 0 && results.match.helperStderrBytes === 0 &&
  results.noMatch.code === "no_match" && results.noMatch.untouched && results.noMatch.helperStderrBytes === 0 &&
  results.otherExtension.code === "disconnected" && results.otherExtension.untouched && results.otherExtension.helperExit === 2;
process.exit(ok ? 0 : 1);
