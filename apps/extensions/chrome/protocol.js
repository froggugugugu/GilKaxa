// Mac アプリとのメッセージ。契約は protocol/native-messaging/。
export const PROTOCOL_VERSION = 1;
export const HOST_NAME = "app.gilkaxa.host";
export const MAX_RESPONSE_BYTES = 65536;
const MAX_ORIGIN = 300;
const MAX_VALUE = 4096;

const REQUEST_ERRORS = ["cancelled", "no_match", "not_ready", "busy"];
const PROTOCOL_ERRORS = ["unsupported_version", "invalid_request", "app_unavailable"];

/** 入力の対象にできる URL の origin。http / https 以外は null。 */
export function originOf(url) {
  try {
    const u = new URL(url);
    if (u.protocol !== "https:" && u.protocol !== "http:") return null;
    return u.origin.length <= MAX_ORIGIN ? u.origin : null;
  } catch {
    return null;
  }
}

export function fillRequest(requestId, origin) {
  return { version: PROTOCOL_VERSION, type: "fill", requestId, origin };
}

function hasOnly(object, keys) {
  return Object.keys(object).every((k) => keys.includes(k));
}

function isValue(v) {
  return typeof v === "string" && [...v].length <= MAX_VALUE;
}

/**
 * 応答を検査する。[request] への応答として受け付けられなければ null。
 * 戻り値は { username, password } か { error: code }。
 */
export function parseResponse(message, request) {
  if (message === null || typeof message !== "object" || Array.isArray(message)) return null;
  if (new TextEncoder().encode(JSON.stringify(message)).length > MAX_RESPONSE_BYTES) return null;
  if (message.version !== PROTOCOL_VERSION) return null;
  if (message.type === "credential") {
    if (!hasOnly(message, ["version", "type", "requestId", "origin", "username", "password"])) return null;
    if (message.requestId !== request.requestId || message.origin !== request.origin) return null;
    if (!isValue(message.username) || !isValue(message.password)) return null;
    return { username: message.username, password: message.password };
  }
  if (message.type === "error") {
    if (!hasOnly(message, ["version", "type", "requestId", "code"])) return null;
    const hasId = "requestId" in message;
    if (hasId && message.requestId !== request.requestId) return null;
    if (REQUEST_ERRORS.includes(message.code)) return hasId ? { error: message.code } : null;
    if (PROTOCOL_ERRORS.includes(message.code)) return { error: message.code };
  }
  return null;
}
