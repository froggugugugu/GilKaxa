import { test } from "node:test";
import assert from "node:assert/strict";
import { fillRequest, originOf, parseResponse } from "../protocol.js";
import { examples, matches } from "./schema.js";

const bytes = (m) => Buffer.byteLength(JSON.stringify(m));
const limit = (name) => (name.includes("-request-") ? 4096 : 65536);
const base = examples.find((e) => e.name === "valid-request-fill.json").message;

test("例は valid と invalid の両方がある", () => {
  assert.ok(examples.some((e) => e.name.startsWith("valid-")));
  assert.ok(examples.some((e) => e.name.startsWith("invalid-")));
  assert.ok(examples.every((e) => /^(valid|invalid)-(request|response)-/.test(e.name)));
});

for (const { name, message } of examples) {
  test(`スキーマと大きさ: ${name}`, () => {
    assert.equal(matches(message) && bytes(message) <= limit(name), name.startsWith("valid-"));
  });
}

for (const { name, message } of examples.filter((e) => e.name.includes("-response-"))) {
  test(`拡張の応答の検査: ${name}`, () => {
    assert.equal(parseResponse(message, base) !== null, name.startsWith("valid-"));
  });
}

test("別の要求・別の origin への応答は受け付けない", () => {
  const credential = examples.find((e) => e.name === "valid-response-credential.json").message;
  assert.equal(parseResponse(credential, { ...base, requestId: "00000000-0000-4000-8000-000000000000" }), null);
  assert.equal(parseResponse(credential, { ...base, origin: "https://evil.example" }), null);
  for (const bad of [null, "x", [], 1]) assert.equal(parseResponse(bad, base), null);
});

test("作る要求は契約に合う", () => {
  for (const url of [
    "https://login.example.com/a?b=1#c",
    "http://192.168.1.10:8080/",
    "https://[::1]:8443/x",
    "https://user:pw@Example.COM:443/",
    "https://日本.example/",
  ]) {
    const request = fillRequest(crypto.randomUUID(), originOf(url));
    assert.ok(matches(request), `${url} -> ${request.origin}`);
  }
});

test("http / https 以外の URL は対象にしない", () => {
  for (const url of ["chrome://settings", "file:///a", "about:blank", "data:text/html,x", undefined, `https://${"a".repeat(400)}.example/`]) {
    assert.equal(originOf(url), null);
  }
});
