import { test } from "node:test";
import assert from "node:assert/strict";
import { input, runInPage } from "./fakes.js";

const CRED = { username: "taro", password: "synthetic-password" };
const ORIGIN = "https://example.com";
const run = (inputs, options, credential = CRED) => runInPage(inputs, [ORIGIN, credential], options).status;

test("同じフォームのユーザー名とパスワードに入力し、input と change を発火する", () => {
  const form = {};
  const search = input("search");
  const user = input("email", { form });
  const pass = input("password", { form });
  assert.equal(run([search, user, pass]), "ok");
  assert.deepEqual([search.value, user.value, pass.value], ["", CRED.username, CRED.password]);
  assert.deepEqual(user.events, ["input:true", "change:true"]);
  assert.deepEqual(pass.events, ["input:true", "change:true"]);
});

test("autocomplete=username を近い欄より優先する", () => {
  const user = input("text", { autocomplete: "section-a username" });
  const other = input("text");
  const pass = input("password");
  run([user, other, pass]);
  assert.deepEqual([user.value, other.value], [CRED.username, ""]);
});

test("current-password を優先し、new-password には入れない", () => {
  const form = {};
  const current = input("password", { form, autocomplete: "current-password" });
  const next = input("password", { form, autocomplete: "new-password" });
  const confirm = input("password", { form });
  run([current, next, confirm]);
  assert.deepEqual([current.value, next.value, confirm.value], [CRED.password, "", ""]);
});

test("フォーカスのあるフォームを選ぶ", () => {
  const a = {}, b = {};
  const passA = input("password", { form: a });
  const userB = input("text", { form: b });
  const passB = input("password", { form: b });
  run([passA, userB, passB], { active: userB });
  assert.deepEqual([passA.value, userB.value, passB.value], ["", CRED.username, CRED.password]);
});

test("別のフォームの欄はユーザー名にしない", () => {
  const other = input("text", { form: {} });
  const pass = input("password", { form: {} });
  assert.equal(run([other, pass]), "ok");
  assert.equal(other.value, "");
});

for (const [name, inputs] of [
  ["欄が無い", []],
  ["ただの検索欄だけ", [input("text")]],
  ["非表示", [input("password", { hidden: true })]],
  ["無効", [input("password", { disabled: true })]],
  ["読み取り専用", [input("password", { readOnly: true })]],
  ["小さすぎる", [input("password", { rect: { width: 1, height: 1, right: 10, bottom: 10 } })]],
  ["画面の外", [input("password", { rect: { width: 200, height: 20, right: -500, bottom: 100 } })]],
  ["新しいパスワードだけ", [input("text", { autocomplete: "username" }), input("password", { autocomplete: "new-password" })]],
  ["指定の無い欄が 2 つ(登録・変更の画面)", [input("password"), input("password")]],
  ["ワンタイムコードの欄", [input("password", { autocomplete: "one-time-code" })]],
]) {
  test(`入力しない: ${name}`, () => {
    assert.equal(run(inputs), "no_field");
    assert.ok(inputs.every((el) => el.value === "" && el.events.length === 0));
  });
}

test("ユーザー名だけの段では、username と明示した欄にだけ入れる", () => {
  const user = input("email", { autocomplete: "username webauthn" });
  assert.equal(run([user, input("password", { hidden: true })]), "ok");
  assert.equal(user.value, CRED.username);
});

test("origin が違う・sandbox の文書には入力しない", () => {
  for (const options of [{ origin: "https://evil.example" }, { documentOrigin: "null" }]) {
    const pass = input("password");
    assert.equal(run([pass], options), "origin_changed");
    assert.equal(pass.value, "");
  }
});

test("credential が null なら調べるだけ", () => {
  const pass = input("password");
  assert.equal(run([pass], {}, null), "ok");
  assert.deepEqual([pass.value, pass.events], ["", []]);
});

test("ユーザー名が空ならユーザー名の欄を変えない", () => {
  const user = input("text", { value: "typed" });
  const pass = input("password");
  run([user, pass], {}, { username: "", password: "p" });
  assert.deepEqual([user.value, pass.value], ["typed", "p"]);
});
