import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, readdirSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("..", import.meta.url));
const manifest = JSON.parse(readFileSync(join(root, "manifest.json"), "utf8"));
const scripts = readdirSync(root).filter((n) => n.endsWith(".js"));

test("権限は activeTab・scripting・nativeMessaging だけ", () => {
  assert.deepEqual([...manifest.permissions].sort(), ["activeTab", "nativeMessaging", "scripting"]);
});

test("常駐のスクリプト・サイトの権限・外からの接続を持たない", () => {
  for (const key of [
    "content_scripts", "host_permissions", "optional_permissions", "optional_host_permissions",
    "externally_connectable", "web_accessible_resources", "content_security_policy", "update_url",
  ]) {
    assert.equal(manifest[key], undefined, key);
  }
});

test("配るコードは記録・保存・通信・文字列の実行をしない", () => {
  for (const name of scripts) {
    const source = readFileSync(join(root, name), "utf8");
    const banned = /\bconsole\.|chrome\.storage|localStorage|sessionStorage|indexedDB|\bfetch\(|XMLHttpRequest|WebSocket|sendBeacon|\beval\(|new Function|innerHTML/;
    assert.doesNotMatch(source, banned, name);
  }
});

test("zip は決めたファイルだけで、同じ内容からは同じバイト列になる", () => {
  const dir = mkdtempSync(join(tmpdir(), "gkx-ext-"));
  try {
    const build = (name) => {
      const out = join(dir, name);
      execFileSync(join(root, "scripts/package.sh"), [out], { stdio: "pipe" });
      return out;
    };
    const first = build("a.zip");
    const entries = execFileSync("unzip", ["-Z1", first], { encoding: "utf8" }).trim().split("\n");
    // テスト・秘密鍵・説明の文書は入らない
    assert.ok(entries.every((e) => !/(^|\/)(test|scripts|dist)\/|\.(pem|key|crx|md)$|package\.json$/.test(e)), entries.join());
    // 参照するファイルはすべて入る
    const referenced = [
      "manifest.json", "popup.html", "popup.js", manifest.background.service_worker,
      ...Object.values(manifest.icons), ...Object.values(manifest.action.default_icon),
      ...scripts,
    ];
    for (const file of referenced) assert.ok(entries.includes(file), file);
    assert.ok(readFileSync(first).equals(readFileSync(build("b.zip"))));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
