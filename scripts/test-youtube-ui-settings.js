// YouTube Music 卡前端測試（jsdom）：載入真正的 index.html＋app-*.js，mock 後端 API。
// 用法：npm i jsdom（任何位置）然後  NODE_PATH=<含 node_modules 的目錄> node scripts/test-youtube-ui-settings.js
process.on("unhandledRejection", () => {}); process.on("uncaughtException", () => {});
const { JSDOM } = require("jsdom"); const http = require("http"); const fs = require("fs");
const WEB = require("path").join(__dirname, "..", "app", "src", "main", "assets", "web") + "/";
let passed = 0, failed = 0;
const check = (ok, n) => { ok ? passed++ : failed++; console.log((ok ? "  ok   " : "  FAIL ") + n); };
async function run(scn) {
  const calls = []; let manual = scn.manual;
  const respond = (url) => {
    const u = new URL(url, "http://x/"); const p = u.pathname.replace(/^\/api\/alpha2\//, ""); const q = Object.fromEntries(u.searchParams);
    if (p === "audio/youtube/settings") return { ok: true, hl: manual ? "ja" : "zh-HK", gl: manual ? "US" : (scn.nogl ? "" : "HK"),
      hlSource: manual ? "manual" : "android", glSource: manual ? "manual" : (scn.nogl ? "ip-pending" : "ip"),
      hlSetting: manual ? "ja" : "", glSetting: manual ? "US" : "", qualitySetting: "auto" };
    if (p === "audio/youtube/settings/set") { calls.push(q); manual = false;
      return { ok: true, hl: "zh-HK", gl: "HK", hlSource: "android", glSource: "ip", hlSetting: "", glSetting: "", qualitySetting: "auto" }; }
    return { ok: true, favorites: [], jobs: [], library: [] };
  };
  const server = http.createServer((req, res) => { const p = decodeURIComponent(req.url.split("?")[0]);
    fs.readFile(WEB + (p === "/" ? "index.html" : p.slice(1)), (e, b) => e ? (res.statusCode = 404, res.end()) : res.end(b)); });
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const dom = await JSDOM.fromURL("http://127.0.0.1:" + server.address().port + "/", { runScripts: "dangerously", resources: "usable", pretendToBeVisual: true,
    beforeParse(w) { w.fetch = (u) => Promise.resolve({ ok: true, status: 200, headers: { get: () => "application/json" },
      json: () => Promise.resolve(respond(String(u))), text: () => Promise.resolve(JSON.stringify(respond(String(u)))) });
      w.matchMedia = () => ({ matches: false, addListener() {}, removeListener() {} }); w.WebSocket = function () { this.close = () => {}; }; w.EventSource = w.WebSocket; w.scrollTo = () => {}; } });
  await new Promise((r) => setTimeout(r, 2000));
  const w = dom.window; w.localStorage.setItem("ui_lang", scn.lang || "zh");
  if (scn.lang) { w.eval('uiLang="' + scn.lang + '"'); w.eval("applyUiLanguage()"); }
  w.eval("ytSettingsLoaded=false; ytLoadSettings()"); await new Promise((r) => setTimeout(r, 500));
  const d = (id) => w.document.getElementById(id).textContent;
  scn.verify(calls, d); server.close();
}
(async () => {
  console.log("[舊版手動值 hl=ja／gl=US → 自動還原做跟隨]");
  await run({ manual: true, verify: (calls, d) => {
    check(calls.length === 1 && calls[0].hl === "auto" && calls[0].gl === "auto", "自動送 hl=auto&gl=auto 還原");
    check(/zh-HK/.test(d("ytLangInfo")) && /Android/.test(d("ytLangInfo")), "還原後語言：" + d("ytLangInfo"));
    check(/HK/.test(d("ytRegionInfo")) && /IP/.test(d("ytRegionInfo")), "還原後地區：" + d("ytRegionInfo")); } });
  console.log("[地區未偵測到]");
  await run({ nogl: true, verify: (calls, d) => {
    check(/偵測中/.test(d("ytRegionInfo")), "顯示「跟隨 IP（偵測中…）」→ " + d("ytRegionInfo"));
    check(calls.length === 0, "唔寫設定"); } });
  console.log("[English UI]");
  await run({ lang: "en", verify: (calls, d) => {
    check(/follows Android/.test(d("ytLangInfo")), "EN 語言：" + d("ytLangInfo"));
    check(/follows IP/.test(d("ytRegionInfo")), "EN 地區：" + d("ytRegionInfo")); } });
  console.log("[English UI] YouTube Music 工具列");
  await run({ lang: "en", verify: (calls, d) => {
    check(d("ytThumbToggle").trim() === "🖼 Thumbnails", "EN 縮圖掣：" + d("ytThumbToggle"));
    check(d("ytLyricsToggle").trim() === "🎤 Lyrics", "EN 歌詞掣：" + d("ytLyricsToggle"));
    check(/Favorites/.test(d("ytFavViewBtn")), "EN 我的最愛掣：" + d("ytFavViewBtn"));
    check(/Downloaded/.test(d("ytDownloadsViewBtn")), "EN 已下載掣：" + d("ytDownloadsViewBtn"));
    check(d("ytAutoNextToggle").trim() === "⏭ Auto-play next", "EN 自動續播掣：" + d("ytAutoNextToggle")); } });
  console.log("ui-test2: " + passed + " passed, " + failed + " failed"); process.exit(failed ? 1 : 0);
})();
