// Open Alpha2 — 介面主題（光／暗）共用模組。
//
// index.html 同 blockly.html 兩頁共用同一個 localStorage key ("ui_theme")，
// 所以在其中一頁揀咗主題，另一頁開返都會跟同一個選擇（與 ui_lang 一樣）。
// 值：
//   "light" = 光（淺色，預設）
//   "dark"  = 暗（深色）
//
// 跟 ubx-player.html 做法：唔要自動模式，只有一個主題掣
// ([data-ui-theme-toggle])，圖示顯示下一個動作（光→🌙、暗→☀️），
// 撳一下 toggleUiTheme() 光暗互換。
//
// 實際生效的主題會寫落 <html data-theme="light|dark">，CSS 全部用
// html[data-theme="dark"] 變數 override；每次生效主題有變都會 dispatch
// window "themechange" 事件（detail = { theme, pref }），等 Blockly theme /
// canvas 圖表重畫。
//
// <head> 有一小段 inline script 先讀 localStorage 設定 data-theme，避免頁面
// 載入時閃一閃淺色；這個檔案負責之後的切換、按鈕狀態同跨分頁同步。
(function () {
  var STORAGE_KEY = "ui_theme";
  var pref = "light";
  try {
    if (localStorage.getItem(STORAGE_KEY) === "dark") pref = "dark";
  } catch (e) {}

  function syncButtons() {
    if (!document.querySelectorAll) return;
    var btns = document.querySelectorAll("[data-ui-theme-toggle]");
    for (var i = 0; i < btns.length; i++) {
      var btn = btns[i];
      // 圖示＝撳一下會轉去邊個主題（同 ubx-player 一樣：光色顯示月亮）。
      btn.textContent = pref === "dark" ? "☀️" : "🌙";
      btn.setAttribute("aria-pressed", pref === "dark" ? "true" : "false");
    }
  }

  function dispatchThemeChange() {
    var detail = { theme: pref, pref: pref };
    try {
      window.dispatchEvent(new CustomEvent("themechange", { detail: detail }));
    } catch (e) {
      try {
        var ev = document.createEvent("Event");
        ev.initEvent("themechange", false, false);
        ev.detail = detail;
        window.dispatchEvent(ev);
      } catch (e2) {}
    }
  }

  function apply(notify) {
    var eff = pref;
    var root = document.documentElement;
    root.setAttribute("data-theme", eff);
    root.setAttribute("data-theme-pref", eff);
    try { root.style.colorScheme = eff; } catch (e) {}
    syncButtons();
    if (notify) dispatchThemeChange();
  }

  /** 目前主題："light" / "dark"。 */
  window.getUiThemePref = function () { return pref; };
  /** 目前實際生效嘅主題："light" / "dark"。 */
  window.getUiTheme = function () { return pref; };
  /** 設定主題（光／暗），記住選擇並即時套用。 */
  window.setUiTheme = function (next) {
    if (next !== "light" && next !== "dark") return;
    pref = next;
    try { localStorage.setItem(STORAGE_KEY, pref); } catch (e) {}
    apply(true);
  };
  /** 光暗互換（單鍵切換用）。 */
  window.toggleUiTheme = function () {
    window.setUiTheme(pref === "dark" ? "light" : "dark");
  };
  window.uiThemeSyncButtons = syncButtons;

  // 另一個分頁（例如 index.html 轉主題）改咗 localStorage：呢頁即時跟。
  window.addEventListener("storage", function (e) {
    if (e && e.key === STORAGE_KEY) {
      try {
        pref = localStorage.getItem(STORAGE_KEY) === "dark" ? "dark" : "light";
      } catch (e2) {
        pref = "light";
      }
      apply(true);
    }
  });

  apply(false);
  document.addEventListener("DOMContentLoaded", function () { apply(false); });
})();
