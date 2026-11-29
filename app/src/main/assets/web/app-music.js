// Open Alpha2 — client logic (app-music.js)
// 本地音樂 tab: 對接 MainActivity.java 已有的 "audio/local_music/*" 這一套
// endpoint (本身給小智語音/AI tool call 用, 現在加回一層瀏覽器 UI)。真正播放
// (STREAM_MUSIC MediaPlayer)、隨機動作全部在 server 端做, 這個檔案
// 純粹是 UI + 定時 poll 狀態來更新進度條, 沒有任何音訊 byte 經過瀏覽器 (同
// app-mic.js 那種即時串流完全不同)。
// 全部函數共用 window/global scope (沒有用 ES module), load 順序見 index.html
// 的 <script src="..."> 排列 - 要在 app-core.js (api()/t() 這些 helper) 之後。

// ---------------- state ----------------

let musicTracks = [];            // 上次 musicRefreshList() 取回來的清單
let musicCurrentName = null;     // 目前揀選/正在播放那首歌的檔名
let musicStatusPollTimer = null;
let musicSeekDragging = false;   // 用戶正在拖進度條當時, 不要給 poll 覆蓋個位置
let musicPlayAllMode = false;    // 「▶ 全部」模式 - 一首播完自動接落一首 (見
                                 // musicPollStatusLoop() 的 hasTrack=false 分支)
let musicRandomMode = false;     // 「🔀 隨機」模式 - 一首播完自動再隨機一首，
                                 // 同「▶ 全部」二選一（撳另一邊即轉 mode）
let musicModeStopSeq = null;     // 入 mode 嗰陣 server 嘅 stopSeq snapshot（null＝等
                                 // 下次 poll 領養）；之後 poll 見到唔同即係出面
                                 // 有人明確撳停（pad 94／stop API／MCP），熄 mode
                                 // 唔接歌。自然播完唔郁世代號，照接。
let musicLastPlayedName = null;  // 上次播過的歌名 - stop 當時 musicCurrentName 會
                                 // 清除, 但之後按「▶」應該重播剛才那首, 不是
                                 // 沒有反應
let musicHasLoadedTrack = false; // server 端 currentMusicPlayer 還 正在load東西嗎 -
                                 // 正在暫停都是 true; 全部停止/播完先變 false。
                                 // 給 musicTogglePlayPause() 分「resume」還是
                                 // 「由頭 play」用
let musicSpectrumTimer = null;   // spectrum 輪詢 timer (setTimeout 鏈)
let musicSpectrumAnimTimer = null; // 平滑動畫 timer (~33ms 重畫)
let musicSpectrumTargets = [];   // 最近一次 server 取回來的目標值
let musicSpectrumSmooth = [];    // 平滑化後用來畫的值
let sharedActiveSource = null;   // "local" 或 "radio"，記錄最後一次播放來源，用於共用上一首/下一首/隨機分流
let ytSongs = [];                // 目前檢視緊嘅可播放歌曲（搜尋結果或 browse 頁）
let ytSearchData = null;         // 最近一次搜尋完整結果（songs/albums/playlists/artists）
let ytView = "search";           // "search" | "browse"
let ytBrowsePage = null;         // 目前 browse 頁（browseResponse 內容）
let ytBrowseStack = [];          // browse 內再入 collection 嘅返回堆疊
let ytDownloads = {};            // videoId -> 下載 job（audio/youtube/download/status）
let ytDownloadPollTimer = null;  // 下載進度輪詢 timer
let ytSettingsLoaded = false;    // 設定只喺第一次入 music tab 時載入，免得蓋過未儲存嘅輸入
let ytDataVersion = 0;           // 每次新搜尋／browse 加一，用嚟判斷要唔要重畫
let ytFilter = "all";            // 搜尋結果分類晶片：all/songs/albums/playlists/artists
let ytLastRenderSig = "";        // 上次重畫嘅 signature（避免 status poll 每秒重建 DOM）
let ytCurrentVideoId = null;     // 目前正在播的 YouTube videoId（用來高亮）
let ytLastSong = null;           // 最後一首 YouTube 歌；播完後按 ▶ 可以重播
let ytSearchSeq = 0;             // 避免慢的舊搜尋 response 覆蓋新搜尋
let ytBrowseSeq = 0;             // 避免慢的舊 browse response 覆蓋新頁／返回

// ---------------- disco LED ----------------
// 🪩 節奏燈：播歌嗰陣眼做左右拍子機。後端跑：
// Visualizer callback 拍點偵測＋DirectLedController 直推燈，唔經 HTTP。
// 呢個掣淨係較後端開關（同隨機動作一樣後端持久化）；熄掣即熄頭+眼燈。
let musicDiscoEnabled = false;

// ---------------- audio spectrum ----------------
// server 端 Visualizer FFT -> audio/local_music/spectrum 每條
// band 一個 0-255 值。輪詢 50ms 更新目標值, 另外有條 ~33ms 的動畫 timer 用
// 「快上慢落」(attack 即刻, release 指數衰減) 插值, bar 才會順滑不會一跳一跳。

function musicStartSpectrumLoop() {
  if (!musicSpectrumTimer) {
    musicSpectrumLoop();
  }
  if (!musicSpectrumAnimTimer) {
    musicSpectrumAnimTimer = setInterval(musicRenderSpectrumFrame, 33);
  }
}

function musicStopSpectrumLoop() {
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

function musicSpectrumLoop() {
  Alpha2Api.audioLocalMusicSpectrum().then(function (res) {
    if (!res.ok) return;
    musicSpectrumTargets = res.bands || [];
    musicSpectrumTimer = setTimeout(musicSpectrumLoop, 50);
  }).catch(function () {
    musicSpectrumTimer = setTimeout(musicSpectrumLoop, 300); // 斷線慢啲再試
  });
}

/** 動畫幀: 每條 band 向目標值「即刻追上、慢慢跌」, 然後畫。 */
function musicRenderSpectrumFrame() {
  const n = musicSpectrumTargets.length || 24;
  if (musicSpectrumSmooth.length !== n) {
    musicSpectrumSmooth = new Array(n).fill(0);
  }
  for (let i = 0; i < n; i++) {
    const target = musicSpectrumTargets[i] || 0;
    const prev = musicSpectrumSmooth[i];
    // attack: 目標高過現值即刻跟上 (不會滯後); release: 每幀衰減 18%,
    // 跌下來順滑自然, 不會彈吓彈吓。
    musicSpectrumSmooth[i] = target >= prev ? target : Math.max(target, prev * 0.82);
  }
  musicDrawSpectrum(musicSpectrumSmooth);
}

/** 二合一畫幀：頻譜柱做底（log 頻率橫軸，同 curve 共用）＋EQ curve 疊面＋handle。
 *  bands=null 就柱全平（停止狀態），curve 照留（EQ 態唔跟播停走）。
 *  由 33ms 動畫 loop、拖點、preset 切換共用。 */
function musicDrawSpectrum(bands) {
  const canvas = document.getElementById("musicEqSpectrum");
  if (!canvas || !canvas.getContext) return;
  // EQ 盒未出（唔支援／未載入）就唔畫——舊獨立頻譜 canvas 已退役，呢度係唯一视图。
  const box = document.getElementById("musicEqBands");
  if (!box || !box.classList.contains("on")) return;
  const ctx = canvas.getContext("2d");
  if (!ctx) return;
  // backing 跟 CSS 闊（x2 retina 清；hit-test 行 CSS px，兩邊同一個座標系先對得上）。
  const w = canvas.clientWidth || 300;
  const h = 150;
  if (canvas.width !== w * 2) { canvas.width = w * 2; canvas.height = h * 2; }
  ctx.setTransform(2, 0, 0, 2, 0, 0);
  ctx.clearRect(0, 0, w, h);
  // 底：24 柱均闊拉滿（bin 序 x，值照後端 bins；色跟 x 位，同 curve 點對齊）。
  const n = 24;
  for (let i = 0; i < n; i++) {
    const x0 = Math.floor(i / n * w), x1 = Math.ceil((i + 1) / n * w);
    const v = bands ? Math.max(0, Math.min(255, bands[i] | 0)) : 0;
    const barH = Math.max(2, Math.round(v / 255 * (h - 6)));
    const y = h - 3 - barH;
    const hue = Math.round(120 * (1 - (i + 0.5) / n));
    const grad = ctx.createLinearGradient(0, y, 0, h - 3);
    grad.addColorStop(0, "hsl(" + hue + ",95%,65%)");
    grad.addColorStop(1, "hsl(" + hue + ",85%,38%)");
    ctx.globalAlpha = 0.45; // 做底，唔好搶 curve
    ctx.fillStyle = v > 0 ? grad : "#e5e7eb";
    ctx.fillRect(x0, y, Math.max(2, x1 - x0 - 1), barH);
    ctx.globalAlpha = 1;
  }
  // 面：EQ curve（無 EQ 態就淨柱；X 尺由 paint 入面跟 geom 拎，唔經呢度傳）。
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
// 搜尋／解析全部在機械人後端做（YouTube 唔准 browser CORS 直打），播放重用
// 同一個 currentMusicPlayer；呢個檔案只係 UI＋poll。後端 endpoint 見
// YouTubeMusicController.java / ApiDispatcher.java 的 audio/youtube/*。
//
// 搜尋結果分四組：歌曲／專輯／播放清單／歌手。撳專輯、播放清單或歌手會經
// audio/youtube/browse 開該頁（頁內再撳其他專輯可以繼續入，返回鍵沿堆疊彈返）。
// 每首歌右邊有下載掣；下載喺後端單線程跑，前端輪詢 download/status 顯示進度。

function ytOnSearchKeydown(evt) {
  if (evt && (evt.key === "Enter" || evt.keyCode === 13)) {
    if (evt.preventDefault) evt.preventDefault();
    ytSearch();
  }
}

function ytSearch() {
  const input = document.getElementById("ytSearchInput");
  const statusEl = document.getElementById("ytSearchStatus");
  const q = input ? input.value.trim() : "";
  if (!q) {
    if (statusEl) statusEl.textContent = t("yt_search_placeholder");
    return;
  }
  const seq = ++ytSearchSeq;
  ytBrowseSeq++; // 新搜尋作廢任何未返嚟嘅 browse
  if (statusEl) statusEl.textContent = t("yt_searching");
  Alpha2Api.audioYoutubeSearch({ q: q }).then(function (res) {
    if (seq !== ytSearchSeq) return; // 已經有更新的搜尋
    if (!res || !res.ok) {
      if (statusEl) statusEl.textContent = t("yt_search_error") + ": " + ((res && res.error) || "");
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
    if (statusEl) statusEl.textContent = t("yt_search_error") + ": " + e;
  });
}

/** 搜尋結果狀態行：四組數量。 */
function ytUpdateSearchStatus() {
  const statusEl = document.getElementById("ytSearchStatus");
  if (!statusEl) return;
  const d = ytSearchData;
  if (!d) { statusEl.textContent = ""; return; }
  const total = d.songs.length + d.albums.length + d.playlists.length + d.artists.length;
  if (!total) { statusEl.textContent = t("yt_empty"); return; }
  statusEl.textContent = t("yt_results_summary")
    .replace("{songs}", String(d.songs.length))
    .replace("{albums}", String(d.albums.length))
    .replace("{playlists}", String(d.playlists.length))
    .replace("{artists}", String(d.artists.length));
}

// ---------------- browse（專輯／播放清單／歌手頁） ----------------

function ytOpenCollection(collection) {
  if (!collection || !collection.browseId) return;
  const statusEl = document.getElementById("ytSearchStatus");
  if (statusEl) statusEl.textContent = t("yt_browse_loading") + " " + (collection.title || "");
  const seq = ++ytBrowseSeq;
  Alpha2Api.audioYoutubeBrowse({ browseId: collection.browseId }).then(function (res) {
    if (seq !== ytBrowseSeq) return; // 已經轉咗頁／返回／新搜尋
    if (!res || !res.ok) {
      if (statusEl) statusEl.textContent = t("yt_browse_error") + ": " + ((res && res.error) || "");
      return;
    }
    // 由搜尋入去就重新開堆疊；喺 browse 頁再入就記住上一頁。
    if (ytView === "browse" && ytBrowsePage) {
      ytBrowseStack.push(ytBrowsePage);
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
    if (statusEl) statusEl.textContent = "";
  }).catch(function (e) {
    if (seq !== ytBrowseSeq) return;
    if (statusEl) statusEl.textContent = t("yt_browse_error") + ": " + e;
  });
}

/** 返回：先彈 browse 堆疊，冇就返搜尋結果。 */
function ytBack() {
  ytBrowseSeq++; // 作廢任何未返嚟嘅 browse
  if (ytBrowseStack.length > 0) {
    ytBrowsePage = ytBrowseStack.pop();
    ytView = "browse";
    ytSongs = ytBrowsePage.songs;
  } else {
    ytView = "search";
    ytBrowsePage = null;
    ytBrowseStack = [];
    ytSongs = ytSearchData ? ytSearchData.songs : [];
  }
  ytDataVersion++;
  ytRenderResults(true);
  if (ytView === "search") ytUpdateSearchStatus();
}

// ---------------- 設定（hl／gl／音質） ----------------

function ytInit() {
  ytLoadSettings();
  ytRefreshDownloadStatus();
}

function ytLoadSettings() {
  if (ytSettingsLoaded) return;
  ytSettingsLoaded = true;
  Alpha2Api.audioYoutubeSettings().then(function (res) {
    if (!res || !res.ok) { ytSettingsLoaded = false; return; }
    const hlEl = document.getElementById("ytHlInput");
    const glEl = document.getElementById("ytGlInput");
    const qEl = document.getElementById("ytQualitySelect");
    if (hlEl) hlEl.value = res.hlSetting || "";
    if (glEl) glEl.value = res.glSetting || "";
    if (qEl) qEl.value = res.qualitySetting || "auto";
    ytShowSettingsStatus(res);
  }).catch(function () {
    ytSettingsLoaded = false;
  });
}

function ytShowSettingsStatus(res) {
  const statusEl = document.getElementById("ytSettingsStatus");
  if (!statusEl || !res) return;
  statusEl.textContent = t("yt_settings_current")
    .replace("{hl}", res.hl || "auto")
    .replace("{gl}", res.gl || "auto")
    .replace("{quality}", res.quality || res.qualitySetting || "auto");
}

function ytSaveSettings() {
  const hlEl = document.getElementById("ytHlInput");
  const glEl = document.getElementById("ytGlInput");
  const qEl = document.getElementById("ytQualitySelect");
  const statusEl = document.getElementById("ytSettingsStatus");
  const hl = hlEl ? hlEl.value.trim() : "";
  const gl = glEl ? glEl.value.trim() : "";
  const quality = qEl ? qEl.value : "auto";
  if (statusEl) statusEl.textContent = t("yt_settings_saving");
  Alpha2Api.audioYoutubeSettingsSet({
    hl: hl || "auto",
    gl: gl || "auto",
    quality: quality
  }).then(function (res) {
    if (!res || !res.ok) {
      if (statusEl) statusEl.textContent = t("yt_settings_error") + ": " + ((res && res.error) || "");
      return;
    }
    if (hlEl) hlEl.value = res.hlSetting || "";
    if (glEl) glEl.value = res.glSetting || "";
    if (qEl) qEl.value = res.qualitySetting || "auto";
    if (statusEl) statusEl.textContent = t("yt_settings_saved") + " · " + t("yt_settings_current")
      .replace("{hl}", res.hl || "auto")
      .replace("{gl}", res.gl || "auto")
      .replace("{quality}", res.quality || res.qualitySetting || "auto");
  }).catch(function (e) {
    if (statusEl) statusEl.textContent = t("yt_settings_error") + ": " + e;
  });
}

// ---------------- 清單渲染 ----------------

/** 任何會改變清單外觀嘅狀態併成 signature，避免 status poll 每秒重建 DOM。
 *  下載進度（bytes）唔入 signature：poll 會直接更新按鈕文字，唔會洗走 scroll。 */
function ytRenderSignature() {
  const dl = Object.keys(ytDownloads).sort().map(function (k) {
    const j = ytDownloads[k];
    return k + ":" + j.state;
  }).join(",");
  return [ytDataVersion, ytView, ytFilter,
          ytBrowsePage ? ytBrowsePage.browseId : "-",
          ytCurrentVideoId || "-", dl].join("|");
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
  if (bar) bar.style.display = ytView === "browse" ? "flex" : "none";
  if (barTitle) {
    barTitle.textContent = (ytView === "browse" && ytBrowsePage)
      ? [ytBrowsePage.title, ytBrowsePage.subtitle].filter(Boolean).join(" • ")
      : "";
  }
  ytRenderFilterBar();

  if (ytView === "browse" && ytBrowsePage) {
    ytRenderBrowsePage(box, ytBrowsePage);
  } else if (ytSearchData) {
    ytRenderSearchPage(box, ytSearchData);
  }
}

function ytRenderFilterBar() {
  const bar = document.getElementById("ytFilterBar");
  if (!bar) return;
  if (ytView !== "search" || !ytSearchData) {
    bar.style.display = "none";
    bar.innerHTML = "";
    return;
  }
  const d = ytSearchData;
  bar.style.display = "flex";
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
    chip.className = "yt-filter-chip" + (ytFilter === item[0] ? " active" : "");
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
  row.className = "yt-row" + (song.videoId === ytCurrentVideoId ? " active" : "");
  row.onclick = function () { ytPlaySong(song); };
  row.appendChild(ytThumbElement(song.thumbnail));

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
  row.appendChild(ytThumbElement(item.thumbnail));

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

  const kind = document.createElement("span");
  kind.className = "yt-kind";
  kind.textContent = ytKindLabel(item.kind);
  row.appendChild(kind);
  return row;
}

function ytKindLabel(kind) {
  if (kind === "album") return t("yt_kind_album");
  if (kind === "playlist") return t("yt_kind_playlist");
  if (kind === "artist") return t("yt_kind_artist");
  return "";
}

/** 舊名保留：status poll 同其他模組都係叫 ytRenderList()。 */
function ytRenderList() {
  ytRenderResults(false);
}

// ---------------- 播放 ----------------

function ytPlaySong(song) {
  if (!song || !song.videoId) return;
  const title = song.title || song.videoId;
  ytLastSong = song;
  ytCurrentVideoId = song.videoId;
  sharedActiveSource = "youtube";
  if (typeof radioCurrentName !== "undefined") radioCurrentName = null;
  if (typeof radioCurrentId !== "undefined") radioCurrentId = null;
  musicCurrentName = title;
  musicLastPlayedName = title;
  musicPlayAllMode = false;
  musicRandomMode = false;
  ytRenderResults(true);
  if (typeof radioRenderList === "function") radioRenderList();
  if (typeof updateSharedNowPlaying === "function") updateSharedNowPlaying(title, false);

  const statusEl = document.getElementById("ytSearchStatus");
  if (statusEl) statusEl.textContent = t("yt_loading") + " " + title;
  Alpha2Api.audioYoutubePlay({ videoId: song.videoId, title: title }).then(function (res) {
    if (!res || !res.ok) {
      if (statusEl) statusEl.textContent = t("yt_error") + ": " + ((res && res.error) || "");
      ytClearActive();
      return;
    }
    if (statusEl) statusEl.textContent = t("yt_playing") + " " + (res.playing || title);
    musicRefreshStatus();
    musicStartStatusPolling();
  }).catch(function (e) {
    if (statusEl) statusEl.textContent = t("yt_error") + ": " + e;
    ytClearActive();
  });
}

/** 清走目前播放高亮，但保留 ytLastSong（播完可以再按 ▶ 重播）。 */
function ytClearActive() {
  ytCurrentVideoId = null;
  ytRenderResults(false);
}

/** 換去本地／電台／總停時用：連 last song 都唔留。 */
function ytForget() {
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

function ytApplyDownloadButton(btn, videoId) {
  const job = ytDownloads[videoId];
  btn.classList.remove("downloading", "done", "error");
  btn.textContent = "⬇";
  btn.title = t("yt_download");
  if (!job) return;
  if (job.state === "done") {
    btn.classList.add("done");
    btn.textContent = "✓";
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

/** 只更新下載掣，唔重建成個清單（保住 scroll 位）。 */
function ytUpdateDownloadButtons() {
  const box = document.getElementById("ytListContainer");
  if (!box || !box.querySelectorAll) return;
  const buttons = box.querySelectorAll(".yt-dl-btn");
  for (let i = 0; i < buttons.length; i++) {
    const btn = buttons[i];
    const videoId = btn.getAttribute("data-video-id");
    if (videoId) ytApplyDownloadButton(btn, videoId);
  }
}

function ytDownloadSong(song) {
  if (!song || !song.videoId) return;
  const existing = ytDownloads[song.videoId];
  if (existing && (existing.state === "queued" || existing.state === "downloading" || existing.state === "done")) return;
  const statusEl = document.getElementById("ytSearchStatus");
  if (statusEl) statusEl.textContent = t("yt_download_started") + " " + (song.title || song.videoId);
  Alpha2Api.audioYoutubeDownload({
    videoId: song.videoId,
    title: song.title || "",
    artist: song.artist || ""
  }).then(function (res) {
    if (!res || !res.ok) {
      if (statusEl) statusEl.textContent = t("yt_download_failed") + ": " + ((res && res.error) || "");
      return;
    }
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
    ytRenderResults(true);
    ytStartDownloadPolling();
  }).catch(function (e) {
    if (statusEl) statusEl.textContent = t("yt_download_failed") + ": " + e;
  });
}

function ytStartDownloadPolling() {
  if (ytDownloadPollTimer) return;
  ytDownloadPollTimer = setTimeout(ytPollDownloads, 800);
}

function ytPollDownloads() {
  ytDownloadPollTimer = null;
  Alpha2Api.audioYoutubeDownloadStatus().then(function (res) {
    if (!res || !res.ok) return;
    const map = {};
    let active = false;
    (res.jobs || []).forEach(function (job) {
      map[job.videoId] = job;
      if (job.state === "queued" || job.state === "downloading") active = true;
    });
    ytDownloads = map;
    ytUpdateDownloadButtons();
    ytRenderResults(false);
    if (active) {
      ytDownloadPollTimer = setTimeout(ytPollDownloads, 1000);
    } else {
      musicRefreshList();
    }
  }).catch(function () {
    // 一次失敗就停；再撳下載會重新開始輪詢。
  });
}

/** 入 music tab 時同步一次：恢復未完成／已完成嘅下載狀態。 */
function ytRefreshDownloadStatus() {
  Alpha2Api.audioYoutubeDownloadStatus().then(function (res) {
    if (!res || !res.ok) return;
    const map = {};
    let active = false;
    (res.jobs || []).forEach(function (job) {
      map[job.videoId] = job;
      if (job.state === "queued" || job.state === "downloading") active = true;
    });
    ytDownloads = map;
    ytUpdateDownloadButtons();
    ytRenderResults(false);
    if (active) ytStartDownloadPolling();
  }).catch(function () {});
}

// ---------------- track list ----------------

function musicRefreshList() {
  const container = document.getElementById("musicListContainer");
  if (!container) return Promise.resolve();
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
  });
}

function musicRenderList() {
  const container = document.getElementById("musicListContainer");
  if (!container) return;
  container.innerHTML = "";
  if (musicTracks.length === 0) {
    const p = document.createElement("p");
    p.className = "hint";
    p.textContent = t("music_list_empty");
    container.appendChild(p);
    return;
  }
  musicTracks.forEach(function (track) {
    const row = document.createElement("div");
    row.className = "music-track-row" + (track.name === musicCurrentName ? " active" : "");

    const nameSpan = document.createElement("span");
    nameSpan.className = "music-track-name";
    nameSpan.textContent = track.name;

    const sizeSpan = document.createElement("span");
    sizeSpan.className = "music-track-size";
    sizeSpan.textContent = musicFormatSize(track.sizeBytes || 0);

    // 成行 click 就播 (user-select:none + cursor:pointer 在 style.css 度)。
    row.onclick = function () { musicPlay(track.name); };

    row.appendChild(nameSpan);
    row.appendChild(sizeSpan);
    container.appendChild(row);
  });
}

// ---------------- playback controls ----------------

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
  // 隨機連播 mode：播完自動再隨機（見 poll loop），同「▶ 全部」二選一
  musicRandomMode = true;
  musicPlayAllMode = false;
  musicModeStopSeq = null; // 入 mode：下次 poll 領養最新世代號做 baseline
  musicAdvanceRandom();
}

/** 「🔀 隨機」模式底下抽下一首 - 避開而家呢首（得一首歌嗰陣無得避）。 */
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
 * 音樂 tab「⏹ 全部停止」— 同語音 tab 總停鍵
 * (xiaozhiStopAll(), 見 app-xiaozhi.js) 看齊: action/stop + speech/stop +
 * audio/local_music/stop + audio/radio/stop 四樣一齊停, 另加上自己個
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
// 拖曳嗰陣即刻推（150ms 節流，唔洗等放手）；放手嗰下 onchange 再送一次準數。
let musicVolLastPushAt = 0;
function onSharedVolumeInput(value) {
  const valEl = document.getElementById("sharedVolumeVal");
  if (valEl) valEl.textContent = value;
  // 反向同步 guard（見 app-servo.js onVolumeChangedEvent）：本地拖緊 400ms
  // 內唔好畀 WS echo 郁返轉頭。markVolLocalInput 住在 app-servo.js，typeof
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
  // 同時將本地 per-track 音量設為 100%，避免兩級音量疊加導致偏細聲；
  // 得個真係有歌 load 緊先打——無歌嗰陣打會食 "no track loaded" 兼彈 error，
  // 而新起嘅 player 預設本來就係 100%，唔打唔會有分別。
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
// 用 setTimeout 鏈 (同 xiaozhiPollActivationStatus() 一致), 保證上一次
// request 拿到結果先至排下一次, 網絡慢當時不會越疊越多。僅在實際有東西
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
    if (res.stopSeq != null && musicModeStopSeq == null) {
      musicModeStopSeq = res.stopSeq; // 初次見：領養做 baseline（唔比對）
    }
    if (!res.hasTrack && (musicPlayAllMode || musicRandomMode)) {
      // 出面有人明確撳停（pad 94 總停鍵／stop API／MCP stop／panel 總停）：
      // 世代號郁咗——熄 mode，唔接歌，跌落去 shared tail 收尾（停 spectrum、
      // 唔再 poll）。自然播完世代號唔郁，先至 advance。
      // （入 mode 到第一次 poll 之間撞正撳停會漏一次，窗口得幾百 ms，接受。）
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
    ytRenderList();
  } else if (res.source === "local") {
    if (sharedActiveSource !== "radio") sharedActiveSource = "local";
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

// ---------------- random filler action toggle ----------------

function musicRefreshFillerToggle() {
  Alpha2Api.audioLocalMusicFillerActionGet().then(function (res) {
    if (!res.ok) return;
    musicApplyFillerToggleUi(res.enabled);
  });
}

function musicSetFillerActionEnabled(enabled) {
  Alpha2Api.audioLocalMusicFillerActionSet( { enabled: enabled ? "true" : "false" }).then(function (res) {
    if (!res.ok) return;
    musicApplyFillerToggleUi(res.enabled);
  });
}

function musicApplyFillerToggleUi(enabled) {
  const checkbox = document.getElementById("musicFillerToggle");
  const label = document.getElementById("musicFillerStateLabel");
  if (checkbox) checkbox.checked = !!enabled;
  if (label) label.textContent = enabled ? t("music_filler_on") : t("music_filler_off");
}

// ---------------- disco LED toggle ----------------
// 同隨機動作一樣：後端 prefs 持久化，唔開瀏覽器都記得；推燈本身後端跑。

function musicRefreshDiscoToggle() {
  Alpha2Api.audioLocalMusicDiscoGet().then(function (res) {
    if (!res.ok) return;
    musicDiscoEnabled = !!res.enabled;
    musicApplyDiscoToggleUi(musicDiscoEnabled);
  });
}

function musicSetDiscoEnabled(enabled) {
  Alpha2Api.audioLocalMusicDiscoSet({ enabled: enabled ? "true" : "false" }).then(function (res) {
    if (!res.ok) return;
    musicDiscoEnabled = !!res.enabled;
    musicApplyDiscoToggleUi(musicDiscoEnabled);
  });
}

function musicApplyDiscoToggleUi(enabled) {
  const checkbox = document.getElementById("musicDiscoToggle");
  const label = document.getElementById("musicDiscoStateLabel");
  if (checkbox) checkbox.checked = !!enabled;
  if (label) label.textContent = enabled ? t("music_disco_on") : t("music_disco_off");
}

// ---------------- equalizer ----------------
// 後端 prefs 持久化（唔開瀏覽器都記得）；推桿行 dB（後端 mB÷100），
// preset 表喺後端 MusicEq，band 數／頻率／範圍全部跟 eq/get 動態起。
let musicEqState = null; // 最後一次 eq/get|cfg 回包
let musicEqPushTimer = null;

const MUSIC_EQ_PRESETS = ["normal", "classical", "dance", "rock", "jazz", "pop", "bass", "treble", "custom"];

function musicEqPresetLabel(name) {
  const s = t("music_eq_preset_" + name);
  return (s && s.indexOf("music_eq_preset_") !== 0) ? s : name;
}

function musicRefreshEq() {
  Alpha2Api.audioLocalMusicEqGet().then(function (res) {
    if (!res || !res.ok) return;
    // 無開關掣：預設開。後端舊 pref 仲係關（或第一版預設關留低）即推返開，
    // 之後播歌自動係標準 preset flat（除非用戶之前揀過其他 preset，有就跟）。
    if (!res.enabled) {
      Alpha2Api.audioLocalMusicEqSet({ enabled: "true" }).then(function (res2) {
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
  Alpha2Api.audioLocalMusicEqSet({ preset: preset }).then(function (res) {
    if (!res || !res.ok) return;
    musicEqState = res;
    musicRenderEq();
  });
}

function musicRenderEq() {
  const row = document.getElementById("musicEqRow");
  const bandsBox = document.getElementById("musicEqBands");
  const unsupported = document.getElementById("musicEqUnsupported");
  if (!row || !musicEqState) return;
  if (!musicEqState.supported) {
    // 後端 latch 證實過真係無 EQ：成列收起，唔阻位。
    row.style.display = "none";
    if (bandsBox) bandsBox.classList.remove("on");
    return;
  }
  row.style.display = "";
  const presetBox = document.getElementById("musicEqPreset");
  if (presetBox) {
    presetBox.innerHTML = "";
    MUSIC_EQ_PRESETS.forEach(function (p) {
      const btn = document.createElement("button");
      btn.type = "button";
      // 同電台快搜同一隻方鍵（secondary），選中加藍。
      btn.className = "secondary eq-preset-sq" + (p === musicEqState.preset ? " selected" : "");
      btn.dataset.preset = p;
      btn.textContent = musicEqPresetLabel(p);
      btn.onclick = function () { musicSetEqPreset(p); };
      presetBox.appendChild(btn);
    });
  }
  if (unsupported) unsupported.style.display = musicEqState.bandsKnown ? "none" : "";
  // Curve 直拖：band 數未知唔起，preset 掣照用得。推桿列已拆（定案：淨 curve）。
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
  musicEqCurveDb = [];
  for (let i = 0; i < bands.length; i++) {
    let v = 0;
    try { v = Math.round(bands[i].levelMb / 100); } catch (e) {}
    musicEqCurveDb.push(v);
  }
  musicEqHookCurvePointer();
  musicEqDrawCurve();
}

// Curve 直拖即時態（唔經後端，拖嗰下就變；送後端行 debounce／放手即送）。
let musicEqCurveDb = [];
let musicEqCurveMinDb = -15;
let musicEqCurveMaxDb = 15;
let musicEqDragBand = -1;

// 二合一 x 軸：後端 bin 序（0-24），唔係真 log 頻率。
// 點解：後端 24 bins 係 (b/24)^2 疏密分佈，真 log 位擺會低頻縮成碎條、高頻一嚿嚿
// （實測 7 條塞 8% 闊，睇唔到）。全幅統一用 bin 序：柱均闊，curve 點企返自己
// 頻率對應嘅 bin 位——同 x 位永遠對齊，唔會再錯位。
// 頻率→bin 位（同後端 buildMusicSpectrumBinMap 同一條式：
// 真 log 均分 40Hz-16kHz，b = 24*log(f/40)/log(400)，夾實 0-24）。
function musicFreqBin(fHz) {
  const fr = Math.log(Math.max(40.0001, Math.min(15999.999, fHz)) / 40) / Math.log(400);
  return Math.max(0, Math.min(24, 24 * fr));
}

// 色跟 x 位（bin 序）：同 x 同色，柱同點永遠對得上。
function musicFreqHue(fHz) {
  return Math.round(120 * (1 - musicFreqBin(fHz) / 24));
}

function musicEqBandHex(bi, n) {
  const bands = (musicEqState && musicEqState.bands) || [];
  const f = (bands[bi] && bands[bi].freqHz > 0) ? bands[bi].freqHz : 20;
  return "hsl(" + musicFreqHue(f) + ",90%,40%)";
}

// Curve 座標（draw＋hit test 共用，唔好各自計兩套）。
function musicEqCurveGeom(w, h) {
  const lo = musicEqCurveMinDb, hi = musicEqCurveMaxDb;
  return {
    // curve x 同柱共用 bin 序（唔係 log 頻率）：X(f)＝個頻率對應邊個 bin 位。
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
        try { musicEqDrawCurve(); } catch (e) {}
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
    // 放手即送（唔等多 400ms；debounce 有剩一齊清，唔好送兩次）。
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
  musicEqDrawCurve();
  musicEqSchedulePush();
}

function musicEqSchedulePush() {
  if (musicEqPushTimer) clearTimeout(musicEqPushTimer);
  musicEqPushTimer = setTimeout(musicEqPushLevels, 400);
}

let musicEqResizeHooked = false;

// 頻響 curve 重畫＝成幅二合一重畫（柱用現 smooth 值，無就全平；curve 用即時拖值）。
function musicEqDrawCurve() {
  try {
    const n = musicSpectrumSmooth.length || 0;
    musicDrawSpectrum(n > 0 ? musicSpectrumSmooth : null);
  } catch (e) {}
}

/** 二合一上面嗰層：grid＋curve＋fill＋handle（由 musicDrawSpectrum 調用）。 */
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
    let accent = "#2563eb";
    try {
      const a = getComputedStyle(document.documentElement).getPropertyValue("--accent");
      if (a && a.trim()) accent = a.trim();
    } catch (e) {}
    ctx.lineWidth = 1;
    if (0 >= minDb && 0 <= maxDb) {
      ctx.strokeStyle = "rgba(0,0,0,0.35)";
      ctx.beginPath(); ctx.moveTo(0, Y(0)); ctx.lineTo(w, Y(0)); ctx.stroke();
    }
    ctx.strokeStyle = "rgba(0,0,0,0.12)";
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
    // Catmull-Rom（index 參數，log-x 已經喺 X 入面）。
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
    // 0dB 以下淡填（有色先係 EQ 郁過嘅位）。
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
    // 5 粒 handle：band 色波＋dB 數（直拖用，hit 半徑 26px 見 hook）。
    try {
      ctx.font = "11px sans-serif";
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
        ctx.strokeStyle = "#222";
        ctx.stroke();
        const label = (musicEqCurveDb[i] > 0 ? "+" : "") + musicEqCurveDb[i];
        ctx.fillStyle = "#333";
        const ly = cy - 14 < 10 ? cy + 22 : cy - 14;
        ctx.fillText(label, cx, ly);
        const fl = bands[i].freqHz >= 1000 ? (bands[i].freqHz / 1000) + "k" : "" + bands[i].freqHz;
        ctx.fillStyle = "#888";
        ctx.fillText(fl, cx, h - 4);
      }
    } catch (e) {}
  } catch (e) {}
}

function musicEqPushLevels() {
  musicEqPushTimer = null;
  const bands = (musicEqState && musicEqState.bands) || [];
  if (bands.length === 0 || musicEqCurveDb.length !== bands.length) return;
  const mbs = [];
  for (let i = 0; i < bands.length; i++) mbs.push(musicEqCurveDb[i] * 100);
  Alpha2Api.audioLocalMusicEqSet({ levels: mbs.join(",") }).then(function (res) {
    if (!res || !res.ok) return;
    musicEqState = res;
    // 推緊桿唔 rebuild（會打斷拖曳），淨同步 preset 藍掣（已轉 custom）。
    musicEqMarkPresetSelected(res.preset);
  });
}

function musicEqMarkPresetSelected(preset) {
  const presetBox = document.getElementById("musicEqPreset");
  if (!presetBox) return;
  const btns = presetBox.querySelectorAll(".eq-preset-sq");
  for (let i = 0; i < btns.length; i++) {
    if (btns[i].dataset.preset === preset) btns[i].classList.add("selected");
    else btns[i].classList.remove("selected");
  }
}

// 中英切換：動態起嘅 preset 藍掣逐粒重標（唔 rebuild，推桿位唔郁）；
// 順手將搬咗去「播放中」嗰行嘅隨機動作／節奏燈狀態字（開／On）一齊轉
// （呢兩個之前淨係撳嗰陣先 t()，切語言會留舊字）。
function musicEqApplyUiLanguage() {
  try {
    const presetBox = document.getElementById("musicEqPreset");
    if (presetBox) {
      const btns = presetBox.querySelectorAll(".eq-preset-sq");
      for (let i = 0; i < btns.length; i++) {
        if (btns[i].dataset.preset) btns[i].textContent = musicEqPresetLabel(btns[i].dataset.preset);
      }
    }
    const fillerToggle = document.getElementById("musicFillerToggle");
    const fillerLabel = document.getElementById("musicFillerStateLabel");
    if (fillerToggle && fillerLabel) {
      fillerLabel.textContent = fillerToggle.checked ? t("music_filler_on") : t("music_filler_off");
    }
    const discoToggle = document.getElementById("musicDiscoToggle");
    const discoLabel = document.getElementById("musicDiscoStateLabel");
    if (discoToggle && discoLabel) {
      discoLabel.textContent = discoToggle.checked ? t("music_disco_on") : t("music_disco_off");
    }
  } catch (e) {}
}

// ---------------- drag & drop import ----------------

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
      if (statusEl) statusEl.textContent = t("music_upload_done");
      musicRefreshList();
      return;
    }
    const file = files[index];
    index++;
    if (statusEl) {
      statusEl.textContent = t("music_upload_uploading") + " (" + index + "/" + files.length + ") " + file.name;
    }
    clearError();
    // 面板 token：啟用中 /upload/music 要驗（Bearer header 主，見 PanelAuth；同 api() 系列一樣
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
      if (statusEl) statusEl.textContent = t("music_upload_failed") + ": " + file.name;
      uploadNext();
    });
  }

  uploadNext();
}

