import { MESSAGES } from "./messages.js";

const query = new URLSearchParams(location.search);
const code = query.get("code");
document.getElementById("message").textContent = Object.hasOwn(MESSAGES, code) ? MESSAGES[code] : MESSAGES.fill_failed;

// 次にアイコンを押したときは入力をやり直せるようにする
const tabId = Number(query.get("tab"));
if (Number.isInteger(tabId) && tabId > 0) {
  chrome.action.setPopup({ tabId, popup: "" });
  chrome.action.setBadgeText({ tabId, text: "" });
  chrome.action.setTitle({ tabId, title: "GilKaxa で入力する" });
}
