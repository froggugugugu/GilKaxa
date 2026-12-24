// ページに注入する関数。chrome.scripting.executeScript は関数の本文だけを送るので、外の名前を参照しない。
/**
 * [credential] が null のときは入力せず、入力できる欄があるかだけを調べる。
 * 戻り値の status は "ok" / "no_field" / "origin_changed"。値は戻り値に含めない。
 */
export function fillLogin(expectedOrigin, credential) {
  // 待っているあいだに遷移していたら入力しない。sandbox の文書(origin が "null")にも入力しない
  if (location.origin !== expectedOrigin || globalThis.origin === "null") return { status: "origin_changed" };

  const tokens = (el) => (el.getAttribute("autocomplete") || "").toLowerCase().split(/\s+/);
  const has = (el, token) => tokens(el).includes(token);
  const usable = (el) => {
    if (el.disabled || el.readOnly || el.getClientRects().length === 0) return false;
    const rect = el.getBoundingClientRect();
    if (rect.width < 2 || rect.height < 2) return false;
    // 画面の外へ追い出した欄
    if (rect.right + globalThis.scrollX <= 0 || rect.bottom + globalThis.scrollY <= 0) return false;
    // 親を含めた透明・非表示
    return el.checkVisibility({ opacityProperty: true, visibilityProperty: true, checkOpacity: true, checkVisibilityCSS: true });
  };
  const isText = (el) => ["text", "email", "tel"].includes(el.type) && !has(el, "one-time-code") && !has(el, "new-password");

  const inputs = [...document.querySelectorAll("input")];
  const passwords = inputs.filter((el) => el.type === "password" && usable(el));
  const known = passwords.filter((el) => !has(el, "new-password") && !has(el, "one-time-code"));

  // current-password の指定があればそれ。無ければ、同じフォームに欄が 1 つだけのもの(変更・登録の画面を避ける)
  let candidates = known.filter((el) => has(el, "current-password"));
  if (candidates.length === 0) candidates = known.filter((el) => known.filter((o) => o.form === el.form).length === 1);
  const activeForm = document.activeElement && document.activeElement.form;
  const password =
    candidates.find((el) => el === document.activeElement) ||
    candidates.find((el) => activeForm && el.form === activeForm) ||
    candidates[0] ||
    null;

  let username = null;
  if (password) {
    const before = inputs
      .slice(0, inputs.indexOf(password))
      .filter((el) => el.form === password.form && isText(el) && usable(el))
      .reverse();
    username = before.find((el) => has(el, "username")) || before.find((el) => has(el, "email")) || before[0] || null;
  } else if (passwords.length === 0) {
    // ユーザー名だけを先に入れる 2 段のログイン。欄が username だと明示しているときだけ
    username = inputs.find((el) => has(el, "username") && isText(el) && usable(el)) || null;
  }

  if (!password && !username) return { status: "no_field" };
  if (credential === null) return { status: "ok" };

  const put = (el, value) => {
    if (!el || value === "") return false;
    el.focus();
    el.value = value;
    el.dispatchEvent(new Event("input", { bubbles: true }));
    el.dispatchEvent(new Event("change", { bubbles: true }));
    return true;
  };
  const filledUsername = put(username, credential.username);
  const filledPassword = put(password, credential.password);
  return { status: filledUsername || filledPassword ? "ok" : "no_field" };
}
