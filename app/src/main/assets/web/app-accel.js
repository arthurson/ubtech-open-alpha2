// Open Alpha2 — client logic (app-accel.js)
// 內容: 加速度計/聲納圖表、頭部降噪、UUID 查詢。
// 全部檔案共用 window/global scope (沒有用 ES module), 載入順序由 index.html 的
// <script src="..."> 順序決定 - 詳見 index.html 頭那段 comment。

// ---------------- 加速度計：開關＋即時 X/Y/Z 圖表 ----------------
//
// 讀數以「accel」WebSocket 事件到達（由 MainActivity 的
// onSensorChanged 發布——見下方 appendLog() 的配套處理），而不是
// 這裡任何 API 呼叫的回應——accelerometer/set 只在伺服器端開／關該資料饋送。
// 用戶端保留 ACCEL_HISTORY_LEN 個取樣，並在
// 每次有新取樣到達時，於普通 2D canvas 上重繪（不使用圖表函式庫）。

const ACCEL_HISTORY_LEN = 150;
const ACCEL_RANGE = 12; // ±12 m/s^2 涵蓋重力（±9.8）加上運動的餘裕
let accelHistory = []; // [{x,y,z}, ...], oldest first

// 測距儀障礙物歷史，由「sonar_obstacle」WebSocket 事件驅動（每當
// CHES_SEND_OBSTACLE 幀到達時，由 MainActivity#handleChestObstacleFrame
// 觸發）。畫成階梯圖：1 = 觸發，0 = 解除，並將目前的門檻畫成參考線，讓你
// 能目視確認讀數與滑桿所要求的相符。
const SONAR_HISTORY_LEN = 150;
let sonarHistory = []; // [{triggered: bool}, ...], oldest first
let sonarThresholdCm = 30; // 與滑桿同步；另存為獨立變數，因為 configureSonar()
                            // 會在放開時立即更新它，早於任何伺服器往返

// Alpha2 PIR 感應器指示燈, 由 "alpha2_pir_state" WebSocket event 驅動 (見
// RobotEventReceiver.java 的 CHEST_ACTION case)。僅反映最新一個 broadcast 的
// 狀態 (紅/綠燈), 不理獨立的「警示反應」(LED+鈴聲) 開關現在開不開 (見
// MainActivity#alpha2SetPirAlertEnabled()), 等你就算警示反應關了都看得到
// broadcast 有沒有到。
function onAlpha2PirState(data) {
  const triggered = !!data.triggered;
  const indicator = document.getElementById("alpha2PirIndicator");
  if (indicator) {
    indicator.className = "pir-indicator " + (triggered ? "pir-indicator-triggered" : "pir-indicator-clear");
  }
}

function toggleAccelerometer() {
  const on = document.getElementById("accelToggle").checked;
  const hint = document.getElementById("accelHint");
  setStatusMessage(hint, on ? t("accel_turning_on_hint") : "", on ? "info" : "");
  // 普通的 Android SensorManager，不由 AIDL 後端自己實作——不論機器人 SDK
  // 版本為何，都是同一個實體 IMU。
  return Alpha2Api.accelerometerSet( { on: String(on) }).then(function (json) {
    if (!json.ok) {
      document.getElementById("accelToggle").checked = false;
      setStatusMessage(hint, json.error || t("accel_turn_on_failed_hint"), "err");
      return json;
    }
    // 成功即跟後端 echo 對一次（與 mapping toggle／別頁改過都不會不對）。
    try {
      const el = document.getElementById("accelToggle");
      if (el && el.checked !== !!json.enabled) el.checked = !!json.enabled;
    } catch (e) {}
    if (!on) {
      accelHistory = [];
      drawAccelChart();
      document.getElementById("accelXVal").textContent = "-";
      document.getElementById("accelYVal").textContent = "-";
      document.getElementById("accelZVal").textContent = "-";
      setStatusMessage(hint, "", "");
    } else {
      setStatusMessage(hint, t("accel_move_hint"), "info");
    }
    return json;
  });
}

// 入頁同步：讀回加速度計實際開關（mapping toggle 改過都會對回）。
function syncAccelToggle() {
  return Alpha2Api.accelerometerGet().then(function (json) {
    if (!json || !json.ok) return json;
    const el = document.getElementById("accelToggle");
    if (el) el.checked = !!json.enabled;
    return json;
  }).catch(function () { return null; });
}

// 每當「accel」WebSocket 事件到達時，由 appendLog() 呼叫。只負責顯示讀數
// ＋圖表——任何「對」加速度計資料作出反應的事（LED 顏色、觸發動作等）都留
// 給建立在此資料之上的 Blockly 程式／index.html 範例，而不是寫死在這裡。
// 見 blockly-toolbox.js 的「傾側控制頭/眼LED」範例，以及 index.html 的跌
// 倒偵測範例腳本。
function onAccelSample(data) {
  document.getElementById("accelXVal").textContent = data.x.toFixed(2);
  document.getElementById("accelYVal").textContent = data.y.toFixed(2);
  document.getElementById("accelZVal").textContent = data.z.toFixed(2);
  accelHistory.push(data);
  if (accelHistory.length > ACCEL_HISTORY_LEN) {
    accelHistory.shift();
  }
  drawAccelChart();
}

// 圖表顏色跟介面主題（光／暗）切換；用 CSS token 讀唔到就 fallback。
function chartThemeColors() {
  const dark = document.documentElement.getAttribute("data-theme") === "dark";
  let border = "";
  try { border = getComputedStyle(document.documentElement).getPropertyValue("--border").trim(); } catch (e) {}
  if (dark) {
    return {
      grid: border || "#273343",
      threshold: "#c084fc",
      sonarLine: "#f472b6",
      x: "#f87171",
      y: "#4ade80",
      z: "#6aa9ff",
    };
  }
  return {
    grid: border || "#e2e6ec",
    threshold: "#a855f7",
    sonarLine: "#db2777",
    x: "#dc2626",
    y: "#16a34a",
    z: "#3b7dff",
  };
}

function drawSonarChart() {
  const canvas = document.getElementById("sonarChart");
  if (!canvas) return;
  const cssWidth = canvas.clientWidth || 900;
  const cssHeight = canvas.clientHeight || 160;
  const dpr = window.devicePixelRatio || 1;
  if (canvas.width !== cssWidth * dpr || canvas.height !== cssHeight * dpr) {
    canvas.width = cssWidth * dpr;
    canvas.height = cssHeight * dpr;
  }
  const ctx = canvas.getContext("2d");
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  const w = cssWidth, h = cssHeight;
  ctx.clearRect(0, 0, w, h);
  const colors = chartThemeColors();

  // 階梯圖：y=0（底部）= 解除，y=1（頂部）= 觸發。
  const topY = h * 0.15, bottomY = h * 0.85;

  // 在解除／觸發水位畫格線作為參考。
  ctx.strokeStyle = colors.grid;
  ctx.lineWidth = 1;
  [topY, bottomY].forEach(function (py) {
    ctx.beginPath();
    ctx.moveTo(0, py);
    ctx.lineTo(w, py);
    ctx.stroke();
  });

  // 門檻參考線（虛線），標示目前的公分設定——純屬資訊用途，因為實際的觸發／
  // 解除線是由感測器本身回傳，而非在用戶端計算。
  ctx.save();
  ctx.strokeStyle = colors.threshold;
  ctx.setLineDash([4, 4]);
  ctx.lineWidth = 1.5;
  const midY = (topY + bottomY) / 2;
  ctx.beginPath();
  ctx.moveTo(0, midY);
  ctx.lineTo(w, midY);
  ctx.stroke();
  ctx.restore();
  ctx.fillStyle = colors.threshold;
  ctx.font = "11px " + uiFontFamily();
  ctx.fillText(t("sonar_threshold_label", { n: sonarThresholdCm }), 6, midY - 6);

  if (sonarHistory.length < 2) return;

  ctx.strokeStyle = colors.sonarLine;
  ctx.lineWidth = 1.8;
  ctx.beginPath();
  sonarHistory.forEach(function (sample, i) {
    const px = (i / (SONAR_HISTORY_LEN - 1)) * w;
    const py = sample.triggered ? topY : bottomY;
    if (i === 0) {
      ctx.moveTo(px, py);
    } else {
      // 階梯式（非斜線）轉換：先在前一水位畫水平線段到此取樣的 x，若狀態改變再
      // 垂直跳變。
      const prevPy = sonarHistory[i - 1].triggered ? topY : bottomY;
      ctx.lineTo(px, prevPy);
      ctx.lineTo(px, py);
    }
  });
  ctx.stroke();
}

function drawAccelChart() {
  const canvas = document.getElementById("accelChart");
  if (!canvas) return;
  // 使 canvas 的繪圖緩衝區大小與其在螢幕上的實際 CSS 尺寸一致（它會隨響應
  // 式版面而變——見 style.css 的 @media 規則），否則在 CSS 將固定屬性大小的
  // canvas 縮小的窄螢幕上，圖表會模糊／比例錯誤。
  const cssWidth = canvas.clientWidth || 900;
  const cssHeight = canvas.clientHeight || 180;
  const dpr = window.devicePixelRatio || 1;
  if (canvas.width !== cssWidth * dpr || canvas.height !== cssHeight * dpr) {
    canvas.width = cssWidth * dpr;
    canvas.height = cssHeight * dpr;
  }
  const ctx = canvas.getContext("2d");
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  const w = cssWidth, h = cssHeight;
  ctx.clearRect(0, 0, w, h);

  // 零線＋幾條格線作為刻度參考。
  const colors = chartThemeColors();
  ctx.strokeStyle = colors.grid;
  ctx.lineWidth = 1;
  [-ACCEL_RANGE / 2, 0, ACCEL_RANGE / 2].forEach(function (gy) {
    const py = h / 2 - (gy / ACCEL_RANGE) * h;
    ctx.beginPath();
    ctx.moveTo(0, py);
    ctx.lineTo(w, py);
    ctx.stroke();
  });

  if (accelHistory.length < 2) return;

  function plot(key, color) {
    ctx.strokeStyle = color;
    ctx.lineWidth = 1.8;
    ctx.beginPath();
    accelHistory.forEach(function (sample, i) {
      const px = (i / (ACCEL_HISTORY_LEN - 1)) * w;
      const clamped = Math.max(-ACCEL_RANGE, Math.min(ACCEL_RANGE, sample[key]));
      const py = h / 2 - (clamped / ACCEL_RANGE) * (h / 2);
      if (i === 0) ctx.moveTo(px, py); else ctx.lineTo(px, py);
    });
    ctx.stroke();
  }
  plot("x", colors.x);
  plot("y", colors.y);
  plot("z", colors.z);
}

// 主題切換時重畫圖表（格線／曲線顏色跟新主題）。
window.addEventListener("themechange", function () {
  try { drawSonarChart(); } catch (e) {}
  try { drawAccelChart(); } catch (e) {}
});

// ---------------- 頭部／其他 ----------------

function requestUuid() {
  document.getElementById("uuidOut").innerHTML = t("uuid_querying_hint");
  // 後端 misc/request_uuid 經 chest cmd55 直讀, HTTP response
  // 會順手附帶 {"ok":true,"uuid":"..."} (見 MainActivity)。這裡兩個都接: HTTP 有 uuid 就立即顯示 (不用等 WS);
  // WS event 照舊經 appendLog() -> uuidUpdateCard() 更新一次 (同一個值, 冪等)。
  // HTTP ok:false 就顯示錯誤, 不再永久停在「查詢中」。
  return Alpha2Api.miscRequestUuid().then(function (res) {
    if (res && res.uuid) {
      var clean = String(res.uuid).replace(/[^A-Za-z0-9\-_]/g, "").trim();
      if (clean) {
        document.getElementById("uuidOut").textContent = clean;
        if (typeof uuidUpdateCard === "function") uuidUpdateCard(clean);
        return res;
      }
    }
    if (res && res.ok === false && res.error) {
      document.getElementById("uuidOut").textContent = "❌ " + res.error;
    }
    // ok:true 但沒有 uuid (舊版後端) / 還正在等 WS event: 保持「查詢中」,
    // WS event 到了 appendLog 會更新。
    return res;
  });
}

// ---------------- UUID card 開關 ---------------------------
// 高風險操作 (直接寫 chest EEPROM), 預設收起內容, 用戶要自己揭開先看到/用到。
// 沒有用 localStorage 記住狀態 — 每次進入這個 tab / 重新整頁都預設關閉, 避免
// 手快快留了開著沒有為意。

function uuidCardToggle(btn) {
  return toggleDisclosure(btn, "uuidCardBody", "uuidCardDisabledHint");
}

// ---------------- UUID card -----------------------
// 顯示 UUID + QR code (離線生成, app-qr.js) + 更改 ID (cmd54 寫入 chest EEPROM,
// server 端 misc/set_uuid)。QR 內容就是 robotSeq=<ID>, 與官方 app 個 bind QR
// 一致。
//
// 輸入框常駐, 打字時 (oninput) 即時在同一個 uuidQrCanvas 換上
// 新 QR 做預覽 (未寫入 EEPROM); 按「寫入 EEPROM」才真正發送cmd54。輸入框留空
// 時, canvas 顯示現有已知的 UUID (uuidCardLast)。

let uuidCardLast = null;

function uuidUpdateCard(uuid) {
  uuidCardLast = uuid;
  const val = document.getElementById("uuidCardValue");
  if (val) val.textContent = uuid || "-";
  const status = document.getElementById("uuidWriteStatus");
  if (status && uuid) setStatusMessage(status, t("uuid_write_done_prefix") + uuid, "info");
  // 輸入框有內容時代表用戶正正在打新 ID 做預覽 — 不要用查詢回來的舊值覆蓋個
  // 預覽 QR; 輸入框空白先顯示現有 UUID 個 QR。
  const input = document.getElementById("uuidNewInput");
  if (!input || !input.value.trim()) {
    uuidDrawQr(uuid);
  }
}

// 純畫 QR, 不改 uuidCardLast/status — 給 uuidUpdateCard() 與
// uuidOnInputChange() 共用。
function uuidDrawQr(uuid) {
  const canvas = document.getElementById("uuidQrCanvas");
  if (canvas && uuid) {
    try {
      // QR 內容是 robotSeq=<ID> 不是僅 ID (用戶實測官方格式)。
      qrDrawToCanvas(canvas, "robotSeq=" + uuid);
    } catch (e) {
      showError("QR", e);
    }
  }
}

// 打新 ID 時即時在同一個 uuidQrCanvas 預覽新 QR。純前端運算, 未寫入 EEPROM — 落 EEPROM 要另外按
// 「寫入 EEPROM」(uuidWriteNew())。輸入清空回顯示現有 UUID。
function uuidOnInputChange() {
  const input = document.getElementById("uuidNewInput");
  const hint = document.getElementById("uuidQrHint");
  const v = input ? input.value.trim() : "";
  if (!v) {
    uuidDrawQr(uuidCardLast);
    if (hint) hint.setAttribute("data-i18n", "uuid_qr_hint"), hint.textContent = t("uuid_qr_hint");
    return;
  }
  if (!/^[A-Za-z0-9\-_]{1,31}$/.test(v)) {
    if (hint) hint.removeAttribute("data-i18n"), hint.textContent = t("uuid_preview_invalid");
    return;
  }
  uuidDrawQr(v);
  if (hint) hint.removeAttribute("data-i18n"), hint.textContent = t("uuid_preview_hint_short");
}

// 隨機碼產生器。在已知合法的編號範圍
// BAF006UBT10000001 ~ BAF006UBT10000504 之間隨機選一個, 填入輸入框並觸發
// QR 預覽 — 只填好輸入框, 不會自動寫入, 用戶要自己按「寫入 EEPROM」
// 確認才會真正寫入 EEPROM。
function uuidGenerateRandom() {
  const min = 10000001;
  const max = 10000504;
  const n = min + Math.floor(Math.random() * (max - min + 1));
  const id = "BAF006UBT" + String(n);
  const input = document.getElementById("uuidNewInput");
  if (input) {
    input.value = id;
    uuidOnInputChange();
  }
}

function uuidWriteNew() {
  const input = document.getElementById("uuidNewInput");
  const status = document.getElementById("uuidWriteStatus");
  const v = input ? input.value.trim() : "";
  if (!/^[A-Za-z0-9\-_]{1,31}$/.test(v)) {
    setStatusMessage(status, t("uuid_write_invalid"), "err");
    return;
  }
  if (!confirm(t("uuid_write_confirm") + "\n\n" + v)) return;
  setStatusMessage(status, t("uuid_write_writing"), "info");
  Alpha2Api.miscSetUuid( { value: v }).then(function (res) {
    if (!res.ok) {
      setStatusMessage(status, t("uuid_write_failed") + ": " + (res.error || "?"), "err");
      return;
    }
    setStatusMessage(status, t("uuid_write_wrote") + v +
        " — " + t("uuid_write_restart_hint"), "ok");
    // 寫入成功立即將輸入框清空, 主顯示/QR 轉回做「已寫入的新值」— 等用戶看到
    // 個 flow 已經去到下一步 (reboot), 而不是還停在「正在預覽」的狀態。
    if (input) input.value = "";
    const hint = document.getElementById("uuidQrHint");
    if (hint) hint.setAttribute("data-i18n", "uuid_qr_hint"), hint.textContent = t("uuid_qr_hint");
    uuidCardLast = v;
    const val = document.getElementById("uuidCardValue");
    if (val) val.textContent = v;
    uuidDrawQr(v);
    // 注意: alpha2services 會 cache 開機時讀到的 SN, 立即 request_uuid 可能還
    // 顯示舊值 — 要重啟 alpha2services (或者重開機) 才會由 EEPROM 重新讀。
  });
}

function uuidCopyId() {
  const v = uuidCardLast || "";
  const status = document.getElementById("uuidWriteStatus");
  if (!v) return;
  function done() {
    if (status) {
      setStatusMessage(status, t("uuid_copied"), "ok");
      setTimeout(function () {
        if (status) setStatusMessage(status, t("uuid_write_done_prefix") + uuidCardLast, "info");
      }, 1500);
    }
  }
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(v).then(done).catch(function () { uuidCopyFallback(v, done); });
  } else {
    uuidCopyFallback(v, done);
  }
}

function uuidCopyFallback(text, done) {
  const ta = document.createElement("textarea");
  ta.value = text;
  ta.style.position = "fixed";
  ta.style.opacity = "0";
  document.body.appendChild(ta);
  ta.select();
  try {
    document.execCommand("copy");
    done();
  } catch (e) {
    showError("copy", e);
  }
  document.body.removeChild(ta);
}

