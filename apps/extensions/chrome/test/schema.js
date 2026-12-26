// messages.schema.json が使う語だけの検査器。知らない語が増えたら失敗させる。
import { readFileSync, readdirSync } from "node:fs";

export const PROTOCOL_DIR = new URL("../../../../protocol/native-messaging/", import.meta.url);
export const schema = JSON.parse(readFileSync(new URL("messages.schema.json", PROTOCOL_DIR), "utf8"));

export const examples = readdirSync(new URL("examples/", PROTOCOL_DIR))
  .filter((n) => n.endsWith(".json"))
  .sort()
  .map((name) => {
    const text = readFileSync(new URL(`examples/${name}`, PROTOCOL_DIR), "utf8");
    return { name, message: JSON.parse(text) };
  });

const ANNOTATIONS = ["$schema", "$defs", "title", "description"];

export function matches(value, node = schema) {
  return Object.entries(node).every(([key, rule]) => {
    if (ANNOTATIONS.includes(key)) return true;
    switch (key) {
      case "$ref": return matches(value, schema.$defs[rule.replace("#/$defs/", "")]);
      case "oneOf": return rule.filter((r) => matches(value, r)).length === 1;
      case "const": return value === rule;
      case "enum": return rule.includes(value);
      case "type":
        if (rule === "object") return value !== null && typeof value === "object" && !Array.isArray(value);
        if (rule === "string") return typeof value === "string";
        throw new Error(`未対応の type: ${rule}`);
      case "maxLength": return typeof value !== "string" || [...value].length <= rule;
      case "pattern": return typeof value !== "string" || new RegExp(rule, "u").test(value);
      case "required": return rule.every((k) => Object.hasOwn(value ?? {}, k));
      case "properties": return Object.entries(rule).every(([k, r]) => !Object.hasOwn(value ?? {}, k) || matches(value[k], r));
      case "additionalProperties":
        if (rule !== false) throw new Error("additionalProperties は false だけ対応");
        return Object.keys(value ?? {}).every((k) => Object.hasOwn(node.properties, k));
      default: throw new Error(`未対応の語: ${key}`);
    }
  });
}
