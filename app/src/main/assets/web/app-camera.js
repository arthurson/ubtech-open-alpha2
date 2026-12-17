// Open Alpha2 — client logic (app-camera.js)
// 內容: 相機直播、影相、錄影、拖拽準星頭部瞄準。
// 全部檔案共用 window/global scope (沒有用 ES module), 載入順序由 index.html 的
// <script src="..."> 順序決定 - 詳見 index.html 頭那段 comment。


// ---------------- 相機：MJPEG 即時串流 ----------------
//
//伺服器持續開著相機（CameraController），並以 multipart/x-mixed-replace
//MJPEG 在 GET /stream/camera 推送預覽幀——瀏覽器的 <img> 標籤原生就能將
//其呈現為即時畫面，不需要 JS 輪詢迴圈，幀率為相機驅動程式實際送出的任何
//幀率（真正的預覽幀，而不是每幀一次 capture()/release() 週期，因此可達
//到驅動程式原生約 30fps，而不會被開／關往返所限制）。
//
//重新連線僅依賴 <img> 的 onerror 事件，瀏覽器在 multipart 連線真的中斷
//時（伺服器重啟、相機錯誤、網路中斷）確實會觸發它。這裡刻意沒有獨立的
//「停滯」計時器：onload 只在初始連線時觸發一次，而且在任何主流瀏覽器中
//都「不會」對每個 MJPEG 部分重新觸發——建立在「自上次 onload 以來的時間」
//之上的計時器，會把每個健康的、仍在串流的連線在數秒後誤判為停滯，並強制
//重新連線，而每次重新連線都會重新開啟相機，使有效幀率又掉回完整開／關週
//期所需的成本。

let cameraLiveRunning = false;
let fpsPollTimer = null;
// webcam 數位變焦 x1-x5
let cameraZoom = 1.0;
let cameraZoomHardwareSupported = false;

function cameraElements() {
  return {
    viewport: document.getElementById("cameraViewport"),
    placeholder: document.getElementById("cameraPlaceholder"),
    badge: document.getElementById("cameraLiveBadge"),
    btn: document.getElementById("cameraToggleBtn"),
    hint: document.getElementById("cameraStatusHint"),
    resolution: document.getElementById("cameraResolution"),
    crosshairPad: document.getElementById("crosshairPad"),
    crosshairMark: document.getElementById("crosshairMark"),
    // 「featureEnabled」是現在同時控制兩個覆蓋層功能（頭部瞄準搖桿面板、麥克
    // 風聆聽耳機 FAB）的單一主核取方塊——在此仍沿用 crosshairToggle 這個名稱，
    // 因為下方所有既有的十字準線拖曳瞄準程式碼已在讀取 els.crosshairToggle。
    crosshairToggle: document.getElementById("featureEnabled"),
    fabRow: document.getElementById("fabRow"),
    micListenFab: document.getElementById("micListenFab"),
  };
}

/** 解析度下拉選單變更時觸發。若串流已在運行，則重新啟動，使新尺寸確實生效
 * （Camera 無法在串流中途調整大小）。若未在運行，目前無事可做——使用者下
 * 次開啟相機時，startCameraLive() 會讀取下拉選單目前的值。 */
function onResolutionChanged() {
  if (cameraLiveRunning) {
    stopCameraLive();
    startCameraLive();
  }
}

// ── 相機縮放 x1-x5 ──
function cameraZoomElements() {
  return {
    slider: document.getElementById("cameraZoom"),
    val: document.getElementById("cameraZoomVal"),
    hint: document.getElementById("cameraZoomHint"),
  };
}
function applyCameraZoomCss(zoom) {
  const els = cameraElements();
  const img = els.viewport ? els.viewport.querySelector("img") : null;
  if (img) {
    const z = Math.max(1.0, Math.min(5.0, parseFloat(zoom) || 1.0));
    img.style.transform = z > 1.01 ? "scale(" + z.toFixed(1) + ")" : "";
    img.style.transformOrigin = "center center";
    // 讓 viewport 保持 overflow:hidden 以裁切放大後的邊緣（見 style.css .camera-viewport）
    img.style.willChange = z > 1.01 ? "transform" : "";
  }
  const els2 = cameraZoomElements();
  if (els2.val) els2.val.textContent = "x" + (parseFloat(zoom)||1.0).toFixed(1);
  if (els2.slider && Math.abs(parseFloat(els2.slider.value) - parseFloat(zoom)) > 0.05) els2.slider.value = zoom;
}
function onCameraZoomInput(val) {
  const z = parseFloat(val) || 1.0;
  cameraZoom = z;
  applyCameraZoomCss(z);
}
async function setCameraZoom(val) {
  const z = Math.max(1.0, Math.min(5.0, parseFloat(val) || 1.0));
  cameraZoom = z;
  applyCameraZoomCss(z);
  try { localStorage.setItem("cameraZoom", String(z)); } catch(e){}
  try {
    const res = await Alpha2Api.cameraZoom({zoom: z});
    if (res && typeof res.hardwareSupported === "boolean") {
      cameraZoomHardwareSupported = res.hardwareSupported;
      const hint = document.getElementById("cameraZoomHint");
      if (hint) {
        const ratio = res.ratios ? res.ratios[Math.min(Math.round((z-1)/4*(res.ratios.length-1)), res.ratios.length-1)] : "?";
        hint.textContent = res.hardwareSupported
          ? t("camera_zoom_hw", { ratio: ratio })
          : t("camera_zoom_sw", { z: z.toFixed(1) });
      }
    }
  } catch(e) {
    // 後端未就緒時僅前端生效，不報錯
  }
}
async function initCameraZoom() {
  let initZ = 1.0;
  try { const s = localStorage.getItem("cameraZoom"); if (s) initZ = parseFloat(s) || 1.0; } catch(e){}
  try {
    const info = await Alpha2Api.cameraZoom({});
    if (info && typeof info.zoom === "number") {
      initZ = info.zoom;
      cameraZoomHardwareSupported = !!info.hardwareSupported;
    } else if (info && typeof info.zoom === "string") {
      initZ = parseFloat(info.zoom) || initZ;
    }
  } catch(e){}
  cameraZoom = Math.max(1.0, Math.min(5.0, initZ));
  const els = cameraZoomElements();
  if (els.slider) els.slider.value = String(cameraZoom);
  applyCameraZoomCss(cameraZoom);
}

function toggleCameraLive() {
  if (cameraLiveRunning) {
    stopCameraLive();
  } else {
    startCameraLive();
  }
}

/** 在伺服器端套用下拉選單所選的「寬x高」解析度，然後（重新）啟動串流。
 * Camera 無法在串流中途變更預覽尺寸，因此即使串流已在運行，也一律走 停止
 * -> 設定解析度 -> 啟動 的流程。 */
async function startCameraLive() {
  const els = cameraElements();
  const placeholder = els.placeholder, badge = els.badge, btn = els.btn, hint = els.hint;

  const [w, h] = (els.resolution ? els.resolution.value : "800x600").split("x").map(Number);
  if (hint) hint.textContent = t("cam_set_res");
  try { await Alpha2Api.cameraResolution( { w: w, h: h }); } catch(e) { if (hint) hint.textContent = t("cam_set_res_fail", { msg: e.message }); return; }

  cameraLiveRunning = true;
  if (btn) {
    btn.textContent = "⏸";
    btn.setAttribute("aria-label", t("cam_live_stop_title"));
    btn.setAttribute("title", t("cam_live_stop_title"));
  }
  if (badge) badge.classList.add("on");
  if (placeholder) placeholder.style.display = "none";
  if (hint) hint.textContent = t("cam_connecting");

  connectCameraStream();
  setupCrosshairIfNeeded();
  updateCrosshairVisibility();
  startFpsPolling();
}

function stopCameraLive() {
  const els = cameraElements();
  const badge = els.badge, btn = els.btn, placeholder = els.placeholder, viewport = els.viewport;
  cameraLiveRunning = false;
  if (mediaRecorder && mediaRecorder.state === "recording") {
    stopRecording(); // 避免對即將被移除的 <img> 進行錄影
  }
  const img = viewport ? viewport.querySelector("img") : null;
  if (img) {
    img.src = ""; // 讓瀏覽器放開仍開著的 multipart 連線
    img.remove();
  }
  if (btn) {
    btn.textContent = "▶";
    btn.setAttribute("aria-label", t("cam_live_start_title"));
    btn.setAttribute("title", t("cam_live_start_title"));
  }
  if (badge) badge.classList.remove("on");
  if (placeholder) {
    placeholder.style.display = "";
    placeholder.textContent = "";
  }
  if (els.hint) els.hint.textContent = "";
  updateCrosshairVisibility();
  stopFpsPolling();
}

// ---------------- 相機：FPS 徽章（右上角）----------------
function startFpsPolling() {
  stopFpsPolling();
  updateFpsBadge();
  fpsPollTimer = setInterval(updateFpsBadge, 1000);
}
function stopFpsPolling() {
  if (fpsPollTimer) {
    clearInterval(fpsPollTimer);
    fpsPollTimer = null;
  }
  const badge = document.getElementById("cameraFpsBadge");
  if (badge) badge.classList.remove("on");
}
function updateFpsBadge() {
  const badge = document.getElementById("cameraFpsBadge");
  if (!badge) return;
  if (!cameraLiveRunning) {
    badge.classList.remove("on");
    return;
  }
  const feat = document.getElementById("featureEnabled");
  if ((feat && !feat.checked) || window.cameraPadViewOn) {
    badge.classList.remove("on");
    return;
  }
  Alpha2Api.cameraFps().then(function (json) {
    if (!json.ok || !json.streaming) {
      badge.classList.remove("on");
      return;
    }
    const fps = typeof json.fps === "number" ? json.fps : parseFloat(json.fps) || 0;
    badge.textContent = fps.toFixed(1) + " FPS";
    badge.classList.add("on");
  }).catch(function () {
    badge.classList.remove("on");
  });
}

// ---------------- 相機：列舉並測試所有解析度 ----------------
async function refreshSupportedSizes() {
  const hint = document.getElementById("supportedSizesHint");
  const sel = document.getElementById("cameraResolution");
  const EXCLUDED = ["176x144","320x240","352x288"];
  try {
    const res = await Alpha2Api.cameraSupportedSizes();
    if (!res.ok) { if (hint) hint.textContent = t("cam_read_fail", { msg: res.error || "" }); return; }
    if (hint) hint.textContent = "Preview: " + (res.preview||[]).join(", ") + " | Picture: " + (res.picture||[]).join(", ") + " | FPS range: " + (res.fpsRanges||[]).join(", ") + " | " + t("cam_current_label") + ": " + res.current;
    if (res.preview && res.preview.length && sel) {
      const cur = sel.value;
      // 過濾掉已取消的低解像度
      const filtered = res.preview.filter(sz => EXCLUDED.indexOf(sz) === -1);
      const list = filtered.length ? filtered : res.preview;
      sel.innerHTML = "";
      list.forEach(function (sz) {
        const opt = document.createElement("option");
        opt.value = sz; opt.textContent = sz;
        if (sz === cur) opt.selected = true;
        sel.appendChild(opt);
      });
      if (!Array.from(sel.options).some(o=>o.selected)) sel.options[0].selected = true;
      // 若當前值是被排除的，強制切到 1280x720
      if (EXCLUDED.indexOf(cur) !== -1) {
        sel.value = "1280x720";
        // 同步到後端
        const [w,h] = "1280x720".split("x").map(Number);
        Alpha2Api.cameraResolution({w:w,h:h});
      }
    }
  } catch (e) { if (hint) hint.textContent = t("cam_read_err", { msg: e.message }); }
}

// ---------------- Camera: 影相並存入 Android (/sdcard/DCIM/Alpha2) ----------------
// 影相後唔再喺相機卡下面 preview；相片統一喺相簿睇（albumRefresh 會即時更新）。
async function buildCameraPhoto9Grid() {
  // 已簡化為單一 4208x3120 按鈕，grid 隱藏，無需動態建
  return;
}
async function capturePhotoAtResolution(w,h,btnEl,isPicture) {
  const hint = document.getElementById("cameraPhoto9Hint");
  const origText = btnEl ? btnEl.innerHTML : "";
  if (btnEl) { btnEl.disabled = true; btnEl.textContent = t("cam_shooting"); }
  const mode = isPicture ? t("cam_mode_picture") : t("cam_mode_snapshot");
  if (hint) hint.textContent = t("cam_shoot_status", { w: w, h: h, mode: mode });
  try {
    // 唔再需要大圖 base64 做 preview，叫後端只存檔（省頻寬／記憶體）。
    const res = isPicture
      ? await Alpha2Api.cameraTakePhotoSave({w:w,h:h,base64:false})
      : await Alpha2Api.cameraSnapshotSave({w:w,h:h});
    if (!res.ok) throw new Error(res.error||"unknown");
    if (hint) hint.textContent = t("cam_saved", { w: w, h: h, path: res.path, bytes: res.bytes || "?" });
    try { Alpha2Api.cameraShutterSound(); } catch(e){}
    try { flashCaptureLed(); } catch(e){}
    try { albumRefresh(); } catch(e){}
  } catch (e) {
    showError(t("cam_photo_ctx", { w: w, h: h }), e);
    if (hint) hint.textContent = t("cam_shoot_fail", { w: w, h: h, msg: e.message });
  } finally {
    if (btnEl) { btnEl.disabled = false; btnEl.innerHTML = origText; }
  }
}

// ---------------- 相機：瀏覽器錄影結果（WebM） ----------------
//
//影相結果唔再經相機卡 preview；下面呢個清單只放瀏覽器 MediaRecorder 錄出嚟嘅
//WebM（機端 mp4 錄影會直接入相簿）。重用 canvas.captureStream 係因為後端冇
//MediaRecorder 管線，見上面「影片錄製」段。

function addCaptureVideoItem(url, filename) {
  const list = document.getElementById("cameraCaptureList");
  if (!list) return;
  const item = document.createElement("div");
  item.className = "capture-item";
  const video = document.createElement("video");
  video.src = url;
  video.controls = true;
  video.muted = true;
  item.appendChild(video);
  const link = document.createElement("a");
  link.href = url;
  link.download = filename;
  link.textContent = t("cam_dl_video");
  item.appendChild(link);
  list.insertBefore(item, list.firstChild);
}

/** 影相一刻頭/眼 LED 白燈閃半秒。"flash" preset 本身會不斷循環閃下去不會自動停
 *  (見 led/head/set 個 p5/p6/p7 timing), 所以要自己計時, 500ms 後主動送回
 *  stop / 或者還原回錄影中/聽聲中那個長開色 (見 restoreBaseLed()) - 不是僅盲目
 *  stop, 否則影相那刻如果剛剛好正在錄影/正在聽聲, 個燈會給這下閃燈永久覆蓋底層長開色。 */
function flashCaptureLed() {
  const headBrightness = document.getElementById("headBrightness").value;
  const eyeBrightness = document.getElementById("eyeBrightness").value;
  Alpha2Api.ledHeadSet( { preset: "flash", color: 7, brightness: headBrightness });
  Alpha2Api.ledEyeSet( { preset: "flash", color: 7, brightness: eyeBrightness });
  setTimeout(restoreBaseLed, 500);
}

/** 取回現在「底層」應該長開的 LED 狀態 - 錄影中(紅) > 聽機械人中(綠) > 沒有(關)。
 *  影相閃燈完之後、或者其他一次性效果完了之後, 用來還原回正確的長開狀態。 */
function restoreBaseLed() {
  const headBrightness = document.getElementById("headBrightness").value;
  const eyeBrightness = document.getElementById("eyeBrightness").value;
  let color = null;
  if (mediaRecorder && mediaRecorder.state === "recording") {
    color = 1; // 紅 - 錄影中
  } else if (micListening) {
    color = 2; // 綠 - 聽機械人中
  }
  if (color === null) {
    Alpha2Api.ledHeadSet( { preset: "stop" });
    Alpha2Api.ledEyeSet( { preset: "stop" });
  } else {
    Alpha2Api.ledHeadSet( { preset: "long", color: color, brightness: headBrightness });
    Alpha2Api.ledEyeSet( { preset: "long", color: color, brightness: eyeBrightness });
  }
}

// ---------------- 相機：影片錄製（用戶端）----------------
//
//伺服器的 CameraController 只會產生單張 JPEG 預覽幀（見其 javadoc：
//「there is no takePicture()/... cycle any more」），背後沒有
//MediaRecorder／基於 Surface 的編碼器管線——在伺服器端新增一個，會以相對
//很小的收益危及可運作的即時串流路徑。因此，錄製改為依計時器將已在運行的
//MJPEG <img> 畫到隱藏的 <canvas> 上，並把 canvas.captureStream() 餵給標
//準的瀏覽器 MediaRecorder，完全在用戶端產生 WebM 檔案。需要即時串流已在
//運行。

let mediaRecorder = null;
let recordChunks = [];
let recordCanvas = null;
let recordDrawTimer = null;

function pickRecorderMimeType() {
  const candidates = ["video/webm;codecs=vp9", "video/webm;codecs=vp8", "video/webm"];
  for (const type of candidates) {
    if (window.MediaRecorder && MediaRecorder.isTypeSupported && MediaRecorder.isTypeSupported(type)) {
      return type;
    }
  }
  return "";
}

function toggleRecording() {
  if (mediaRecorder && mediaRecorder.state === "recording") {
    stopRecording();
  } else {
    startRecording();
  }
}

function startRecording() {
  const hint = document.getElementById("cameraStatusHint");
  if (!cameraLiveRunning) {
    hint.textContent = t("cam_need_open");
    return;
  }
  if (!window.MediaRecorder) {
    hint.textContent = t("cam_no_mediarecorder");
    return;
  }
  const img = cameraElements().viewport.querySelector("img");
  if (!img) {
    hint.textContent = t("cam_no_frame");
    return;
  }

  recordCanvas = document.createElement("canvas");
  recordCanvas.width = img.naturalWidth || 640;
  recordCanvas.height = img.naturalHeight || 480;
  const ctx = recordCanvas.getContext("2d");

  // 每秒約 15 次將目前的 MJPEG 幀重畫到 canvas 上——<img> 本身沒有「onframe」
  // 事件，因此輪詢其目前的點陣圖，是取得供 captureStream() 編碼的幀串流的
  // 唯一方法。
  recordDrawTimer = setInterval(function () {
    if (recordCanvas.width !== (img.naturalWidth || recordCanvas.width)) {
      recordCanvas.width = img.naturalWidth || recordCanvas.width;
      recordCanvas.height = img.naturalHeight || recordCanvas.height;
    }
    try {
      ctx.drawImage(img, 0, 0, recordCanvas.width, recordCanvas.height);
    } catch (e) {
      // 忽略幀交換中途的暫時性繪製；下一個 tick 會成功。
    }
  }, 66);

  const stream = recordCanvas.captureStream(15);
  const mimeType = pickRecorderMimeType();
  recordChunks = [];
  try {
    mediaRecorder = mimeType ? new MediaRecorder(stream, { mimeType: mimeType }) : new MediaRecorder(stream);
  } catch (e) {
    clearInterval(recordDrawTimer);
    showError(t("cam_record_ctx"), e);
    return;
  }
  mediaRecorder.ondataavailable = function (e) {
    if (e.data && e.data.size > 0) recordChunks.push(e.data);
  };
  mediaRecorder.onstop = function () {
    clearInterval(recordDrawTimer);
    recordDrawTimer = null;
    const blob = new Blob(recordChunks, { type: mediaRecorder.mimeType || "video/webm" });
    const url = URL.createObjectURL(blob);
    const filename = "alpha2-video-" + Date.now() + ".webm";
    addCaptureVideoItem(url, filename);
    document.getElementById("cameraStatusHint").textContent = t("cam_rec_stopped");
  };
  mediaRecorder.start();
  document.getElementById("recordFab").classList.add("recording");
  hint.textContent = t("cam_recording");
  setRecordingLed(true);
}

function stopRecording() {
  if (mediaRecorder && mediaRecorder.state !== "inactive") {
    mediaRecorder.stop();
  }
  document.getElementById("recordFab").classList.remove("recording");
  setRecordingLed(false);
}

/** 錄影中頭/眼 LED 長開紅燈, 停止錄影就關回。 */
function setRecordingLed(on) {
  if (on) {
    const headBrightness = document.getElementById("headBrightness").value;
    const eyeBrightness = document.getElementById("eyeBrightness").value;
    Alpha2Api.ledHeadSet( { preset: "long", color: 1, brightness: headBrightness });
    Alpha2Api.ledEyeSet( { preset: "long", color: 1, brightness: eyeBrightness });
  } else {
    Alpha2Api.ledHeadSet( { preset: "stop" });
    Alpha2Api.ledEyeSet( { preset: "stop" });
  }
}

// ---------------- Camera: 機端錄影 mp4 ----------------
// 同上面瀏覽器 toggleRecording 不同：這個是機器人本機經 MediaRecorder 錄影，
// 檔存 /sdcard/DCIM/Alpha2（相簿即見），經手柄映射 video_toggle 都按到。
// 正在錄的時候拍照／改解像度後端會拒（保編碼器），MJPEG 訂閱者會因無新幀超時自斷。
let robotVideoRecording = false;
let robotVideoBusy = false; // robotVideoToggle 重入保護：連按兩下不要發兩個 start/stop

function robotVideoSyncFab() {
  const fab = document.getElementById("robotVideoFab");
  if (fab) fab.classList.toggle("recording", robotVideoRecording);
}

function robotVideoHintDone(json) {
  if (!json || !json.ok) return "";
  const secs = Math.round((json.durationMs || 0) / 1000);
  return t("cam_rrec_done", { path: json.path || "", secs: secs,
    audio: json.hasAudio ? t("cam_audio_yes2") : t("cam_audio_no2") });
}

async function robotVideoToggle() {
  if (robotVideoBusy) return;
  robotVideoBusy = true;
  const hint = document.getElementById("cameraStatusHint");
  try {
    if (robotVideoRecording) {
      const json = await Alpha2Api.cameraVideoStop();
      if (json && json.ok) {
        robotVideoRecording = false;
        robotVideoSyncFab();
        if (hint) hint.textContent = robotVideoHintDone(json);
      } else if (hint) {
        hint.textContent = t("cam_rrec_stop_fail", { msg: (json && json.error) || t("err_unknown") });
      }
    } else {
      const json = await Alpha2Api.cameraVideoStart({});
      if (json && json.ok && json.recording) {
        robotVideoRecording = true;
        robotVideoSyncFab();
        if (hint) hint.textContent = t("cam_rrec_on", { audio: json.hasAudio ? t("cam_audio_yes") : t("cam_audio_no") });
      } else if (hint) {
        hint.textContent = t("cam_rrec_start_fail", { msg: (json && json.error) || t("err_unknown") });
      }
    }
  } catch (e) {
    if (hint) hint.textContent = t("cam_rrec_fail", { msg: e.message });
  } finally {
    robotVideoBusy = false;
  }
}

// ---------------- 相機十字準線：拖曳瞄準頭部控制（舵機 19 水平轉動／20
//俯仰）----
//
//十字準線標記在視口內的位置，線性對應到舵機 19/20 的角度。搖桿面板的中
//心 = 各舵機的原位；將旋鈕往任一方向拖到面板邊緣，就會到達該舵機的最小
//值或最大值。只有拖曳的「結束」（pointerup）會送出 servo/one——拖曳過程
//中持續更新旋鈕在螢幕上的位置以提供視覺回饋，否則每個 pointermove tick
//都會以一個舵機指令灌爆 AIDL 橋接。放開時旋鈕彈回中心，對應實體自動回中
//搖桿的行為。

let crosshairDragging = false;
let crosshairSetupDone = false;
// 搖桿自動回中開關（關閉後鬆手保持角度，不回正）
let joystickAutoReturn = true;

/** axisValue 在 [-1, 1]：-1 = 舵機最小值，0 = 舵機原位，+1 = 舵機最大值。 */
function crosshairAxisToAngle(id, axisValue) {
  const cal = SERVO_CALIBRATION[id];
  if (!cal) return null;
  const span = axisValue >= 0 ? (cal.max - cal.home) : (cal.home - cal.min);
  return clampServoAngle(id, Math.round(cal.home + axisValue * span));
}

function setKnobPosition(nx, ny) {
  const mark = cameraElements().crosshairMark;
  if (!mark) return;
  const clampedNx = Math.max(-1, Math.min(1, nx));
  const clampedNy = Math.max(-1, Math.min(1, ny));
  mark.style.left = (50 + clampedNx * 35) + "%";
  mark.style.top = (50 + clampedNy * 35) + "%";
}

function updateCrosshairVisibility() {
  const els = cameraElements();
  const shouldShow = cameraLiveRunning && els.crosshairToggle && els.crosshairToggle.checked
    && !window.cameraPadViewOn;
  if (els.crosshairPad) {
    els.crosshairPad.classList.toggle("active", shouldShow);
  }
  if (els.fabRow) {
    els.fabRow.classList.toggle("active", shouldShow);
  }
  // 統一風格 — 解像度(左上)、Zoom(相機鍵上)、回中(joystick右)、FPS(右上) 皆為功能鍵內容
  const resWrap = document.getElementById("cameraResolutionWrap");
  if (resWrap) resWrap.style.display = shouldShow ? "block" : "none";
  const resSel = document.getElementById("cameraResolution");
  if (resSel) resSel.disabled = !shouldShow;
  const zoomV = document.getElementById("cameraZoomVertical");
  if (zoomV) zoomV.style.display = shouldShow ? "flex" : "none";
  const zs = document.getElementById("cameraZoom");
  if (zs) zs.disabled = !shouldShow;
  const joyWrap = document.getElementById("joystickAutoReturnWrap");
  if (joyWrap) joyWrap.style.display = shouldShow ? "flex" : "none";
  const jrCb = document.getElementById("joystickAutoReturn");
  if (jrCb) jrCb.disabled = !shouldShow;
  const fpsBadge = document.getElementById("cameraFpsBadge");
  if (fpsBadge) {
    if (!shouldShow) fpsBadge.classList.remove("on");
    else if (cameraLiveRunning) updateFpsBadge();
  }
  // 取消勾選主核取方塊（或停止相機）時，不得讓麥克風聆聽在其 FAB 被隱藏的
  // 情況下悄悄繼續運行——強制將它關閉，使控制狀態永遠與螢幕上實際看到的一致。
  if (!shouldShow) {
    if (micListening) stopMicListen();
  }
}
function joystickAutoReturnToggle() {
  const cb = document.getElementById("joystickAutoReturn");
  joystickAutoReturn = cb ? cb.checked : true;
  try { localStorage.setItem("joystickAutoReturn", joystickAutoReturn ? "1" : "0"); } catch(e){}
  if (joystickAutoReturn) {
    // 開啟自動回中時立即回正（符合「關了再重新開啟會立即回中」預期）
    setKnobPosition(0, 0);
    try {
      const t = (typeof servoTime === 'function' ? servoTime() : 500);
      Alpha2Api.servoOne({id:19, angle: crosshairAxisToAngle(19,0), time: t});
      Alpha2Api.servoOne({id:20, angle: crosshairAxisToAngle(20,0), time: t});
    } catch(e){}
  }
}
function initJoystickAutoReturn() {
  try {
    const v = localStorage.getItem("joystickAutoReturn");
    if (v !== null) joystickAutoReturn = v === "1";
  } catch(e){}
  const cb = document.getElementById("joystickAutoReturn");
  if (cb) cb.checked = joystickAutoReturn;
}

function setupCrosshairIfNeeded() {
  if (crosshairSetupDone) return;
  crosshairSetupDone = true;

  const els = cameraElements();
  const pad = els.crosshairPad;
  if (!pad) return;

  // 節流拖曳在指標移動時實際送出 servo/one 的頻率——pointermove 的觸發速度
  // 可能遠快於 AIDL 橋接（及舵機硬體本身）所能有效跟上的速度。lastSendTime
  // ／pendingTimer 確保最新的位置絕不會被悄悄丟棄：若在冷卻視窗內有移動到
  // 達，就會安排一次尾端呼叫，恰好在冷卻結束時送出，而不是只在下一個移動事
  // 件時才送出（若使用者按住不動，下一個移動事件可能永遠不會來）。
  const SERVO_LIVE_THROTTLE_MS = 120;
  let lastSendTime = 0;
  let pendingTimer = null;

  function sendServoForAxis(nx, ny) {
    const panAngle = crosshairAxisToAngle(19, nx);
    const tiltAngle = crosshairAxisToAngle(20, ny);
    // 使用與舵機分頁相同的移動時間設定（servoTime()）。
    const time = servoTime();
    if (panAngle !== null) Alpha2Api.servoOne( { id: 19, angle: panAngle, time: time });
    if (tiltAngle !== null) Alpha2Api.servoOne( { id: 20, angle: tiltAngle, time: time });
  }

  function sendServoThrottled(nx, ny) {
    const now = Date.now();
    const elapsed = now - lastSendTime;
    if (pendingTimer) {
      clearTimeout(pendingTimer);
      pendingTimer = null;
    }
    if (elapsed >= SERVO_LIVE_THROTTLE_MS) {
      lastSendTime = now;
      sendServoForAxis(nx, ny);
    } else {
      pendingTimer = setTimeout(function () {
        pendingTimer = null;
        lastSendTime = Date.now();
        sendServoForAxis(nx, ny);
      }, SERVO_LIVE_THROTTLE_MS - elapsed);
    }
  }

  function axisFromEvent(evt) {
    const rect = pad.getBoundingClientRect();
    const cx = rect.left + rect.width / 2;
    const cy = rect.top + rect.height / 2;
    const radius = rect.width / 2;
    const nx = (evt.clientX - cx) / radius;
    const ny = (evt.clientY - cy) / radius;
    return { nx: Math.max(-1, Math.min(1, nx)), ny: Math.max(-1, Math.min(1, ny)) };
  }

  function onPointerDown(evt) {
    if (!els.crosshairToggle || !els.crosshairToggle.checked) return;
    crosshairDragging = true;
    const mk = cameraElements().crosshairMark;
    if (mk) mk.classList.add("dragging");
    try { pad.setPointerCapture(evt.pointerId); } catch(e){}
    const { nx, ny } = axisFromEvent(evt);
    setKnobPosition(nx, ny);
    lastSendTime = Date.now();
    sendServoForAxis(nx, ny); // 觸碰按下時立即送出，不節流
    evt.preventDefault();
  }

  function onPointerMove(evt) {
    if (!crosshairDragging) return;
    const { nx, ny } = axisFromEvent(evt);
    setKnobPosition(nx, ny);
    sendServoThrottled(nx, ny);
    evt.preventDefault();
  }

  function onPointerUp(evt) {
    if (!crosshairDragging) return;
    crosshairDragging = false;
    const mk2 = cameraElements().crosshairMark;
    if (mk2) mk2.classList.remove("dragging");
    if (pendingTimer) {
      clearTimeout(pendingTimer);
      pendingTimer = null;
    }
    if (joystickAutoReturn) {
      setKnobPosition(0, 0); // 自動回中，如同實體搖桿
      sendServoForAxis(0, 0); // 立即讓頭部回到原位，不節流
    } else {
      // 關閉自動回中：鬆手保持當前角度，僅結束拖拽狀態，不回正
    }
  }

  pad.addEventListener("pointerdown", onPointerDown);
  pad.addEventListener("pointermove", onPointerMove);
  pad.addEventListener("pointerup", onPointerUp);
  pad.addEventListener("pointercancel", onPointerUp);

  els.crosshairToggle.addEventListener("change", updateCrosshairVisibility);

  // ---- 鍵盤控制：方向鍵 -> 舵機 19/20（水平轉動／俯仰）----
  //
  //重用上方指標拖曳相同的 axisToAngle／節流／旋鈕位置管線，使鍵盤與滑鼠／
  //觸控的手感相同，且彼此永不衝突——按住方向鍵只是另一種把旋鈕「拖」到面板
  //上該方向邊緣的方式，位置為 ARROW_KEY_AXIS 所代表的任何軸值。
  const ARROW_KEY_AXIS = 0.6; // 每次按鍵只做部分偏轉，而非完整的最小／最大值——
                                // 單一按鍵一次只驅動一個方向（不像拖曳可以到達任何對角方向），因此刻意採
                                // 用適中的值，避免頭部每按一下就撞到硬性終點。
  const heldArrowKeys = new Set();

  function arrowKeysToAxis() {
    let nx = 0, ny = 0;
    if (heldArrowKeys.has("ArrowLeft")) nx -= 1;
    if (heldArrowKeys.has("ArrowRight")) nx += 1;
    if (heldArrowKeys.has("ArrowUp")) ny -= 1;
    if (heldArrowKeys.has("ArrowDown")) ny += 1;
    return { nx: nx * ARROW_KEY_AXIS, ny: ny * ARROW_KEY_AXIS };
  }

  function applyArrowKeyState() {
    if (!els.crosshairToggle || !els.crosshairToggle.checked) return;
    const { nx, ny } = arrowKeysToAxis();
    setKnobPosition(nx, ny);
    sendServoThrottled(nx, ny);
  }

  const ARROW_KEYS = ["ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight"];

  els.viewport.addEventListener("keydown", function (evt) {
    if (!els.crosshairToggle || !els.crosshairToggle.checked) return;
    if (ARROW_KEYS.indexOf(evt.key) !== -1) {
      evt.preventDefault(); // 阻止頁面本身因方向鍵而捲動
      if (!heldArrowKeys.has(evt.key)) {
        heldArrowKeys.add(evt.key);
        applyArrowKeyState();
      }
      return;
    }
  });

  els.viewport.addEventListener("keyup", function (evt) {
    if (ARROW_KEYS.indexOf(evt.key) !== -1) {
      heldArrowKeys.delete(evt.key);
      if (heldArrowKeys.size === 0 && !joystickAutoReturn) {
        // 關閉自動回中時，鬆開最後一鍵保持當前角度，不回正
        // 僅清除 dragging 視覺，保留 knob 位置與 servo 角度
      } else {
        applyArrowKeyState(); // 移除這個按鍵後重新計算——現在可能回到 (0,0)
        if (heldArrowKeys.size === 0 && joystickAutoReturn) {
          setKnobPosition(0, 0);
          sendServoForAxis(0, 0); // 立即回到原位，對應 pointerup 的行為
        }
      }
      return;
    }
  });

  // 若視口完全失去鍵盤焦點（Tab 切走、點擊其他地方）而某個按鍵在實體上仍被
  // 按住，對應的 keyup 事件就永遠到不了這個監聽器——沒有這段處理的話，頭部
  // 可能一直卡在「開啟」狀態，直到碰巧有其他事件把它重設。
  els.viewport.addEventListener("blur", function () {
    if (heldArrowKeys.size > 0) {
      heldArrowKeys.clear();
      if (joystickAutoReturn) {
        setKnobPosition(0, 0);
        sendServoForAxis(0, 0);
      }
    }
  });

}

/** （重新）將視口的 <img> 指向全新的 /stream/camera 連線。查詢字串的
 * cache-buster 會強制瀏覽器開啟真正新的 multipart 連線，而不是重用它仍認
 * 為在「載入中」的、可能已死的連線。 */
function connectCameraStream() {
  const els = cameraElements();
  const viewport = els.viewport, hint = els.hint;
  let img = viewport.querySelector("img");
  if (!img) {
    img = document.createElement("img");
    // 阻止瀏覽器原生的「儲存圖片」／「複製圖片」右鍵選單——長按（觸控）或右鍵
    // （桌面）否則會在這個 <img> 上顯示它——該手勢會直接與十字準線面板上的拖
    // 曳瞄準衝突。draggable=false 另外阻止在圖片本身上的點擊拖曳啟動作業系統
    // 層級的「把這張圖片拖出去」操作，若指標剛好在圖片上（面板與圖片重疊於同
    // 一視口區域），那同樣會劫持本該是搖桿面板拖曳的操作。
    img.oncontextmenu = function () { return false; };
    img.draggable = false;
    img.onload = function () {
      // 只在連線首次建立時觸發一次——此處僅用來顯示實際使用的解析度。在主流瀏覽
      // 器中不會對每個 MJPEG 部分再次觸發，因此不作為持續的存活訊號（見上方的
      // 區塊註解）。
      Alpha2Api.cameraInfo( {}).then(function (resp) {
        if (resp && resp.previewWidth) {
          hint.textContent = t("cam_actual_res", { w: resp.previewWidth, h: resp.previewHeight });
        } else {
          hint.textContent = "";
        }
      }).catch(function () {
        hint.textContent = "";
      });
    };
    img.onerror = function () {
      if (!cameraLiveRunning) return;
      hint.textContent = t("cam_stream_retry");
      setTimeout(function () {
        if (cameraLiveRunning) connectCameraStream();
      }, 3000);
    };
    viewport.appendChild(img);
  }
  // 每次重建串流都需重套當前變焦（新 <img> 無舊 transform）
  try { applyCameraZoomCss(cameraZoom); } catch(e){}
  // 面板 token：<img> 設不到 header，鎖機時用 ?panel_token= query fallback（見 PanelAuth）。
  let camUrl = "/stream/camera?t=" + Date.now();
  try {
    const pt = (typeof panelTokenGet === "function") ? panelTokenGet() : "";
    if (pt) camUrl += "&panel_token=" + encodeURIComponent(pt);
  } catch (ign) {}
  img.src = camUrl;
}

// DOMContentLoaded 單次初始化變焦與搖桿回中（不依賴 app-log.js 順序，自身亦可獨立起）
function initCameraUiToggles() { try { initCameraZoom(); } catch(e){} try { initJoystickAutoReturn(); } catch(e){} try { updateCrosshairVisibility(); } catch(e){} try { faceTrackRefreshStatus(); } catch(e){} try { colorTrackRefreshStatus(); } catch(e){} try { objectTrackRefreshStatus(); } catch(e){} try { objectTrackSelectInit(); } catch(e){} }
if (document.readyState === "loading") {
  document.addEventListener("DOMContentLoaded", initCameraUiToggles);
} else {
  initCameraUiToggles();
}

// ---------------- Camera: Android 內置人臉追蹤 ----------------
//
// 後端 FaceTrackCenter（framework FaceDetector，零依賴）：檢到最大一張臉即按
// 偏移步進驅動頭部 19/20（定案預設：步進 17°、死區 0.10、自動間隔 500/100ms，
// 追頭＋ROI 預設開）。前端只剩功能鍵行一個開關＋viewport 綠框 overlay，不做任何
// 影像分析（分析全在機械人端，瀏覽器只畫框）。
// 注意：播動作（UbxPlayer）時請先停追蹤，兩邊與搶頭部舵機會打架。
//
// 卡片已移除（定案收斂），`faceTrackStatusHint` 等設定控件不存在——下面所有
// getElementById 全部有 null-guard，找不到即跳過。

let faceTrackPollTimer = null;
let faceTrackRunning = false;
let faceTrackWalkFollow = false;

function faceTrackRenderBox(json) {
  const box = document.getElementById("faceTrackBox");
  const viewport = document.getElementById("cameraViewport");
  if (!box || !viewport) return;
  if (!json || !json.running || !json.faces || json.fx == null || json.fx < 0) {
    box.classList.remove("on");
    return;
  }
  const rect = objectTrackContentRect() || { left: 0, top: 0, width: viewport.clientWidth, height: viewport.clientHeight };
  const fx = Number(json.fx), fy = Number(json.fy);
  const fw = Number(json.fw) || 0.25, fh = Number(json.fh) || 0.3;
  if (!(fx >= 0 && fx <= 1 && fy >= 0 && fy <= 1)) { box.classList.remove("on"); return; }
  // 中心＋寬高（歸一化）轉 viewport px；img 是 object-fit:contain，簡單按 viewport
  // 全區定位（近似框，調試用，不保證與 MJPEG 像素級對齊）。
  const w = Math.max(24, fw * rect.width);
  const h = Math.max(24, fh * rect.height);
  const left = rect.left + Math.max(0, Math.min(rect.width - w, fx * rect.width - w / 2));
  const top = rect.top + Math.max(0, Math.min(rect.height - h, fy * rect.height - h / 2));
  box.style.left = left + "px";
  box.style.top = top + "px";
  box.style.width = w + "px";
  box.style.height = h + "px";
  box.classList.add("on");
}

function faceTrackRenderStatus(json) {
  const toggle = document.getElementById("faceTrackToggle");
  if (!json || !json.ok) return;
  faceTrackRunning = !!json.running;
  if (toggle && toggle.checked !== faceTrackRunning) toggle.checked = faceTrackRunning;
  faceTrackRenderBox(json);
  // 行走跟隨以後端 config echo 為準（舊版無這個欄位即當關）；共用開關由 trackOptionsUpdate 按當前模式畫。
  faceTrackWalkFollow = !!(json.config && json.config.walkFollow);
  if (json.running) cameraModeEnforce();
  trackOptionsUpdate();
}



async function faceTrackRefreshStatus() {
  try {
    const json = await Alpha2Api.faceTrackStatus();
    faceTrackRenderStatus(json);
    // 開頁時後端已經正在行／其他客戶端（手機、手柄）啟停：按 running 自動開關輪詢，框才會動、不會輪詢到永遠。
    if (json && json.ok) {
      if (json.running && !faceTrackPollTimer) faceTrackStartPolling();
      else if (!json.running && faceTrackPollTimer) faceTrackStopPolling();
    }
  } catch (e) {
    showError(t("face_track_label"), e);
  }
}

function faceTrackStartPolling() {
  faceTrackStopPolling();
  faceTrackPollTimer = setInterval(faceTrackRefreshStatus, 1500);
}

function faceTrackStopPolling() {
  if (faceTrackPollTimer) { clearInterval(faceTrackPollTimer); faceTrackPollTimer = null; }
  const box = document.getElementById("faceTrackBox");
  if (box) box.classList.remove("on");
}

async function faceTrackToggleChanged() {
  const toggle = document.getElementById("faceTrackToggle");
  const on = toggle ? toggle.checked : false;
  try {
    if (on) {
      cameraModeBegin(); // 5選1：開追蹤即關功能鍵／手柄
      // 設定卡已移除：空參數即用後端定案預設（步進 17／死區 0.10／自動 500/100ms，追頭＋ROI 開）。
      const json = await Alpha2Api.faceTrackStart({});
      faceTrackRenderStatus(json);
      if (json && json.ok && json.running) { faceTrackStartPolling(); colorTrackSyncOff(); objectTrackSyncOff(); }
      else if (toggle) toggle.checked = false;
    } else {
      const json = await Alpha2Api.faceTrackStop();
      faceTrackRenderStatus(json);
      faceTrackStopPolling();
      // 停後再讀一次確保框清除
      faceTrackRenderBox({ running: false });
    }
  } catch (e) {
    showError(t("face_track_label"), e);
    if (toggle) toggle.checked = faceTrackRunning;
  }
}

// ---------------- Camera: 純 Java 顏色追蹤 ----------------
//
// 後端 ColorTrackCenter（HSV 閾值＋最大 blob，零依賴）：跟到最大色塊質心即按
// 偏移步進驅動頭部 19/20（定案預設：紅色 hue 335-25°、步進 17°、死區 0.10、
// 自動間隔 200/100ms，追頭預設開）。前端只剩功能鍵行一個開關＋viewport 橙框
// overlay，不做任何影像分析。
// 互斥：後端 start 一邊即停另一邊，前端兩邊 toggle／輪詢亦要同步關（見
// colorTrackSyncOff／faceTrackSyncOff，由成功 start 那邊調用）。
// 注意：播動作（UbxPlayer）時請先停追蹤，兩邊與搶頭部舵機會打架。

let colorTrackPollTimer = null;
let colorTrackRunning = false;

// 追色選擇：與 LED 七色碼對應（見 app-led.js LED_COLORS 1=紅…7=白），hex 照抄那邊；
// HSV 範圍是相機實物經驗值（不是 LED 發光色本身，現場光有偏差，框出不到先放寬 sMin）。
// 白色靠 sMax 去彩色（後端新加，沒有它白什麼都 match）。
const COLOR_TRACK_PRESETS = [
  { code: 1, key: "color_name_red",    hex: "#ff3b3b", hMin: 335, hMax: 25,  sMin: 0.45, sMax: 1.0,  vMin: 0.25, vMax: 1.0 },
  { code: 2, key: "color_name_green",  hex: "#3bff5c", hMin: 85,  hMax: 155, sMin: 0.40, sMax: 1.0,  vMin: 0.25, vMax: 1.0 },
  { code: 3, key: "color_name_blue",   hex: "#3b6bff", hMin: 195, hMax: 255, sMin: 0.40, sMax: 1.0,  vMin: 0.25, vMax: 1.0 },
  { code: 4, key: "color_name_yellow", hex: "#ffe93b", hMin: 38,  hMax: 75,  sMin: 0.45, sMax: 1.0,  vMin: 0.30, vMax: 1.0 },
  { code: 5, key: "color_name_purple", hex: "#a83bff", hMin: 250, hMax: 300, sMin: 0.40, sMax: 1.0,  vMin: 0.25, vMax: 1.0 },
  { code: 6, key: "color_name_cyan",   hex: "#3bfff0", hMin: 155, hMax: 195, sMin: 0.40, sMax: 1.0,  vMin: 0.25, vMax: 1.0 },
  { code: 7, key: "color_name_white",  hex: "#ffffff", hMin: 0,   hMax: 360, sMin: 0,    sMax: 0.25, vMin: 0.60, vMax: 1.0 },
];
let colorTrackPreset = 1; // 預設紅（與後端定案預設一致）
let colorTrackWalkFollow = false;

function colorTrackPresetParams(code) {
  for (let i = 0; i < COLOR_TRACK_PRESETS.length; i++) {
    const p = COLOR_TRACK_PRESETS[i];
    if (p.code === code) return { hMin: p.hMin, hMax: p.hMax, sMin: p.sMin, sMax: p.sMax, vMin: p.vMin, vMax: p.vMax };
  }
  return {};
}

function colorTrackBuildPresets() {
  const wrap = document.getElementById("colorTrackDots");
  if (!wrap || wrap.dataset.built) return;
  COLOR_TRACK_PRESETS.forEach(function (p) {
    const dot = document.createElement("button");
    dot.type = "button";
    dot.className = "color-dot" + (p.code === colorTrackPreset ? " selected" : "");
    dot.style.background = p.hex;
    dot.dataset.code = p.code;
    dot.title = t(p.key);
    dot.onclick = function () { colorTrackPickPreset(p.code); };
    wrap.appendChild(dot);
  });
  wrap.dataset.built = "1";
}

function colorTrackMarkSelected() {
  const wrap = document.getElementById("colorTrackDots");
  if (!wrap) return;
  wrap.querySelectorAll(".color-dot").forEach(function (d) {
    if (Number(d.dataset.code) === colorTrackPreset) d.classList.add("selected");
    else d.classList.remove("selected");
  });
}

function colorTrackUpdatePresetVisibility() {
  const wrap = document.getElementById("colorTrackPresets");
  if (!wrap) return;
  const show = colorTrackRunning;
  if ((wrap.style.display !== "none") === show) return;
  wrap.style.display = show ? "" : "none";
  if (show) { colorTrackBuildPresets(); colorTrackMarkSelected(); }
}

async function colorTrackPickPreset(code) {
  colorTrackPreset = code;
  colorTrackMarkSelected();
  if (!colorTrackRunning) return; // 未正在行：記下選擇，下次 start 用
  try {
    // 正在行：config 即時換色，不必停 tracking（後端參數 volatile，下幀即用新範圍）。
    const json = await Alpha2Api.colorTrackConfig(colorTrackPresetParams(code));
    colorTrackRenderStatus(json);
  } catch (e) {
    showError(t("color_track_label"), e);
  }
}


function colorTrackRenderBox(json) {
  const box = document.getElementById("colorTrackBox");
  const viewport = document.getElementById("cameraViewport");
  if (!box || !viewport) return;
  if (!json || !json.running || !json.faces || json.fx == null || json.fx < 0) {
    box.classList.remove("on");
    return;
  }
  const rect = objectTrackContentRect() || { left: 0, top: 0, width: viewport.clientWidth, height: viewport.clientHeight };
  const fx = Number(json.fx), fy = Number(json.fy);
  const fw = Number(json.fw) || 0.25, fh = Number(json.fh) || 0.3;
  if (!(fx >= 0 && fx <= 1 && fy >= 0 && fy <= 1)) { box.classList.remove("on"); return; }
  // 中心＋寬高（歸一化）轉 viewport px；與人臉框一樣按 viewport 全區定位（近似框）。
  const w = Math.max(24, fw * rect.width);
  const h = Math.max(24, fh * rect.height);
  const left = rect.left + Math.max(0, Math.min(rect.width - w, fx * rect.width - w / 2));
  const top = rect.top + Math.max(0, Math.min(rect.height - h, fy * rect.height - h / 2));
  box.style.left = left + "px";
  box.style.top = top + "px";
  box.style.width = w + "px";
  box.style.height = h + "px";
  box.classList.add("on");
}

function colorTrackRenderStatus(json) {
  const toggle = document.getElementById("colorTrackToggle");
  if (!json || !json.ok) return;
  colorTrackRunning = !!json.running;
  if (toggle && toggle.checked !== colorTrackRunning) toggle.checked = colorTrackRunning;
  colorTrackRenderBox(json);
  colorTrackUpdatePresetVisibility();
  // 行走跟隨以後端 config echo 為準（舊版無這個欄位即當關）；共用開關由 trackOptionsUpdate 按當前模式畫。
  colorTrackWalkFollow = !!(json.config && json.config.walkFollow);
  if (json.running) cameraModeEnforce();
  trackOptionsUpdate();
}

async function colorTrackRefreshStatus() {
  try {
    const json = await Alpha2Api.colorTrackStatus();
    colorTrackRenderStatus(json);
    if (json && json.ok) {
      if (json.running && !colorTrackPollTimer) colorTrackStartPolling();
      else if (!json.running && colorTrackPollTimer) colorTrackStopPolling();
    }
  } catch (e) {
    showError(t("color_track_label"), e);
  }
}

function colorTrackStartPolling() {
  colorTrackStopPolling();
  colorTrackPollTimer = setInterval(colorTrackRefreshStatus, 1500);
}

function colorTrackStopPolling() {
  if (colorTrackPollTimer) { clearInterval(colorTrackPollTimer); colorTrackPollTimer = null; }
  const box = document.getElementById("colorTrackBox");
  if (box) box.classList.remove("on");
}

// 對面（人臉）成功 start 後調：後端已停顏色，前端同步關 toggle＋輪詢＋框＋選色列。
function colorTrackSyncOff() {
  colorTrackRunning = false;
  colorTrackStopPolling();
  const toggle = document.getElementById("colorTrackToggle");
  if (toggle) toggle.checked = false;
  colorTrackUpdatePresetVisibility();
  trackOptionsUpdate();
}

// 人臉側成功 start 後調（上面 faceTrackToggleChanged 已接）：後端已停人臉，前端同步關。
function faceTrackSyncOff() {
  faceTrackRunning = false;
  faceTrackStopPolling(); // 內已清人臉框 .on
  const toggle = document.getElementById("faceTrackToggle");
  if (toggle) toggle.checked = false;
  trackOptionsUpdate();
}

async function colorTrackToggleChanged() {
  const toggle = document.getElementById("colorTrackToggle");
  const on = toggle ? toggle.checked : false;
  try {
    if (on) {
      cameraModeBegin(); // 5選1：開追蹤即關功能鍵／手柄
      // 帶當前選色起（預設紅；選色列點過即換 colorTrackPreset，start 即用）。
      const json = await Alpha2Api.colorTrackStart(colorTrackPresetParams(colorTrackPreset));
      colorTrackRenderStatus(json);
      if (json && json.ok && json.running) { colorTrackStartPolling(); faceTrackSyncOff(); objectTrackSyncOff(); }
      else if (toggle) toggle.checked = false;
    } else {
      const json = await Alpha2Api.colorTrackStop();
      colorTrackRenderStatus(json);
      colorTrackStopPolling();
      // 停後再讀一次確保框清除
      colorTrackRenderBox({ running: false });
    }
  } catch (e) {
    showError(t("color_track_label"), e);
    if (toggle) toggle.checked = colorTrackRunning;
  }
}

// ---------------- Camera: 純 Java 物件追蹤 ----------------
//
// 後端 ObjectTrackCenter（灰階模板匹配 ZSAD，零依賴）：用戶在預覽畫面拖框（或點一下）
// 選任意物件做目標，之後按偏移步進驅動頭部 19/20，可選行走跟隨（共用 WalkFollower）。
// 開關預設以畫面正中框做目標（將物件對正鏡頭再開）；追蹤中再拖框＝重新選目標（config 帶 bx/by/bw/bh）。
// 與人臉／顏色追蹤互斥（後端 CameraApi 層 start 一邊即停另外兩邊，前端用 *SyncOff 對齊 UI）。
let objectTrackRunning = false;
let objectTrackPollTimer = null;
let objectTrackWalkFollow = false;
let objectTrackLastStatus = null; // 最近一次 status（提示文字用）
let objectTrackSel = null; // 拖框中：{ x0, y0, x1, y1 }（viewport 局部 px）
// 點一下選點時用的預設框大小（與後端預設正中框一致：寬 25%、高 30%）。
const OBJECT_TRACK_TAP_W = 0.25;
const OBJECT_TRACK_TAP_H = 0.30;
const OBJECT_TRACK_DRAG_MIN_PX = 12;

// 預覽畫面真正顯示的範圍（img 是 object-fit:contain，16:9 串流在 4:3 viewport 會有黑邊）；
// 未有 img／未載入就退回整個 viewport。座標：viewport 局部 px。
function objectTrackContentRect() {
  const viewport = document.getElementById("cameraViewport");
  if (!viewport) return null;
  const r = viewport.getBoundingClientRect();
  const full = { left: 0, top: 0, width: r.width, height: r.height };
  const img = viewport.querySelector("img");
  if (!img || !img.naturalWidth || !img.naturalHeight || !r.width || !r.height) return full;
  const scale = Math.min(r.width / img.naturalWidth, r.height / img.naturalHeight);
  const cw = img.naturalWidth * scale;
  const ch = img.naturalHeight * scale;
  return { left: (r.width - cw) / 2, top: (r.height - ch) / 2, width: cw, height: ch };
}

function objectTrackRenderBox(json) {
  const box = document.getElementById("objectTrackBox");
  if (!box) return;
  const cr = objectTrackContentRect();
  if (!cr || !json || !json.running || json.fx == null || json.fx < 0 || !json.selected) {
    box.classList.remove("on", "lost");
    return;
  }
  const fx = Number(json.fx), fy = Number(json.fy);
  const fw = Number(json.fw) || OBJECT_TRACK_TAP_W, fh = Number(json.fh) || OBJECT_TRACK_TAP_H;
  if (!(fx >= 0 && fx <= 1 && fy >= 0 && fy <= 1)) { box.classList.remove("on", "lost"); return; }
  const w = Math.max(16, fw * cr.width);
  const h = Math.max(16, fh * cr.height);
  const left = cr.left + Math.max(0, Math.min(cr.width - w, fx * cr.width - w / 2));
  const top = cr.top + Math.max(0, Math.min(cr.height - h, fy * cr.height - h / 2));
  box.style.left = left + "px";
  box.style.top = top + "px";
  box.style.width = w + "px";
  box.style.height = h + "px";
  box.classList.add("on");
  // 跟丟：框停在最後位置、變虛線半透明（faces=0）
  if (json.faces) box.classList.remove("lost"); else box.classList.add("lost");
}

// 物件追蹤狀態對應的提示文字（顯示在共用追蹤選項列左邊）。
function objectTrackHintText() {
  const json = objectTrackLastStatus;
  if (json && json.selected && json.lowTexture) return t("object_track_low_texture");
  if (json && json.selected && !json.faces) return t("object_track_lost");
  if (json && json.error) return json.error;
  return t("object_track_hint");
}

function objectTrackUpdateUi(json) {
  objectTrackLastStatus = json || null;
  const viewport = document.getElementById("cameraViewport");
  if (viewport) viewport.classList.toggle("object-selecting", objectTrackRunning);
  trackOptionsUpdate();
}

function objectTrackRenderStatus(json) {
  const toggle = document.getElementById("objectTrackToggle");
  if (!json || !json.ok) return;
  objectTrackRunning = !!json.running;
  if (toggle && toggle.checked !== objectTrackRunning) toggle.checked = objectTrackRunning;
  objectTrackRenderBox(json);
  // 行走跟隨以後端 config echo 為準；共用開關由 trackOptionsUpdate 按當前模式畫。
  objectTrackWalkFollow = !!(json.config && json.config.walkFollow);
  if (json.running) cameraModeEnforce();
  objectTrackUpdateUi(json);
}

async function objectTrackRefreshStatus() {
  try {
    const json = await Alpha2Api.objectTrackStatus();
    objectTrackRenderStatus(json);
    if (json && json.ok) {
      if (json.running && !objectTrackPollTimer) objectTrackStartPolling();
      else if (!json.running && objectTrackPollTimer) objectTrackStopPolling();
    }
  } catch (e) {
    showError(t("object_track_label"), e);
  }
}

function objectTrackStartPolling() {
  objectTrackStopPolling();
  // 物件會動，框要跟得上：比顏色／人臉（1.5 s）密，status 是純記憶體讀取。
  objectTrackPollTimer = setInterval(objectTrackRefreshStatus, 600);
}

function objectTrackStopPolling() {
  if (objectTrackPollTimer) { clearInterval(objectTrackPollTimer); objectTrackPollTimer = null; }
  const box = document.getElementById("objectTrackBox");
  if (box) box.classList.remove("on", "lost");
}

// 另一邊（人臉／顏色）成功 start 後調用：只對齊 UI，不再發 stop（後端已互斥停了）。
function objectTrackSyncOff() {
  objectTrackRunning = false;
  objectTrackStopPolling();
  const toggle = document.getElementById("objectTrackToggle");
  if (toggle) toggle.checked = false;
  objectTrackUpdateUi(null);
  objectTrackSelectHide();
}

async function objectTrackToggleChanged() {
  const toggle = document.getElementById("objectTrackToggle");
  const on = toggle ? toggle.checked : false;
  try {
    if (on) {
      cameraModeBegin(); // 5選1：開追蹤即關功能鍵／手柄
      // 空參數＝以畫面正中框做目標；開了之後拖框／點一下可重新選。
      const json = await Alpha2Api.objectTrackStart({});
      objectTrackRenderStatus(json);
      if (json && json.ok && json.running) { objectTrackStartPolling(); faceTrackSyncOff(); colorTrackSyncOff(); }
      else if (toggle) toggle.checked = false;
    } else {
      const json = await Alpha2Api.objectTrackStop();
      objectTrackRenderStatus(json);
      objectTrackStopPolling();
      objectTrackRenderBox({ running: false });
      objectTrackSelectHide();
    }
  } catch (e) {
    showError(t("object_track_label"), e);
    if (toggle) toggle.checked = objectTrackRunning;
  }
}


// ── 拖框選目標（pointer events，掛在 viewport；只在物件追蹤正在行、手柄視圖沒有開的時候先理） ──
const OBJECT_TRACK_IGNORE_SEL =
  "#fabRow, #cameraZoomVertical, #cameraResolutionWrap, #joystickAutoReturnWrap, #crosshairPad, #cameraPadCanvas, select, button, input, label";

function objectTrackSelectHide() {
  objectTrackSel = null;
  const sel = document.getElementById("objectTrackSelBox");
  if (sel) sel.classList.remove("on");
}

function objectTrackPadVisible() {
  const cv = document.getElementById("cameraPadCanvas");
  return !!(cv && cv.style.display !== "none");
}

function objectTrackLocalPoint(e) {
  const viewport = document.getElementById("cameraViewport");
  const r = viewport.getBoundingClientRect();
  return { x: e.clientX - r.left, y: e.clientY - r.top };
}

function objectTrackSelectDraw() {
  const sel = document.getElementById("objectTrackSelBox");
  if (!sel || !objectTrackSel) return;
  const s = objectTrackSel;
  sel.style.left = Math.min(s.x0, s.x1) + "px";
  sel.style.top = Math.min(s.y0, s.y1) + "px";
  sel.style.width = Math.abs(s.x1 - s.x0) + "px";
  sel.style.height = Math.abs(s.y1 - s.y0) + "px";
  sel.classList.add("on");
}

function objectTrackOnDown(e) {
  if (!objectTrackRunning || objectTrackPadVisible()) return;
  if (e.button !== undefined && e.button !== 0) return;
  if (e.target && e.target.closest && e.target.closest(OBJECT_TRACK_IGNORE_SEL)) return;
  const p = objectTrackLocalPoint(e);
  objectTrackSel = { x0: p.x, y0: p.y, x1: p.x, y1: p.y, id: e.pointerId };
  try { e.currentTarget.setPointerCapture(e.pointerId); } catch (err) {}
  e.preventDefault();
}

function objectTrackOnMove(e) {
  if (!objectTrackSel || objectTrackSel.id !== e.pointerId) return;
  const p = objectTrackLocalPoint(e);
  objectTrackSel.x1 = p.x;
  objectTrackSel.y1 = p.y;
  // 太細的拖動當是點擊，不畫框（免閃一下）
  if (Math.abs(p.x - objectTrackSel.x0) >= OBJECT_TRACK_DRAG_MIN_PX ||
      Math.abs(p.y - objectTrackSel.y0) >= OBJECT_TRACK_DRAG_MIN_PX) {
    objectTrackSelectDraw();
  }
}

async function objectTrackOnUp(e) {
  const s = objectTrackSel;
  if (!s || s.id !== e.pointerId) return;
  const p = objectTrackLocalPoint(e);
  s.x1 = p.x;
  s.y1 = p.y;
  objectTrackSelectHide();
  if (e.type === "pointercancel") return;
  const cr = objectTrackContentRect();
  if (!cr || !cr.width || !cr.height) return;
  const dragW = Math.abs(s.x1 - s.x0);
  const dragH = Math.abs(s.y1 - s.y0);
  let nx, ny, nw, nh;
  if (dragW < OBJECT_TRACK_DRAG_MIN_PX && dragH < OBJECT_TRACK_DRAG_MIN_PX) {
    // 點一下＝以該點為中心的預設大小框
    nw = OBJECT_TRACK_TAP_W;
    nh = OBJECT_TRACK_TAP_H;
    nx = (s.x1 - cr.left) / cr.width - nw / 2;
    ny = (s.y1 - cr.top) / cr.height - nh / 2;
  } else {
    nx = (Math.min(s.x0, s.x1) - cr.left) / cr.width;
    ny = (Math.min(s.y0, s.y1) - cr.top) / cr.height;
    nw = dragW / cr.width;
    nh = dragH / cr.height;
  }
  // 夾回在畫面裡面（框可以拖出黑邊／畫面外）
  const x0 = Math.max(0, Math.min(1, nx));
  const y0 = Math.max(0, Math.min(1, ny));
  const x1 = Math.max(0, Math.min(1, nx + nw));
  const y1 = Math.max(0, Math.min(1, ny + nh));
  const bw = x1 - x0;
  const bh = y1 - y0;
  if (bw < 0.04 || bh < 0.04) return; // 太細（後端最細約 8 像素），忽略
  try {
    const json = await Alpha2Api.objectTrackConfig({ bx: x0, by: y0, bw: bw, bh: bh });
    objectTrackRenderStatus(json);
  } catch (err) {
    showError(t("object_track_label"), err);
  }
}

function objectTrackSelectInit() {
  const viewport = document.getElementById("cameraViewport");
  if (!viewport || viewport.dataset.objectSelectInit) return;
  viewport.dataset.objectSelectInit = "1";
  viewport.addEventListener("pointerdown", objectTrackOnDown);
  viewport.addEventListener("pointermove", objectTrackOnMove);
  viewport.addEventListener("pointerup", objectTrackOnUp);
  viewport.addEventListener("pointercancel", objectTrackOnUp);
}

// ---------------- 追蹤選項列（共用「行走跟隨」） ----------------
//
// 人臉／顏色／物件三個追蹤共用同一個「行走跟隨」開關，按當前正在行的模式送去對應 config
// （後端三個 Center 共用 WalkFollower，各自一份 walkFollow 狀態；停了追蹤即復位成 false）。
function trackActiveMode() {
  if (faceTrackRunning) return "face";
  if (colorTrackRunning) return "color";
  if (objectTrackRunning) return "object";
  return null;
}

function trackOptionsUpdate() {
  const mode = trackActiveMode();
  const row = document.getElementById("trackOptionsRow");
  if (row) {
    const show = !!mode;
    if ((row.style.display !== "none") !== show) row.style.display = show ? "" : "none";
  }
  const hint = document.getElementById("trackHint");
  if (hint) {
    let msg = "";
    if (mode === "face") msg = t("face_track_hint");
    else if (mode === "object") msg = objectTrackHintText();
    if (hint.textContent !== msg) hint.textContent = msg;
    const want = msg ? "" : "none";
    if (hint.style.display !== want) hint.style.display = want;
  }
  const tg = document.getElementById("walkFollowToggle");
  if (tg) {
    const on = mode === "face" ? faceTrackWalkFollow
      : mode === "color" ? colorTrackWalkFollow
      : mode === "object" ? objectTrackWalkFollow : false;
    if (tg.checked !== on) tg.checked = on;
  }
}

async function trackWalkFollowChanged() {
  const toggle = document.getElementById("walkFollowToggle");
  const on = toggle ? toggle.checked : false;
  const mode = trackActiveMode();
  if (!mode) { if (toggle) toggle.checked = false; return; }
  const cur = mode === "face" ? faceTrackWalkFollow
    : mode === "color" ? colorTrackWalkFollow : objectTrackWalkFollow;
  // 平地＋清空＋有人看住先開：開即部機會行，browser confirm 閘一閘（誤碰不會立即行）。
  if (on && !cur) {
    const ok = window.confirm
      ? window.confirm(t("walk_follow_confirm", { label: t("walk_follow_label") }))
      : true;
    if (!ok) { if (toggle) toggle.checked = false; return; }
  }
  try {
    if (mode === "face") faceTrackRenderStatus(await Alpha2Api.faceTrackConfig({ walkFollow: on }));
    else if (mode === "color") colorTrackRenderStatus(await Alpha2Api.colorTrackConfig({ walkFollow: on }));
    else objectTrackRenderStatus(await Alpha2Api.objectTrackConfig({ walkFollow: on }));
  } catch (e) {
    showError(t("walk_follow_label"), e);
    if (toggle) toggle.checked = cur; // 失敗還原
  }
}

// ---------------- 相機模式 5選1 ----------------
//
// 功能鍵／手柄／人臉追蹤／顏色追蹤／物件追蹤 互斥：同一時間最多開一個（可以全關）。
// 開一個即全部關其餘；追蹤之間後端亦互斥（CameraApi 層 start 一邊即停另外兩邊）。
// 後端／其他客戶端（手機、手柄）起了追蹤，status 輪詢到 running 亦會即關功能鍵／手柄
// （cameraModeEnforce），開頁時對齊後端狀態都靠這個。
let cameraModeQuietUntil = 0; // 這個時間前不強制（自己切換中，避免在途輪詢的舊 running 打回轉頭）

function cameraModeQuiet(ms) { cameraModeQuietUntil = Date.now() + (ms || 2500); }

// 關功能鍵＋手柄（各自走回原本的開關處理，行為與人手按一樣）。
function cameraModeLeaveOverlays() {
  const f = document.getElementById("featureEnabled");
  if (f && f.checked) {
    f.checked = false;
    try { cameraFeatureToggle(); } catch (e) {}
  }
  const p = document.getElementById("cameraPadToggle");
  if (p && p.checked) {
    p.checked = false;
    try { cameraPadToggleView(); } catch (e) {}
  }
}

// 追蹤要開：先關功能鍵／手柄。
function cameraModeBegin() {
  cameraModeQuiet();
  cameraModeLeaveOverlays();
}

// 輪詢／事件見到追蹤正在行：對齊 UI（自己切換中不做）。
function cameraModeEnforce() {
  if (Date.now() < cameraModeQuietUntil) return;
  cameraModeLeaveOverlays();
}

// 功能鍵／手柄開了：全部停正在行的追蹤（逐個走回各自的開關處理＝發 stop，框與輪詢一起清）。
async function cameraModeStopTrackers() {
  cameraModeQuiet();
  const list = [
    ["faceTrackToggle", function () { return faceTrackRunning; }, faceTrackToggleChanged],
    ["colorTrackToggle", function () { return colorTrackRunning; }, colorTrackToggleChanged],
    ["objectTrackToggle", function () { return objectTrackRunning; }, objectTrackToggleChanged],
  ];
  for (const item of list) {
    const tg = document.getElementById(item[0]);
    if ((tg && tg.checked) || item[1]()) {
      if (tg) tg.checked = false;
      try { await item[2](); } catch (e) {}
    }
  }
  cameraModeQuiet(1500);
}





// ---------------- 相機：相簿（機端 /sdcard/DCIM/Alpha2） ----------------
//
// 後端：camera/photos（分頁列表，jpg＋mp4；kind 篩選／sort 排序喺機端做，分頁先準）、
// camera/photo（jpg 原圖／縮圖；mp4 只出縮圖＝機端抽一格）、camera/photo_delete（jpg／mp4）、
// /stream/album（mp4 播放／下載，支援 Range seek）、/stream/album_zip（多選打包下載）。
// 縮圖用 data: URL（細），大圖用 Blob URL（可直接下載）；影片由 stream endpoint 播放。
// 縮圖逐張慢慢攞（同時 2 張），唔好一次過壓機器人；cache 以「檔名＋mtime」為 key。
// 功能：篩選（全部／相片／影片）、排序、按日期分組（只喺新→舊／舊→新有效）、
// 多選（批量刪除、批量 zip 下載）。篩選／排序／分組嘅選擇記喺 localStorage。
const ALBUM_PAGE = 24;
const ALBUM_THUMB_WORKERS = 2;
const ALBUM_STALE_MS = 10000;
const ALBUM_ZIP_CHUNK = 50;                      // 每個 zip 最多幾多檔（後端上限 100；request line 上限 8192 字元）
const ALBUM_ZIP_CONFIRM_BYTES = 300 * 1048576;   // 超過呢個大細先問一聲
const ALBUM_PREFS_KEY = "alpha2.album.prefs";
let albumItems = [];          // [{name,kind,size,mtime}]，按目前篩選／排序，同後端 offset 對應
let albumTotal = 0;           // 符合目前篩選嘅總數（分頁用）
let albumCounts = { all: 0, photo: 0, video: 0 };   // 唔受篩選影響，俾篩選掣顯示數量
let albumKind = "all";        // all | photo | video
let albumSort = "newest";     // newest | oldest | name | size
let albumGroup = true;        // 按日期分組（name／size 排序時無效）
let albumSelectMode = false;
const albumSelected = new Set();   // 已選檔名（跨重新整理保留，退出選擇模式先清）
let albumLastDay = null;      // 最後一個已加落 grid 嘅日期組 key
let albumReloadPending = false;    // 載入期間改咗篩選／排序：載完即重新載入
let albumLoading = false;
let albumLoadedAt = 0;
let albumGen = 0;             // 每次重新整理／重畫 +1，舊一輪嘅縮圖回應直接丟棄
const albumThumbCache = {};   // key -> data URL（jpg 同影片縮圖）
const albumDurCache = {};     // key -> 影片片長 ms
let albumThumbQueue = [];
let albumThumbActive = 0;
let albumViewerIdx = -1;
let albumViewerUrl = null;    // 目前大圖嘅 Blob URL（換圖／關閉時 revoke）
let albumViewerSeq = 0;

function albumKey(it) { return it.name + "|" + it.mtime; }

function albumIsVideo(it) {
  return !!(it && (it.kind === "video" || /\.mp4$/i.test(it.name || "")));
}

/** 面板 token（鎖機時）以 query fallback 帶，<video>／下載連結設不到 header。 */
function albumTokenQuery() {
  try {
    const pt = (typeof panelTokenGet === "function") ? panelTokenGet() : "";
    if (pt) return "&panel_token=" + encodeURIComponent(pt);
  } catch (e) {}
  return "";
}

/** 機端相簿檔案 URL；<video> 同下載連結都用它。 */
function albumMediaUrl(name) {
  return "/stream/album?name=" + encodeURIComponent(name) + albumTokenQuery();
}

/** 多選打包下載 URL：names 以 "/" 相連（檔名不可能含 "/"）。 */
function albumZipUrl(names) {
  return "/stream/album_zip?names=" + encodeURIComponent(names.join("/")) + albumTokenQuery();
}

function albumFmtSize(n) {
  if (n >= 1048576) return (n / 1048576).toFixed(1) + " MB";
  if (n >= 1024) return Math.round(n / 1024) + " KB";
  return n + " B";
}

function albumPad2(n) { return (n < 10 ? "0" : "") + n; }

function albumFmtDur(ms) {
  const s = Math.round(ms / 1000);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  return (h > 0 ? h + ":" + albumPad2(m) : String(m)) + ":" + albumPad2(s % 60);
}

function albumSetHint(msg) {
  const el = document.getElementById("albumHint");
  if (el) el.textContent = msg || "";
}

// ---- 篩選／排序／分組偏好 ----
function albumPrefsLoad() {
  try {
    const p = JSON.parse(localStorage.getItem(ALBUM_PREFS_KEY) || "{}");
    if (["all", "photo", "video"].indexOf(p.kind) >= 0) albumKind = p.kind;
    if (["newest", "oldest", "name", "size"].indexOf(p.sort) >= 0) albumSort = p.sort;
    if (typeof p.group === "boolean") albumGroup = p.group;
  } catch (e) {}
}

function albumPrefsSave() {
  try {
    localStorage.setItem(ALBUM_PREFS_KEY, JSON.stringify({ kind: albumKind, sort: albumSort, group: albumGroup }));
  } catch (e) {}
}

/** 日期分組只喺按時間排序先有意義。 */
function albumGroupActive() {
  return albumGroup && (albumSort === "newest" || albumSort === "oldest");
}

function albumDayKey(ms) {
  const d = new Date(ms);
  return d.getFullYear() + "-" + albumPad2(d.getMonth() + 1) + "-" + albumPad2(d.getDate());
}

function albumDayLabel(ms) {
  const key = albumDayKey(ms);
  const now = new Date();
  let lead = "";
  if (key === albumDayKey(now.getTime())) {
    lead = t("album_today") + " · ";
  } else if (key === albumDayKey(new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1).getTime())) {
    lead = t("album_yesterday") + " · ";
  }
  let wd = "";
  try {
    wd = new Date(ms).toLocaleDateString(uiLang === "en" ? "en-US" : "zh-HK", { weekday: "short" });
  } catch (e) {}
  return lead + key + (wd ? " " + wd : "");
}

function albumMakeGroupHead(ms) {
  const head = document.createElement("div");
  head.className = "album-group-head";
  head.textContent = albumDayLabel(ms);
  return head;
}

// ---- 工具列／計數 ----
function albumRenderToolbar() {
  const segs = document.querySelectorAll("#albumFilterRow .album-seg-btn");
  for (let i = 0; i < segs.length; i++) {
    segs[i].classList.toggle("active", segs[i].getAttribute("data-kind") === albumKind);
  }
  const nAll = document.getElementById("albumNAll");
  const nPhoto = document.getElementById("albumNPhoto");
  const nVideo = document.getElementById("albumNVideo");
  if (nAll) nAll.textContent = albumCounts.all ? "(" + albumCounts.all + ")" : "";
  if (nPhoto) nPhoto.textContent = albumCounts.photo ? "(" + albumCounts.photo + ")" : "";
  if (nVideo) nVideo.textContent = albumCounts.video ? "(" + albumCounts.video + ")" : "";
  const sortSel = document.getElementById("albumSort");
  if (sortSel) sortSel.value = albumSort;
  const grp = document.getElementById("albumGroupDate");
  if (grp) {
    grp.checked = albumGroup;
    grp.disabled = !(albumSort === "newest" || albumSort === "oldest");
  }
}

function albumRenderCount() {
  const el = document.getElementById("albumCount");
  if (el) el.textContent = t("album_count", { n: albumTotal });
  const more = document.getElementById("albumMoreBtn");
  if (more) more.style.display = albumItems.length < albumTotal ? "" : "none";
  if (!albumLoading) {
    albumSetHint(albumTotal === 0 ? t(albumCounts.all === 0 ? "album_empty" : "album_empty_filtered") : "");
  }
  albumRenderToolbar();
}

function albumB64ToBlobUrl(b64) {
  const bin = atob(b64);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  return URL.createObjectURL(new Blob([bytes], { type: "image/jpeg" }));
}

// ---- 縮圖格 ----
function albumMakeTile(it) {
  const tile = document.createElement("button");
  tile.type = "button";
  tile.title = it.name;
  tile.setAttribute("data-key", albumKey(it));
  tile.onclick = function () {
    if (albumSelectMode) { albumToggleSelect(it.name, tile); return; }
    const idx = albumItems.findIndex(function (x) { return x.name === it.name; });
    if (idx >= 0) albumViewerOpen(idx);
  };
  const video = albumIsVideo(it);
  // 影片：未有縮圖（或抽幀失敗）時以播放圖示＋檔名做封面；有縮圖後見 albumFillTile。
  tile.className = video ? "album-tile album-tile-video" : "album-tile loading";
  if (albumSelected.has(it.name)) tile.classList.add("selected");
  if (video) {
    const play = document.createElement("span");
    play.className = "album-play-badge";
    play.textContent = "▶";
    const dur = document.createElement("span");
    dur.className = "album-duration";
    dur.style.display = "none";
    const name = document.createElement("span");
    name.className = "album-video-name";
    name.textContent = it.name;
    tile.appendChild(play);
    tile.appendChild(dur);
    tile.appendChild(name);
  }
  const check = document.createElement("span");
  check.className = "album-check";
  check.textContent = "✓";
  tile.appendChild(check);
  const cached = albumThumbCache[albumKey(it)];
  if (cached) albumFillTile(tile, cached, it);
  else albumQueueThumb(it, albumGen);
  return tile;
}

function albumFillTile(tile, src, it) {
  tile.classList.remove("loading");
  const old = tile.querySelector("img");
  if (old) old.remove();
  const img = document.createElement("img");
  img.src = src;
  img.alt = "";
  tile.insertBefore(img, tile.firstChild);
  if (albumIsVideo(it)) {
    tile.classList.add("has-thumb");
    const ms = albumDurCache[albumKey(it)];
    const dur = tile.querySelector(".album-duration");
    if (dur && ms > 0) {
      dur.textContent = albumFmtDur(ms);
      dur.style.display = "";
    }
  }
}

function albumQueueThumb(it, gen) {
  albumThumbQueue.push({ it: it, gen: gen });
  albumPumpThumbs();
}

function albumPumpThumbs() {
  while (albumThumbActive < ALBUM_THUMB_WORKERS && albumThumbQueue.length) {
    const job = albumThumbQueue.shift();
    if (job.gen !== albumGen) continue;
    albumThumbActive++;
    albumFetchThumb(job).then(function () {
      albumThumbActive--;
      albumPumpThumbs();
    });
  }
}

async function albumFetchThumb(job) {
  const it = job.it;
  try {
    const res = await Alpha2Api.cameraPhoto({ name: it.name, thumb: true });
    if (!res.ok) throw new Error(res.error || "unknown");
    const src = "data:image/jpeg;base64," + res.jpegBase64;
    albumThumbCache[albumKey(it)] = src;
    if (albumIsVideo(it) && res.durationMs > 0) albumDurCache[albumKey(it)] = res.durationMs;
    if (job.gen !== albumGen) return;
    const grid = document.getElementById("albumGrid");
    if (!grid) return;
    const tiles = grid.querySelectorAll(".album-tile");
    for (let i = 0; i < tiles.length; i++) {
      if (tiles[i].getAttribute("data-key") === albumKey(it)) { albumFillTile(tiles[i], src, it); break; }
    }
  } catch (e) {
    // 單張縮圖失敗唔打斷成個相簿（例如剛好被刪咗、影片未寫完抽唔到幀）；
    // 相片格仔留低「…」，影片格仔維持播放圖示＋檔名封面。
  }
}

/** 將一批 item 加落 grid 尾（按需要先插日期分組標題）。 */
function albumAppendItems(list) {
  const grid = document.getElementById("albumGrid");
  if (!grid) return;
  const grouped = albumGroupActive();
  for (let i = 0; i < list.length; i++) {
    if (grouped) {
      const day = albumDayKey(list[i].mtime);
      if (day !== albumLastDay) {
        grid.appendChild(albumMakeGroupHead(list[i].mtime));
        albumLastDay = day;
      }
    }
    grid.appendChild(albumMakeTile(list[i]));
  }
}

/** 用目前 albumItems 重畫整個 grid（刪除、改分組後用；縮圖有 cache 唔使重攞）。 */
function albumRenderGrid() {
  albumGen++;
  albumThumbQueue = [];
  const grid = document.getElementById("albumGrid");
  if (!grid) return;
  grid.textContent = "";
  albumLastDay = null;
  albumAppendItems(albumItems);
  albumRenderCount();
}

async function albumLoadPage(reset) {
  if (albumLoading) {
    if (reset) albumReloadPending = true;   // 載入期間改咗篩選／排序：載完再重新載入，唔好吞咗
    return;
  }
  albumLoading = true;
  const refreshBtn = document.getElementById("albumRefreshBtn");
  const moreBtn = document.getElementById("albumMoreBtn");
  if (refreshBtn) refreshBtn.disabled = true;
  if (moreBtn) moreBtn.disabled = true;
  albumSetHint(t("album_loading"));
  try {
    if (reset) {
      albumGen++;
      albumThumbQueue = [];
    }
    const offset = reset ? 0 : albumItems.length;
    const res = await Alpha2Api.cameraPhotos({
      limit: ALBUM_PAGE, offset: offset, kind: albumKind, sort: albumSort });
    if (!res.ok) throw new Error(res.error || "unknown");
    const grid = document.getElementById("albumGrid");
    if (reset) {
      albumItems = [];
      albumLastDay = null;
      if (grid) grid.textContent = "";
    }
    albumTotal = res.total;
    // 舊版機端冇 totalAll／photoCount／videoCount：退回用 total
    albumCounts = {
      all: res.totalAll != null ? res.totalAll : res.total,
      photo: res.photoCount != null ? res.photoCount : 0,
      video: res.videoCount != null ? res.videoCount : 0
    };
    const fresh = [];
    const list = res.photos || [];
    for (let i = 0; i < list.length; i++) {
      // 分頁之間如果有新相片插隊，同名會重覆；跳過已有嘅
      if (albumItems.some(function (x) { return x.name === list[i].name; })) continue;
      albumItems.push(list[i]);
      fresh.push(list[i]);
    }
    albumAppendItems(fresh);
    albumLoadedAt = Date.now();
  } catch (e) {
    showError(t("album_ctx"), e);
    albumSetHint(t("album_load_fail", { msg: e.message }));
  } finally {
    albumLoading = false;
    if (refreshBtn) refreshBtn.disabled = false;
    if (moreBtn) moreBtn.disabled = false;
    albumRenderCount();
    if (albumReloadPending) {
      albumReloadPending = false;
      albumLoadPage(true);
    }
  }
}

function albumRefresh() { return albumLoadPage(true); }
function albumLoadMore() { return albumLoadPage(false); }

// 入相機 tab 時順手更新（相片可能由語音／其他頁影咗）；10 秒內唔重複攞。
function albumEnsureFresh() {
  if (albumLoading) return;
  if (Date.now() - albumLoadedAt > ALBUM_STALE_MS) albumRefresh();
}
document.addEventListener("click", function (e) {
  const btn = e.target && e.target.closest ? e.target.closest('.tab-btn[data-tab="tab-camera"]') : null;
  if (btn) albumEnsureFresh();
});

// ---- 篩選／排序／分組 ----
function albumSetKind(k) {
  if (k === albumKind) return;
  albumKind = k;
  albumSelected.clear();            // 唔俾揀咗但睇唔到嘅檔案被批量刪除
  albumPrefsSave();
  albumRenderToolbar();
  albumRenderSelBar();
  albumRefresh();
}

function albumSetSort(v) {
  if (v === albumSort) return;
  albumSort = v;
  albumSelected.clear();
  albumPrefsSave();
  albumRenderToolbar();
  albumRenderSelBar();
  albumRefresh();
}

function albumSetGroup(on) {
  albumGroup = !!on;
  albumPrefsSave();
  albumRenderGrid();
}

// ---- 多選：批量刪除／批量 zip 下載 ----
function albumSyncTileSelection() {
  const grid = document.getElementById("albumGrid");
  if (!grid) return;
  const tiles = grid.querySelectorAll(".album-tile");
  for (let i = 0; i < tiles.length; i++) {
    tiles[i].classList.toggle("selected", albumSelected.has(tiles[i].title));
  }
}

function albumRenderSelBar() {
  const cnt = document.getElementById("albumSelCount");
  if (cnt) cnt.textContent = t("album_sel_count", { n: albumSelected.size });
  const none = albumSelected.size === 0;
  const dl = document.getElementById("albumSelDlBtn");
  const del = document.getElementById("albumSelDelBtn");
  if (dl) dl.disabled = none;
  if (del) del.disabled = none;
}

function albumApplySelectUi() {
  const grid = document.getElementById("albumGrid");
  if (grid) grid.classList.toggle("select-mode", albumSelectMode);
  const bar = document.getElementById("albumSelBar");
  if (bar) bar.style.display = albumSelectMode ? "" : "none";
  const btn = document.getElementById("albumSelectBtn");
  if (btn) {
    const key = albumSelectMode ? "album_select_done" : "album_select";
    btn.setAttribute("data-i18n", key);
    btn.textContent = t(key);
  }
  albumSyncTileSelection();
  albumRenderSelBar();
}

function albumSelectToggle() {
  albumSelectMode = !albumSelectMode;
  if (!albumSelectMode) albumSelected.clear();
  albumApplySelectUi();
}

function albumToggleSelect(name, tile) {
  if (albumSelected.has(name)) albumSelected.delete(name);
  else albumSelected.add(name);
  if (tile) tile.classList.toggle("selected", albumSelected.has(name));
  albumRenderSelBar();
}

function albumSelectAllLoaded() {
  for (let i = 0; i < albumItems.length; i++) albumSelected.add(albumItems[i].name);
  albumSyncTileSelection();
  albumRenderSelBar();
}

function albumSelectNone() {
  albumSelected.clear();
  albumSyncTileSelection();
  albumRenderSelBar();
}

async function albumSelDownload() {
  const names = Array.from(albumSelected);
  if (!names.length) { albumSetHint(t("album_sel_none_hint")); return; }
  const sizeOf = {};
  for (let i = 0; i < albumItems.length; i++) sizeOf[albumItems[i].name] = albumItems[i].size;
  let bytes = 0;
  for (let i = 0; i < names.length; i++) bytes += sizeOf[names[i]] || 0;
  if (bytes > ALBUM_ZIP_CONFIRM_BYTES
      && !window.confirm(t("album_zip_big_confirm", { size: albumFmtSize(bytes) }))) return;
  const chunks = [];
  for (let i = 0; i < names.length; i += ALBUM_ZIP_CHUNK) chunks.push(names.slice(i, i + ALBUM_ZIP_CHUNK));
  albumSetHint(t("album_zip_started", { n: names.length, k: chunks.length }));
  for (let i = 0; i < chunks.length; i++) {
    const a = document.createElement("a");
    a.href = albumZipUrl(chunks[i]);
    a.download = "";
    a.style.display = "none";
    document.body.appendChild(a);
    a.click();
    a.remove();
    // 瀏覽器對連續多個下載會較嚴，錯開一下
    if (i < chunks.length - 1) await new Promise(function (r) { setTimeout(r, 1200); });
  }
}

/** 刪除成功（或機端已經冇咗呢個檔）之後：改 albumItems／計數／選擇／縮圖 cache。批量同 viewer 刪除共用。 */
function albumAfterDelete(name) {
  const idx = albumItems.findIndex(function (x) { return x.name === name; });
  const it = idx >= 0 ? albumItems[idx] : { name: name };
  if (idx >= 0) {
    delete albumThumbCache[albumKey(it)];
    delete albumDurCache[albumKey(it)];
    albumItems.splice(idx, 1);
  }
  albumSelected.delete(name);
  const video = albumIsVideo(it);
  albumCounts.all = Math.max(0, albumCounts.all - 1);
  if (video) albumCounts.video = Math.max(0, albumCounts.video - 1);
  else albumCounts.photo = Math.max(0, albumCounts.photo - 1);
  if (albumKind === "all" || (albumKind === "video") === video) albumTotal = Math.max(0, albumTotal - 1);
}

async function albumSelDelete() {
  const names = Array.from(albumSelected);
  if (!names.length) { albumSetHint(t("album_sel_none_hint")); return; }
  if (!window.confirm(t("album_confirm_delete_n", { n: names.length }))) return;
  const dl = document.getElementById("albumSelDlBtn");
  const del = document.getElementById("albumSelDelBtn");
  if (dl) dl.disabled = true;
  if (del) del.disabled = true;
  let ok = 0, fail = 0, lastErr = "";
  for (let i = 0; i < names.length; i++) {
    albumSetHint(t("album_deleting_n", { i: i + 1, n: names.length }));
    try {
      const res = await Alpha2Api.cameraPhotoDelete({ name: names[i] });
      // 機端已經冇呢個檔（例如另一部瀏覽器刪咗）：當成功，同步移走
      if (!res.ok && res.error !== "file not found") throw new Error(res.error || "unknown");
      albumAfterDelete(names[i]);
      ok++;
    } catch (e) {
      fail++;
      lastErr = e.message;
    }
  }
  albumRenderGrid();
  albumRenderSelBar();
  albumSetHint(fail
    ? t("album_delete_partial", { ok: ok, fail: fail, msg: lastErr })
    : t("album_deleted_n", { n: ok }));
}

function albumInit() {
  albumPrefsLoad();
  albumRenderToolbar();
  albumApplySelectUi();
}
if (document.readyState === "loading") {
  document.addEventListener("DOMContentLoaded", albumInit);
} else {
  albumInit();
}

// ---- 大圖／影片檢視 ----
// JPG：滾輪／雙指縮放、拖曳平移、雙擊 1x/2.5x；影片：原生 controls，唔做縮放。
let albumZoom = 1;
let albumPanX = 0;
let albumPanY = 0;
let albumZoomPtrs = {};
let albumPinchLastDist = 0;
let albumDragLast = null;
let albumViewerZoomBound = false;

function albumViewerRevoke() {
  if (albumViewerUrl) { try { URL.revokeObjectURL(albumViewerUrl); } catch (e) {} albumViewerUrl = null; }
}

function albumViewerIsVideoOpen() {
  const video = document.getElementById("albumViewerVideo");
  return !!(video && video.style.display !== "none");
}

function albumViewerApplyZoom() {
  const img = document.getElementById("albumViewerImg");
  const stage = document.getElementById("albumViewerStage");
  if (!img) return;
  if (albumZoom <= 1.001) {
    albumZoom = 1;
    albumPanX = 0;
    albumPanY = 0;
    img.style.transform = "";
  } else {
    img.style.transform = "translate(" + albumPanX.toFixed(1) + "px," + albumPanY.toFixed(1) + "px) scale(" + albumZoom.toFixed(3) + ")";
  }
  if (stage) {
    stage.classList.toggle("zoomed", albumZoom > 1.01);
    stage.classList.toggle("dragging", !!albumDragLast);
  }
  const reset = document.getElementById("albumViewerReset");
  if (reset) reset.style.display = albumZoom > 1.01 ? "" : "none";
  const hint = document.getElementById("albumViewerZoomHint");
  if (hint && !albumViewerIsVideoOpen()) {
    hint.textContent = albumZoom > 1.01
      ? t("album_zoom_level", { z: albumZoom.toFixed(1) })
      : t("album_zoom_hint");
  }
}

function albumViewerClampPan() {
  const stage = document.getElementById("albumViewerStage");
  const img = document.getElementById("albumViewerImg");
  if (!stage || !img || albumZoom <= 1.001) {
    albumPanX = 0;
    albumPanY = 0;
    return;
  }
  const sw = stage.clientWidth, sh = stage.clientHeight;
  const iw = img.clientWidth, ih = img.clientHeight;
  if (!sw || !sh || !iw || !ih) return;
  const maxX = Math.max(0, (iw * albumZoom - sw) / 2);
  const maxY = Math.max(0, (ih * albumZoom - sh) / 2);
  albumPanX = Math.max(-maxX, Math.min(maxX, albumPanX));
  albumPanY = Math.max(-maxY, Math.min(maxY, albumPanY));
}

function albumViewerResetZoom() {
  albumZoom = 1;
  albumPanX = 0;
  albumPanY = 0;
  albumZoomPtrs = {};
  albumPinchLastDist = 0;
  albumDragLast = null;
  albumViewerApplyZoom();
}

function albumViewerZoomAt(factor, clientX, clientY) {
  const stage = document.getElementById("albumViewerStage");
  if (!stage) return;
  const prev = albumZoom;
  const next = Math.max(1, Math.min(8, prev * factor));
  if (Math.abs(next - prev) < 0.001) return;
  const r = stage.getBoundingClientRect();
  const px = clientX - (r.left + r.width / 2);
  const py = clientY - (r.top + r.height / 2);
  const ratio = next / prev;
  albumPanX = px - (px - albumPanX) * ratio;
  albumPanY = py - (py - albumPanY) * ratio;
  albumZoom = next;
  albumViewerClampPan();
  albumViewerApplyZoom();
}

function albumViewerSetVideoMode(on) {
  const img = document.getElementById("albumViewerImg");
  const video = document.getElementById("albumViewerVideo");
  const hint = document.getElementById("albumViewerZoomHint");
  if (img) img.style.display = on ? "none" : "";
  if (video) video.style.display = on ? "" : "none";
  if (hint) hint.style.display = on ? "none" : "";
  if (!on) {
    const reset = document.getElementById("albumViewerReset");
    if (reset) reset.style.display = albumZoom > 1.01 ? "" : "none";
    if (hint) hint.textContent = albumZoom > 1.01
      ? t("album_zoom_level", { z: albumZoom.toFixed(1) })
      : t("album_zoom_hint");
  }
}

function albumViewerStopVideo() {
  const video = document.getElementById("albumViewerVideo");
  if (!video) return;
  try { video.pause(); } catch (e) {}
  video.removeAttribute("src");
  try { video.load(); } catch (e) {}
}

async function albumViewerOpen(idx) {
  if (idx < 0 || idx >= albumItems.length) return;
  albumViewerIdx = idx;
  const it = albumItems[idx];
  const seq = ++albumViewerSeq;
  const box = document.getElementById("albumViewer");
  const img = document.getElementById("albumViewerImg");
  const video = document.getElementById("albumViewerVideo");
  const meta = document.getElementById("albumViewerMeta");
  const dl = document.getElementById("albumViewerDl");
  if (!box) return;
  box.style.display = "flex";
  albumViewerRevoke();
  albumViewerStopVideo();
  albumViewerResetZoom();
  dl.removeAttribute("href");
  const isVideo = albumIsVideo(it);
  albumViewerSetVideoMode(isVideo);
  const info = it.name + " · " + albumFmtSize(it.size) + " · " + new Date(it.mtime).toLocaleString()
    + " · " + (idx + 1) + "/" + albumItems.length;
  if (isVideo) {
    meta.textContent = info;
    const url = albumMediaUrl(it.name);
    dl.href = url;
    dl.download = it.name;
    if (video) {
      video.src = url;
      try { video.load(); } catch (e) {}
      try {
        const p = video.play();
        if (p && p.catch) p.catch(function () {});
      } catch (e) {}
    }
    return;
  }
  // 先用縮圖頂住，原圖（可能幾 MB 嘅 base64）攞到再換
  if (img) img.src = albumThumbCache[albumKey(it)] || "";
  meta.textContent = info + " · " + t("album_full_loading");
  try {
    const res = await Alpha2Api.cameraPhoto({ name: it.name });
    if (!res.ok) throw new Error(res.error || "unknown");
    if (seq !== albumViewerSeq) return;   // 期間已經跳去另一張／關咗
    albumViewerUrl = albumB64ToBlobUrl(res.jpegBase64);
    if (img) img.src = albumViewerUrl;
    dl.href = albumViewerUrl;
    dl.download = it.name;
    meta.textContent = info;
  } catch (e) {
    if (seq !== albumViewerSeq) return;
    showError(t("album_ctx"), e);
    meta.textContent = it.name + " · " + t("album_load_fail", { msg: e.message });
  }
}

function albumViewerStep(d) {
  if (albumViewerIdx < 0 || !albumItems.length) return;
  const n = albumViewerIdx + d;
  if (n < 0 || n >= albumItems.length) return;
  albumViewerOpen(n);
}

function albumViewerClose() {
  albumViewerSeq++;
  albumViewerIdx = -1;
  albumViewerRevoke();
  albumViewerStopVideo();
  albumViewerResetZoom();
  const box = document.getElementById("albumViewer");
  if (box) box.style.display = "none";
  const img = document.getElementById("albumViewerImg");
  if (img) { img.removeAttribute("src"); img.style.display = ""; }
  const video = document.getElementById("albumViewerVideo");
  if (video) video.style.display = "none";
}

async function albumViewerDelete() {
  if (albumViewerIdx < 0) return;
  const it = albumItems[albumViewerIdx];
  if (!window.confirm(t("album_confirm_delete", { name: it.name }))) return;
  try {
    const res = await Alpha2Api.cameraPhotoDelete({ name: it.name });
    if (!res.ok) throw new Error(res.error || "unknown");
  } catch (e) {
    showError(t("album_ctx"), e);
    albumSetHint(t("album_delete_fail", { msg: e.message }));
    return;
  }
  const idx = albumViewerIdx;
  albumAfterDelete(it.name);   // 同批量刪除共用：改 albumItems／計數／選擇／縮圖 cache
  albumRenderGrid();
  albumSetHint(t("album_deleted", { name: it.name }));
  if (!albumItems.length) { albumViewerClose(); return; }
  albumViewerOpen(Math.min(idx, albumItems.length - 1));   // 刪完跳去下一張（最後一張就上一張）
}

function albumViewerZoomInit() {
  if (albumViewerZoomBound) return;
  const stage = document.getElementById("albumViewerStage");
  if (!stage) return;
  albumViewerZoomBound = true;

  function pointersList() {
    const a = [];
    for (const k in albumZoomPtrs) {
      if (Object.prototype.hasOwnProperty.call(albumZoomPtrs, k)) a.push(albumZoomPtrs[k]);
    }
    return a;
  }
  function pinchDist() {
    const a = pointersList();
    if (a.length < 2) return 0;
    const dx = a[0].x - a[1].x;
    const dy = a[0].y - a[1].y;
    return Math.sqrt(dx * dx + dy * dy);
  }

  stage.addEventListener("wheel", function (e) {
    if (albumViewerIsVideoOpen()) return;
    e.preventDefault();
    albumViewerZoomAt(Math.exp(-e.deltaY * 0.0015), e.clientX, e.clientY);
  }, false);

  stage.addEventListener("dblclick", function (e) {
    if (albumViewerIsVideoOpen()) return;
    e.preventDefault();
    if (albumZoom > 1.01) albumViewerResetZoom();
    else albumViewerZoomAt(2.5, e.clientX, e.clientY);
  });

  stage.addEventListener("pointerdown", function (e) {
    if (albumViewerIsVideoOpen()) return;
    if (e.pointerType === "mouse") {
      if (albumZoom <= 1.01) return; // 未放大：唔攔正常 click／右鍵
      if (e.button !== 0) return;
    }
    albumZoomPtrs[e.pointerId] = { x: e.clientX, y: e.clientY };
    try { stage.setPointerCapture(e.pointerId); } catch (err) {}
    const n = Object.keys(albumZoomPtrs).length;
    if (n >= 2) {
      albumDragLast = null;
      albumPinchLastDist = pinchDist();
    } else if (albumZoom > 1.01) {
      albumDragLast = { x: e.clientX, y: e.clientY };
      stage.classList.add("dragging");
    }
  });

  stage.addEventListener("pointermove", function (e) {
    const prev = albumZoomPtrs[e.pointerId];
    if (!prev) return;
    const dx = e.clientX - prev.x;
    const dy = e.clientY - prev.y;
    albumZoomPtrs[e.pointerId] = { x: e.clientX, y: e.clientY };
    const n = Object.keys(albumZoomPtrs).length;
    if (n >= 2) {
      const dist = pinchDist();
      if (albumPinchLastDist > 0 && dist > 0) {
        const a = pointersList();
        const mx = a.length >= 2 ? (a[0].x + a[1].x) / 2 : e.clientX;
        const my = a.length >= 2 ? (a[0].y + a[1].y) / 2 : e.clientY;
        const factor = dist / albumPinchLastDist;
        if (Math.abs(factor - 1) > 0.001) albumViewerZoomAt(factor, mx, my);
      }
      albumPinchLastDist = dist;
      e.preventDefault();
      return;
    }
    if (albumDragLast && albumZoom > 1.01) {
      albumPanX += dx;
      albumPanY += dy;
      albumDragLast = { x: e.clientX, y: e.clientY };
      albumViewerClampPan();
      albumViewerApplyZoom();
      e.preventDefault();
    }
  });

  function endPointer(e) {
    if (!albumZoomPtrs[e.pointerId]) return;
    delete albumZoomPtrs[e.pointerId];
    try { stage.releasePointerCapture(e.pointerId); } catch (err) {}
    const n = Object.keys(albumZoomPtrs).length;
    if (n < 2) albumPinchLastDist = 0;
    if (n === 0) {
      albumDragLast = null;
      stage.classList.remove("dragging");
      albumViewerApplyZoom();
    } else if (n === 1) {
      const a = pointersList();
      albumDragLast = albumZoom > 1.01 ? { x: a[0].x, y: a[0].y } : null;
    }
  }
  stage.addEventListener("pointerup", endPointer);
  stage.addEventListener("pointercancel", endPointer);
}

if (document.readyState === "loading") {
  document.addEventListener("DOMContentLoaded", albumViewerZoomInit);
} else {
  albumViewerZoomInit();
}

document.addEventListener("keydown", function (e) {
  const box = document.getElementById("albumViewer");
  if (!box || box.style.display === "none") return;
  const video = document.getElementById("albumViewerVideo");
  if (video && video.style.display !== "none" && document.activeElement === video) return;
  if (e.key === "Escape") albumViewerClose();
  else if (e.key === "ArrowLeft") albumViewerStep(-1);
  else if (e.key === "ArrowRight") albumViewerStep(1);
});
