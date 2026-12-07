// YouTube Music 卡前端測試（jsdom）：載入真正的 index.html＋app-*.js，mock 後端 API。
// 用法：npm i jsdom（任何位置）然後  NODE_PATH=<含 node_modules 的目錄> node scripts/test-youtube-ui.js
process.on("unhandledRejection", () => {}); process.on("uncaughtException", () => {});
const { JSDOM } = require("jsdom");
const http = require("http");
const fs = require("fs");
const path = require("path");
const WEB = require("path").join(__dirname, "..", "app", "src", "main", "assets", "web") + "/";
let passed = 0, failed = 0;
function check(ok, name) { if (ok) { passed++; console.log("  ok   " + name); } else { failed++; console.log("  FAIL " + name); } }

const state = { settingsSetCalls: [], library: ["AAAAAAAAAAA"], manual: process.env.MANUAL === "1" };
function respond(url) {
  const u = new URL(url, "http://localhost/");
  const p = u.pathname.replace(/^\/api\/alpha2\//, "");
  const q = Object.fromEntries(u.searchParams.entries());
  if (p === "audio/youtube/settings") {
    return { ok: true, hl: "zh-HK", gl: process.env.NOGL ? "" : "HK", hlSource: state.manual ? "manual" : "android",
             glSource: state.manual ? "manual" : (process.env.NOGL ? "ip-pending" : "ip"),
             hlSetting: state.manual ? "ja" : "", glSetting: state.manual ? "US" : "", qualitySetting: "auto", quality: "auto" };
  }
  if (p === "audio/youtube/settings/set") {
    state.settingsSetCalls.push(q); if (q.hl === "auto") state.manual = false;
    return { ok: true, hl: "zh-HK", gl: "HK", hlSource: "android", glSource: "ip", hlSetting: "", glSetting: "", qualitySetting: q.quality || "auto" };
  }
  if (p === "audio/youtube/download/status") {
    const r = { ok: true, jobs: [], library: state.library };
    if (q.items === "1") r.libraryItems = [{ videoId: "AAAAAAAAAAA", title: "Downloaded Song", artist: "Artist A", filename: "Artist A - Downloaded Song [AAAAAAAAAAA].m4a", size: 3, addedAt: 1 }];
    return r;
  }
  if (p === "audio/youtube/favorites") return { ok: true, favorites: [] };
  if (p === "audio/youtube/search") return { ok: true, query: "x", songs: [
      { videoId: "AAAAAAAAAAA", title: "Downloaded Song", artist: "Artist A", duration: "3:00", durationSeconds: 180, thumbnail: "" },
      { videoId: "BBBBBBBBBBB", title: "Online Song", artist: "Artist B", duration: "3:10", durationSeconds: 190, thumbnail: "" }],
      albums: [], playlists: [], artists: [] };
  return { ok: true };
}

(async () => {
  const server = http.createServer((req, res) => {
    const p = decodeURIComponent(req.url.split("?")[0]);
    const f = WEB + (p === "/" ? "index.html" : p.replace(/^\//, ""));
    fs.readFile(f, (err, buf) => { if (err) { res.statusCode = 404; res.end("nf"); } else { res.end(buf); } });
  });
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const base = "http://127.0.0.1:" + server.address().port + "/";
  const dom = await JSDOM.fromURL(base, {
    runScripts: "dangerously", resources: "usable", pretendToBeVisual: true,
    beforeParse(window) {
      window.fetch = (url) => Promise.resolve({ ok: true, status: 200, headers: { get: () => "application/json" },
        json: () => Promise.resolve(respond(String(url))), text: () => Promise.resolve(JSON.stringify(respond(String(url)))) });
      window.matchMedia = window.matchMedia || (() => ({ matches: false, addListener() {}, removeListener() {} }));
      window.WebSocket = window.WebSocket || function () { this.close = () => {}; };
      window.EventSource = window.EventSource || function () { this.close = () => {}; };
      window.scrollTo = () => {};
    },
  });
  const w = dom.window;
  await new Promise((r) => setTimeout(r, 2500)); // 等所有 script 載入／初始化
  const $ = (id) => w.document.getElementById(id);
  const ev = (code) => w.eval(code);

  // ---- 1. 統一：沒有 checkbox、沒有 ✓
  const card = $("youtubeMusicCard");
  check(card && card.querySelectorAll('input[type="checkbox"]').length === 0, "YouTube 卡冇 checkbox");
  check(!/[✓✔☑]/.test(card.textContent), "YouTube 卡版面冇 ✓／✔／☑ 字符");
  ["ytFavViewBtn", "ytDownloadsViewBtn", "ytThumbToggle", "ytLyricsToggle", "ytAutoNextToggle"].forEach((id) =>
    check($(id) && $(id).tagName === "BUTTON" && !$(id).classList.contains("yt-filter-chip"), id + " 係平常方型掣（唔再係圓角 chip）"));

  // ---- 方型 toggle 開關（藍＝開、灰＝關）
  w.ytLoadPrefs();
  check($("ytThumbToggle").classList.contains("active") && !$("ytThumbToggle").classList.contains("secondary") && $("ytThumbToggle").getAttribute("aria-pressed") === "true", "縮圖預設亮（開）");
  check($("ytLyricsToggle").classList.contains("secondary") && !$("ytLyricsToggle").classList.contains("active") && $("ytLyricsToggle").getAttribute("aria-pressed") === "false", "歌詞預設熄（灰）");
  $("ytLyricsToggle").click();
  check($("ytLyricsToggle").classList.contains("active") && !$("ytLyricsToggle").classList.contains("secondary") && ev("ytShowLyrics") === true, "撳歌詞掣 → 開");
  check(w.localStorage.getItem("ytShowLyrics") === "1", "歌詞狀態記入 localStorage");
  $("ytThumbToggle").click();
  check(!$("ytThumbToggle").classList.contains("active") && $("ytThumbToggle").classList.contains("secondary") && ev("ytShowThumbs") === false, "撳縮圖掣 → 關");
  $("ytAutoNextToggle").click();
  check(!$("ytAutoNextToggle").classList.contains("active") && $("ytAutoNextToggle").classList.contains("secondary") && ev("ytAutoNext") === false, "撳自動續播掣 → 關");

  // ---- 設定：語言跟 Android、地區跟 IP（唯讀）
  await w.eval("ytLoadSettings()") ; await new Promise((r) => setTimeout(r, 300));
  check(!$("ytHlInput") && !$("ytGlInput"), "冇 hl／gl 輸入框（唔使人手填）");
  check(/zh-HK/.test($("ytLangInfo").textContent) && /Android/.test($("ytLangInfo").textContent), "語言顯示：zh-HK（跟隨 Android）→ " + $("ytLangInfo").textContent);
  check(/HK/.test($("ytRegionInfo").textContent) && /IP/.test($("ytRegionInfo").textContent), "地區顯示：HK（跟隨 IP）→ " + $("ytRegionInfo").textContent);
  check(state.settingsSetCalls.length === 0, "冇舊手動值時唔會亂寫設定");
  $("ytQualitySelect").value = "low"; $("ytQualitySelect").dispatchEvent(new w.Event("change"));
  await new Promise((r) => setTimeout(r, 300));
  check(state.settingsSetCalls.length === 1 && state.settingsSetCalls[0].quality === "low" && state.settingsSetCalls[0].hl === undefined,
        "改音質即自動儲存（只送 quality，唔碰 hl／gl）");

  // ---- 搜尋結果 + 已下載標示
  await w.eval("ytRefreshDownloadStatus()"); await new Promise((r) => setTimeout(r, 300));
  $("ytSearchInput").value = "x";
  w.ytSearch();
  await new Promise((r) => setTimeout(r, 600));
  w.ytSetShowThumbs(true);
  const rows = Array.from(w.document.querySelectorAll("#ytListContainer .yt-row"));
  const rowA = rows.find((r) => r.textContent.includes("Downloaded Song"));
  const rowB = rows.find((r) => r.textContent.includes("Online Song"));
  check(rowA && rowB, "搜尋結果有 2 首歌");
  check(rowA.classList.contains("yt-downloaded") && !rowB.classList.contains("yt-downloaded"), "已下載嗰首 row 有 yt-downloaded，未下載冇");
  const btnA = rowA.querySelector(".yt-dl-btn"), btnB = rowB.querySelector(".yt-dl-btn");
  check(btnA.classList.contains("done") && btnA.textContent.trim() === "已下載", "已下載：掣顯示「已下載」文字（唔係 tick）→ " + btnA.textContent);
  check(!/[✓✔]/.test(btnA.textContent) && btnB.textContent.trim() === "⬇", "未下載：顯示 ⬇");
  check($("ytDownloadsViewBtn").textContent.includes("1"), "「已下載」掣顯示數量 → " + $("ytDownloadsViewBtn").textContent.trim());

  // ---- 已下載清單 view
  $("ytDownloadsViewBtn").click();
  await new Promise((r) => setTimeout(r, 500));
  check(ev("ytView") === "downloads" && $("ytDownloadsViewBtn").classList.contains("active"), "入咗已下載 view，掣亮");
  const dRows = Array.from(w.document.querySelectorAll("#ytListContainer .yt-row"));
  check(dRows.length === 1 && dRows[0].textContent.includes("Downloaded Song") && dRows[0].textContent.includes("Artist A"), "已下載清單顯示歌名＋歌手");
  check(dRows[0].classList.contains("yt-downloaded"), "清單入面嘅歌都有已下載標示");
  check($("ytBrowseBar").style.display === "flex" && /已下載/.test($("ytBrowseTitle").textContent), "頂部有返回列＋標題「已下載」");
  $("ytDownloadsViewBtn").click();
  check(ev("ytView") === "search", "再撳掣 → 返回搜尋結果");

  // ---- 空清單
  state.library = [];
  w.eval("ytLibraryItems = []; ytLibrary = {};");
  $("ytDownloadsViewBtn").click();
  await new Promise((r) => setTimeout(r, 300));
  w.eval("ytLibraryItems = []; ytSongs = []; ytDataVersion++; ytRenderResults(true);");
  check(/未有已下載/.test($("ytListContainer").textContent), "冇下載時顯示提示");

  console.log("ui-test: " + passed + " passed, " + failed + " failed");
  server.close(); process.exit(failed ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(2); });
