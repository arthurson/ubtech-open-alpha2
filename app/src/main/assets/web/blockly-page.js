// Open Alpha2 — Blockly 頁面初始化。
// 提供與 index.html (app-core.js) 完全一致的 api()/連 WebSocket 邏輯 (獨立一份, 等這版
// 頁面可以自己開一個分頁使用, 不一定要靠 index.html 那邊已經正在執行), 再初始化 Blockly
// workspace、綁定工具列按鈕、接駁 blockly-run.js 的事件系統。

const API = '/api/';

function showError(context, err) {
  // 面板鎖屏中（見下面 panelLockCheck）：未解鎖的 401 不洗版，等用戶先解鎖。
  if (window.__panelLocked) return;
  const banner = document.getElementById('errorBanner');
  let msg = (err && err.message) ? err.message : String(err);
  banner.textContent = '⚠ ' + context + ': ' + msg;
  banner.style.display = 'block';
  console.error(context, err);
}
function clearError() {
  const banner = document.getElementById('errorBanner');
  banner.style.display = 'none';
  banner.textContent = '';
}
window.addEventListener('error', function (e) { showError('JavaScript error', e.error || e.message); });
window.addEventListener('unhandledrejection', function (e) { showError('Unhandled promise rejection', e.reason); });

// 面板 token（見 PanelAuth.java＋app-core.js）：啟用後整個面板上鎖（/api＋upload＋stream＋ws
// 都要驗）。key 與 index.html 共用（localStorage "panel_token"，同一個 browser＋同一個
// 面板地址跨 tab 共用），在實驗 tab 解鎖一次，這頁即用到。
// /api 行 Authorization: Bearer header（不入 URL）；<img>／WebSocket 先用 ?panel_token= fallback。
function panelTokenGet() {
  try { return localStorage.getItem('panel_token') || ''; } catch (e) { return ''; }
}
function panelTokenSet(tok) {
  try {
    if (tok) localStorage.setItem('panel_token', tok);
    else localStorage.removeItem('panel_token');
  } catch (e) { /* private mode 等寫不入就當無記住，不阻操作 */ }
}
function panelAuthHeaders(params) {
  const tok = (params && params.panel_token) ? params.panel_token : panelTokenGet();
  if (!tok) return {};
  return { 'Authorization': 'Bearer ' + tok };
}
function stripPanelToken(params) {
  if (!params) return params;
  if (params.panel_token == null) return params;
  const out = {};
  for (const k in params) { if (k !== 'panel_token') out[k] = params[k]; }
  return out;
}
function apiQuery(params) {
  const clean = stripPanelToken(params);
  return clean ? '?' + new URLSearchParams(clean).toString() : '';
}
function withPanelToken(params) {
  const tok = panelTokenGet();
  if (!tok) return params;
  const out = {};
  if (params) { for (const k in params) { out[k] = params[k]; } }
  if (out.panel_token == null) out.panel_token = tok;
  return out;
}

// 統一的 api() helper — 與 app-core.js 個版本行為一致 (Bearer header＋query string, 回傳 parsed JSON)。
window.api = function (path, params) {
  clearError();
  // 鏡像模式（群控 tab 主頁定義，localStorage 同源共用，blockly.html 照跟；未開主頁都不爆）。
  try { if (typeof mirrorFanout === "function") mirrorFanout("alpha2", path, params); } catch (e) {}
  const qs = apiQuery(params);
  return fetch(API + 'alpha2/' + path + qs, { headers: panelAuthHeaders(params) }).then(function (res) {
    return res.json().catch(function () {
      return { ok: false, error: 'invalid response (status ' + res.status + ')' };
    }).then(function (json) {
      if (!json.ok) {
        showError('API /' + path, new Error(json.error || json.code || 'request failed'));
      }
      return json;
    });
  }).catch(function (networkErr) {
    showError('Network error calling /' + path, networkErr);
    return { ok: false, error: String(networkErr) };
  });
};

// 命名空間 helper — 對應 MainActivity 三個獨立路由, 與 app-core.js /
// app-xiaozhi.js 那套一樣形狀。api-client.js (Alpha2Api.*) 會自動選中的
// 一個: sysApi() -> /api/system/*, directApi() -> /api/direct/*,
// xiaozhiApi() -> /api/xiaozhi/*。hwApi 是 api() 的 alias (給 api-client.js
// 的 legacy hw() 用, 與 index.html 一致)。
function namespacedApi(prefix, label) {
  return function (path, params) {
    clearError();
    // 鏡像模式（見上；prefix 是 "system/" 之類，掹走尾 slash 先傳）。
    try { if (typeof mirrorFanout === "function") mirrorFanout(prefix.replace(/\/$/, ""), path, params); } catch (e) {}
    const qs = apiQuery(params);
    return fetch(API + prefix + path + qs, { headers: panelAuthHeaders(params) }).then(function (res) {
      return res.json().catch(function () {
        return { ok: false, error: 'invalid response (status ' + res.status + ')' };
      }).then(function (json) {
        if (!json.ok) {
          showError('API /' + label + path, new Error(json.error || json.code || 'request failed'));
        }
        return json;
      });
    }).catch(function (networkErr) {
      showError('Network error calling /' + label + path, networkErr);
      return { ok: false, error: String(networkErr) };
    });
  };
}
window.sysApi = namespacedApi('system/', 'system/');
window.directApi = namespacedApi('direct/', 'direct/');
window.xiaozhiApi = namespacedApi('xiaozhi/', 'xiaozhi/');
window.hwApi = window.api;

// ---------------- WebSocket：接駁事件驅動 blocks ----------------
let ws = null;
let wsReconnectTimer = null;
let wsBootId = null; // server bootId（舊頁自動 reload 用，見 app-log.js）。
let wsConnected = false;

// 手機 header 闊度有限: 520px 以下只顯示「● 未連接/已連接」, 不再頂住
// 個標題。state 記在 wsConnected, 切語言/轉螢幕方向都可以重算一次。
function wsStatusCompact() {
  return !!(window.matchMedia && window.matchMedia('(max-width: 520px)').matches);
}
function setWsStatus(connected) {
  wsConnected = connected;
  const dot = document.getElementById('wsStatusDot');
  const textEl = document.getElementById('wsStatusText');
  if (dot) dot.className = 'run-status-dot ' + (connected ? 'running' : 'idle');
  if (!textEl) return;
  const label = connected ? t('page_ws_connected') : t('page_ws_disconnected_word');
  textEl.textContent = (wsStatusCompact() ? '' : 'WebSocket: ') + label;
  const box = textEl.parentElement;
  if (box) {
    box.title = 'WebSocket: ' + label;
    box.setAttribute('aria-label', 'WebSocket: ' + label);
  }
}
// 語言切換會經 applyUiTextLocale() 重設 #wsStatusText (它有 data-i18n),
// 所以 blockly-i18n.js 切完語言要 call 這個還原成目前連線狀態的短字。
window.refreshBlocklyWsStatus = function () { setWsStatus(wsConnected); };

function connectWs() {
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  // 面板 token：WebSocket 設不到 header，鎖機時用 ?panel_token= query fallback（見 PanelAuth）。
  let wsUrl = proto + '//' + location.host + '/ws';
  try {
    const pt = panelTokenGet();
    if (pt) wsUrl += '?panel_token=' + encodeURIComponent(pt);
  } catch (e) {}
  try {
    ws = new WebSocket(wsUrl);
  } catch (e) {
    showError(t('page_ws_connect_failed'), e);
    scheduleReconnect();
    return;
  }
  const sock = ws;
  let lastRx = Date.now();
  // 與 app-log.js 一樣：30 秒收唔到任何嘢（server 約每 10 秒送 hb）就棄掉重連。
  const watchdog = setInterval(function () {
    if (Date.now() - lastRx < 30000) return;
    const onclose = sock.onclose;
    sock.onopen = sock.onmessage = sock.onerror = sock.onclose = null;
    try { sock.close(); } catch (e) {}
    onclose();
  }, 5000);
  ws.onopen = function () { setWsStatus(true); };
  ws.onclose = function () { clearInterval(watchdog); setWsStatus(false); scheduleReconnect(); };
  // 2026-09-09：error 即 close，行統一 onclose→重連（之前僅 set 燈，
  // error 後無 close 事件就永不重連；與 app-log.js 看齊）。
  ws.onerror = function () { setWsStatus(false); try { ws.close(); } catch (e) {} };
  ws.onmessage = function (evt) {
    lastRx = Date.now();
    let parsed;
    try {
      parsed = JSON.parse(evt.data);
    } catch (e) {
      return;
    }
    if (parsed && parsed.type === "hb") return;
    // 與主面板一樣：app 重裝/重啟 bootId 轉了，這頁 JS 舊了即 reload（見 app-log.js）。
    if (parsed && parsed.type === "connected" && parsed.bootId) {
      if (wsBootId && wsBootId !== parsed.bootId) {
        location.reload();
        return;
      }
      wsBootId = parsed.bootId;
      return;
    }
    if (parsed && parsed.type && parsed.type !== 'connected' && window.AlphaBlockly) {
      window.AlphaBlockly.onWsEvent(parsed);
    }
  };
}
function scheduleReconnect() {
  clearTimeout(wsReconnectTimer);
  wsReconnectTimer = setTimeout(connectWs, 2000);
}

// ---------------- Blockly workspace 初始化 ----------------
let workspace = null;

// 在頁面頂部 header 顯示實際正在載入的 Blockly 版本 —— 直接讀 Blockly.VERSION
// (Blockly library 內建常數, 在 blockly_compressed.js 裡面已經寫死), 不是手動
// 打一個數字落 HTML, 這樣升級/替換 blockly_compressed.js 之後個顯示會自動跟
// 回實際檔案版本, 不會疏漏漏更新。
function showBlocklyVersionBadge() {
  const badge = document.getElementById('blocklyVersionBadge');
  if (!badge) return;
  const ver = (typeof Blockly !== 'undefined' && Blockly.VERSION) ? Blockly.VERSION : t('page_blockly_version_unknown');
  badge.textContent = 'Blockly v' + ver;
}

function initWorkspace() {
  showBlocklyVersionBadge();
  // 手機畫布剩低闊度得 ~240px, 中文積木本身闊 (~300-400px, 見截圖
  // 「播放本地音樂」被右緣切走), startScale 0.9 會一入來就出界要左右丟。
  // 2026-10: 按螢幕闊度分級 —— 平板用 0.7 (比手機大粒、易看易按),
  // 普通手機 0.58, 窄手機 (360/320) 再細一點點, 主要是等 toolbox (112px)
  // 加 flyout 打開時仍然留回少量畫布位可以放積木; desktop 維持 0.9。
  const startMq = (typeof window !== 'undefined' && window.matchMedia)
    ? window.matchMedia.bind(window)
    : null;
  const startScale = !startMq ? 0.9
    : startMq('(max-width: 340px)').matches ? 0.5
    : startMq('(max-width: 380px)').matches ? 0.55
    : startMq('(max-width: 480px)').matches ? 0.58
    : startMq('(max-width: 900px)').matches ? 0.7
    : 0.9;
  workspace = Blockly.inject('blocklyDiv', {
    toolbox: window.ALPHA_TOOLBOX,
    // 這個 Blockly 版本的預設 pathToMedia 是 "https://static.blockly.com/media/"
    // (外部 CDN) —— 在這個 app 的 WebView 環境裡面拿不到。改用本機 media/
    // 資料夾 (已經 copy 了 Blockly 官方 npm package 的 media 檔案下來), 全部
    // offline 可用。(2026-09: zoom sprite 按鈕與垃圾桶 sprite 已經不用 ——
    // zoom 關了 controls 用自畫組, 垃圾桶換了 vector art, media/ 純粹留做後備。)
    media: 'media/',
    // 格線固定用淺色 attribute；深色主題由 blockly.css 的
    // html[data-theme="dark"] pattern line override（轉主題即時跟）。
    grid: { spacing: 24, length: 2, colour: '#c3cad6', snap: true },
    // 2026-09: zoom.controls 關掉 —— 內建三個 sprite 按鈕 (zoom-in/out/reset)
    // 與 Code Lab 風格不夾, 改用 blockly-run.js ZoomFabControls 自畫垂直組
    // (歸中/放大/縮細, 與 edit 橫排同一個深色圓系列)。wheel 縮放保留。
    zoom: { controls: false, wheel: true, startScale: startScale, maxScale: 3, minScale: 0.3, scaleSpeed: 1.1 },
    trashcan: true,
    move: { scrollbars: true, drag: true, wheel: false },
    theme: buildAlphaTheme(),
    sounds: false,
  });
  window.__alphaBlocklyWorkspace = workspace; // 給 blockly-i18n.js 切語言當時取回來用
  // AlphaBlockly.init() 裡面現在一併起回「復原/剪貼按鈕列」「縮放按鈕列」這兩組
  // Blockly IPositionable component (詳見 blockly-run.js
  // 的 EditFabControls/ZoomFabControls 大段註解) ——
  // 它們與垃圾桶用回完全同一套 Blockly 官方定位管線, 一定要在 workspace
  // inject 了之後才可以起。(側欄收起按鈕是 HTML #bkSideTrigger, 不經這裡。)
  window.AlphaBlockly.init(workspace);

  // 視窗 resize 時重新計算 Blockly 畫布大小。
  window.addEventListener('resize', resizeBlockly);
  // iOS/Android 地址欄收合、螢幕小鍵盤彈出，有時只觸發 visualViewport
  // resize 而不觸發 window resize；補一條 listener 等畫布不會用錯高度。
  if (window.visualViewport) {
    window.visualViewport.addEventListener('resize', resizeBlockly);
  }
  resizeBlockly();

  // 抄自 Code Lab (見對話紀錄的截圖): 側欄 (執行紀錄面板) 收起/展開狀態,
  // 記在 localStorage, 等使用者下次重新開啟這個分頁都記得住上次選的收/開。用
  // setSidePanelCollapsedInitial() 不是 toggleSidePanel(), 因為這個是
  // 「頁面剛剛 load 就要已經是這樣」, 不應該播 0.18s 的收起動畫。
  //
  // 2026-09: desktop 與手機都是「第一次入預設收起側欄」—— 畫布全部用整個
  // 螢幕闊度, 使用者要 log 先按回開 (狀態會記住)。
  try {
    const savedCollapsed = localStorage.getItem('blocklySideCollapsed');
    if (savedCollapsed === '1' || savedCollapsed == null) {
      window.AlphaBlockly.setSidePanelCollapsedInitial(true);
      resizeBlockly();
    }
  } catch (e) { /* localStorage 在部分 WebView 環境可能不可用, 沒有記錄就預設展開, 不重要 */ }

  // 手機旋轉/地址列收展會觸發 resize; 另外 layout 第一幀可能未 settle,
  // 延遲多 call 一次 svgResize 保證 Blockly 取到正確畫布尺寸。
  window.addEventListener('orientationchange', function () {
    setTimeout(resizeBlockly, 200);
    setTimeout(resizeBlockly, 500);
  });
  setTimeout(resizeBlockly, 300);
}

// 視窗 resize / 側欄收/展開之後都要重新計算 Blockly 畫布大小 —— Blockly.svgResize()
// 一 call, 內部會自動一併 ComponentManager 那批 POSITIONABLE component
// (垃圾桶/我們自己的 EditFabControls/ZoomFabControls) 一起重新
// 定位, 不用各自另外再動它們。拆做獨立 function 等 window resize listener 與
// AlphaBlockly.toggleSidePanel() 可以共用。
function resizeBlockly() {
  if (workspace) Blockly.svgResize(workspace);
}
// 語言切換可能令工具列由一行變兩/三行 (英文 label 較長), body flex 會
// 重新分配高度, 但 Blockly 自己不會知道, 所以要由 blockly-i18n.js call
// 這個 function 補一次 svgResize。
window.resizeBlocklyWorkspace = resizeBlockly;

function toggleSidePanel() {
  if (window.AlphaBlockly && window.AlphaBlockly.toggleSidePanel) {
    window.AlphaBlockly.toggleSidePanel();
  }
}
window.toggleSidePanel = toggleSidePanel;

// ---------------- 全螢幕（整頁 Blockly） ----------------
// 用原生 Fullscreen API（HTML root）；唔支援（舊 WebView／iOS Safari）就跌落
// CSS fallback（body.page-fs-fallback 固定蓋滿整個 viewport），同手柄圖做法一致。
function blocklyFullscreenNativeEl() {
  try { return document.fullscreenElement || document.webkitFullscreenElement || null; } catch (e) { return null; }
}
function blocklyIsFullscreen() {
  if (blocklyFullscreenNativeEl()) return true;
  try { return !!(document.body && document.body.classList.contains('page-fs-fallback')); } catch (e) { return false; }
}
window.refreshBlocklyFullscreenLabel = function () {
  const btn = document.getElementById('blocklyFsBtn');
  if (!btn) return;
  const on = blocklyIsFullscreen();
  const key = on ? 'fullscreen_exit' : 'fullscreen_enter';
  let label = '';
  try { label = (typeof t === 'function') ? t(key) : ''; } catch (e) { label = ''; }
  if (!label) label = on ? '退出全螢幕' : '全螢幕';
  btn.title = label;
  btn.setAttribute('aria-label', label);
  if (btn.classList) {
    if (on) btn.classList.add('is-fs'); else btn.classList.remove('is-fs');
  }
  btn.setAttribute('aria-pressed', on ? 'true' : 'false');
};
function blocklySetFullscreenFallback(on) {
  try {
    if (document.body) {
      if (on) document.body.classList.add('page-fs-fallback');
      else document.body.classList.remove('page-fs-fallback');
    }
  } catch (e) {}
  window.refreshBlocklyFullscreenLabel();
  if (typeof resizeBlockly === 'function') resizeBlockly();
}
function blocklyFullscreenChanged() {
  window.refreshBlocklyFullscreenLabel();
  if (typeof resizeBlockly === 'function') resizeBlockly();
}
function toggleBlocklyFullscreen() {
  if (blocklyIsFullscreen()) {
    if (blocklyFullscreenNativeEl()) {
      const exit = document.exitFullscreen || document.webkitExitFullscreen;
      if (exit) {
        try {
          const p = exit.call(document);
          if (p && p.catch) p.catch(function () {});
        } catch (e) {}
      }
    } else {
      blocklySetFullscreenFallback(false);
    }
    return;
  }
  const root = document.documentElement;
  const req = root.requestFullscreen || root.webkitRequestFullscreen;
  if (!req) {
    blocklySetFullscreenFallback(true);
    return;
  }
  try {
    const p = req.call(root);
    if (p && p.then) {
      p.then(function () { blocklyFullscreenChanged(); }, function () {
        blocklySetFullscreenFallback(true);
      });
    }
  } catch (e) {
    blocklySetFullscreenFallback(true);
  }
}
window.toggleBlocklyFullscreen = toggleBlocklyFullscreen;
function initBlocklyFullscreenUi() {
  const btn = document.getElementById('blocklyFsBtn');
  if (!btn) return;
  const onError = function () {
    // 原生全螢幕要求失敗（權限／唔支援）就轉用 CSS fallback，等粒掣照有反應。
    if (!blocklyFullscreenNativeEl()) blocklySetFullscreenFallback(true);
  };
  try { document.addEventListener('fullscreenchange', blocklyFullscreenChanged); } catch (e) {}
  try { document.addEventListener('webkitfullscreenchange', blocklyFullscreenChanged); } catch (e) {}
  try { document.addEventListener('fullscreenerror', onError); } catch (e) {}
  try { document.addEventListener('webkitfullscreenerror', onError); } catch (e) {}
  window.refreshBlocklyFullscreenLabel();
}

function alphaThemeIsDark() {
  try {
    if (typeof window.getUiTheme === 'function') return window.getUiTheme() === 'dark';
  } catch (e) {}
  return document.documentElement.getAttribute('data-theme') === 'dark';
}

function buildAlphaTheme() {
  // 跟介面主題（光／暗）揀 Blockly 畫布／工具箱／flyout 配色；
  // 與 style.css 同一套色 token，睇落同主控制面板同一個產品。
  // 積木／下拉選單文字亦用 body 同一套 --font-sans（中英文同一字體）。
  try {
    let fontFamily = '';
    try { fontFamily = getComputedStyle(document.body).fontFamily; } catch (e) {}
    const dark = alphaThemeIsDark();
    const componentStyles = dark ? {
      workspaceBackgroundColour: '#0d1218',
      toolboxBackgroundColour: '#151c25',
      toolboxForegroundColour: '#e6edf5',
      flyoutBackgroundColour: '#1a222d',
      flyoutForegroundColour: '#e6edf5',
      flyoutOpacity: 1,
      scrollbarColour: '#3a4a5e',
      insertionMarkerColour: '#6aa9ff',
      insertionMarkerOpacity: 0.4,
      markerColour: '#6aa9ff',
      cursorColour: '#6aa9ff',
    } : {
      workspaceBackgroundColour: '#f5f7fa',
      toolboxBackgroundColour: '#ffffff',
      toolboxForegroundColour: '#1c2126',
      flyoutBackgroundColour: '#eef1f6',
      flyoutForegroundColour: '#1c2126',
      flyoutOpacity: 1,
      scrollbarColour: '#c6ccd6',
      insertionMarkerColour: '#3b7dff',
      insertionMarkerOpacity: 0.4,
      markerColour: '#3b7dff',
      cursorColour: '#3b7dff',
    };
    const config = {
      base: Blockly.Themes.Classic,
      componentStyles: componentStyles,
    };
    if (fontFamily) config.fontStyle = { family: fontFamily };
    return Blockly.Theme.defineTheme(dark ? 'alphaDarkTheme' : 'alphaLightTheme', config);
  } catch (e) {
    console.warn('theme build failed, fallback to classic', e);
    return Blockly.Themes.Classic;
  }
}

// 主題切換（光／暗，theme.js 發出 themechange）：即時換 Blockly theme。
function applyAlphaThemeToWorkspace() {
  if (!workspace) return;
  try { workspace.setTheme(buildAlphaTheme()); } catch (e) { console.warn('setTheme failed', e); }
  resizeBlockly();
}
window.addEventListener('themechange', applyAlphaThemeToWorkspace);

// ---------------- 工具列按鈕 wiring ----------------
function doSaveNamed() {
  const input = document.getElementById('saveNameInput');
  const name = input.value.trim();
  if (!name) {
    showError(t('page_save_program_ctx'), new Error(t('page_save_program_need_name')));
    return;
  }
  AlphaBlockly.saveNamed(name);
}
function doLoadNamed() {
  const sel = document.getElementById('savedProgramSelect');
  if (!sel.value) return;
  AlphaBlockly.loadNamed(sel.value);
  document.getElementById('saveNameInput').value = sel.value;
}
function doDeleteNamed() {
  const sel = document.getElementById('savedProgramSelect');
  if (!sel.value) return;
  if (confirm(t('page_confirm_delete', { name: sel.value }))) {
    AlphaBlockly.deleteNamed(sel.value);
  }
}
function onImportFile(input) {
  const file = input.files && input.files[0];
  if (file) AlphaBlockly.importXmlFile(file);
  input.value = '';
}
function onClearWorkspace() {
  if (confirm(t('page_confirm_clear_workspace'))) {
    AlphaBlockly.clearWorkspace();
  }
}

// ---------------- 工具列橫捲提示 ----------------
// 工具列在手機/窄平板是一行橫向捲動 (不換行佔用高度)。手機瀏覽器多數不顯示
// scrollbar, 使用者未必知道右邊還有「載入/刪除/匯入/匯出/清空」。這裡按實際
// scrollLeft 開關 .bk-toolbar-wrap 的左右漸變, 提示還有內容可以丟。
let toolbarHintRaf = 0;
function updateToolbarScrollHints() {
  const wrap = document.getElementById('bkToolbarWrap');
  const bar = document.getElementById('bkToolbar');
  if (!wrap || !bar) return;
  const max = bar.scrollWidth - bar.clientWidth;
  wrap.classList.toggle('can-scroll-left', bar.scrollLeft > 4);
  wrap.classList.toggle('can-scroll-right', max > 4 && bar.scrollLeft < max - 4);
}
function scheduleToolbarScrollHints() {
  if (toolbarHintRaf) return;
  toolbarHintRaf = window.requestAnimationFrame(function () {
    toolbarHintRaf = 0;
    updateToolbarScrollHints();
  });
}
window.updateBlocklyToolbarHints = updateToolbarScrollHints;

// ---------------- 啟動 ----------------
document.addEventListener('DOMContentLoaded', function () {
  initBlocklyFullscreenUi();
  initWorkspace();
  // 側欄收起按鈕是 <button>, 初始 aria-expanded 要跟實際 class 對齊
  // (setSidePanelCollapsedInitial() 只改 class, 這裡補回 ARIA)。
  const sideMain = document.querySelector('.bk-main');
  const sideTrigger = document.getElementById('bkSideTrigger');
  if (sideMain && sideTrigger) {
    sideTrigger.setAttribute('aria-expanded', sideMain.classList.contains('bk-side-collapsed') ? 'false' : 'true');
  }
  setWsStatus(false);
  connectWs();

  // 工具列漸變 + 語言切換/轉向後重新量度。ResizeObserver/MutationObserver
  // 都有就一起用 (舊 WebView 沒有就靠 resize + setTimeout fallback)。
  const toolbarBar = document.getElementById('bkToolbar');
  if (toolbarBar) {
    toolbarBar.addEventListener('scroll', scheduleToolbarScrollHints, { passive: true });
    if (window.ResizeObserver) {
      try { new ResizeObserver(scheduleToolbarScrollHints).observe(toolbarBar); } catch (e) {}
    }
    if (window.MutationObserver) {
      try {
        new MutationObserver(scheduleToolbarScrollHints).observe(toolbarBar, {
          childList: true, subtree: true, characterData: true,
        });
      } catch (e) {}
    }
  }
  window.addEventListener('resize', scheduleToolbarScrollHints);
  updateToolbarScrollHints();
  setTimeout(updateToolbarScrollHints, 300);
  setTimeout(updateToolbarScrollHints, 1000);
  // 520px 界線會影響 header 的 WebSocket 短字, 轉向/縮放視窗後重算。
  if (window.matchMedia) {
    try {
      const wsmq = window.matchMedia('(max-width: 520px)');
      const onWsMq = function () { setWsStatus(wsConnected); };
      if (wsmq.addEventListener) wsmq.addEventListener('change', onWsMq);
      else if (wsmq.addListener) wsmq.addListener(onWsMq);
    } catch (e) {}
  }
  // 2026-09: 開頁自動抓動作清單 (actioninfo.txt) + 本地音樂清單, fire-and-
  // forget 不阻 workspace; 失敗會有 error banner + dropdown fallback, 與之前
  // 手按下按鈕一樣。頂欄那兩個手動按鈕已移除 (見 blockly.html)。
  try {
    if (window.AlphaBlockly) {
      window.AlphaBlockly.refreshActionDropdown();
      window.AlphaBlockly.refreshMusicDropdown();
    }
  } catch (e) { /* showError / fallback 會處理, 不重要 */ }
});



// ---------------- 面板鎖屏浮層（與 app-core.js panelLockCheck/panelLockUnlock 一致） ----------------
// blockly.html 不載 app-core.js，所以獨立一份。auth 啟用＋記住的 token 驗不過→開浮層
// （#panelLockOverlay）蓋住整頁；解鎖即記住 token＋reload。HTML／JS 靜態檔本身擋不住下載，
// 真正敏感數據靠後端全面板閘口（未解鎖 API 一律 401），浮層只是不 show 操作面。
// 浮層字串雙語並列（不經 blockly-i18n，免切語言時被覆寫）。
function panelLockSay(zh, en, extra, kind) {
  const msg = document.getElementById('panelLockMsg');
  if (!msg) return;
  msg.textContent = zh + ' / ' + en + (extra ? ' ' + extra : '');
  msg.classList.remove('status-info', 'status-ok', 'status-warn', 'status-err');
  if (kind) msg.classList.add('status-' + kind);
}

function panelLockCheck() {
  if (typeof Alpha2Api === 'undefined' || !Alpha2Api.systemAuthStatus) return;
  Alpha2Api.systemAuthStatus({}).then(function (res) {
    if (!res || !res.ok || !res.enabled) return;  // 停用＝全開，什麼都不做
    const open = function () {
      window.__panelLocked = true;  // 壓住 showError：後面 init 的 401 不洗版
      const ov = document.getElementById('panelLockOverlay');
      if (ov && ov.classList) ov.classList.add('open');
      const banner = document.getElementById('errorBanner');
      if (banner) { banner.style.display = 'none'; banner.textContent = ''; }
    };
    if (!panelTokenGet()) { open(); return; }  // 記住都無，直接鎖
    // 有記住都要 verify（可能在另一 tab 清了／改了）。
    Alpha2Api.systemAuthVerify({}).then(function (v) {
      if (!(v && v.ok && v.valid)) open();
    });
  });
}

/** 浮層解鎖按鈕（＋Enter）：得即記住＋reload；不得留在鎖屏顯示錯。 */
function panelLockUnlock() {
  const input = document.getElementById('panelLockInput');
  const token = input ? (input.value || '').trim() : '';
  if (!token) { panelLockSay('請先輸入 Token', 'Enter a token first', '', 'warn'); return; }
  Alpha2Api.systemAuthSet({ token: token, current: token }).then(function (res) {
    if (res && res.ok) {
      panelTokenSet(token);
      location.reload();
    } else if (res && res.error && /too many/i.test(res.error)) {
      // 被節流（HTTP 429）：照實顯示要等幾耐，不要誤報「Token 不正確」。
      panelLockSay('❌ 失敗：', '❌ Failed:', res.error, 'err');
    } else {
      panelLockSay('❌ Token 不正確，請再試', '❌ Wrong token, try again', '', 'err');
    }
  });
}

/** 密碼框「眼仔」開關（與 app-core.js togglePwVisibility）。 */
function togglePwVisibility(inputId, btn) {
  const el = document.getElementById(inputId);
  if (!el) return;
  const show = el.type !== 'text';
  el.type = show ? 'text' : 'password';
  if (btn) {
    btn.textContent = show ? '🙈' : '👁️';
    btn.title = show ? '隱藏輸入 / Hide input' : '顯示輸入 / Show input';
    btn.setAttribute('aria-label', btn.title);
  }
}

// api-client.js 在 blockly-page.js 之後載入，所以等 DOM 齊先 check。
document.addEventListener('DOMContentLoaded', panelLockCheck);
