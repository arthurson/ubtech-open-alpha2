// Open Alpha2 — client logic (app-music.js)
// 本地音樂 tab: 對接 MainActivity.java 已有的 "audio/local_music/*" 這一套
// endpoint (本身給小智語音/AI tool call 用, 現在加回一層瀏覽器 UI)。真正播放
// (STREAM_MUSIC MediaPlayer)、隨機動作全部在 server 端做, 這個檔案
// 純粹是 UI + 定時 poll 狀態來更新進度條, 沒有任何音訊 byte 經過瀏覽器 (與
// app-mic.js 那種即時串流完全不同)。
// 全部函數共用 window/global scope (沒有用 ES module), load 順序見 index.html
// 的 <script src="..."> 排列 - 要在 app-core.js (api()/t() 這些 helper) 之後。

// ---------------- 狀態 ----------------

let musicTracks = [];            // 上次 musicRefreshList() 取回來的清單
let musicRenamingName = null;    // 正在改名嗰首（檔名）；null＝冇人改名
let musicRenameDraft = "";       // 改名輸入框內容（清單重畫時保住輸入）
let musicDeletingName = null;    // 正在確認刪除嗰首（檔名）；null＝冇人刪
let musicCurrentName = null;     // 目前選選/正在播放那首歌的檔名
let musicStatusPollTimer = null;
let musicSeekDragging = false;   // 用戶正在拖進度條當時, 不要給 poll 覆蓋個位置
let musicPlayAllMode = false;    // 「▶ 全部」模式 - 一首播完自動接落一首 (見
                                 // musicPollStatusLoop() 的 hasTrack=false 分支)
let musicRandomMode = false;     // 「🔀 隨機」模式 - 一首播完自動再隨機一首，
                                 // 與「▶ 全部」二選一（按另一邊即轉 mode）
let musicModeStopSeq = null;     // 入 mode 的時候 server 的 stopSeq snapshot（null＝等
                                 // 下次 poll 領養）；之後 poll 見到不同即是外面
                                 // 有人明確按停（pad 94／stop API／MCP），關 mode
                                 // 不接歌。自然播完不動世代號，照接。
let musicLastPlayedName = null;  // 上次播過的歌名 - stop 當時 musicCurrentName 會
                                 // 清除, 但之後按「▶」應該重播剛才那首, 不是
                                 // 沒有反應
let musicHasLoadedTrack = false; // server 端 currentMusicPlayer 還 正在load東西嗎 -
                                 // 正在暫停都是 true; 全部停止/播完才變 false。
                                 // 給 musicTogglePlayPause() 分「resume」還是
                                 // 「由頭 play」用
let musicSpectrumTimer = null;   // spectrum 輪詢 timer (setTimeout 鏈)
let musicSpectrumAnimTimer = null; // 平滑動畫 timer (~33ms 重畫)
let musicSpectrumTargets = [];   // 最近一次 server 取回來的目標值
let musicSpectrumSmooth = [];    // 平滑化後用來畫的值
let sharedActiveSource = null;   // "local" 或 "radio"，記錄最後一次播放來源，用於共用上一首/下一首/隨機分流
let ytSongs = [];                // 目前檢正在視的可播放歌曲（搜尋結果或 browse 頁）
let ytSearchData = null;         // 最近一次搜尋完整結果（songs/albums/playlists/artists）
let ytView = "search";           // "search" | "browse" | "favorites" | "downloads"
let ytBrowsePage = null;         // 目前 browse 頁（browseResponse 內容）
let ytBrowseStack = [];          // browse 內再入 collection 的返回堆疊
let ytDownloads = {};            // videoId -> 下載 job（audio/youtube/download/status）
let ytDownloadPollTimer = null;  // 下載進度輪詢 timer
let ytSettingsLoaded = false;    // 設定只在第一次入 music tab 時載入，免得蓋過未儲存的輸入
let ytDataVersion = 0;           // 每次新搜尋／browse 加一，用來判斷要不要重畫
let ytFilter = "all";            // 搜尋結果分類晶片：all/songs/albums/playlists/artists
let ytLastRenderSig = "";        // 上次重畫的 signature（避免 status poll 每秒重建 DOM）
let ytCurrentVideoId = null;     // 目前正在播的 YouTube videoId（用來高亮）
let ytLastSong = null;           // 最後一首 YouTube 歌；播完後按 ▶ 可以重播
let ytSearchSeq = 0;             // 避免慢的舊搜尋 response 覆蓋新搜尋
let ytBrowseSeq = 0;             // 避免慢的舊 browse response 覆蓋新頁／返回
let ytFavorites = [];            // 我的最愛（後端回傳，新→舊）：song/album/playlist/artist
let ytFavKeys = {};              // "type:id" -> true（O(1) 判斷 ♡／♥）
let ytFavVersion = 0;            // 最愛有變就加一，入 render signature
let ytShowThumbs = true;         // 縮圖開關（localStorage: ytShowThumbs）
let ytShowLyrics = false;        // 歌詞開關（localStorage: ytShowLyrics）
let ytSuggestTimer = null;       // 搜尋建議 debounce
let ytSuggestSeq = 0;            // 避免慢的舊建議覆蓋新輸入
let ytSuggestItems = [];         // 目前正在顯示的建議
let ytSuggestIndex = -1;         // 鍵盤正在選哪條（-1 = 沒有）
let ytLyricsSeq = 0;             // 避免慢的舊歌詞覆蓋新歌
let ytLyricsFor = null;          // 歌詞面板現在屬於哪個 videoId
let ytLyricsLines = null;        // 同步歌詞 [{t(ms), text}]；純文字歌詞或未載入＝null
let ytLyricsActive = -1;         // 目前高亮那行
let ytLyricsLastPos = 0;         // 最近一次 status 的播放位置（ms）
let ytLyricsCache = {};          // videoId -> 成功的歌詞 response
let ytLibraryItems = [];          // 已下載清單（download/status?items=1：videoId／title／artist／filename／size）
let ytLibrary = {};              // 本機音樂資料夾已有的 videoId -> true（後端 download/status.library；不受 10 分鐘工作保留期影響）
let ytAutoNext = true;           // 播完自動接下一首（localStorage: ytAutoNext；不 wrap，清單尾就停）
let ytTrackSeen = null;          // 最近一次見到 YouTube 有 track 的 {videoId, stopSeq}：用來分辨「播完」與「被停」
let ytPlayPendingId = null;      // 按了播放但 play API 未回來：這段時間舊歌 status 不要搶走歌詞
const YT_FAV_SENTINEL = { favoritesPage: true }; // browse 堆疊裡面代表「回我的最愛頁」

// ---------------- disco LED ----------------
// 🪩 節奏燈：播歌的時候眼做左右拍子機。後端跑：
// Visualizer callback 拍點偵測＋DirectLedController 直推燈，不經 HTTP。
// 這個按鈕只是較後端開關（與隨機動作一樣後端持久化）；關按鈕即關頭+眼燈。
let musicDiscoEnabled = false;

// ---------------- audio spectrum ----------------
// server 端 Visualizer FFT -> audio/local_music/spectrum 每條
// band 一個 0-255 值。輪詢 50ms 更新目標值, 另外有條 ~33ms 的動畫 timer 用
// 「快上慢落」(attack 立即, release 指數衰減) 插值, bar 才會順滑不會一跳一跳。

// 世代號：停咗之後先返嚟嘅舊 request 唔可以再排下一輪（否則 loop 永遠停唔到），
// 首個 request 未返時重複 start 亦唔可以開多條 loop。
let musicSpectrumGen = 0;
let musicSpectrumRunning = false;

/** 音樂分頁係咪顯示緊（睇 class，唔讀 layout，免得每幀迫 browser reflow）。 */
function musicSpectrumTabVisible() {
  if (document.hidden) return false;
  const tab = document.getElementById("tab-music");
  return !!(tab && tab.classList.contains("active"));
}

function musicStartSpectrumLoop() {
  if (!musicSpectrumRunning) {
    musicSpectrumRunning = true;
    musicSpectrumLoop(++musicSpectrumGen);
  }
  if (!musicSpectrumAnimTimer) {
    musicSpectrumAnimTimer = setInterval(musicRenderSpectrumFrame, 33);
  }
}

function musicStopSpectrumLoop() {
  musicSpectrumRunning = false;
  musicSpectrumGen++;
  if (musicSpectrumTimer) {
    clearTimeout(musicSpectrumTimer);
    musicSpectrumTimer = null;
  }
  if (musicSpectrumAnimTimer) {
    clearInterval(musicSpectrumAnimTimer);
    musicSpectrumAnimTimer = null;
  }
  musicSpectrumTargets = [];
  musicSpectrumSmooth = [];
  musicDrawSpectrum(null); // 收工重畫全平
}

function musicSpectrumLoop(gen) {
  Alpha2Api.audioLocalMusicSpectrum().then(function (res) {
    if (gen !== musicSpectrumGen) return;
    const ok = !!(res && res.ok);
    if (ok) musicSpectrumTargets = res.bands || [];
    // 唔喺音樂分頁／頁面喺背景：唔使 20Hz 輪詢，減低手機同機械人 HTTP 負擔。
    const delay = ok ? (musicSpectrumTabVisible() ? 50 : 250) : 300;
    musicSpectrumTimer = setTimeout(function () { musicSpectrumLoop(gen); }, delay);
  }).catch(function () {
    if (gen !== musicSpectrumGen) return;
    musicSpectrumTimer = setTimeout(function () { musicSpectrumLoop(gen); }, 300); // 斷線慢些再試
  });
}

/** 動畫幀: 每條 band 向目標值「立即追上、慢慢跌」, 然後畫。 */
function musicRenderSpectrumFrame() {
  // 音樂分頁隱藏（display:none）時唔好白畫 300px fallback backing；切返嚟
  // 會有 observer／下一個 frame 重畫。
  if (!musicSpectrumTabVisible()) return;
  const n = musicSpectrumTargets.length || 24;
  if (musicSpectrumSmooth.length !== n) {
    musicSpectrumSmooth = new Array(n).fill(0);
  }
  for (let i = 0; i < n; i++) {
    const target = musicSpectrumTargets[i] || 0;
    const prev = musicSpectrumSmooth[i];
    // attack: 目標高過現值立即跟上 (不會滯後); release: 每幀衰減 18%,
    // 跌下來順滑自然, 不會彈下彈下。
    musicSpectrumSmooth[i] = target >= prev ? target : Math.max(target, prev * 0.82);
  }
  musicDrawSpectrum(musicSpectrumSmooth);
}

const MUSIC_CANVAS_COLORS_LIGHT = {
  emptyBar: "#e5e7eb",
  gridStrong: "rgba(0,0,0,0.35)",
  gridWeak: "rgba(0,0,0,0.12)",
  handleStroke: "#222",
  labelText: "#333",
  axisText: "#888",
};
const MUSIC_CANVAS_COLORS_DARK = {
  emptyBar: "#2c3a4b",
  gridStrong: "rgba(255,255,255,0.30)",
  gridWeak: "rgba(255,255,255,0.12)",
  handleStroke: "#0d1218",
  labelText: "#e6edf5",
  axisText: "#93a4b8",
};

/** 頻譜／EQ 畫布顏色跟介面主題（光／暗）切換。 */
function musicCanvasThemeColors() {
  const dark = document.documentElement.getAttribute("data-theme") === "dark";
  return dark ? MUSIC_CANVAS_COLORS_DARK : MUSIC_CANVAS_COLORS_LIGHT;
}

// --accent 只跟主題變；cache 住，唔好每幀 getComputedStyle（會迫同步 style recalc）。
let musicAccentColorCache = "";
let musicAccentColorKey = null;
function musicCanvasAccent() {
  const key = document.documentElement.getAttribute("data-theme") || "";
  if (musicAccentColorCache && musicAccentColorKey === key) return musicAccentColorCache;
  let accent = "#2563eb";
  try {
    const a = getComputedStyle(document.documentElement).getPropertyValue("--accent");
    if (a && a.trim()) accent = a.trim();
  } catch (e) {}
  musicAccentColorCache = accent;
  musicAccentColorKey = key;
  return accent;
}

// 頻譜柱色／gradient 快取：每幀 24 條柱唔使重建 hsl 字串；靜止（v=0）完全唔建 gradient。
let musicSpectrumBarStops = null;
let musicSpectrumBarGrads = [];
function musicSpectrumBarColors() {
  if (musicSpectrumBarStops) return musicSpectrumBarStops;
  const out = [];
  for (let i = 0; i < 24; i++) {
    const hue = Math.round(120 * (1 - (i + 0.5) / 24));
    out.push(["hsl(" + hue + ",95%,65%)", "hsl(" + hue + ",85%,38%)"]);
  }
  musicSpectrumBarStops = out;
  return out;
}

/** 二合一畫幀：頻譜柱做底（log 頻率橫軸，與 curve 共用）＋EQ curve 疊面＋handle。
 *  bands=null 就柱全平（停止狀態），curve 照留（EQ 態不跟播停走）。
 *  由 33ms 動畫 loop、拖點、preset 切換共用。 */
function musicDrawSpectrum(bands) {
  const canvas = document.getElementById("musicEqSpectrum");
  if (!canvas || !canvas.getContext) return;
  // EQ 盒未出（不支援／未載入）就不畫——舊獨立頻譜 canvas 已退役，這裡是唯一視圖。
  const box = document.getElementById("musicEqBands");
  if (!box || !box.classList.contains("on")) return;
  const ctx = canvas.getContext("2d");
  if (!ctx) return;
  // backing 跟 CSS 闊（x2 retina 清；hit-test 行 CSS px，兩邊同一個座標系先對得上）。
  const w = canvas.clientWidth || 300;
  const h = 150;
  if (canvas.width !== w * 2) {
    canvas.width = w * 2;
    canvas.height = h * 2;
    musicSpectrumBarGrads = []; // backing reset，舊 gradient 唔重用
  }
  ctx.setTransform(2, 0, 0, 2, 0, 0);
  ctx.clearRect(0, 0, w, h);
  // 底：24 柱均闊拉滿（bin 序 x，值照後端 bins；色跟 x 位，與 curve 點對齊）。
  const themeColors = musicCanvasThemeColors();
  const barStops = musicSpectrumBarColors();
  const n = 24;
  ctx.globalAlpha = 0.45; // 做底，不要搶 curve
  for (let i = 0; i < n; i++) {
    const x0 = Math.floor(i / n * w), x1 = Math.ceil((i + 1) / n * w);
    const v = bands ? Math.max(0, Math.min(255, bands[i] | 0)) : 0;
    const barH = Math.max(2, Math.round(v / 255 * (h - 6)));
    const y = h - 3 - barH;
    if (v > 0) {
      let cached = musicSpectrumBarGrads[i];
      if (!cached || cached.y !== y) {
        const grad = ctx.createLinearGradient(0, y, 0, h - 3);
        grad.addColorStop(0, barStops[i][0]);
        grad.addColorStop(1, barStops[i][1]);
        cached = { y: y, grad: grad };
        musicSpectrumBarGrads[i] = cached;
      }
      ctx.fillStyle = cached.grad;
    } else {
      ctx.fillStyle = themeColors.emptyBar; // 靜止：唔使 createLinearGradient
    }
    ctx.fillRect(x0, y, Math.max(2, x1 - x0 - 1), barH);
  }
  ctx.globalAlpha = 1;
  // 面：EQ curve（無 EQ 態就只柱；X 尺由 paint 裡面跟 geom 取，不經這裡傳）。
  if (musicEqState && musicEqState.bands && musicEqState.bands.length > 0
      && musicEqCurveDb.length === musicEqState.bands.length) {
    musicEqPaintCurve(ctx, w, h);
  }
}

function musicFormatTime(ms) {
  const totalSec = Math.max(0, Math.floor((ms || 0) / 1000));
  const min = Math.floor(totalSec / 60);
  const sec = totalSec % 60;
  return min + ":" + (sec < 10 ? "0" : "") + sec;
}

function musicFormatSize(bytes) {
  if (bytes >= 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + " MB";
  if (bytes >= 1024) return (bytes / 1024).toFixed(0) + " KB";
  return bytes + " B";
}

function musicInit() {
  musicRefreshList();
  musicRefreshStatus();
  musicRefreshFillerToggle();
  musicRefreshDiscoToggle();
  musicRefreshEq();
  refreshSharedVolume();
  ytInit();
  // 頻譜共用：無論本地或電台，同一 canvas 同一輪詢
  // 若本地有播放即啟動，否則由 radioInit 觸發
}

// ---------------- YouTube Music (免登入 InnerTube) ----------------
// 搜尋／解析全部在機械人後端做（YouTube 不准 browser CORS 直打），播放重用
// 同一個 currentMusicPlayer；這個檔案只是 UI＋poll。後端 endpoint 見
// YouTubeMusicController.java / ApiDispatcher.java 的 audio/youtube/*。
//
// 搜尋結果分四組：歌曲／專輯／播放清單／歌手。按專輯、播放清單或歌手會經
// audio/youtube/browse 開該頁（頁內再按其他專輯可以繼續入，返回鍵沿堆疊彈回）。
// 每首歌右邊有下載按鈕；下載在後端單線程跑，前端輪詢 download/status 顯示進度。

function ytOnSearchKeydown(evt) {
  if (!evt) return;
  const open = ytSuggestItems.length > 0;
  if (open && (evt.key === "ArrowDown" || evt.key === "ArrowUp")) {
    if (evt.preventDefault) evt.preventDefault();
    const n = ytSuggestItems.length;
    if (evt.key === "ArrowDown") ytSuggestIndex = (ytSuggestIndex + 1) % n;
    else ytSuggestIndex = ytSuggestIndex <= 0 ? n - 1 : ytSuggestIndex - 1;
    ytRenderSuggest();
    return;
  }
  if (evt.key === "Escape" && open) {
    ytHideSuggest();
    return;
  }
  if (evt.key === "Enter" || evt.keyCode === 13) {
    if (evt.isComposing) return; // 輸入法選字的 Enter 不應該觸發搜尋
    if (evt.preventDefault) evt.preventDefault();
    if (open && ytSuggestIndex >= 0) {
      ytPickSuggest(ytSuggestItems[ytSuggestIndex]);
      return;
    }
    ytSearch();
  }
}

// ---------------- 搜尋建議（audio/youtube/suggest，debounce 250ms） ----------------

/** 不經 api()：建議／歌詞找不到是正常情況，不應該彈全域錯誤條，亦不要洗走其他錯誤。 */
function ytQuietApi(path, params) {
  return fetch(API + "alpha2/" + path + apiQuery(params), { headers: panelAuthHeaders(params) })
    .then(function (res) {
      return res.json().catch(function () {
        return { ok: false, error: "invalid response (status " + res.status + ")" };
      });
    })
    .catch(function (e) { return { ok: false, error: String(e) }; });
}

function ytOnSearchInput() {
  const input = document.getElementById("ytSearchInput");
  const q = input ? input.value.trim() : "";
  if (ytSuggestTimer) { clearTimeout(ytSuggestTimer); ytSuggestTimer = null; }
  if (!q) { ytHideSuggest(); return; }
  ytSuggestTimer = setTimeout(function () {
    ytSuggestTimer = null;
    ytFetchSuggest(q);
  }, 250);
}

function ytFetchSuggest(q) {
  const seq = ++ytSuggestSeq;
  ytQuietApi("audio/youtube/suggest", { q: q }).then(function (res) {
    if (seq !== ytSuggestSeq) return; // 已經有新輸入／已搜尋／已失焦
    const input = document.getElementById("ytSearchInput");
    if (!input || input.value.trim() !== q || document.activeElement !== input) return;
    if (!res || !res.ok) { ytHideSuggest(); return; }
    ytSuggestItems = (res.suggestions || []).filter(function (x) {
      return typeof x === "string" && x;
    });
    ytSuggestIndex = -1;
    ytRenderSuggest();
  });
}

function ytRenderSuggest() {
  const box = document.getElementById("ytSuggestBox");
  if (!box) return;
  box.innerHTML = "";
  if (!ytSuggestItems.length) { box.hidden = true; return; }
  ytSuggestItems.forEach(function (text, i) {
    const item = document.createElement("div");
    item.className = "yt-suggest-item" + (i === ytSuggestIndex ? " active" : "");
    item.textContent = text;
    // mousedown 而不是 click：click 之前 input 已經 blur，dropdown 會先被收起。
    item.onmousedown = function (evt) {
      if (evt && evt.preventDefault) evt.preventDefault();
      ytPickSuggest(text);
    };
    box.appendChild(item);
  });
  box.hidden = false;
}

function ytHideSuggest() {
  ytSuggestSeq++; // 作廢未回來的建議
  if (ytSuggestTimer) { clearTimeout(ytSuggestTimer); ytSuggestTimer = null; }
  ytSuggestItems = [];
  ytSuggestIndex = -1;
  const box = document.getElementById("ytSuggestBox");
  if (box) { box.hidden = true; box.innerHTML = ""; }
}

function ytPickSuggest(text) {
  const input = document.getElementById("ytSearchInput");
  if (input) {
    input.value = text;
    if (input.blur) input.blur(); // 收起手機鍵盤，直接見結果
  }
  ytHideSuggest();
  ytSearch();
}

function ytSearch() {
  const input = document.getElementById("ytSearchInput");
  const statusEl = document.getElementById("ytSearchStatus");
  const q = input ? input.value.trim() : "";
  if (!q) {
    setStatusMessage(statusEl, t("yt_search_placeholder"), "warn");
    return;
  }
  ytHideSuggest();
  const seq = ++ytSearchSeq;
  ytBrowseSeq++; // 新搜尋作廢任何未回來的 browse
  setStatusMessage(statusEl, t("yt_searching"), "info");
  Alpha2Api.audioYoutubeSearch({ q: q }).then(function (res) {
    if (seq !== ytSearchSeq) return; // 已經有更新的搜尋
    if (!res || !res.ok) {
      setStatusMessage(statusEl, t("yt_search_error") + ": " + ((res && res.error) || ""), "err");
      return;
    }
    ytView = "search";
    ytBrowsePage = null;
    ytBrowseStack = [];
    ytFilter = "all";
    ytSearchData = {
      query: res.query || q,
      songs: res.songs || [],
      albums: res.albums || [],
      playlists: res.playlists || [],
      artists: res.artists || []
    };
    ytSongs = ytSearchData.songs;
    ytDataVersion++;
    ytRenderResults(true);
    ytUpdateSearchStatus();
  }).catch(function (e) {
    if (seq !== ytSearchSeq) return;
    setStatusMessage(statusEl, t("yt_search_error") + ": " + e, "err");
  });
}

/** 搜尋結果狀態行：四組數量。 */
function ytUpdateSearchStatus() {
  const statusEl = document.getElementById("ytSearchStatus");
  if (!statusEl) return;
  const d = ytSearchData;
  if (!d) { setStatusMessage(statusEl, "", ""); return; }
  const total = d.songs.length + d.albums.length + d.playlists.length + d.artists.length;
  if (!total) { setStatusMessage(statusEl, t("yt_empty"), "warn"); return; }
  setStatusMessage(statusEl, t("yt_results_summary")
    .replace("{songs}", String(d.songs.length))
    .replace("{albums}", String(d.albums.length))
    .replace("{playlists}", String(d.playlists.length))
    .replace("{artists}", String(d.artists.length)), "info");
}

// ---------------- browse（專輯／播放清單／歌手頁） ----------------

function ytOpenCollection(collection) {
  if (!collection || !collection.browseId) return;
  const statusEl = document.getElementById("ytSearchStatus");
  setStatusMessage(statusEl, t("yt_browse_loading") + " " + (collection.title || ""), "info");
  const seq = ++ytBrowseSeq;
  Alpha2Api.audioYoutubeBrowse({ browseId: collection.browseId }).then(function (res) {
    if (seq !== ytBrowseSeq) return; // 已經轉了頁／返回／新搜尋
    if (!res || !res.ok) {
      setStatusMessage(statusEl, t("yt_browse_error") + ": " + ((res && res.error) || ""), "err");
      return;
    }
    // 由搜尋入去就重新開堆疊；在 browse 頁再入就記住上一頁。
    if (ytView === "browse" && ytBrowsePage) {
      ytBrowseStack.push(ytBrowsePage);
    } else if (ytView === "favorites") {
      ytBrowseStack = [YT_FAV_SENTINEL]; // 由我的最愛入來，返回就回最愛頁
    } else {
      ytBrowseStack = [];
    }
    ytBrowsePage = {
      browseId: res.browseId || collection.browseId,
      kind: res.kind || collection.kind || "",
      title: res.title || collection.title || "",
      subtitle: res.subtitle || collection.subtitle || "",
      thumbnail: res.thumbnail || collection.thumbnail || "",
      songs: res.songs || [],
      albums: res.albums || [],
      playlists: res.playlists || [],
      artists: res.artists || []
    };
    ytView = "browse";
    ytSongs = ytBrowsePage.songs;
    ytDataVersion++;
    ytRenderResults(true);
    setStatusMessage(statusEl, "", "");
  }).catch(function (e) {
    if (seq !== ytBrowseSeq) return;
    setStatusMessage(statusEl, t("yt_browse_error") + ": " + e, "err");
  });
}

/** 返回：先彈 browse 堆疊，沒有就回搜尋結果。 */
function ytBack() {
  ytBrowseSeq++; // 作廢任何未回來的 browse
  if (ytBrowseStack.length > 0) {
    const prev = ytBrowseStack.pop();
    if (prev === YT_FAV_SENTINEL) {
      ytBrowsePage = null;
      ytView = "favorites";
      ytSongs = ytFavoriteSongs();
    } else {
      ytBrowsePage = prev;
      ytView = "browse";
      ytSongs = ytBrowsePage.songs;
    }
  } else {
    ytView = "search";
    ytBrowsePage = null;
    ytBrowseStack = [];
    ytSongs = ytSearchData ? ytSearchData.songs : [];
  }
  ytDataVersion++;
  ytRenderResults(true);
  if (ytView === "search") ytUpdateSearchStatus();
  else { setStatusMessage("ytSearchStatus", "", ""); }
}

// ---------------- 設定（hl／gl／音質） ----------------

function ytInit() {
  ytLoadPrefs();
  ytLoadSettings();
  ytRefreshDownloadStatus();
  ytLoadFavorites();
}

function ytLoadSettings() {
  if (ytSettingsLoaded) return;
  ytSettingsLoaded = true;
  Alpha2Api.audioYoutubeSettings().then(function (res) {
    if (!res || !res.ok) { ytSettingsLoaded = false; return; }
    ytApplySettingsView(res);
    // 語言一律跟 Android、地區一律跟 IP：舊版手動儲存過的值（hl／gl）自動還原做「跟隨」。
    if (res.hlSetting || res.glSetting) {
      Alpha2Api.audioYoutubeSettingsSet({ hl: "auto", gl: "auto" }).then(function (r) {
        if (r && r.ok) ytApplySettingsView(r);
      }).catch(function () {});
    }
  }).catch(function () {
    ytSettingsLoaded = false;
  });
}

/** 語言／地區是唯讀（跟 Android／跟 IP），只有音質可以改。 */
function ytApplySettingsView(res) {
  if (!res) return;
  const langEl = document.getElementById("ytLangInfo");
  const regionEl = document.getElementById("ytRegionInfo");
  const qEl = document.getElementById("ytQualitySelect");
  if (langEl) {
    langEl.textContent = t(res.hlSource === "manual" ? "yt_lang_manual" : "yt_lang_value")
      .replace("{hl}", res.hl || "—");
  }
  if (regionEl) {
    if (res.glSource === "manual") {
      regionEl.textContent = t("yt_region_manual").replace("{gl}", res.gl || "—");
    } else if (res.gl) {
      regionEl.textContent = t("yt_region_value").replace("{gl}", res.gl);
    } else {
      regionEl.textContent = t("yt_region_pending");
    }
  }
  if (qEl) qEl.value = res.qualitySetting || res.quality || "auto";
}

function ytSaveSettings() {
  const qEl = document.getElementById("ytQualitySelect");
  const statusEl = document.getElementById("ytSettingsStatus");
  const quality = qEl ? qEl.value : "auto";
  setStatusMessage(statusEl, t("yt_settings_saving"), "info");
  Alpha2Api.audioYoutubeSettingsSet({ quality: quality }).then(function (res) {
    if (!res || !res.ok) {
      setStatusMessage(statusEl, t("yt_settings_error") + ": " + ((res && res.error) || ""), "err");
      return;
    }
    ytApplySettingsView(res);
    setStatusMessage(statusEl, t("yt_settings_saved"), "ok");
  }).catch(function (e) {
    setStatusMessage(statusEl, t("yt_settings_error") + ": " + e, "err");
  });
}

// ---------------- 清單渲染 ----------------

/** 任何會改變清單外觀的狀態併成 signature，避免 status poll 每秒重建 DOM。
 *  下載進度（bytes）不入 signature：poll 會直接更新按鈕文字，不會洗走 scroll。 */
function ytRenderSignature() {
  const dl = Object.keys(ytDownloads).sort().map(function (k) {
    const j = ytDownloads[k];
    return k + ":" + j.state;
  }).join(",") + "|L" + Object.keys(ytLibrary).length;
  return [ytDataVersion, ytView, ytFilter,
          ytBrowsePage ? ytBrowsePage.browseId : "-",
          ytCurrentVideoId || "-", dl,
          ytShowThumbs ? "T" : "t", ytFavVersion].join("|");
}

function ytRenderResults(force) {
  const box = document.getElementById("ytListContainer");
  if (!box) return;
  const sig = ytRenderSignature();
  if (!force && sig === ytLastRenderSig && box.childNodes.length > 0) return;
  ytLastRenderSig = sig;
  box.innerHTML = "";

  const bar = document.getElementById("ytBrowseBar");
  const barTitle = document.getElementById("ytBrowseTitle");
  if (bar) bar.hidden = !(ytView === "browse" || ytView === "favorites" || ytView === "downloads");
  if (barTitle) {
    if (ytView === "browse" && ytBrowsePage) {
      barTitle.textContent = [ytBrowsePage.title, ytBrowsePage.subtitle].filter(Boolean).join(" • ");
    } else {
      barTitle.textContent = ytView === "favorites" ? t("yt_fav_title")
        : (ytView === "downloads" ? t("yt_downloads_title") : "");
    }
  }
  ytRenderFilterBar();
  ytUpdateBrowseBarButtons();
  ytUpdateFavToolbar();
  ytUpdateCancelButton();

  if (ytView === "browse" && ytBrowsePage) {
    ytRenderBrowsePage(box, ytBrowsePage);
  } else if (ytView === "favorites") {
    ytRenderFavoritesPage(box);
  } else if (ytView === "downloads") {
    ytRenderDownloadsPage(box);
  } else if (ytSearchData) {
    ytRenderSearchPage(box, ytSearchData);
  }
}

function ytRenderFilterBar() {
  const bar = document.getElementById("ytFilterBar");
  if (!bar) return;
  if (ytView !== "search" || !ytSearchData) {
    bar.hidden = true;
    bar.innerHTML = "";
    return;
  }
  const d = ytSearchData;
  bar.hidden = false;
  bar.innerHTML = "";
  const total = d.songs.length + d.albums.length + d.playlists.length + d.artists.length;
  const items = [
    ["all", t("yt_filter_all"), total],
    ["songs", t("yt_section_songs"), d.songs.length],
    ["albums", t("yt_section_albums"), d.albums.length],
    ["playlists", t("yt_section_playlists"), d.playlists.length],
    ["artists", t("yt_section_artists"), d.artists.length]
  ];
  items.forEach(function (item) {
    const chip = document.createElement("button");
    chip.type = "button";
    const on = ytFilter === item[0];
    chip.className = "chip" + (on ? " active" : "");
    chip.setAttribute("aria-pressed", on ? "true" : "false");
    chip.textContent = item[1] + " " + item[2];
    chip.onclick = function () {
      ytFilter = item[0];
      ytRenderResults(true);
    };
    bar.appendChild(chip);
  });
}

function ytRenderSearchPage(box, data) {
  let rendered = 0;
  if ((ytFilter === "all" || ytFilter === "songs")
      && ytRenderSongSection(box, data.songs, t("yt_section_songs"))) rendered++;
  if ((ytFilter === "all" || ytFilter === "albums")
      && ytRenderCollectionSection(box, data.albums, t("yt_section_albums"))) rendered++;
  if ((ytFilter === "all" || ytFilter === "playlists")
      && ytRenderCollectionSection(box, data.playlists, t("yt_section_playlists"))) rendered++;
  if ((ytFilter === "all" || ytFilter === "artists")
      && ytRenderCollectionSection(box, data.artists, t("yt_section_artists"))) rendered++;
  if (!rendered && ytFilter !== "all") {
    const p = document.createElement("p");
    p.className = "hint";
    p.textContent = t("yt_filter_empty");
    box.appendChild(p);
  }
}

function ytRenderBrowsePage(box, page) {
  let rendered = 0;
  if (ytRenderSongSection(box, page.songs, t("yt_section_songs"))) rendered++;
  if (ytRenderCollectionSection(box, page.albums, t("yt_section_albums"))) rendered++;
  if (ytRenderCollectionSection(box, page.playlists, t("yt_section_playlists"))) rendered++;
  if (ytRenderCollectionSection(box, page.artists, t("yt_section_artists"))) rendered++;
  if (!rendered) {
    const p = document.createElement("p");
    p.className = "hint";
    p.textContent = t("yt_browse_empty");
    box.appendChild(p);
  }
}

function ytRenderFavoritesPage(box) {
  let rendered = 0;
  if (ytRenderSongSection(box, ytSongs, t("yt_section_songs"))) rendered++;
  if (ytRenderCollectionSection(box, ytFavoriteCollections("album"), t("yt_section_albums"))) rendered++;
  if (ytRenderCollectionSection(box, ytFavoriteCollections("playlist"), t("yt_section_playlists"))) rendered++;
  if (ytRenderCollectionSection(box, ytFavoriteCollections("artist"), t("yt_section_artists"))) rendered++;
  if (!rendered) {
    const p = document.createElement("p");
    p.className = "hint";
    p.textContent = t("yt_fav_empty");
    box.appendChild(p);
  }
}

function ytRenderDownloadsPage(box) {
  if (ytRenderSongSection(box, ytSongs, t("yt_downloads_title"))) return;
  const p = document.createElement("p");
  p.className = "hint";
  p.textContent = t("yt_downloads_empty");
  box.appendChild(p);
}

function ytSectionHeader(box, label, count) {
  const h = document.createElement("div");
  h.className = "yt-section-title";
  h.textContent = label + (count != null ? " (" + count + ")" : "");
  box.appendChild(h);
}

function ytRenderSongSection(box, songs, label) {
  if (!songs || !songs.length) return false;
  ytSectionHeader(box, label, songs.length);
  songs.forEach(function (song) {
    box.appendChild(ytBuildSongRow(song));
  });
  return true;
}

function ytRenderCollectionSection(box, items, label) {
  if (!items || !items.length) return false;
  ytSectionHeader(box, label, items.length);
  items.forEach(function (item) {
    box.appendChild(ytBuildCollectionRow(item));
  });
  return true;
}

function ytThumbElement(src) {
  if (!ytShowThumbs) return null;
  if (src) {
    const img = document.createElement("img");
    img.className = "yt-thumb";
    img.alt = "";
    img.loading = "lazy";
    img.src = src;
    img.onerror = function () { img.style.visibility = "hidden"; };
    return img;
  }
  const ph = document.createElement("div");
  ph.className = "yt-thumb yt-thumb-placeholder";
  ph.textContent = "♪";
  return ph;
}

function ytBuildSongRow(song) {
  const row = document.createElement("div");
  row.className = "yt-row" + (song.videoId === ytCurrentVideoId ? " active" : "")
    + (ytIsDownloaded(song.videoId) ? " yt-downloaded" : "");
  row.onclick = function () { ytPlaySong(song); };
  const thumb = ytThumbElement(song.thumbnail);
  if (thumb) row.appendChild(thumb); else row.classList.add("yt-no-thumb");

  const main = document.createElement("div");
  main.className = "yt-main";
  const title = document.createElement("div");
  title.className = "yt-title";
  title.textContent = song.title || song.videoId;
  const sub = document.createElement("div");
  sub.className = "yt-sub";
  sub.textContent = [song.artist, song.album].filter(Boolean).join(" • ");
  main.appendChild(title);
  main.appendChild(sub);
  row.appendChild(main);

  const actions = document.createElement("div");
  actions.className = "yt-actions";
  const dur = document.createElement("span");
  dur.className = "yt-duration";
  dur.textContent = song.duration || "";
  actions.appendChild(dur);
  actions.appendChild(ytBuildFavButton("song", song));

  const dl = document.createElement("button");
  dl.type = "button";
  dl.className = "yt-dl-btn";
  dl.setAttribute("data-video-id", song.videoId);
  ytApplyDownloadButton(dl, song.videoId);
  dl.onclick = function (evt) {
    if (evt && evt.stopPropagation) evt.stopPropagation();
    ytDownloadSong(song);
  };
  actions.appendChild(dl);
  row.appendChild(actions);
  return row;
}

function ytBuildCollectionRow(item) {
  const row = document.createElement("div");
  row.className = "yt-row yt-collection";
  row.onclick = function () { ytOpenCollection(item); };
  const thumb = ytThumbElement(item.thumbnail);
  if (thumb) row.appendChild(thumb); else row.classList.add("yt-no-thumb");

  const main = document.createElement("div");
  main.className = "yt-main";
  const title = document.createElement("div");
  title.className = "yt-title";
  title.textContent = item.title || item.browseId;
  const sub = document.createElement("div");
  sub.className = "yt-sub";
  sub.textContent = item.subtitle || "";
  main.appendChild(title);
  if (sub.textContent) main.appendChild(sub);
  row.appendChild(main);

  const actions = document.createElement("div");
  actions.className = "yt-actions";
  const kind = document.createElement("span");
  kind.className = "yt-kind";
  kind.textContent = ytKindLabel(item.kind);
  actions.appendChild(kind);
  if (ytFavType(item.kind)) actions.appendChild(ytBuildFavButton(item.kind, item));
  if (item.kind === "album" || item.kind === "playlist") {
    const dl = document.createElement("button");
    dl.type = "button";
    dl.className = "yt-dl-btn";
    dl.textContent = "⬇";
    dl.title = t("yt_download_all_title");
    dl.onclick = function (evt) {
      if (evt && evt.stopPropagation) evt.stopPropagation();
      ytDownloadCollection(item, dl);
    };
    actions.appendChild(dl);
  }
  row.appendChild(actions);
  return row;
}

function ytKindLabel(kind) {
  if (kind === "album") return t("yt_kind_album");
  if (kind === "playlist") return t("yt_kind_playlist");
  if (kind === "artist") return t("yt_kind_artist");
  return "";
}

/** 舊名保留：status poll 與其他模組都是叫 ytRenderList()。 */
function ytRenderList() {
  ytRenderResults(false);
}

// ---------------- 播放 ----------------

function ytPlaySong(song) {
  if (!song || !song.videoId) return;
  const title = song.title || song.videoId;
  ytLastSong = song;
  ytCurrentVideoId = song.videoId;
  ytPlayPendingId = song.videoId;
  sharedActiveSource = "youtube";
  if (typeof radioCurrentName !== "undefined") radioCurrentName = null;
  if (typeof radioCurrentId !== "undefined") radioCurrentId = null;
  musicCurrentName = title;
  musicLastPlayedName = title;
  musicPlayAllMode = false;
  musicRandomMode = false;
  ytRenderResults(true);
  ytLyricsRefresh();
  if (typeof radioRenderList === "function") radioRenderList();
  if (typeof updateSharedNowPlaying === "function") updateSharedNowPlaying(title, false);

  const statusEl = document.getElementById("ytSearchStatus");
  setStatusMessage(statusEl, t("yt_loading") + " " + title, "info");
  const playParams = { videoId: song.videoId, title: title };
  // 歌長（秒）：已下載歌曲不經 resolve，用這個校正 FFmpeg player 偏短的 getDuration()。
  if (song.durationSeconds > 0) playParams.durationSeconds = String(song.durationSeconds);
  Alpha2Api.audioYoutubePlay(playParams).then(function (res) {
    if (ytPlayPendingId === song.videoId) ytPlayPendingId = null;
    // 被更新的 play／stop 取代：不是錯誤。千祈不要 ytClearActive()，否則會洗走新歌的高亮。
    if (res && res.superseded) return;
    if (!res || !res.ok) {
      setStatusMessage(statusEl, t("yt_error") + ": " + ((res && res.error) || ""), "err");
      ytClearActive();
      return;
    }
    setStatusMessage(statusEl, t("yt_playing") + " " + (res.playing || title), "ok");
    musicRefreshStatus();
    musicStartStatusPolling();
  }).catch(function (e) {
    if (ytPlayPendingId === song.videoId) ytPlayPendingId = null;
    setStatusMessage(statusEl, t("yt_error") + ": " + e, "err");
    ytClearActive();
  });
}

/** 清走目前播放高亮，但保留 ytLastSong（播完可以再按 ▶ 重播）。 */
function ytClearActive() {
  ytCurrentVideoId = null;
  ytRenderResults(false);
  ytLyricsRefresh();
}

/** 換去本地／電台／總停時用：連 last song 都不留。 */
function ytForget() {
  ytTrackSeen = null;
  ytClearActive();
  ytLastSong = null;
}

function isYouTubeActive() {
  return sharedActiveSource === "youtube";
}

function ytCurrentIndex() {
  if (!ytCurrentVideoId) return -1;
  for (let i = 0; i < ytSongs.length; i++) {
    if (ytSongs[i].videoId === ytCurrentVideoId) return i;
  }
  return -1;
}

function ytPlayNext() {
  if (ytSongs.length === 0) return false;
  const idx = ytCurrentIndex();
  const next = (idx < 0 || idx >= ytSongs.length - 1) ? 0 : idx + 1;
  ytPlaySong(ytSongs[next]);
  return true;
}

/** 自然播完：接清單下一首（不 wrap）。回傳 true＝已經開了下一首。 */
function ytAutoAdvance() {
  if (ytSongs.length === 0) return false;
  const idx = ytCurrentIndex();
  if (idx < 0 || idx >= ytSongs.length - 1) return false;
  ytPlaySong(ytSongs[idx + 1]);
  return true;
}

/**
 * poll 見到「沒有 track」時叫：之前是 YouTube 正在播的話，分辨三種情況——
 *   被人停（stopSeq 變了）→ 什麼都不做；MediaPlayer 出錯（status.lastError）→ 顯示錯誤、不接歌（免得壞曲連環失敗）；
 *   自然播完 → 自動續播。回傳 true＝已經接了歌，poll loop 不必再 apply「沒有 track」。
 */
function ytOnTrackGone(res) {
  const seen = ytTrackSeen;
  ytTrackSeen = null;
  if (!seen) return false;
  if (ytPlayPendingId) return false; // 新歌還在載入，status 暫時沒有 track 是正常
  // 電台已經接手（YouTube 被電台停了，不是播完）：不要接歌。
  if (typeof radioCurrentName !== "undefined" && radioCurrentName) return false;
  if (sharedActiveSource !== "youtube") return false;
  if (res.stopSeq != null && seen.stopSeq != null && res.stopSeq !== seen.stopSeq) return false;
  if (res.lastError && res.lastErrorVideoId === seen.videoId) {
    const statusEl = document.getElementById("ytSearchStatus");
    setStatusMessage(statusEl, t("yt_error") + ": " + res.lastError, "err");
    return false;
  }
  if (!ytAutoNext) return false;
  return ytAutoAdvance();
}

function ytPlayPrev() {
  if (ytSongs.length === 0) return false;
  const idx = ytCurrentIndex();
  const prev = idx <= 0 ? ytSongs.length - 1 : idx - 1;
  ytPlaySong(ytSongs[prev]);
  return true;
}

function ytPlayRandom() {
  if (ytSongs.length === 0) return false;
  let idx = Math.floor(Math.random() * ytSongs.length);
  if (ytSongs.length > 1) {
    let guard = 0;
    while (ytSongs[idx].videoId === ytCurrentVideoId && guard++ < 10) {
      idx = Math.floor(Math.random() * ytSongs.length);
    }
  }
  ytPlaySong(ytSongs[idx]);
  return true;
}

// ---------------- 下載到本地音樂庫 ----------------

/** 這首歌現在的下載狀態：工作紀錄優先；沒有紀錄但本機已有檔案＝done（不受 10 分鐘保留期影響）。 */
function ytJobOf(videoId) {
  const job = ytDownloads[videoId];
  if (job && job.state !== "cancelled") return job;
  if (ytLibrary[videoId]) return { videoId: videoId, state: "done", alreadyExists: true };
  return null;
}
/** 本機已有這首歌（下載完成，或者音樂資料夾本身已有）。 */
function ytIsDownloaded(videoId) {
  const job = ytJobOf(videoId);
  return !!(job && job.state === "done");
}
function ytApplyDownloadButton(btn, videoId) {
  const job = ytJobOf(videoId);
  btn.classList.remove("downloading", "done", "error");
  btn.textContent = "⬇";
  btn.title = t("yt_download");
  if (!job) return;
  if (job.state === "done") {
    btn.classList.add("done");
    btn.textContent = t("yt_badge_downloaded");
    btn.title = job.alreadyExists ? t("yt_download_exists") : t("yt_download_done");
  } else if (job.state === "error") {
    btn.classList.add("error");
    btn.textContent = "⚠";
    btn.title = t("yt_download_failed") + (job.error ? ": " + job.error : "");
  } else {
    btn.classList.add("downloading");
    if (job.totalBytes > 0 && job.bytes > 0) {
      btn.textContent = Math.min(99, Math.round(job.bytes / job.totalBytes * 100)) + "%";
    } else {
      btn.textContent = "…";
    }
    btn.title = t("yt_downloading");
  }
}

/** 只更新下載按鈕，不重建成個清單（保住 scroll 位）。 */
function ytUpdateDownloadButtons() {
  const box = document.getElementById("ytListContainer");
  if (!box || !box.querySelectorAll) return;
  const buttons = box.querySelectorAll(".yt-dl-btn");
  for (let i = 0; i < buttons.length; i++) {
    const btn = buttons[i];
    const videoId = btn.getAttribute("data-video-id");
    if (!videoId) continue;
    ytApplyDownloadButton(btn, videoId);
    let row = btn;
    while (row && !(row.classList && row.classList.contains("yt-row"))) row = row.parentNode;
    if (row) row.classList.toggle("yt-downloaded", ytIsDownloaded(videoId));
  }
  ytUpdateBrowseBarButtons();
}

/** 提交一首落後端下載隊列。resolve {ok, skipped?, error?}：skipped＝已在隊列／已下載。 */
function ytQueueDownload(song) {
  if (!song || !song.videoId) return Promise.resolve({ ok: false, skipped: true });
  const existing = ytJobOf(song.videoId);
  if (existing && (existing.state === "queued" || existing.state === "downloading" || existing.state === "done")) {
    return Promise.resolve({ ok: true, skipped: true });
  }
  return Alpha2Api.audioYoutubeDownload({
    videoId: song.videoId,
    title: song.title || "",
    artist: song.artist || ""
  }).then(function (res) {
    if (!res || !res.ok) return { ok: false, error: (res && res.error) || "" };
    ytDownloads[song.videoId] = {
      jobId: res.jobId,
      videoId: song.videoId,
      title: song.title || "",
      state: res.state || "queued",
      bytes: 0,
      totalBytes: -1,
      filename: res.filename || null,
      error: null,
      alreadyExists: !!res.alreadyExists
    };
    ytUpdateCancelButton();
    return { ok: true };
  }).catch(function (e) {
    return { ok: false, error: String(e) };
  });
}

function ytDownloadSong(song) {
  if (!song || !song.videoId) return;
  const existing = ytJobOf(song.videoId);
  if (existing && (existing.state === "queued" || existing.state === "downloading" || existing.state === "done")) return;
  const statusEl = document.getElementById("ytSearchStatus");
  setStatusMessage(statusEl, t("yt_download_started") + " " + (song.title || song.videoId), "info");
  ytQueueDownload(song).then(function (r) {
    if (!r.ok) {
      setStatusMessage(statusEl, t("yt_download_failed") + ": " + (r.error || ""), "err");
      return;
    }
    ytRenderResults(true);
    ytStartDownloadPolling();
  });
}

/** 整張專輯／播放清單：逐首排入後端單線程下載隊列（已有／已排隊的會略過）。 */
function ytDownloadAll(songs, label) {
  const statusEl = document.getElementById("ytSearchStatus");
  const list = (songs || []).filter(function (s) { return s && s.videoId; });
  if (!list.length) {
    setStatusMessage(statusEl, t("yt_download_all_empty"), "warn");
    return Promise.resolve();
  }
  setStatusMessage(statusEl, t("yt_download_all_started")
    .replace("{n}", String(list.length)).replace("{title}", label || ""), "info");
  let queued = 0, skipped = 0, failed = 0, lastError = "";
  let chain = Promise.resolve();
  list.forEach(function (song) {
    chain = chain.then(function () {
      return ytQueueDownload(song).then(function (r) {
        if (r.skipped) skipped++;
        else if (r.ok) {
          queued++;
          if (queued === 1) { ytRenderResults(true); ytStartDownloadPolling(); }
        } else { failed++; lastError = r.error || lastError; }
      });
    });
  });
  return chain.then(function () {
    ytRenderResults(true);
    ytStartDownloadPolling();
    ytUpdateBrowseBarButtons();
    if (statusEl) {
      const text = t("yt_download_all_summary")
        .replace("{queued}", String(queued)).replace("{skipped}", String(skipped))
        .replace("{failed}", String(failed)) + (failed && lastError ? "（" + lastError + "）" : "");
      setStatusMessage(statusEl, text, failed ? "warn" : "ok");
    }
  });
}

/** browse 頁頂部「下載全部」。 */
function ytDownloadBrowsePage() {
  if (ytView !== "browse" || !ytBrowsePage) return;
  ytDownloadAll(ytBrowsePage.songs, ytBrowsePage.title);
}

/** 搜尋結果／最愛裡面的專輯、清單行上的 ⬇：未開頁就先 browse 取歌單再下載。 */
function ytDownloadCollection(item, btn) {
  if (!item || !item.browseId) return;
  if (ytView === "browse" && ytBrowsePage && ytBrowsePage.browseId === item.browseId) {
    ytDownloadAll(ytBrowsePage.songs, ytBrowsePage.title || item.title);
    return;
  }
  const statusEl = document.getElementById("ytSearchStatus");
  setStatusMessage(statusEl, t("yt_browse_loading") + " " + (item.title || ""), "info");
  if (btn) { btn.disabled = true; btn.textContent = "…"; }
  const restore = function () { if (btn) { btn.disabled = false; btn.textContent = "⬇"; } };
  Alpha2Api.audioYoutubeBrowse({ browseId: item.browseId }).then(function (res) {
    restore();
    if (!res || !res.ok) {
      setStatusMessage(statusEl, t("yt_browse_error") + ": " + ((res && res.error) || ""), "err");
      return;
    }
    return ytDownloadAll(res.songs || [], res.title || item.title);
  }).catch(function (e) {
    restore();
    setStatusMessage(statusEl, t("yt_browse_error") + ": " + e, "err");
  });
}

/** browse 頁頂部按鈕：♡ 與「下載全部」（含進度）。 */
function ytUpdateBrowseBarButtons() {
  const favBtn = document.getElementById("ytBrowseFavBtn");
  const dlBtn = document.getElementById("ytBrowseDlAllBtn");
  const page = (ytView === "browse") ? ytBrowsePage : null;
  if (favBtn) {
    const type = page ? ytFavType(page.kind) : "";
    const ok = !!(type && page.browseId);
    favBtn.hidden = !ok;
    if (ok) {
      favBtn.setAttribute("data-fav-type", type);
      favBtn.setAttribute("data-fav-id", page.browseId);
      ytApplyFavButton(favBtn);
    }
  }
  if (dlBtn) {
    const ok = !!(page && (page.kind === "album" || page.kind === "playlist") && page.songs.length > 0);
    dlBtn.hidden = !ok;
    if (ok) {
      let done = 0, active = 0;
      page.songs.forEach(function (song) {
        const job = ytJobOf(song.videoId);
        if (!job) return;
        if (job.state === "done") done++;
        else if (job.state === "queued" || job.state === "downloading") active++;
      });
      const total = page.songs.length;
      dlBtn.classList.remove("downloading", "done");
      dlBtn.title = t("yt_download_all_title");
      if (done >= total) {
        dlBtn.classList.add("done");
        dlBtn.textContent = t("yt_download_all_done");
      } else if (active > 0) {
        dlBtn.classList.add("downloading");
        dlBtn.textContent = "⬇ " + done + "/" + total;
      } else {
        dlBtn.textContent = t("yt_download_all") + " (" + total + ")";
      }
      dlBtn.setAttribute("aria-label", dlBtn.textContent);
    }
  }
}

function ytStartDownloadPolling() {
  if (ytDownloadPollTimer) return;
  ytDownloadPollTimer = setTimeout(ytPollDownloads, 800);
}

/** 套用 download/status：更新工作表與 library；回傳是否還有進行中／排隊中的工作。 */
function ytApplyDownloadStatus(res) {
  const map = {};
  let active = 0;
  (res.jobs || []).forEach(function (job) {
    map[job.videoId] = job;
    if (job.state === "queued" || job.state === "downloading") active++;
  });
  ytDownloads = map;
  const lib = {};
  (res.library || []).forEach(function (id) { lib[id] = true; });
  const libChanged = Object.keys(lib).length !== Object.keys(ytLibrary).length;
  ytLibrary = lib;
  if (libChanged && ytView === "downloads") ytLoadLibraryItems();
  ytUpdateDownloadButtons();
  ytUpdateCancelButton();
  ytRenderResults(false);
  return active > 0;
}
function ytPollDownloads() {
  ytDownloadPollTimer = null;
  Alpha2Api.audioYoutubeDownloadStatus().then(function (res) {
    if (!res || !res.ok) return;
    if (ytApplyDownloadStatus(res)) {
      ytDownloadPollTimer = setTimeout(ytPollDownloads, 1000);
    } else {
      musicRefreshList();
    }
  }).catch(function () {
    // 一次失敗就停；再按下載會重新開始輪詢。
  });
}

/** 入 music tab 時同步一次：恢復未完成／已完成的下載狀態。 */
function ytRefreshDownloadStatus() {
  return Alpha2Api.audioYoutubeDownloadStatus().then(function (res) {
    if (!res || !res.ok) return;
    if (ytApplyDownloadStatus(res)) ytStartDownloadPolling();
  }).catch(function () {});
}

/** 取消全部排隊中／下載中的下載。 */
function ytCancelDownloads() {
  const statusEl = document.getElementById("ytSearchStatus");
  Alpha2Api.audioYoutubeDownloadCancel({ all: "true" }).then(function (res) {
    if (statusEl) {
      if (res && res.ok) {
        setStatusMessage(statusEl, t("yt_download_cancelled").replace("{n}", String(res.cancelled || 0)), "ok");
      } else {
        setStatusMessage(statusEl, t("yt_download_failed") + ": " + ((res && res.error) || ""), "err");
      }
    }
    return ytRefreshDownloadStatus();
  }).catch(function (e) {
    setStatusMessage(statusEl, t("yt_download_failed") + ": " + e, "err");
  });
}

/** 取消按鈕：有排隊中／下載中工作先顯示；數量由本地工作表即時計（不必等下一次 poll）。 */
function ytUpdateCancelButton() {
  const btn = document.getElementById("ytCancelDlBtn");
  if (!btn) return;
  let active = 0;
  Object.keys(ytDownloads).forEach(function (k) {
    const st = ytDownloads[k].state;
    if (st === "queued" || st === "downloading") active++;
  });
  btn.hidden = active <= 0;
  btn.textContent = t("yt_download_cancel") + " (" + active + ")";
}

/** 語言一轉（中／英）：重寫所有由 JS 產生的文字。
 *  data-i18n 的靜態按鈕由 applyUiLanguage() 負責；這裡補回帶數量／狀態的
 *  工具列、browse 列與歌詞面板，不必等下一次 status poll。 */
function ytApplyUiLanguage() {
  ytUpdateFavToolbar();
  ytUpdateBrowseBarButtons();
  ytUpdateCancelButton();
  if (ytShowLyrics && ytCurrentVideoId) {
    ytLyricsFor = null; // 強制重畫（有 cache 就立即，不會重新上網）
    ytLyricsRefresh();
  }
}

// ---------------- 縮圖／歌詞開關（記在瀏覽器 localStorage） ----------------

function ytLoadPrefs() {
  try {
    ytShowThumbs = localStorage.getItem("ytShowThumbs") !== "0";
    ytShowLyrics = localStorage.getItem("ytShowLyrics") === "1";
    ytAutoNext = localStorage.getItem("ytAutoNext") !== "0";
  } catch (e) {}
  ytSyncToolButtons();
  ytLyricsRefresh();
}

/** 縮圖／歌詞／自動續播是平常方型按鈕：藍＝開，灰（secondary）＝關。
 *  與「我的最愛」一樣用亮起狀態，不用 checkbox／tick。 */
function ytSyncToolButtons() {
  const toggles = [["ytThumbToggle", ytShowThumbs], ["ytLyricsToggle", ytShowLyrics], ["ytAutoNextToggle", ytAutoNext]];
  for (let i = 0; i < toggles.length; i++) {
    ytSetToolButtonState(document.getElementById(toggles[i][0]), toggles[i][1]);
  }
}

/** 共用 toggle-btn：狀態只靠 aria-pressed（CSS 控制淡底／白底外觀）。 */
function ytSetToolButtonState(el, on) {
  if (!el) return;
  el.classList.toggle("active", !!on);
  el.setAttribute("aria-pressed", on ? "true" : "false");
}

function ytSetShowThumbs(on) {
  ytShowThumbs = !!on;
  try { localStorage.setItem("ytShowThumbs", ytShowThumbs ? "1" : "0"); } catch (e) {}
  ytSyncToolButtons();
  ytRenderResults(true);
}

function ytSetAutoNext(on) {
  ytAutoNext = !!on;
  try { localStorage.setItem("ytAutoNext", ytAutoNext ? "1" : "0"); } catch (e) {}
  ytSyncToolButtons();
}

function ytSetShowLyrics(on) {
  ytShowLyrics = !!on;
  try { localStorage.setItem("ytShowLyrics", ytShowLyrics ? "1" : "0"); } catch (e) {}
  ytSyncToolButtons();
  ytLyricsFor = null; // 強制重新載入（上次失敗都可以靠開關重試）
  ytLyricsRefresh();
}

// ---------------- 我的最愛（後端 SharedPreferences，上限 200） ----------------

function ytFavType(kind) {
  return (kind === "song" || kind === "album" || kind === "playlist" || kind === "artist") ? kind : "";
}

function ytFavKey(type, id) { return type + ":" + id; }

function ytIsFav(type, id) { return !!ytFavKeys[ytFavKey(type, id)]; }

function ytSetFavorites(list) {
  ytFavorites = Array.isArray(list) ? list : [];
  ytFavKeys = {};
  ytFavorites.forEach(function (f) { ytFavKeys[ytFavKey(f.type, f.id)] = true; });
  ytFavVersion++;
  if (ytView === "favorites") ytSongs = ytFavoriteSongs();
  ytUpdateFavButtons();
  ytUpdateFavToolbar();
}

function ytLoadFavorites() {
  return ytQuietApi("audio/youtube/favorites").then(function (res) {
    if (!res || !res.ok) return;
    ytSetFavorites(res.favorites);
    if (ytView === "favorites") ytRenderResults(true);
  });
}

function ytFavoriteSongs() {
  return ytFavorites.filter(function (f) { return f.type === "song" && f.videoId; }).map(function (f) {
    return {
      videoId: f.videoId, title: f.title || f.videoId, artist: f.artist || "", album: f.album || "",
      duration: f.duration || "", durationSeconds: f.durationSeconds || 0, thumbnail: f.thumbnail || ""
    };
  });
}

function ytFavoriteCollections(kind) {
  return ytFavorites.filter(function (f) { return f.type === kind && f.browseId; }).map(function (f) {
    return { browseId: f.browseId, title: f.title || f.browseId, subtitle: f.subtitle || "",
             thumbnail: f.thumbnail || "", kind: kind };
  });
}

function ytApplyFavButton(btn) {
  const on = ytIsFav(btn.getAttribute("data-fav-type"), btn.getAttribute("data-fav-id"));
  btn.classList.toggle("on", on);
  btn.textContent = on ? "♥" : "♡";
  btn.title = on ? t("yt_fav_remove") : t("yt_fav_add");
}

function ytBuildFavButton(type, item) {
  const id = type === "song" ? item.videoId : item.browseId;
  const btn = document.createElement("button");
  btn.type = "button";
  btn.className = "yt-fav-btn";
  btn.setAttribute("data-fav-type", type);
  btn.setAttribute("data-fav-id", id || "");
  ytApplyFavButton(btn);
  btn.onclick = function (evt) {
    if (evt && evt.stopPropagation) evt.stopPropagation();
    ytToggleFavorite(type, item);
  };
  return btn;
}

/** 只更新 ♡／♥ 外觀，不重建清單（保住 scroll 位）。 */
function ytUpdateFavButtons() {
  const buttons = document.querySelectorAll(".yt-fav-btn");
  for (let i = 0; i < buttons.length; i++) {
    if (buttons[i].getAttribute("data-fav-id")) ytApplyFavButton(buttons[i]);
  }
}

function ytUpdateFavToolbar() {
  const btn = document.getElementById("ytFavViewBtn");
  if (btn) {
    btn.textContent = t("yt_fav_btn") + (ytFavorites.length ? " " + ytFavorites.length : "");
    ytSetToolButtonState(btn, ytView === "favorites");
  }
  const dlBtn = document.getElementById("ytDownloadsViewBtn");
  if (dlBtn) {
    const n = Object.keys(ytLibrary).length;
    dlBtn.textContent = t("yt_downloads_btn") + (n ? " " + n : "");
    ytSetToolButtonState(dlBtn, ytView === "downloads");
  }
}

// ---------------- 已下載清單（本機音樂資料夾裡面有 [videoId] 標記的檔案） ----------------

/** download/status?items=1 → 清單；按歌即用本機檔案播放（不上網）。 */
function ytLoadLibraryItems() {
  return Alpha2Api.audioYoutubeDownloadStatus({ items: "1" }).then(function (res) {
    if (!res || !res.ok) return;
    ytLibraryItems = Array.isArray(res.libraryItems) ? res.libraryItems : [];
    const lib = {};
    (res.library || []).forEach(function (id) { lib[id] = true; });
    ytLibrary = lib;
    if (ytView === "downloads") {
      ytSongs = ytLibrarySongs();
      ytDataVersion++;
      ytRenderResults(true);
    } else {
      ytUpdateFavToolbar();
    }
  }).catch(function () {});
}

function ytLibrarySongs() {
  return ytLibraryItems.filter(function (it) { return it && it.videoId; }).map(function (it) {
    return {
      videoId: it.videoId, title: it.title || it.videoId, artist: it.artist || "", album: "",
      duration: "", durationSeconds: 0, thumbnail: "" // 無縮圖：離線都顯示得到（♪ 佔位）
    };
  });
}

function ytToggleDownloadsView() {
  if (ytView === "downloads") { ytBack(); return; }
  ytBrowseSeq++;
  ytBrowseStack = [];
  ytBrowsePage = null;
  ytView = "downloads";
  ytSongs = ytLibrarySongs();
  ytDataVersion++;
  const statusEl = document.getElementById("ytSearchStatus");
  setStatusMessage(statusEl, "", "");
  ytRenderResults(true);
  ytLoadLibraryItems(); // 順手取最新清單
}

function ytToggleFavorite(type, item) {
  const id = type === "song" ? item.videoId : item.browseId;
  if (!id || !ytFavType(type)) return;
  // 明確指定目標狀態（favorite=true|false）：重試、雙擊、另一部裝置同時按都不會反轉。
  const params = { type: type, id: id, favorite: ytIsFav(type, id) ? "false" : "true" };
  ["title", "artist", "album", "subtitle", "thumbnail", "duration"].forEach(function (k) {
    if (item[k]) params[k] = String(item[k]);
  });
  if (item.durationSeconds > 0) params.durationSeconds = String(item.durationSeconds);
  Alpha2Api.audioYoutubeFavoritesToggle(params).then(function (res) {
    if (!res || !res.ok) {
      setStatusMessage("ytSearchStatus", t("yt_fav_error") + ": " + ((res && res.error) || ""), "err");
      return;
    }
    ytSetFavorites(res.favorites);
    if (ytView === "favorites") ytRenderResults(true); // 最愛頁：移走那行要立即消失
  }).catch(function (e) {
    setStatusMessage("ytSearchStatus", t("yt_fav_error") + ": " + e, "err");
  });
}

function ytToggleBrowseFavorite() {
  if (ytView !== "browse" || !ytBrowsePage) return;
  const type = ytFavType(ytBrowsePage.kind);
  if (!type) return;
  ytToggleFavorite(type, ytBrowsePage);
}

function ytToggleFavoritesView() {
  if (ytView === "favorites") { ytBack(); return; }
  ytBrowseSeq++;
  ytBrowseStack = [];
  ytBrowsePage = null;
  ytView = "favorites";
  ytSongs = ytFavoriteSongs();
  ytDataVersion++;
  const statusEl = document.getElementById("ytSearchStatus");
  setStatusMessage(statusEl, "", "");
  ytRenderResults(true);
  ytLoadFavorites(); // 順手與後端同步（可能在另一部裝置改過）
}

// ---------------- 歌詞（audio/youtube/lyrics → lrclib.net；有同步歌詞就跟住播放位置高亮） ----------------

/** 解析 LRC："[mm:ss.xx]text"，一行可有多個時間戳；[ar:..] 之類 metadata 自動略過。 */
function ytParseLrc(lrc) {
  const out = [];
  String(lrc || "").split(/\r?\n/).forEach(function (line) {
    const re = /\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]/g;
    const times = [];
    let m, last = 0;
    while ((m = re.exec(line)) !== null) {
      const frac = m[3] ? parseInt((m[3] + "00").slice(0, 3), 10) : 0;
      times.push(parseInt(m[1], 10) * 60000 + parseInt(m[2], 10) * 1000 + frac);
      last = re.lastIndex;
    }
    if (!times.length) return;
    const text = line.slice(last).trim();
    times.forEach(function (ms) { out.push({ t: ms, text: text }); });
  });
  out.sort(function (a, b) { return a.t - b.t; });
  return out;
}

/** 按目前狀態顯示／隱藏歌詞面板；同一首歌不重複載入。titleHint＝status 給的歌名（後備）。 */
function ytLyricsRefresh(titleHint) {
  const box = document.getElementById("ytLyricsBox");
  if (!box) return;
  if (!ytShowLyrics || !ytCurrentVideoId || !isYouTubeActive()) {
    box.hidden = true;
    ytLyricsFor = null;
    ytLyricsLines = null;
    ytLyricsActive = -1;
    ytLyricsSeq++;
    return;
  }
  box.hidden = false;
  if (ytLyricsFor === ytCurrentVideoId) return;
  const videoId = ytCurrentVideoId;
  ytLyricsFor = videoId;
  ytLyricsLines = null;
  ytLyricsActive = -1;
  const song = (ytLastSong && ytLastSong.videoId === videoId)
    ? ytLastSong
    : { videoId: videoId, title: titleHint || musicCurrentName || "" };
  ytLyricsRender(song, null);
  const seq = ++ytLyricsSeq;
  const cached = ytLyricsCache[videoId];
  const params = { videoId: videoId };
  if (song.title) params.title = song.title;
  if (song.artist) params.artist = song.artist;
  if (song.album) params.album = song.album;
  if (song.durationSeconds > 0) params.duration = String(song.durationSeconds);
  (cached ? Promise.resolve(cached) : ytQuietApi("audio/youtube/lyrics", params)).then(function (res) {
    if (seq !== ytLyricsSeq) return; // 已換歌／已關開關
    if (res && res.ok) {
      if (Object.keys(ytLyricsCache).length >= 30) ytLyricsCache = {};
      ytLyricsCache[videoId] = res;
    }
    ytLyricsRender(song, res || { ok: false, error: "" });
  });
}

/** res＝null 代表載入中。 */
function ytLyricsRender(song, res) {
  const box = document.getElementById("ytLyricsBox");
  if (!box) return;
  box.innerHTML = "";
  const head = document.createElement("div");
  head.className = "yt-lyrics-head";
  head.textContent = "🎤 " + [song.title, song.artist].filter(Boolean).join(" — ");
  const body = document.createElement("div");
  body.className = "yt-lyrics-body";
  body.id = "ytLyricsBody";
  box.appendChild(head);
  box.appendChild(body);

  const msg = function (text) {
    const p = document.createElement("div");
    p.className = "yt-lyrics-msg";
    p.textContent = text;
    body.appendChild(p);
  };
  if (!res) { msg(t("yt_lyrics_loading")); return; }
  if (!res.ok) {
    msg(res.error === "lyrics not found" ? t("yt_lyrics_none")
        : t("yt_lyrics_error") + (res.error ? ": " + res.error : ""));
    return;
  }
  if (res.instrumental && !res.plainLyrics && !res.syncedLyrics) { msg(t("yt_lyrics_instrumental")); return; }

  const lines = res.syncedLyrics ? ytParseLrc(res.syncedLyrics) : [];
  if (lines.length) {
    ytLyricsLines = lines;
    ytLyricsActive = -1;
    lines.forEach(function (ln) {
      const div = document.createElement("div");
      div.className = "yt-lyric-line";
      div.textContent = ln.text || "♪";
      body.appendChild(div);
    });
  } else {
    const pre = document.createElement("div");
    pre.className = "yt-lyrics-plain";
    pre.textContent = res.plainLyrics || "";
    body.appendChild(pre);
  }
  if (res.source) {
    const credit = document.createElement("div");
    credit.className = "yt-lyrics-credit";
    credit.textContent = res.source;
    box.appendChild(credit);
  }
  ytLyricsSync(ytLyricsLastPos);
}

/** 跟住播放位置高亮並捲到中間（二分搜尋；提前 250ms 抵消 poll 延遲）。 */
function ytLyricsSync(posMs) {
  const lines = ytLyricsLines;
  if (!lines || !lines.length) return;
  const target = (posMs || 0) + 250;
  let lo = 0, hi = lines.length - 1, idx = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (lines[mid].t <= target) { idx = mid; lo = mid + 1; } else { hi = mid - 1; }
  }
  if (idx === ytLyricsActive) return;
  const body = document.getElementById("ytLyricsBody");
  if (!body) return;
  const kids = body.children;
  if (ytLyricsActive >= 0 && kids[ytLyricsActive]) kids[ytLyricsActive].classList.remove("active");
  ytLyricsActive = idx;
  if (idx >= 0 && kids[idx]) {
    const el = kids[idx];
    el.classList.add("active");
    body.scrollTop = el.offsetTop - (body.clientHeight - el.offsetHeight) / 2;
  }
}

/** musicApplyStatus 在 source=youtube 時叫：處理外部換歌（語音／API）＋同步位置。 */
function ytLyricsOnStatus(res) {
  ytLyricsLastPos = res.positionMs || 0;
  if (!ytShowLyrics) return;
  // 按了播放但 play API 未回來：status 還是舊歌，不要搶走新歌的歌詞。
  if (ytPlayPendingId && res.videoId !== ytPlayPendingId) return;
  ytLyricsRefresh(res.name);
  ytLyricsSync(ytLyricsLastPos);
}

// ---------------- 曲目清單 ----------------

function musicRefreshList() {
  const container = document.getElementById("musicListContainer");
  if (!container) return Promise.resolve();
  // 「載入中」會清空內容，記住捲到邊，載完重畫後復原（改名／刪除後唔會彈返頂）。
  const scrollTop = container.scrollTop;
  const scrollLeft = container.scrollLeft;
  container.textContent = t("music_list_loading");
  return Alpha2Api.audioLocalMusicList().then(function (res) {
    if (!res.ok) return;
    // 清單直接來自 server 端 listLocalMusicFiles() 單一 LOCAL_MUSIC_DIR；這裡多一層去重 (跟檔名) 保險，不應該實際命中。
    const seen = new Set();
    musicTracks = (res.files || []).filter(function (f) {
      if (seen.has(f.name)) return false;
      seen.add(f.name);
      return true;
    });
    musicRenderList();
    container.scrollTop = scrollTop;
    container.scrollLeft = scrollLeft;
  });
}

function musicRenderList() {
  const container = document.getElementById("musicListContainer");
  if (!container) return;
  // 重畫時保住捲動位置：focus 輸入框／增刪項目都唔會令清單彈上彈落。
  const scrollTop = container.scrollTop;
  const scrollLeft = container.scrollLeft;
  container.innerHTML = "";
  if (musicTracks.length === 0) {
    const p = document.createElement("p");
    p.className = "hint";
    p.textContent = t("music_list_empty");
    container.appendChild(p);
    return;
  }
  let renameInput = null;
  musicTracks.forEach(function (track) {
    const row = document.createElement("div");
    row.className = "music-track-row" + (track.name === musicCurrentName ? " active" : "");

    if (track.name === musicDeletingName) {
      // 刪除確認模式：位置／闊度保持不變（唔再跨成行），只將右手邊兩個
      // icon 換成「刪除／取消」；確認問題放喺清單上方 status 行，唔會撐走
      // 取消鍵。永久刪除冇得復原，所以要再撳一次「刪除」。
      row.classList.add("deleting");
      row.style.cursor = "default";
      const nameSpan = document.createElement("span");
      nameSpan.className = "music-track-name";
      nameSpan.textContent = track.name;
      const meta = document.createElement("div");
      meta.className = "music-track-meta";
      const btns = document.createElement("span");
      btns.className = "music-track-actions";
      const delBtn = document.createElement("button");
      delBtn.type = "button";
      delBtn.className = "music-rename-btn danger-btn";
      delBtn.textContent = t("music_delete_btn");
      delBtn.onclick = function () { musicSubmitDelete(track.name); };
      const cancelBtn = document.createElement("button");
      cancelBtn.type = "button";
      cancelBtn.className = "music-rename-btn secondary";
      cancelBtn.textContent = t("music_rename_cancel");
      cancelBtn.onclick = function () { musicCancelDelete(); };
      btns.appendChild(delBtn);
      btns.appendChild(cancelBtn);
      meta.appendChild(btns);
      row.appendChild(nameSpan);
      row.appendChild(meta);
      container.appendChild(row);
      return;
    }

    if (track.name === musicRenamingName) {
      // 改名模式：輸入框原地取代歌名，儲存／取消喺同一格右邊；唔再橫跨
      // 成行，所以清單唔會跳位，取消鍵亦一定喺原本嗰格。副檔名提示放喺
      // 清單上方 status 行。
      row.classList.add("renaming");
      row.style.cursor = "default";
      const input = document.createElement("input");
      input.type = "text";
      input.className = "music-rename-input";
      input.value = musicRenameDraft;
      input.setAttribute("aria-label", t("music_rename_placeholder"));
      input.placeholder = t("music_rename_placeholder");
      input.oninput = function () { musicRenameDraft = input.value; };
      input.onkeydown = function (e) {
        if (e.key === "Enter") { e.preventDefault(); musicSubmitRename(track.name); }
        else if (e.key === "Escape") { e.preventDefault(); musicCancelRename(); }
      };
      renameInput = input;

      const meta = document.createElement("div");
      meta.className = "music-track-meta";
      const btns = document.createElement("span");
      btns.className = "music-track-actions";
      const okBtn = document.createElement("button");
      okBtn.type = "button";
      okBtn.className = "music-rename-btn";
      okBtn.textContent = t("music_rename_save");
      okBtn.onclick = function () { musicSubmitRename(track.name); };
      const cancelBtn = document.createElement("button");
      cancelBtn.type = "button";
      cancelBtn.className = "music-rename-btn secondary";
      cancelBtn.textContent = t("music_rename_cancel");
      cancelBtn.onclick = function () { musicCancelRename(); };
      btns.appendChild(okBtn);
      btns.appendChild(cancelBtn);
      meta.appendChild(btns);
      row.appendChild(input);
      row.appendChild(meta);
      container.appendChild(row);
      return;
    }

    const nameSpan = document.createElement("span");
    nameSpan.className = "music-track-name";
    nameSpan.textContent = track.name;

    const sizeSpan = document.createElement("span");
    sizeSpan.className = "music-track-size";
    sizeSpan.textContent = musicFormatSize(track.sizeBytes || 0);

    const meta = document.createElement("div");
    meta.className = "music-track-meta";
    const editBtn = document.createElement("button");
    editBtn.type = "button";
    editBtn.className = "music-rename-btn icon";
    editBtn.textContent = "✏️";
    editBtn.title = t("music_rename_title");
    editBtn.setAttribute("aria-label", t("music_rename_title"));
    // 唔好觸發整行嘅「播放」。
    editBtn.onclick = function (e) { e.stopPropagation(); musicStartRename(track.name); };
    const delIconBtn = document.createElement("button");
    delIconBtn.type = "button";
    delIconBtn.className = "music-rename-btn icon";
    delIconBtn.textContent = "🗑️";
    delIconBtn.title = t("music_delete_title");
    delIconBtn.setAttribute("aria-label", t("music_delete_title"));
    delIconBtn.onclick = function (e) { e.stopPropagation(); musicStartDelete(track.name); };
    const iconBox = document.createElement("span");
    iconBox.className = "music-track-actions";
    iconBox.appendChild(editBtn);
    iconBox.appendChild(delIconBtn);
    meta.appendChild(sizeSpan);
    meta.appendChild(iconBox);

    // 整行 click 就播 (user-select:none + cursor:pointer 在 style.css 度)。
    row.onclick = function () { musicPlay(track.name); };

    row.appendChild(nameSpan);
    row.appendChild(meta);
    container.appendChild(row);
  });
  if (renameInput) {
    // 重畫後輸入框已係新元素：補返焦點（游標放最後）。
    // preventScroll：唔好一 focus 就將清單捲去唔同位置（會「彈下彈下」）。
    try { renameInput.focus({ preventScroll: true }); } catch (e) { renameInput.focus(); }
    const len = renameInput.value.length;
    try { renameInput.setSelectionRange(len, len); } catch (e) { /* 舊瀏覽器 */ }
  }
  container.scrollTop = scrollTop;
  container.scrollLeft = scrollLeft;
}

// ---------------- 改名 ----------------
// 後端 audio/local_music/rename（AudioCenter.localMusicRename）：副檔名自動保留、下載檔尾嘅
// [videoId] 標記自動保留、唔覆蓋同名檔、正在播放嗰首唔准改。前端只負責輸入同顯示結果。

/** 檔名嘅副檔名（含「.」，無則空字串）。 */
function musicFileExt(name) {
  const i = name.lastIndexOf(".");
  return i >= 0 ? name.slice(i) : "";
}

/** 改名輸入框預設值：去走副檔名同尾巴 [videoId]（後端會補返，唔使用戶見到）。 */
function musicRenameBaseName(name) {
  let base = name.replace(/\.[A-Za-z0-9]+$/, "");
  base = base.replace(/\s*\[[A-Za-z0-9_-]{11}\]$/, "");
  return base;
}

function musicStartRename(name) {
  musicDeletingName = null;
  musicRenamingName = name;
  musicRenameDraft = musicRenameBaseName(name);
  musicSetListStatus(t("music_rename_ext_hint", { ext: musicFileExt(name) }));
  musicRenderList();
  // 預設全選方便直接打新名（musicRenderList 已 focus；select 一次）。
  const el = document.querySelector("#musicListContainer .music-rename-input");
  if (el) el.select();
}

function musicCancelRename() {
  musicRenamingName = null;
  musicRenameDraft = "";
  musicSetListStatus("");
  musicRenderList();
}

function musicSetListStatus(msg, kind) {
  const el = document.getElementById("musicListStatus");
  if (el) setStatusMessage(el, msg || "", kind || "info");
}

/** 後端 error 字串 → i18n；未知就原文顯示。 */
function musicRenameErrorText(err) {
  const map = {
    "file not found": "music_rename_err_notfound",
    "invalid file name": "music_rename_err_invalid",
    "cannot change file extension": "music_rename_err_ext",
    "a file with that name already exists": "music_rename_err_exists",
    "file is playing, stop it first": "music_rename_err_playing",
    "rename failed": "music_rename_err_failed"
  };
  return map[err] ? t(map[err]) : String(err || t("music_rename_err_failed"));
}

function musicSubmitRename(oldName) {
  const newName = (musicRenameDraft || "").trim();
  if (!newName) { musicSetListStatus(t("music_rename_err_invalid"), "err"); return; }
  musicSetListStatus(t("music_rename_working"), "info");
  Alpha2Api.audioLocalMusicRename({ name: oldName, new_name: newName }).then(function (res) {
    if (!res || !res.ok) {
      // 保持改名模式，俾用戶改咗再試。
      musicSetListStatus(musicRenameErrorText(res && res.error), "err");
      return;
    }
    const finalName = res.name || newName;
    // 清單／狀態入面記住嘅舊檔名要跟住轉，否則「上次播過」會指住唔存在嘅檔。
    if (musicCurrentName === oldName) musicCurrentName = finalName;
    if (musicLastPlayedName === oldName) musicLastPlayedName = finalName;
    musicRenamingName = null;
    musicRenameDraft = "";
    musicSetListStatus(res.unchanged ? t("music_rename_unchanged") : t("music_rename_done", { name: finalName }), "ok");
    return musicRefreshList();
  }).catch(function (err) {
    musicSetListStatus(t("err_prefix", { msg: err && err.message ? err.message : String(err) }), "err");
  });
}

// ---------------- 刪除 ----------------
// 後端 audio/local_music/delete（AudioCenter.localMusicDelete）：檔名完全相同先刪、只刪音樂資料夾內嘅音訊檔、
// 正在播放嗰首唔准刪。永久刪除冇得復原，所以前端要喺清單行內再確認一次。

function musicStartDelete(name) {
  musicRenamingName = null;
  musicRenameDraft = "";
  musicDeletingName = name;
  musicSetListStatus(t("music_delete_confirm", { name: name }), "warn");
  musicRenderList();
}

function musicCancelDelete() {
  musicDeletingName = null;
  musicSetListStatus("");
  musicRenderList();
}

function musicDeleteErrorText(err) {
  const map = {
    "file not found": "music_rename_err_notfound",
    "file is playing, stop it first": "music_delete_err_playing",
    "delete failed": "music_delete_err_failed"
  };
  return map[err] ? t(map[err]) : String(err || t("music_delete_err_failed"));
}

function musicSubmitDelete(name) {
  musicSetListStatus(t("music_delete_working"), "info");
  Alpha2Api.audioLocalMusicDelete({ name: name }).then(function (res) {
    if (!res || !res.ok) {
      // 失敗（例如正在播放）：收返確認，狀態行講原因。
      musicDeletingName = null;
      musicRenderList();
      musicSetListStatus(musicDeleteErrorText(res && res.error), "err");
      return;
    }
    // 記住嘅檔名指住已刪嘅檔就清走，免得「播放／上次播過」去播一個唔存在嘅檔。
    if (musicCurrentName === name) musicCurrentName = null;
    if (musicLastPlayedName === name) musicLastPlayedName = null;
    musicDeletingName = null;
    musicSetListStatus(t("music_delete_done", { name: name }), "ok");
    return musicRefreshList();
  }).catch(function (err) {
    musicDeletingName = null;
    musicRenderList();
    musicSetListStatus(t("err_prefix", { msg: err && err.message ? err.message : String(err) }), "err");
  });
}

// ---------------- 播放控制 ----------------

function musicPlay(name) {
  musicCurrentName = name;
  musicLastPlayedName = name;
  sharedActiveSource = "local";
  ytForget();
  if (typeof radioCurrentName !== "undefined") radioCurrentName = null;
  if (typeof radioCurrentId !== "undefined") radioCurrentId = null;
  musicRenderList();
  if (typeof radioRenderList === "function") radioRenderList();
  if (typeof updateSharedNowPlaying === "function") updateSharedNowPlaying(name, false);
  Alpha2Api.audioLocalMusicPlay( { name: name }).then(function (res) {
    if (!res.ok) return;
    musicRefreshStatus();
    musicStartStatusPolling();
  });
}

// ---------------- prev / next / random / play-all ----------------
// 全部 client 端排歌 — server audio/local_music/* 沒有 playlist 概念，僅「播這個檔」。這幾個 function 在 musicTracks 計下一首，再 call musicPlay()。

/** 目前正在播那首在 musicTracks 裡面的 index, 找不到 (清單變了/沒有播) 回 -1。 */
function musicCurrentIndex() {
  if (!musicCurrentName) return -1;
  for (let i = 0; i < musicTracks.length; i++) {
    if (musicTracks[i].name === musicCurrentName) return i;
  }
  return -1;
}

function isRadioActive() {
  if (sharedActiveSource === "radio") return true;
  if (sharedActiveSource === "local") return false;
  // 未有明確來源時，以當前是否有電台正在播作判斷
  return typeof radioCurrentName !== "undefined" && radioCurrentName && typeof radioStations !== "undefined" && radioStations.length > 0;
}
function musicPlayPrev() {
  if (isYouTubeActive() && ytPlayPrev()) return;
  if (isRadioActive() && typeof radioPlayPrev === "function") { radioPlayPrev(); return; }
  if (musicTracks.length === 0) return;
  const idx = musicCurrentIndex();
  const target = idx <= 0 ? musicTracks.length - 1 : idx - 1;
  musicPlay(musicTracks[target].name);
}
function musicPlayNext() {
  if (isYouTubeActive() && ytPlayNext()) return;
  if (isRadioActive() && typeof radioPlayNext === "function") { radioPlayNext(); return; }
  if (musicTracks.length === 0) return;
  const idx = musicCurrentIndex();
  const target = idx < 0 || idx >= musicTracks.length - 1 ? 0 : idx + 1;
  musicPlay(musicTracks[target].name);
}
function musicPlayRandom() {
  if (isYouTubeActive() && ytPlayRandom()) return;
  if (isRadioActive() && typeof radioPlayRandom === "function") { radioPlayRandom(); return; }
  if (musicTracks.length === 0) return;
  // 隨機連播 mode：播完自動再隨機（見 poll loop），與「▶ 全部」二選一
  musicRandomMode = true;
  musicPlayAllMode = false;
  musicModeStopSeq = null; // 入 mode：下次 poll 領養最新世代號做 baseline
  musicAdvanceRandom();
}

/** 「🔀 隨機」模式底下抽下一首 - 避開現在這首（得一首歌的時候無得避）。 */
function musicAdvanceRandom() {
  if (!musicRandomMode || musicTracks.length === 0) return;
  let idx = Math.floor(Math.random() * musicTracks.length);
  if (musicTracks.length > 1) {
    let guard = 0;
    while (musicTracks[idx].name === musicCurrentName && guard++ < 10) {
      idx = Math.floor(Math.random() * musicTracks.length);
    }
  }
  musicPlay(musicTracks[idx].name);
}
function musicPlayAll() {
  if (isRadioActive()) return; // 電台為直播，無「全部」概念
  if (isYouTubeActive() && ytSongs.length > 0) { ytPlaySong(ytSongs[0]); return; }
  if (musicTracks.length === 0) return;
  musicPlayAllMode = true;
  musicRandomMode = false;
  musicModeStopSeq = null; // 入 mode：下次 poll 領養最新世代號做 baseline
  const idx = musicCurrentIndex();
  if (idx < 0) {
    musicPlay(musicTracks[0].name);
  } else {
    musicStartStatusPolling();
  }
}

/** 「▶ 全部」模式底下找下一首 - 由現在那首開始向後找, 到了最尾繞回頭。 */
function musicAdvancePlayAll() {
  if (!musicPlayAllMode || musicTracks.length === 0) return;
  const idx = musicCurrentIndex();
  const next = idx < 0 ? 0 : (idx + 1) % musicTracks.length;
  musicPlay(musicTracks[next].name);
}

function musicTogglePlayPause() {
  if (isRadioActive()) {
    // 電台無暫停，▶/⏸ 切換視為 停止/重播當前電台
    const btn = document.getElementById("musicPlayPauseBtn");
    const isPlaying = btn && btn.textContent.trim() === "⏸";
    if (isPlaying && typeof radioStop === "function") { radioStop(); }
    else if (radioCurrentName) { radioPlay(radioCurrentName); }
    else if (typeof radioPlayRandom === "function") { radioPlayRandom(); }
    return;
  }
  // YouTube 播完（server 已 release player）但 last song 仍在：按 ▶ 重播
  if (isYouTubeActive() && !musicHasLoadedTrack && ytLastSong) {
    ytPlaySong(ytLastSong);
    return;
  }
  const btn = document.getElementById("musicPlayPauseBtn");
  const isPlaying = btn && btn.textContent.trim() === "⏸";
  if (isPlaying) {
    Alpha2Api.audioLocalMusicPause().then(musicRefreshStatus);
  } else if (musicCurrentName || musicLastPlayedName) {
    // 有 track load 了 (就算停了機都未 release, 例如正在暫停/播完) → resume;
    // 真正沒有 → fallback 由頭播上次那首。
    const hasLoadedTrack = musicHasLoadedTrack;
    const name = musicCurrentName || musicLastPlayedName;
    if (hasLoadedTrack) {
      Alpha2Api.audioLocalMusicResume().then(function (res) {
        if (res.ok && res.hasTrack !== false) {
          musicRefreshStatus();
          return;
        }
        // resume 失敗 (例如已經被 stop 清除) - YouTube 就重播 last song，本地就由頭播過
        if (isYouTubeActive() && ytLastSong) ytPlaySong(ytLastSong);
        else musicPlay(name);
      });
    } else {
      musicPlay(name);
    }
  } else if (musicTracks.length > 0) {
    musicPlay(musicTracks[0].name);
  }
}

/**
 * 音樂 tab「⏹ 全部停止」— 與語音 tab 總停鍵
 * (xiaozhiStopAll(), 見 app-xiaozhi.js) 看齊: action/stop + speech/stop +
 * audio/local_music/stop + audio/radio/stop 四樣一起停, 另加上自己個
 * 「▶ 全部」自動接歌模式。直接重用 xiaozhiStopAll() 不另寫一套, 保證兩邊
 * 行為永遠一致; 它裡面 Promise.all 已經包了單一 endpoint 失敗不影響其餘。
 */
function musicStopAll() {
  musicPlayAllMode = false;
  musicRandomMode = false;
  musicHasLoadedTrack = false;
  sharedActiveSource = null;
  ytForget();
  xiaozhiResetTtsQueue();
  Promise.all([
    Alpha2Api.actionStop(),
    Alpha2Api.speechStop(),
    Alpha2Api.audioLocalMusicStop(),
    Alpha2Api.audioRadioStop(),
    Alpha2Api.ledHeadSet({ preset: "stop" }), // 總停埋頭燈（嘴燈跟 TTS 停）。
    Alpha2Api.ledEyeSet({ preset: "stop" }), // 眼燈同上。
  ]).then(function () {
    musicStopStatusPolling();
    musicCurrentName = null;
    musicLastPlayedName = null;
    if (typeof radioCurrentName !== "undefined") radioCurrentName = null;
    if (typeof radioCurrentId !== "undefined") radioCurrentId = null;
    musicRenderList();
    if (typeof radioRenderList === "function") radioRenderList();
    musicApplyStatus({ ok: true, hasTrack: false, playing: false,
      positionMs: 0, durationMs: 0, name: null });
    if (typeof updateSharedNowPlaying === "function") updateSharedNowPlaying(t("music_now_playing_none"), false);
    musicStopSpectrumLoop();
  });
}

function musicOnSeekInput(value) {
  musicSeekDragging = true;
  document.getElementById("musicPositionLabel").textContent = musicFormatTime(Number(value));
}

function musicSeekTo(value) {
  Alpha2Api.audioLocalMusicSeek( { ms: String(Math.round(Number(value))) }).then(function () {
    musicSeekDragging = false;
    musicRefreshStatus();
  });
}

// 共用音量（系統 STREAM_MUSIC，同時影響本地與電台）— 前端共用滑桿。
// 拖曳的時候立即推（150ms 節流，不洗等放手）；放手那下 onchange 再送一次準數。
let musicVolLastPushAt = 0;
function onSharedVolumeInput(value) {
  const valEl = document.getElementById("sharedVolumeVal");
  if (valEl) valEl.textContent = value;
  // 反向同步 guard（見 app-servo.js onVolumeChangedEvent）：本地正在拖 400ms
  // 內不要給 WS echo 動回轉頭。markVolLocalInput 住在 app-servo.js，typeof
  // guard 防 load 序問題。
  if (typeof markVolLocalInput === "function") markVolLocalInput();
  const now = Date.now();
  if (now - musicVolLastPushAt < 150) return;
  musicVolLastPushAt = now;
  const v = Math.max(0, Math.min(15, parseInt(value, 10) || 0));
  Alpha2Api.audioVolumeSet( { level: String(v) }).then(function (res) {
    if (res.ok) {
      const statusSlider = document.getElementById("volumeSlider");
      const statusVal = document.getElementById("volumeVal");
      const rv = String(res.volume != null ? res.volume : v);
      if (statusSlider) statusSlider.value = rv;
      if (statusVal) statusVal.textContent = rv;
    }
  });
}
function setSharedVolume(value) {
  if (typeof markVolLocalInput === "function") markVolLocalInput(); // 反向同步 guard
  const v = Math.max(0, Math.min(15, parseInt(value, 10) || 0));
  Alpha2Api.audioVolumeSet( { level: String(v) }).then(function (res) {
    if (res.ok) {
      const valEl = document.getElementById("sharedVolumeVal");
      if (valEl) valEl.textContent = String(res.volume != null ? res.volume : v);
      const slider = document.getElementById("sharedVolumeSlider");
      if (slider) slider.value = String(res.volume != null ? res.volume : v);
      // 同步狀態頁的 slider
      const statusSlider = document.getElementById("volumeSlider");
      const statusVal = document.getElementById("volumeVal");
      if (statusSlider) statusSlider.value = String(res.volume != null ? res.volume : v);
      if (statusVal) statusVal.textContent = String(res.volume != null ? res.volume : v);
    }
  });
  // 同時將本地 per-track 音量設為 100%，避免兩級音量疊加導致偏小聲；
  // 得個真是有歌 load 中先打——無歌的時候打會吃 "no track loaded" 兼彈 error，
  // 而新起的 player 預設本來就是 100%，不打不會有分別。
  if (typeof musicHasLoadedTrack !== "undefined" && musicHasLoadedTrack) {
    Alpha2Api.audioLocalMusicVolume( { percent: "100" });
  }
}
function refreshSharedVolume() {
  Alpha2Api.audioVolumeGet().then(function (res) {
    if (!res.ok) return;
    const slider = document.getElementById("sharedVolumeSlider");
    const valEl = document.getElementById("sharedVolumeVal");
    if (slider) { slider.max = String(res.max || 15); slider.value = String(res.volume); }
    if (valEl) valEl.textContent = String(res.volume);
  });
}

// ---------------- status polling ----------------
//
// 用 setTimeout 鏈 (與 xiaozhiPollActivationStatus() 一致), 保證上一次
// request 拿到結果才排下一次, 網絡慢當時不會越疊越多。僅在實際有東西
// 正在播 (hasTrack=true) 先繼續 poll。
function musicStartStatusPolling() {
  musicStopStatusPolling();
  musicPollStatusLoop();
}

function musicStopStatusPolling() {
  if (musicStatusPollTimer) {
    clearTimeout(musicStatusPollTimer);
    musicStatusPollTimer = null;
  }
  musicStopSpectrumLoop();
}

function musicPollStatusLoop() {
  Alpha2Api.audioLocalMusicStatus().then(function (res) {
    if (!res.ok) return;
    if (!res.hasTrack && ytOnTrackGone(res)) return; // YouTube 播完：已接下一首（ytPlaySong 會重啟 polling）
    if (res.stopSeq != null && musicModeStopSeq == null) {
      musicModeStopSeq = res.stopSeq; // 初次見：領養做 baseline（不比對）
    }
    if (!res.hasTrack && (musicPlayAllMode || musicRandomMode)) {
      // 外面有人明確按停（pad 94 總停鍵／stop API／MCP stop／panel 總停）：
      // 世代號動了——關 mode，不接歌，跌落去 shared tail 收尾（停 spectrum、
      // 不再 poll）。自然播完世代號不動，才 advance。
      // （入 mode 到第一次 poll 之間撞正按停會漏一次，窗口得幾百 ms，接受。）
      if (res.stopSeq != null && musicModeStopSeq != null && res.stopSeq !== musicModeStopSeq) {
        musicPlayAllMode = false;
        musicRandomMode = false;
        musicCurrentName = null;
        musicLastPlayedName = null;
        musicRenderList();
        if (typeof updateSharedNowPlaying === "function") updateSharedNowPlaying(t("music_now_playing_none"), false);
      } else {
        if (musicRandomMode) musicAdvanceRandom();
        else musicAdvancePlayAll();
        return;
      }
    }
    musicApplyStatus(res);
    if (res.hasTrack) {
      musicStartSpectrumLoop();
      musicStatusPollTimer = setTimeout(musicPollStatusLoop, 1000);
    } else {
      musicPlayAllMode = false;
      musicRandomMode = false;
      // 共用頻譜：本地停了但電台還正在播，保留頻譜
      if (!radioCurrentName) {
        musicStopSpectrumLoop();
      }
    }
  });
}

function musicRefreshStatus() {
  return Alpha2Api.audioLocalMusicStatus().then(function (res) {
    if (!res.ok) return;
    musicApplyStatus(res);
    if (res.hasTrack) musicStartStatusPolling();
  });
}

function updateSharedNowPlaying(text, isRadio) {
  if (isRadio && (ytLastSong || ytCurrentVideoId)) ytForget();
  const shared = document.getElementById("sharedNowPlaying");
  const progressRow = document.getElementById("sharedProgressRow");
  if (shared) {
    shared.textContent = text || t("music_now_playing_none");
    shared.classList.toggle("radio-playing", !!isRadio);
  }
  if (progressRow) {
    // 電台為直播無進度，隱藏進度條；本地有進度則顯示
    progressRow.style.display = isRadio ? "none" : "flex";
  }
}

function musicApplyStatus(res) {
  const nowPlaying = document.getElementById("musicNowPlaying");
  const sharedNow = document.getElementById("sharedNowPlaying");
  const playPauseBtn = document.getElementById("musicPlayPauseBtn");
  const seekBar = document.getElementById("musicSeekBar");
  const posLabel = document.getElementById("musicPositionLabel");
  const durLabel = document.getElementById("musicDurationLabel");
  if (!nowPlaying || !playPauseBtn || !seekBar) return;

  if (!res.hasTrack) {
    musicHasLoadedTrack = false;
    nowPlaying.textContent = t("music_now_playing_none");
    if (sharedNow && !radioCurrentName) updateSharedNowPlaying(t("music_now_playing_none"), false);
    if (sharedActiveSource === "youtube") ytClearActive();
    playPauseBtn.textContent = "▶";
    seekBar.max = "0";
    seekBar.value = "0";
    posLabel.textContent = "0:00";
    durLabel.textContent = "0:00";
    return;
  }

  musicHasLoadedTrack = true;
  if (res.source === "youtube") {
    sharedActiveSource = "youtube";
    ytCurrentVideoId = res.videoId || ytCurrentVideoId;
    ytTrackSeen = { videoId: res.videoId || ytCurrentVideoId, stopSeq: res.stopSeq };
    ytRenderList();
    ytLyricsOnStatus(res);
  } else if (res.source === "local") {
    if (sharedActiveSource !== "radio") sharedActiveSource = "local";
    ytTrackSeen = null; // 本地歌接手：之後本地歌播完不可以觸發 YouTube 續播
    ytClearActive();
  }
  musicCurrentName = res.name;
  if (res.name) musicLastPlayedName = res.name;
  nowPlaying.textContent = res.name || "";
  if (sharedNow) updateSharedNowPlaying(res.name || "", false);
  playPauseBtn.textContent = res.playing ? "⏸" : "▶";
  playPauseBtn.title = res.playing ? t("music_pause_btn_title") : t("music_play_btn_title");

  if (res.durationMs > 0) {
    seekBar.max = String(res.durationMs);
    durLabel.textContent = musicFormatTime(res.durationMs);
  }
  if (!musicSeekDragging) {
    seekBar.value = String(res.positionMs);
    posLabel.textContent = musicFormatTime(res.positionMs);
  }
  musicRenderList();
}

// ---------------- 隨機填充動作開關 ----------------

let musicFillerEnabled = true; // 後端預設 true；最後一次確認的 server 狀態（失敗回滾用）
let musicFillerReqSeq = 0;    // 連續 toggle 時，慢的舊回包不可以蓋新狀態

function musicRefreshFillerToggle() {
  const seq = ++musicFillerReqSeq;
  Alpha2Api.audioLocalMusicFillerActionGet().then(function (res) {
    if (seq !== musicFillerReqSeq) return;
    if (!res || !res.ok) return;
    musicFillerEnabled = !!res.enabled;
    musicApplyFillerToggleUi(musicFillerEnabled);
  });
}

function musicSetFillerActionEnabled(enabled) {
  const on = !!enabled;
  const seq = ++musicFillerReqSeq;
  const prev = musicFillerEnabled;
  // 即時樂觀更新（checkbox 已由點擊切換；再套一次確保 UI 一致），不必等網絡來回。
  musicFillerEnabled = on;
  musicApplyFillerToggleUi(on);
  Alpha2Api.audioLocalMusicFillerActionSet({ enabled: on ? "true" : "false" }).then(function (res) {
    if (seq !== musicFillerReqSeq) return;
    if (!res || !res.ok) {
      musicFillerEnabled = prev;
      musicApplyFillerToggleUi(prev);
      return;
    }
    musicFillerEnabled = !!res.enabled;
    musicApplyFillerToggleUi(musicFillerEnabled);
  }).catch(function () {
    if (seq !== musicFillerReqSeq) return;
    musicFillerEnabled = prev;
    musicApplyFillerToggleUi(prev);
  });
}

function musicApplyFillerToggleUi(enabled) {
  const checkbox = document.getElementById("musicFillerToggle");
  if (checkbox) checkbox.checked = !!enabled;
}

// ---------------- disco LED toggle ----------------
// 與隨機動作一樣：後端 prefs 持久化，不開瀏覽器都記得；推燈本身後端跑。

let musicDiscoReqSeq = 0;

function musicRefreshDiscoToggle() {
  const seq = ++musicDiscoReqSeq;
  Alpha2Api.audioLocalMusicDiscoGet().then(function (res) {
    if (seq !== musicDiscoReqSeq) return;
    if (!res || !res.ok) return;
    musicDiscoEnabled = !!res.enabled;
    musicApplyDiscoToggleUi(musicDiscoEnabled);
  });
}

function musicSetDiscoEnabled(enabled) {
  const on = !!enabled;
  const seq = ++musicDiscoReqSeq;
  const prev = musicDiscoEnabled;
  // 同上：即時樂觀更新，唔等 server 回包。
  musicDiscoEnabled = on;
  musicApplyDiscoToggleUi(on);
  Alpha2Api.audioLocalMusicDiscoSet({ enabled: on ? "true" : "false" }).then(function (res) {
    if (seq !== musicDiscoReqSeq) return;
    if (!res || !res.ok) {
      musicDiscoEnabled = prev;
      musicApplyDiscoToggleUi(prev);
      return;
    }
    musicDiscoEnabled = !!res.enabled;
    musicApplyDiscoToggleUi(musicDiscoEnabled);
  }).catch(function () {
    if (seq !== musicDiscoReqSeq) return;
    musicDiscoEnabled = prev;
    musicApplyDiscoToggleUi(prev);
  });
}

function musicApplyDiscoToggleUi(enabled) {
  const checkbox = document.getElementById("musicDiscoToggle");
  if (checkbox) checkbox.checked = !!enabled;
}

// ---------------- equalizer ----------------
// 後端 prefs 持久化（不開瀏覽器都記得）；推桿行 dB（後端 mB÷100），
// preset 表在後端 MusicEq，band 數／頻率／範圍全部跟 eq/get 動態起。
let musicEqState = null; // 最後一次 eq/get|cfg 回包
let musicEqPushTimer = null;
let musicEqReqSeq = 0;    // 每次 preset/global/推桿遞增：慢的舊回包不可以蓋新狀態

const MUSIC_EQ_PRESETS = ["normal", "classical", "dance", "rock", "jazz", "pop", "bass", "treble", "custom"];
// 同後端 MusicEq.presetDb 一致：點 preset 即刻樂觀更新曲線，不必等網絡來回。
const MUSIC_EQ_PRESET_DB = {
  normal: [0, 0, 0, 0, 0],
  classical: [4, 3, -1, 3, 5],
  dance: [5, 3, 0, 1, 4],
  rock: [5, 3, -2, 3, 5],
  jazz: [3, 2, 1, 3, 4],
  pop: [-1, 2, 4, 2, -1],
  bass: [6, 5, 2, 0, 0],
  treble: [0, 0, 2, 5, 6],
};

/** preset 5-band dB 表 resample 到目前 band 數（線性插值，跟後端 MusicEq.resampleDb）。 */
function musicEqPresetDbForBands(preset, n) {
  const src = MUSIC_EQ_PRESET_DB[preset];
  if (!src || !(n > 0)) return null;
  if (n === 1) {
    let sum = 0;
    for (let i = 0; i < src.length; i++) sum += src[i];
    return [Math.round(sum / src.length)];
  }
  if (src.length === n) return src.slice();
  const out = [];
  for (let i = 0; i < n; i++) {
    const pos = i * (src.length - 1) / (n - 1);
    const lo = Math.floor(pos);
    const hi = Math.min(src.length - 1, lo + 1);
    const frac = pos - lo;
    out.push(Math.round(src[lo] * (1 - frac) + src[hi] * frac));
  }
  return out;
}

function musicEqPresetLabel(name) {
  const s = t("music_eq_preset_" + name);
  return (s && s.indexOf("music_eq_preset_") !== 0) ? s : name;
}

function musicRefreshEq() {
  const seq = ++musicEqReqSeq;
  Alpha2Api.audioLocalMusicEqGet().then(function (res) {
    if (seq !== musicEqReqSeq) return;
    if (!res || !res.ok) return;
    // 無開關：預設開。後端舊 pref 還是關（或第一版預設關留下）即推回開，
    // 之後播歌自動是標準 preset flat（除非用戶之前選過其他 preset，有就跟）。
    if (!res.enabled) {
      Alpha2Api.audioLocalMusicEqSet({ enabled: "true" }).then(function (res2) {
        if (seq !== musicEqReqSeq) return;
        if (!res2 || !res2.ok) return;
        musicEqState = res2;
        musicRenderEq();
      });
      return;
    }
    musicEqState = res;
    musicRenderEq();
  });
}

function musicSetEqPreset(preset) {
  const seq = ++musicEqReqSeq;
  const prev = musicEqState;
  // 即時樂觀更新：按鈕高亮＋曲線跟 preset 表即刻變，不等後端來回（慢網絡都不會「等成秒」）。
  if (prev && prev.supported) {
    musicEqState = Object.assign({}, prev, { preset: preset });
    const bands = prev.bands || [];
    const db = musicEqPresetDbForBands(preset, bands.length);
    if (db) {
      musicEqCurveDb = db;
      if (musicEqDragBand < 0) musicEqRequestDraw();
    }
    musicEqMarkPresetSelected(preset);
  }
  Alpha2Api.audioLocalMusicEqSet({ preset: preset }).then(function (res) {
    if (seq !== musicEqReqSeq) return;
    if (!res || !res.ok) {
      musicEqState = prev;
      if (musicEqState) musicRenderEq();
      return;
    }
    musicEqState = res;
    musicRenderEq();
  }).catch(function () {
    if (seq !== musicEqReqSeq) return;
    musicEqState = prev;
    if (musicEqState) musicRenderEq();
  });
}

function musicToggleEqGlobal(enabled) {
  const on = typeof enabled === "boolean" ? enabled : !(musicEqState && musicEqState.global);
  const seq = ++musicEqReqSeq;
  const prev = musicEqState;
  if (prev) {
    musicEqState = Object.assign({}, prev, { global: on });
    const gToggle = document.getElementById("musicEqGlobalToggle");
    if (gToggle) gToggle.checked = on;
    // 未收到 server 回包前不亂閃「唔支援全局 EQ」——等 response 的 globalActive 為準。
    const gInactive = document.getElementById("musicEqGlobalInactive");
    if (gInactive) gInactive.hidden = true;
  }
  Alpha2Api.audioLocalMusicEqSet({ global: on ? "true" : "false" }).then(function (res) {
    if (seq !== musicEqReqSeq) return;
    if (!res || !res.ok) {
      musicEqState = prev;
      if (musicEqState) musicRenderEq();
      return;
    }
    musicEqState = res;
    musicRenderEq();
  }).catch(function () {
    if (seq !== musicEqReqSeq) return;
    musicEqState = prev;
    if (musicEqState) musicRenderEq();
  });
}

function musicRenderEq() {
  const row = document.getElementById("musicEqRow");
  const bandsBox = document.getElementById("musicEqBands");
  const unsupported = document.getElementById("musicEqUnsupported");
  if (!row || !musicEqState) return;
  if (!musicEqState.supported) {
    // 後端 latch 證實過真是無 EQ：成列收起，不阻位。
    row.hidden = true;
    const gWrapOff = document.getElementById("musicEqGlobalWrap");
    if (gWrapOff) gWrapOff.hidden = true;
    if (bandsBox) bandsBox.classList.remove("on");
    return;
  }
  row.hidden = false;
  // 全局音質開關喺「隨機動作／節奏燈」同一行；EQ 支援先顯示。
  const gWrap = document.getElementById("musicEqGlobalWrap");
  const gToggle = document.getElementById("musicEqGlobalToggle");
  if (gWrap) gWrap.hidden = false;
  if (gToggle) gToggle.checked = !!musicEqState.global;
  const gInactive = document.getElementById("musicEqGlobalInactive");
  if (gInactive) gInactive.hidden = !(musicEqState.global && !musicEqState.globalActive);
  const presetBox = document.getElementById("musicEqPreset");
  if (presetBox) {
    // 只建一次按鈕，之後原地更新 active／label；避免每次切 preset／toggle 都清空
    // innerHTML 重建 DOM（會閃、會食走點擊，慢機好似成個畫面停一停）。
    let btns = presetBox.querySelectorAll(".segmented-btn[data-preset]");
    if (btns.length !== MUSIC_EQ_PRESETS.length) {
      presetBox.innerHTML = "";
      MUSIC_EQ_PRESETS.forEach(function (p) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "segmented-btn";
        btn.dataset.preset = p;
        btn.onclick = function () { musicSetEqPreset(p); };
        presetBox.appendChild(btn);
      });
      btns = presetBox.querySelectorAll(".segmented-btn[data-preset]");
    }
    for (let i = 0; i < MUSIC_EQ_PRESETS.length; i++) {
      const p = MUSIC_EQ_PRESETS[i];
      const btn = btns[i];
      if (!btn || btn.dataset.preset !== p) continue;
      const on = p === musicEqState.preset;
      btn.classList.toggle("active", on);
      btn.setAttribute("aria-pressed", on ? "true" : "false");
      btn.textContent = musicEqPresetLabel(p);
    }
  }
  if (unsupported) unsupported.hidden = musicEqState.bandsKnown;
  // Curve 直拖：band 數未知不起，preset 按鈕照用得。推桿列已拆（定案：只 curve）。
  if (!bandsBox) return;
  bandsBox.classList.remove("on");
  const bands = musicEqState.bands || [];
  if (bands.length === 0) return;
  bandsBox.classList.add("on");
  try {
    musicEqCurveMinDb = Math.round(bands[0].minMb / 100);
    musicEqCurveMaxDb = Math.round(bands[0].maxMb / 100);
    if (!(musicEqCurveMaxDb > musicEqCurveMinDb)) { musicEqCurveMinDb = -15; musicEqCurveMaxDb = 15; }
  } catch (e) { musicEqCurveMinDb = -15; musicEqCurveMaxDb = 15; }
  // 正在拖 curve 時，server 回包不要重設緊即時拖動嘅 curve（拖完放手後 push 會再同步）。
  if (musicEqDragBand < 0) {
    musicEqCurveDb = [];
    for (let i = 0; i < bands.length; i++) {
      let v = 0;
      try { v = Math.round(bands[i].levelMb / 100); } catch (e) {}
      musicEqCurveDb.push(v);
    }
  }
  musicEqHookCurvePointer();
  musicEqRequestDraw();
}

// Curve 直拖即時態（不經後端，拖那下就變；送後端行 debounce／放手即送）。
let musicEqCurveDb = [];
let musicEqCurveMinDb = -15;
let musicEqCurveMaxDb = 15;
let musicEqDragBand = -1;

// 二合一 x 軸：後端 bin 序（0-24），不是真 log 頻率。
// 為何：後端 24 bins 是 (b/24)^2 疏密分佈，真 log 位擺會低頻縮成碎條、高頻一塊塊
// （實測 7 條塞 8% 闊，看不到）。全幅統一用 bin 序：柱均闊，curve 點站回自己
// 頻率對應的 bin 位——與 x 位永遠對齊，不會再錯位。
// 頻率→bin 位（與後端 buildMusicSpectrumBinMap 同一條式：
// 真 log 均分 40Hz-16kHz，b = 24*log(f/40)/log(400)，夾實 0-24）。
function musicFreqBin(fHz) {
  const fr = Math.log(Math.max(40.0001, Math.min(15999.999, fHz)) / 40) / Math.log(400);
  return Math.max(0, Math.min(24, 24 * fr));
}

// 色跟 x 位（bin 序）：與 x 與色，柱與點永遠對得上。
function musicFreqHue(fHz) {
  return Math.round(120 * (1 - musicFreqBin(fHz) / 24));
}

function musicEqBandHex(bi, n) {
  const bands = (musicEqState && musicEqState.bands) || [];
  const f = (bands[bi] && bands[bi].freqHz > 0) ? bands[bi].freqHz : 20;
  return "hsl(" + musicFreqHue(f) + ",90%,40%)";
}

// Curve 座標（draw＋hit test 共用，不要各自計兩套）。
function musicEqCurveGeom(w, h) {
  const lo = musicEqCurveMinDb, hi = musicEqCurveMaxDb;
  return {
    // curve x 與柱共用 bin 序（不是 log 頻率）：X(f)＝個頻率對應哪個 bin 位。
    X: function (f) { return musicFreqBin(f) / 24 * w; },
    Y: function (db) { return h - 4 - (db - lo) / (hi - lo) * (h - 8); }
  };
}

function musicEqHookCurvePointer() {
  const cv = document.getElementById("musicEqSpectrum");
  if (!cv || cv.dataset.hooked) return;
  cv.dataset.hooked = "1";
  if (!musicEqResizeHooked) {
    musicEqResizeHooked = true;
    try {
      window.addEventListener("resize", function () {
        try { musicEqRequestDraw(); } catch (e) {}
      });
    } catch (e) {}
  }
  function posOf(evt) {
    const r = cv.getBoundingClientRect();
    return { x: evt.clientX - r.left, y: evt.clientY - r.top, w: r.width, h: r.height };
  }
  cv.addEventListener("pointerdown", function (evt) {
    try {
      const bands = (musicEqState && musicEqState.bands) || [];
      if (bands.length === 0 || musicEqCurveDb.length !== bands.length) return;
      const p = posOf(evt);
      if (!(p.w > 0 && p.h > 0)) return;
      const g = musicEqCurveGeom(p.w, p.h);
      let best = -1, bestD = 26 * 26;
      for (let i = 0; i < bands.length; i++) {
        const f = bands[i].freqHz > 0 ? bands[i].freqHz : 40;
        const dx = g.X(f) - p.x, dy = g.Y(musicEqCurveDb[i]) - p.y;
        const d = dx * dx + dy * dy;
        if (d < bestD) { bestD = d; best = i; }
      }
      if (best < 0) return;
      musicEqDragBand = best;
      try { cv.setPointerCapture(evt.pointerId); } catch (e) {}
      cv.style.cursor = "grabbing";
      musicEqDragTo(p);
      if (evt.preventDefault) evt.preventDefault();
    } catch (e) {}
  });
  cv.addEventListener("pointermove", function (evt) {
    if (musicEqDragBand < 0) return;
    try { musicEqDragTo(posOf(evt)); } catch (e) {}
  });
  function endDrag() {
    if (musicEqDragBand < 0) return;
    musicEqDragBand = -1;
    cv.style.cursor = "grab";
    // 放手即送（不等多 400ms；debounce 有剩一起清，不要送兩次）。
    if (musicEqPushTimer) { clearTimeout(musicEqPushTimer); musicEqPushTimer = null; }
    musicEqPushLevels();
  }
  cv.addEventListener("pointerup", endDrag);
  cv.addEventListener("pointercancel", endDrag);
}

function musicEqDragTo(p) {
  const bands = (musicEqState && musicEqState.bands) || [];
  const i = musicEqDragBand;
  if (i < 0 || i >= bands.length || i >= musicEqCurveDb.length) return;
  if (!(p.h > 8)) return;
  const lo = musicEqCurveMinDb, hi = musicEqCurveMaxDb;
  let db = lo + (p.h - 4 - p.y) / (p.h - 8) * (hi - lo); // Y 反函數
  db = Math.max(lo, Math.min(hi, Math.round(db)));
  if (db === musicEqCurveDb[i]) return;
  musicEqCurveDb[i] = db;
  // 一拖就轉 custom：作廢未返的 preset request，避免它回來蓋走拖動中的曲線。
  if (!musicEqState || musicEqState.preset !== "custom") {
    musicEqReqSeq++;
    if (musicEqState) musicEqState = Object.assign({}, musicEqState, { preset: "custom" });
    musicEqMarkPresetSelected("custom");
  }
  musicEqRequestDraw();
  musicEqSchedulePush();
}

function musicEqSchedulePush() {
  if (musicEqPushTimer) clearTimeout(musicEqPushTimer);
  musicEqPushTimer = setTimeout(musicEqPushLevels, 400);
}

let musicEqResizeHooked = false;
let musicEqDrawScheduled = false;

/** 合併同一 frame 內多次重畫請求（pointermove 可能一秒過百次）。 */
function musicEqRequestDraw() {
  if (musicEqDrawScheduled) return;
  musicEqDrawScheduled = true;
  const run = function () {
    musicEqDrawScheduled = false;
    musicEqDrawCurve();
  };
  if (window.requestAnimationFrame) window.requestAnimationFrame(run);
  else setTimeout(run, 16);
}

// 頻響 curve 重畫＝成幅二合一重畫（柱用現 smooth 值，無就全平；curve 用即時拖值）。
function musicEqDrawCurve() {
  try {
    const n = musicSpectrumSmooth.length || 0;
    musicDrawSpectrum(n > 0 ? musicSpectrumSmooth : null);
  } catch (e) {}
}

/** 二合一上面那層：grid＋curve＋fill＋handle（由 musicDrawSpectrum 調用）。 */
function musicEqPaintCurve(ctx, w, h) {
  try {
    const bands = (musicEqState && musicEqState.bands) || [];
    if (bands.length === 0 || musicEqCurveDb.length !== bands.length) return;
    const X = musicEqCurveGeom(w, h).X;
    const minDb = musicEqCurveMinDb, maxDb = musicEqCurveMaxDb;
    function Y(db) {
      return h - 4 - (db - minDb) / (maxDb - minDb) * (h - 8);
    }
    // 底 grid：0dB 實線＋band 位虛線。
    const themeColors = musicCanvasThemeColors();
    const accent = musicCanvasAccent();
    ctx.lineWidth = 1;
    if (0 >= minDb && 0 <= maxDb) {
      ctx.strokeStyle = themeColors.gridStrong;
      ctx.beginPath(); ctx.moveTo(0, Y(0)); ctx.lineTo(w, Y(0)); ctx.stroke();
    }
    ctx.strokeStyle = themeColors.gridWeak;
    ctx.setLineDash([3, 3]);
    for (let i = 0; i < bands.length; i++) {
      const fx = X(bands[i].freqHz > 0 ? bands[i].freqHz : 40);
      ctx.beginPath(); ctx.moveTo(fx, 0); ctx.lineTo(fx, h); ctx.stroke();
    }
    ctx.setLineDash([]);
    // 控制點：band（bin 序 x 即時 dB）＋兩邊拉平到軸邊。
    const n = bands.length;
    const px = [], py = [];
    const db0 = musicEqCurveDb[0], dbN = musicEqCurveDb[n - 1];
    px.push(0); py.push(db0);
    for (let i = 0; i < n; i++) {
      const f = bands[i].freqHz > 0 ? bands[i].freqHz : 40;
      px.push(X(f)); py.push(musicEqCurveDb[i]);
    }
    px.push(w); py.push(dbN);
    // Catmull-Rom（index 參數，log-x 已經在 X 裡面）。
    ctx.beginPath();
    const SEG = 64;
    for (let k = 0; k <= SEG; k++) {
      const t = k / SEG * (px.length - 1);
      const i0 = Math.min(px.length - 2, Math.floor(t)), fr = t - i0;
      const q0x = px[Math.max(0, i0 - 1)], q1x = px[i0], q2x = px[i0 + 1], q3x = px[Math.min(px.length - 1, i0 + 2)];
      const q0y = py[Math.max(0, i0 - 1)], q1y = py[i0], q2y = py[i0 + 1], q3y = py[Math.min(py.length - 1, i0 + 2)];
      const fr2 = fr * fr, fr3 = fr2 * fr;
      const x = 0.5 * ((2 * q1x) + (-q0x + q2x) * fr + (2 * q0x - 5 * q1x + 4 * q2x - q3x) * fr2 + (-q0x + 3 * q1x - 3 * q2x + q3x) * fr3);
      const yv = 0.5 * ((2 * q1y) + (-q0y + q2y) * fr + (2 * q0y - 5 * q1y + 4 * q2y - q3y) * fr2 + (-q0y + 3 * q1y - 3 * q2y + q3y) * fr3);
      if (k === 0) ctx.moveTo(x, Y(yv)); else ctx.lineTo(x, Y(yv));
    }
    ctx.strokeStyle = accent;
    ctx.lineWidth = 2;
    ctx.stroke();
    // 0dB 以下淡填（有色才是 EQ 動過的位）。
    ctx.lineTo(w, Y(0)); ctx.lineTo(0, Y(0)); ctx.closePath();
    let fill = accent;
    try {
      const m = accent.match(/^#([0-9a-f]{6})$/i);
      if (m) {
        const r = parseInt(m[1].slice(0, 2), 16), g = parseInt(m[1].slice(2, 4), 16), b = parseInt(m[1].slice(4, 6), 16);
        fill = "rgba(" + r + "," + g + "," + b + ",0.15)";
      }
    } catch (e) {}
    ctx.fillStyle = fill;
    ctx.fill();
    // 5 個 handle：band 色波＋dB 數（直拖用，hit 半徑 26px 見 hook）。
    try {
      ctx.font = "11px " + uiFontFamily();
      ctx.textAlign = "center";
      for (let i = 0; i < n; i++) {
        const f = bands[i].freqHz > 0 ? bands[i].freqHz : 40;
        const cx = X(f), cy = Y(musicEqCurveDb[i]);
        const hex = musicEqBandHex(i, n);
        ctx.beginPath();
        ctx.arc(cx, cy, 9, 0, Math.PI * 2);
        ctx.fillStyle = hex;
        ctx.fill();
        ctx.lineWidth = 2;
        ctx.strokeStyle = themeColors.handleStroke;
        ctx.stroke();
        const label = (musicEqCurveDb[i] > 0 ? "+" : "") + musicEqCurveDb[i];
        ctx.fillStyle = themeColors.labelText;
        const ly = cy - 14 < 10 ? cy + 22 : cy - 14;
        ctx.fillText(label, cx, ly);
        const fl = bands[i].freqHz >= 1000 ? (bands[i].freqHz / 1000) + "k" : "" + bands[i].freqHz;
        ctx.fillStyle = themeColors.axisText;
        ctx.fillText(fl, cx, h - 4);
      }
    } catch (e) {}
  } catch (e) {}
}

// 主題切換時重畫頻譜／EQ canvas（底色同文字顏色跟新主題）。
window.addEventListener("themechange", function () {
  musicAccentColorCache = "";
  musicAccentColorKey = null;
  try {
    if (document.getElementById("musicEqBands")) {
      musicEqRequestDraw();
    }
  } catch (e) {}
});

// 由其他分頁切返音樂分頁（或由背景返嚟）：canvas 之前可能喺 display:none
// 狀態用 fallback 闊度畫，即時按實際闊度重畫一次。
(function () {
  function musicTabShownRefresh() {
    if (!musicSpectrumTabVisible()) return;
    try {
      if (musicSpectrumRunning) musicRenderSpectrumFrame();
      else musicEqRequestDraw();
    } catch (e) {}
  }
  try {
    const tab = document.getElementById("tab-music");
    if (tab && window.MutationObserver) {
      new MutationObserver(function () {
        if (tab.classList.contains("active")) musicTabShownRefresh();
      }).observe(tab, { attributes: true, attributeFilter: ["class"] });
    }
  } catch (e) {}
  try {
    document.addEventListener("visibilitychange", function () {
      if (!document.hidden) musicTabShownRefresh();
    });
  } catch (e) {}
})();

function musicEqPushLevels() {
  musicEqPushTimer = null;
  const bands = (musicEqState && musicEqState.bands) || [];
  if (bands.length === 0 || musicEqCurveDb.length !== bands.length) return;
  const mbs = [];
  for (let i = 0; i < bands.length; i++) mbs.push(musicEqCurveDb[i] * 100);
  const seq = ++musicEqReqSeq;
  Alpha2Api.audioLocalMusicEqSet({ levels: mbs.join(",") }).then(function (res) {
    if (seq !== musicEqReqSeq) return;
    if (!res || !res.ok) return;
    musicEqState = res;
    // 正在推桿不 rebuild（會打斷拖曳），只同步 preset 藍按鈕（已轉 custom）。
    musicEqMarkPresetSelected(res.preset);
  });
}

function musicEqMarkPresetSelected(preset) {
  const presetBox = document.getElementById("musicEqPreset");
  if (!presetBox) return;
  const btns = presetBox.querySelectorAll(".segmented-btn");
  for (let i = 0; i < btns.length; i++) {
    const on = btns[i].dataset.preset === preset;
    btns[i].classList.toggle("active", on);
    btns[i].setAttribute("aria-pressed", on ? "true" : "false");
  }
}

// 中英切換：動態起的 preset 藍按鈕逐粒重標（不 rebuild，推桿位不動）。
function musicEqApplyUiLanguage() {
  try {
    const presetBox = document.getElementById("musicEqPreset");
    if (presetBox) {
      const btns = presetBox.querySelectorAll(".segmented-btn[data-preset]");
      for (let i = 0; i < btns.length; i++) {
        if (btns[i].dataset.preset) btns[i].textContent = musicEqPresetLabel(btns[i].dataset.preset);
      }
    }
  } catch (e) {}
}

// ---------------- 拖放匯入 ----------------

function musicOnDragOver(evt) {
  evt.preventDefault();
  const zone = document.getElementById("musicDropZone");
  if (zone) zone.classList.add("dragover");
}

function musicOnDragLeave(evt) {
  const zone = document.getElementById("musicDropZone");
  if (zone) zone.classList.remove("dragover");
}

function musicOnDrop(evt) {
  evt.preventDefault();
  const zone = document.getElementById("musicDropZone");
  if (zone) zone.classList.remove("dragover");
  const files = evt.dataTransfer && evt.dataTransfer.files;
  if (files && files.length > 0) musicUploadFiles(files);
}

function musicOnFileInputChange(files) {
  if (files && files.length > 0) musicUploadFiles(files);
  // 清除 input 個 value, 等用戶下次選回同一個檔名都會再 fire change 事件
  document.getElementById("musicFileInput").value = "";
}

/** 逐個上載 (不平行) - 每次上載都是一整條 HTTP POST body (整個檔案的內容),
 *  平行推多個大檔上載對這部機 (RK3288, ARMv7, 1.1.7.3.20) 的記憶體/網絡都
 *  無謂這麼大壓力, 逐個來簡單又夠用。*/
function musicUploadFiles(fileList) {
  const files = Array.prototype.slice.call(fileList);
  const statusEl = document.getElementById("musicUploadStatus");
  let index = 0;

  function uploadNext() {
    if (index >= files.length) {
      setStatusMessage(statusEl, t("music_upload_done"), "ok");
      musicRefreshList();
      return;
    }
    const file = files[index];
    index++;
    if (statusEl) {
      setStatusMessage(statusEl, t("music_upload_uploading") + " (" + index + "/" + files.length + ") " + file.name, "info");
    }
    clearError();
    // 面板 token：啟用中 /upload/music 要驗（Bearer header 主，見 PanelAuth；與 api() 系列一樣
    // 由 localStorage 拿，panelAuthHeaders 全局，見 app-core.js）。
    const hdrs = (typeof panelAuthHeaders === "function") ? panelAuthHeaders() : {};
    fetch("/upload/music?" + new URLSearchParams({ name: file.name }).toString(), {
      method: "POST",
      body: file,
      headers: hdrs,
    }).then(function (res) {
      return res.json().catch(function () {
        return { ok: false, error: "invalid response (status " + res.status + ")" };
      });
    }).then(function (json) {
      if (!json.ok) {
        showError("Upload " + file.name, new Error(json.error || "upload failed"));
      }
      uploadNext();
    }).catch(function (networkErr) {
      showError("Network error uploading " + file.name, networkErr);
      setStatusMessage(statusEl, t("music_upload_failed") + ": " + file.name, "err");
      uploadNext();
    });
  }

  uploadNext();
}

