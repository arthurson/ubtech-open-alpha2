// Open Alpha2 — client logic (app-log.js)
// 內容: WebSocket event log、頁面初始化 (DOMContentLoaded)。這個檔案要最後 load, 因為 init() 要用完其他所有 app-*.js 定義的 build*()/refresh*() function。
// 全部檔案共用 window/global scope (沒有用 ES module), 載入順序由 index.html 的
// <script src="..."> 順序決定 - 詳見 index.html 頭那段 comment。

// ---------------- WebSocket event log ----------------

let ws;
let wsBootId = null; // server 每次起身派新 bootId（見 WebSocketServer.BOOT_ID）——
function connectWs() { // 舊 tab（裝機嗰陣開住）斷線重連見到唔同即 reload 攞新 JS。
  const proto = location.protocol === "https:" ? "wss://" : "ws://";
  // 面板 token：WebSocket 設不到 header，鎖機時用 ?panel_token= query fallback（見 PanelAuth）。
  let wsUrl = proto + location.host + "/ws";
  try {
    const pt = (typeof panelTokenGet === "function") ? panelTokenGet() : "";
    if (pt) wsUrl += "?panel_token=" + encodeURIComponent(pt);
  } catch (ign) {}
  ws = new WebSocket(wsUrl);

  ws.onopen = function () {
    appendLog({ type: "connection", time: nowTimeStr(), data: t("ws_connected") });
  };
  ws.onclose = function () {
    appendLog({ type: "connection", time: nowTimeStr(), data: t("ws_disconnected_retry") });
    // 機械人死機／reboot：停 IK 動畫，唔好重連後自動做返舊動作。
    try { if (typeof ikOnLinkDown === "function") ikOnLinkDown(); } catch (ign) {}
    setTimeout(connectWs, 3000);
  };
  ws.onerror = function () {
    // 有啲死機情況 TCP 未即刻斷，onclose 可能唔會即時嚟；onerror 先停 IK。
    try { if (typeof ikOnLinkDown === "function") ikOnLinkDown(); } catch (ign) {}
    ws.close();
  };
  ws.onmessage = function (evt) {
    try {
      const msg = JSON.parse(evt.data);
      if (msg && msg.type === "connected" && msg.bootId) {
        if (wsBootId && wsBootId !== msg.bootId) {
          location.reload(); // app 重裝/重啟，呢頁 JS 舊咗——即刻攞新版。
          return;
        }
        wsBootId = msg.bootId;
      }
      appendLog(msg);
    } catch (e) {
      appendLog({ type: "raw", time: "", data: evt.data });
    }
  };
}

function nowTimeStr() {
  return new Date().toLocaleTimeString("zh-HK", { hour12: false });
}

/** 統一的語意配對＋TTS＋動作觸發函數 — 各種輸入方法（文字輸入等）都用這個
 *  方法處理，同 sendSpeechChatText() 後半段邏輯一致。 */
function triggerSemanticSimulate(text, fromVoice) {
  if (!text) return;
  Alpha2Api.speechSemanticSimulate( { text: text }).then(function (res) {
    if (!res || !res.ok) return;
    if (!res.matched) {
      appendSpeechChatLine("xiaozhi-msg-system", t("speech_chat_simulate_no_match"));
      return;
    }
    // 對話界面僅顯示中英文對白 — [TYPE operation] 動作ID detail 行不在對話流顯示 (Event Log 有同樣資訊)。
    if (res.answer) {
      appendSpeechChatLine("xiaozhi-msg-assistant", res.answer);
    }
  });
}

/** 對話界面文字過濾：如果辨識結果還是 JSON 字串
 * （例如 {"text":"你好","rc":4}），抽出個 text 出來；抽不到就回空字串，
 *  user 氣泡不會出現大括號／引號等「代碼」。 */
function cleanChatText(s) {
  if (!s) return "";
  const t = String(s).trim();
  if (t.indexOf("{") === 0 && t.indexOf("}") > 0) {
    const m = t.match(/"text"\s*:\s*"([^"]*)"/);
    return m ? m[1] : "";
  }
  return t;
}

const MAX_LOG_LINES = 200;

// chest_broadcast_debug / mic_broadcast_debug 這兩個 event type 純粹是
// RobotEventReceiver.java 度收集「未知 payload」用的診斷 event (見
// RobotEventReceiver 個 CHEST_ACTION 同那 8 個 mic-related case 的 comment) -
// 沒有對應的 UI tile/chart, 印落 Event Log 僅洗版, 沒有實質資訊價值 (真正想看
// payload 要靠 logcat 的 Log.i, 不是靠這個 WebSocket event)。同 accel 一樣,
// 跳過 log DOM, 但不阻擋這個 event 本身經 EventBus 繼續 publish - 這裡僅
// 前端不顯示, RobotEventReceiver.java 那邊的收集機制完全沒有改。
const SILENCED_LOG_TYPES = ["accel", "chest_broadcast_debug", "mic_broadcast_debug"];

function appendLog(msg) {
  if (SILENCED_LOG_TYPES.indexOf(msg.type) === -1) {
    const log = document.getElementById("eventLog");
    const line = document.createElement("div");
    // type 白名單入 className（server 控字串）；time/data 照 escapeHtml。
    const safeType = /^[A-Za-z0-9_-]+$/.test(msg.type || "") ? msg.type : "raw";
    line.className = "log-line log-type-" + safeType;
    const dataStr = typeof msg.data === "object" ? JSON.stringify(msg.data) : msg.data;
    line.innerHTML = "<span class=\"log-time\">[" + escapeHtml(msg.time) + "]</span> <b>" + escapeHtml(msg.type) + "</b> " + escapeHtml(dataStr);
    log.appendChild(line);
    // Cap the number of DOM nodes kept around for any other, lower-frequency event
    // type too, as a safety net against unbounded growth over a long session.
    while (log.childElementCount > MAX_LOG_LINES) {
      log.removeChild(log.firstChild);
    }
    if (document.getElementById("autoScroll").checked) {
      log.scrollTop = log.scrollHeight;
    }
  }

  // A couple of event types also update a dedicated tile, not just the scrolling log,
  // since the HTTP call that triggered them (requestRobotUUID(), the battery receiver)
  // doesn't carry the actual result back in its own response.
  if (msg.type === "robot_uuid" && msg.data) {
    const el = document.getElementById("uuidOut");
    // 後端讀不到 (timeout/空) 會 publish {"uuid":null}；uuid:null 顯示讀取失敗，有 uuid 先走清洗+顯示流程。
    if (!msg.data.uuid) {
      if (el) el.textContent = t("chest_cmd55_fail");
      return;
    }
    // SN 欄位可能帶 \0 padding — 去除控制字元先顯示。
    // EEPROM 尾段殘留可能是非零垃圾 byte，顯示會出方塊/亂碼 (Java 端 RobotEventReceiver 已有白名單過濾，這裡第二重保障)。SN 合法字元集只有英數/-/_。
    const clean = String(msg.data.uuid).replace(/[^A-Za-z0-9\-_]/g, "").trim();
    if (el) el.textContent = clean;
    uuidUpdateCard(clean);
  }
  // 配對碼經 EventBus publish "xiaozhi_activation" type，除了印上面通用 #eventLog，亦觸發 xiaozhiShowActivationCode()
  // (用 typeof 檢查，因 app-log.js 可能在 app-xiaozhi.js 之前執行，或 build 無小智功能)。xiaozhiShowActivationCode() 已有防重複顯示，這裡不再擋。
  if (msg.type === "xiaozhi_activation" && msg.data && msg.data.code) {
    if (typeof xiaozhiShowActivationCode === "function") {
      xiaozhiShowActivationCode(msg.data.code);
    }
  }
  if (msg.type === "battery" && msg.data) {
    const el = document.getElementById("batteryOut");
    const d = msg.data;
    const pct = (d.level != null && d.level >= 0)
      ? (d.scale != null && d.scale > 0 ? Math.round(d.level * 100 / d.scale) : d.level)
      : null;
    if (el) el.textContent = (pct != null ? pct + "%" : "—") + (d.charging ? " " + t("battery_charging") : "");
  }
  if (msg.type === "asr_result" && msg.data) {
    // 對話界面：辨識結果顯示做 user 氣泡 (經 cleanChatText 過濾，JSON 碎片不出現在對話流)。
    const cleanAsr = cleanChatText(msg.data.text);
    if (cleanAsr && typeof appendSpeechChatLine === "function") {
      // 單字 final（啊/嗯/哦之類底噪）連氣泡都不出——真人單字指令（嗨）
      // 一樣不出氣泡，可用「你好」代替；打字照出不影響。
      // 想看 Vosk 實際聽到什麼，語音頁即時 partial 行＋logcat "final:" 照有。
      if (cleanAsr.length < 2) {
        // 不出氣泡，不配對，直接處理下一個 event。
      } else {
        appendSpeechChatLine("xiaozhi-msg-user", cleanAsr);
        triggerSemanticSimulate(cleanAsr, true);
      }
    }
  }
  // Vosk 即時 partial — 僅顯示在語音頁 Vosk 卡狀態行，不入對話流 (成句先經 asr_result 入氣泡＋管線)。
  if (msg.type === "asr_partial" && msg.data && msg.data.text) {
    const partial = document.getElementById("voskPartialOut");
    if (partial) partial.textContent = msg.data.text;
  }
  if (msg.type === "vosk_state" && msg.data) {
    if (typeof voskRenderStatus === "function") voskRenderStatus(msg.data);
  }
  // Vosk 模型下載進度（後端 VoskController.publishDl 主動推，downloading/unzipping 每 ~0.5s 一個，done/error/cancelled 收尾一個）。
  if (msg.type === "vosk_download" && msg.data) {
    if (typeof voskRenderDownload === "function") voskRenderDownload(msg.data);
    // event 推 done 都要執行 poll 收尾那截（停 timer＋refresh＋自動 load 狀態），
    // 不是僅渲染 % 會停在 100% 不懂跳去 ready。
    if (msg.data.state === "done" || msg.data.state === "error" || msg.data.state === "cancelled") {
      if (typeof voskPollDownloadOnce === "function") voskPollDownloadOnce();
    } else if (typeof voskPollDownload === "function") {
      voskPollDownload();
    }
  }
  // 動作包下載進度（後端 ActionsPackController.publishPack 主動推，同 vosk_download 一致）。
  if (msg.type === "actions_pack" && msg.data) {
    if (typeof actionsPackRenderStatus === "function") actionsPackRenderStatus(msg.data);
    if (msg.data.state === "done" || msg.data.state === "error" || msg.data.state === "cancelled") {
      if (typeof actionsPackPollDownloadOnce === "function") actionsPackPollDownloadOnce();
    } else if (typeof actionsPackPollDownload === "function") {
      actionsPackPollDownload();
    }
  }
  // APK 下載進度（後端 ApkDownloadController.publishApk 主動推，同上）。
  if (msg.type === "apk" && msg.data) {
    if (typeof apkRenderStatus === "function") apkRenderStatus(msg.data);
    if (msg.data.state === "done" || msg.data.state === "error" || msg.data.state === "cancelled") {
      if (typeof apkPollDownloadOnce === "function") apkPollDownloadOnce();
    } else if (typeof apkPollDownload === "function") {
      apkPollDownload();
    }
  }
  if (msg.type === "sonar_obstacle" && msg.data) {
    sonarThresholdCm = msg.data.thresholdCm;
    sonarHistory.push({ triggered: !!msg.data.triggered });
    if (sonarHistory.length > SONAR_HISTORY_LEN) {
      sonarHistory.shift();
    }
    drawSonarChart();
  }
  if (msg.type === "alpha2_pir_state" && msg.data) {
    onAlpha2PirState(msg.data);
  }
  // 音量反向同步：機械人嗰邊改音量（頭頂 +/- 鍵／語音大細聲／第二個分頁條
  // slider）→ LedCenter volume receiver 播 volume_changed → 兩邊 slider
  // 即時跟（見 app-servo.js onVolumeChangedEvent；正向 HTML→機械人經 API
  // 回包同步，唔經呢度）。
  if (msg.type === "volume_changed" && msg.data) {
    if (typeof onVolumeChangedEvent === "function") onVolumeChangedEvent(msg.data);
  }
  if (msg.type === "accel" && msg.data) {
    onAccelSample(msg.data);
  }
  // 跌倒後自動起身的開關狀態（FallRecoveryCenter 於狀態改變時發佈；僅用於同步加速度計卡片的開關）。
  if (msg.type === "fall_recovery" && msg.data && typeof fallApplyStatus === "function") {
    try { fallApplyStatus(msg.data); } catch (e) { /* ignore */ }
  }
  // 小智 (XiaoZhi) AI 對話 - 全部 xiaozhi_* event type 交給 app-xiaozhi.js 的
  // xiaozhiHandleEvent() 統一處理 (state/stt/llm/tts/mcp/system/alert), 這裡僅
  // 做 dispatch, 不在這個檔案重複寫渲染邏輯。app-xiaozhi.js 雖然在 index.html
  // 排在這個檔案之前 load, 但 appendLog() 本身要等 WebSocket message 才會 call
  // 到, 所以 xiaozhiHandleEvent 這個時候實質上一定已經定義了。
  if (msg.type.indexOf("xiaozhi_") === 0 && msg.data) {
    xiaozhiHandleEvent(msg.type, msg.data);
  }
  // 手柄事件直達手柄頁「最後按鍵」等即時位 (gamepad_key/bt/axis)，唔經 Log 先顯示。
  // app-gamepad.js 雖然排在這個檔案之前 load，但呢度係 WS message 到先 call，
  // 實質一定已定義；加 typeof 守衛防舊緩存頁。
  if ((msg.type === "gamepad_key" || msg.type === "gamepad_bt" || msg.type === "gamepad_axis"
      || msg.type === "gamepad_state")
      && msg.data && typeof onGamepadKeyEvent === "function") {
    try { onGamepadKeyEvent(msg.type, msg.data); } catch (e) { /* ignore */ }
  }
  // tts_end 不帶 "xiaozhi_" 前綴 (機身/Android 本地 TTS 讀完一句的全域訊號,
  // 不止小智專用, 見 MainActivity 個 onServerPlayEnd/
  // UtteranceProgressListener.onDone() 兩處 comment), 所以行不到上面那條
  // catch-all - 這裡獨立轉一句去 xiaozhiHandleEvent(), 等小智 tab 的本地
  // TTS 隊列 (xiaozhiTtsQueue) 知道可以讀下一句 (見 xiaozhiHandleEvent() 個
  // "tts_end" case)。
  if (msg.type === "tts_end") {
    xiaozhiHandleEvent(msg.type, msg.data);
  }
}

function clearLog() {
  document.getElementById("eventLog").innerHTML = "";
}

/** 複製目前 Event Log 畫面內容到剪貼簿（DOM 最多保留 MAX_LOG_LINES 行，所以只複製
 *  畫面所見的內容）。用 textContent 取回已渲染文字，時間／type／data 格式與畫面一致。 */
function copyLog() {
  const log = document.getElementById("eventLog");
  if (!log) return;
  const lines = [];
  for (let i = 0; i < log.children.length; i++) {
    lines.push(log.children[i].textContent);
  }
  const text = lines.join("\n") + (lines.length ? "\n" : "");
  const btn = document.getElementById("copyLogBtn");
  function done() {
    if (!btn) return;
    btn.textContent = t("log_copied");
    setTimeout(function () { btn.textContent = t("copy_log_btn"); }, 1500);
  }
  // 舊 WebView（http 區網）冇 navigator.clipboard，用 textarea＋execCommand fallback。
  function fallback() {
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
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(done).catch(fallback);
  } else {
    fallback();
  }
}

function escapeHtml(s) {
  const div = document.createElement("div");
  div.textContent = s;
  return div.innerHTML;
}

// ---------------- init ----------------

window.addEventListener("DOMContentLoaded", function () {
  // 鎖屏檢查行先：啟用＋未解鎖即開浮層蓋住面版＋壓住後面 init 的 401 誤報（見 app-core.js）。
  if (typeof panelLockCheck === "function") panelLockCheck();
  buildServoGrid();
  buildHeadColorPicker();
  buildEyeColorPicker();
  if (typeof perledBuild === "function") perledBuild();
  if (typeof perledPollLoop === "function") perledPollLoop();
  setTtsEngine("android"); // Android 內置 TTS，載入引擎/語言清單
  // Vosk 卡初始化 (model 掃描＋狀態同步，有卡先做)。
  if (document.getElementById("voskModelBtns") && typeof voskRefreshModels === "function") {
    voskRefreshModels();
  }
  // 裝置資訊 UUID＋胸板固件改入頁自動直顯 (不用再按鈕)。
  refreshDeviceInfo();
  refreshAppVersion();
  requestUuid();
  refreshChestFw();
  // 實驗 tab 面板 token 狀態行（有卡先做；auth/status 永遠開放，不用驚 401）。
  if (typeof panelAuthRefreshStatus === "function") panelAuthRefreshStatus();
  applyUiLanguage();
  refreshVolume();
  if (typeof gamepadInitPage === "function") gamepadInitPage();
  // 掣淨識推唔識讀嗰幾組：入頁問返機身真態擺返個掣（mapping toggle 改過都會對返）。
  if (typeof syncSonarUi === "function") syncSonarUi();
  if (typeof syncPirUi === "function") syncPirUi();
  if (typeof syncAccelToggle === "function") syncAccelToggle();
  if (typeof fallInit === "function") fallInit();
  connectWs();
  musicInit();
  if (typeof radioInit === "function") radioInit();
  if (typeof refreshSupportedSizes === "function") refreshSupportedSizes();
  if (typeof buildCameraPhoto9Grid === "function") buildCameraPhoto9Grid();
});


