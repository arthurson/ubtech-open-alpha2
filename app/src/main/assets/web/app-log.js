// Open Alpha2 — client logic (app-log.js)
// 內容: WebSocket event log、頁面初始化 (DOMContentLoaded)。這個檔案要最後 load, 因為 init() 要用完其他所有 app-*.js 定義的 build*()/refresh*() function。
// 全部檔案共用 window/global scope (沒有用 ES module), 載入順序由 index.html 的
// <script src="..."> 順序決定 - 詳見 index.html 頭那段 comment。

// ---------------- WebSocket 事件日誌 ----------------

let ws;
let wsBootId = null; // server 每次起身派新 bootId（見 WebSocketServer.BOOT_ID）——
function connectWs() { // 舊 tab（裝機的時候開住）斷線重連見到不同即 reload 取新 JS。
  const proto = location.protocol === "https:" ? "wss://" : "ws://";
  // 面板 token：WebSocket 設不到 header，鎖機時用 ?panel_token= query fallback（見 PanelAuth）。
  let wsUrl = proto + location.host + "/ws";
  try {
    const pt = (typeof panelTokenGet === "function") ? panelTokenGet() : "";
    if (pt) wsUrl += "?panel_token=" + encodeURIComponent(pt);
  } catch (ign) {}
  ws = new WebSocket(wsUrl);
  const sock = ws;
  let lastRx = Date.now();
  // 機械人 reboot 後舊 socket 可能半開（或者卡喺 CONNECTING），onclose 唔會嚟。
  // server 約每 10 秒送 hb，30 秒收唔到任何嘢就自己棄掉重連。
  const watchdog = setInterval(function () {
    if (Date.now() - lastRx < 30000) return;
    const onclose = sock.onclose;
    sock.onopen = sock.onmessage = sock.onerror = sock.onclose = null;
    try { sock.close(); } catch (ign) {}
    onclose();
  }, 5000);

  ws.onopen = function () {
    appendLog({ type: "connection", time: nowTimeStr(), data: t("ws_connected") });
  };
  ws.onclose = function () {
    clearInterval(watchdog);
    appendLog({ type: "connection", time: nowTimeStr(), data: t("ws_disconnected_retry") });
    // 機械人死機／reboot：停 IK 動畫，不要重連後自動做回舊動作。
    try { if (typeof ikOnLinkDown === "function") ikOnLinkDown(); } catch (ign) {}
    setTimeout(connectWs, 3000);
  };
  ws.onerror = function () {
    // 有些死機情況 TCP 未立即斷，onclose 可能不會即時來；onerror 先停 IK。
    try { if (typeof ikOnLinkDown === "function") ikOnLinkDown(); } catch (ign) {}
    ws.close();
  };
  ws.onmessage = function (evt) {
    lastRx = Date.now();
    try {
      const msg = JSON.parse(evt.data);
      if (msg && msg.type === "hb") return;
      if (msg && msg.type === "connected" && msg.bootId) {
        if (wsBootId && wsBootId !== msg.bootId) {
          location.reload(); // app 重裝/重啟，這頁 JS 舊了——立即取新版。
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
 *  方法處理，與 sendSpeechChatText() 後半段邏輯一致。 */
function triggerSemanticSimulate(text, fromVoice) {
  if (!text) return;
  const thinking = (typeof speechThinkingStart === "function") ? speechThinkingStart() : null;
  Alpha2Api.speechSemanticSimulate( { text: text }).then(function (res) {
    if (typeof speechThinkingDone === "function") speechThinkingDone(thinking);
    if (!res || !res.ok) return;
    if (res.streaming || res.busy) return; // LLM：內容經 llm_reply event 到
    if (!res.matched) {
      appendSpeechChatLine("xiaozhi-msg-system", t("speech_chat_simulate_no_match"));
      return;
    }
    // 對話界面僅顯示中英文對白 — [TYPE operation] 動作ID detail 行不在對話流顯示 (Event Log 有同樣資訊)。
    if (res.answer) {
      appendSpeechChatLine("xiaozhi-msg-assistant", res.answer);
    }
    if (res.llm && res.llmStats && typeof llmStatsText === "function") {
      const statsLine = llmStatsText(res.llmStats, true);
      if (statsLine) appendSpeechChatLine("xiaozhi-msg-system", statsLine);
    }
  }).catch(function () {
    if (typeof speechThinkingDone === "function") speechThinkingDone(thinking);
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

const MAX_LOG_LINES = 500;
// 後台 buffer 比畫面大：toggle 關住時收到的 chest_rcv 都會記住，
// 開回 toggle 可以立即補顯示（畫面仍然最多 MAX_LOG_LINES 行）。
const MAX_LOG_BUFFER = 2000;
const logBuffer = [];

// chest_rcv toggle：開=顯示所有已記錄的胸板 raw frame（包括 toggle 關住時收到的），
// 關=立即 hide 晒所有 chest_rcv（其他 event 照舊）。預設關，記 localStorage。
let chestRcvVisible = false;
try { chestRcvVisible = localStorage.getItem("chestRcvVisible") === "1"; } catch (ign) {}
function setChestRcvToggle(on) {
  chestRcvVisible = !!on;
  try { localStorage.setItem("chestRcvVisible", on ? "1" : "0"); } catch (ign) {}
  renderLogFromBuffer();
}

// chest_broadcast_debug / mic_broadcast_debug 這兩個 event type 純粹是
// RobotEventReceiver.java 度收集「未知 payload」用的診斷 event (見
// RobotEventReceiver 個 CHEST_ACTION 與那 8 個 mic-related case 的 comment) -
// 沒有對應的 UI tile/chart, 印落 Event Log 僅洗版, 沒有實質資訊價值 (真正想看
// payload 要靠 logcat 的 Log.i, 不是靠這個 WebSocket event)。與 accel 一樣,
// 跳過 log DOM, 但不阻擋這個 event 本身經 EventBus 繼續 publish - 這裡僅
// 前端不顯示, RobotEventReceiver.java 那邊的收集機制完全沒有改。
const SILENCED_LOG_TYPES = ["accel", "chest_broadcast_debug", "mic_broadcast_debug", "llm_reply"];

// 解釋型 event 對應的來源 chest cmd：顯示在 type 前面，方便與 raw frame 對照。
// 升級類 event 橫跨多個 cmd，所以用範圍／斜線表示。
const LOG_TYPE_CMD = {
  robot_uuid: "0x37",
  battery: "0x80",
  alpha2_pir_state: "0x93",
  chest_mute_key: "0x91",
  chest_shutdown: "0x83",
  chest_fw: "0x33",
  battery_fw: "0x39",
  sonar_obstacle: "0x81",
  chest_upgrade_progress: "0x30–0x32",
  chest_upgrade_done: "0x30–0x32",
  battery_upgrade_progress: "0x45–0x47",
  battery_upgrade_done: "0x45–0x47",
  servo_upgrade_progress: "0x10/0x11",
  servo_upgrade_done: "0x10/0x11/0x86",
  servo_upgrade_result: "0x86",
  chest_battery_update: "0x94",
  chest_forbid_action: "0x8C",
  chest_low_battery: "0x80",
  chest_overheat_squat: "0x92",
  chest_touch_board: "0x89"
};

// 來自頭板 cmd 嘅解釋型 event（顯示成「頭 0x81 …」／「Head 0x81 …」）。
const LOG_TYPE_HEAD_CMD = {
  head_fall_direction: "0x83",
  head_sound_direction: "0x82"
};

// Event type 顯示名（跟 uiLang 切中／英）；未知 type 就 fallback 原字串。
const LOG_TYPE_LABELS = {
  accel: { zh: "加速度", en: "Accelerometer" },
  action_stop: { zh: "動作停止", en: "Action stopped" },
  actions_pack: { zh: "動作包", en: "Actions pack" },
  alpha2_pir_state: { zh: "PIR 感應", en: "PIR sensor" },
  apk: { zh: "APK 下載", en: "APK download" },
  asr_partial: { zh: "語音辨識中", en: "ASR partial" },
  asr_result: { zh: "語音辨識結果", en: "ASR result" },
  authorize: { zh: "授權", en: "Authorize" },
  battery: { zh: "電池", en: "Battery" },
  battery_fw: { zh: "電池固件", en: "Battery firmware" },
  bt_connection: { zh: "藍牙連線", en: "Bluetooth connection" },
  chest_broadcast_debug: { zh: "胸板 broadcast 診斷", en: "Chest broadcast debug" },
  chest_battery_update: { zh: "胸板電池升級結果", en: "Chest battery update result" },
  chest_forbid_action: { zh: "胸板禁止動作", en: "Chest: action forbidden" },
  chest_low_battery: { zh: "胸板低電旗標", en: "Chest low-battery flag" },
  chest_fw: { zh: "胸板固件", en: "Chest firmware" },
  chest_mute_key: { zh: "胸板 mute 鍵", en: "Chest mute key" },
  chest_rcv: { zh: "胸板原始回報", en: "Chest raw frame" },
  chest_overheat_squat: { zh: "過熱蹲下", en: "Overheat squat" },
  chest_shutdown: { zh: "胸板關機通知", en: "Chest shutdown notice" },
  chest_touch_board: { zh: "胸板觸摸板", en: "Chest touch board" },
  chest_upgrade_done: { zh: "胸板升級完成", en: "Chest upgrade done" },
  chest_upgrade_progress: { zh: "胸板升級進度", en: "Chest upgrade progress" },
  battery_upgrade_done: { zh: "電池升級完成", en: "Battery upgrade done" },
  battery_upgrade_progress: { zh: "電池升級進度", en: "Battery upgrade progress" },
  connection: { zh: "WebSocket 連線", en: "WebSocket connection" },
  fall_recovery: { zh: "跌倒恢復", en: "Fall recovery" },
  gamepad_axis: { zh: "手柄搖桿", en: "Gamepad axis" },
  gamepad_bt: { zh: "手柄藍牙", en: "Gamepad Bluetooth" },
  gamepad_key: { zh: "手柄按鍵", en: "Gamepad key" },
  gamepad_state: { zh: "手柄狀態", en: "Gamepad state" },
  gamepad_touch: { zh: "手柄觸控", en: "Gamepad touch" },
  gesture: { zh: "手勢", en: "Gesture" },
  head_fall_direction: { zh: "頭板跌倒方向", en: "Head fall direction" },
  head_key: { zh: "頭板按鍵", en: "Head key" },
  head_key_native: { zh: "頭板原生按鍵", en: "Head native key" },
  head_rcv: { zh: "頭板原始回報", en: "Head raw frame" },
  head_sound_direction: { zh: "頭板聲源方向", en: "Head sound direction" },
  llm_state: { zh: "本地 LLM 狀態", en: "Local LLM state" },
  mic_broadcast_debug: { zh: "MIC broadcast 診斷", en: "MIC broadcast debug" },
  mic_state: { zh: "MIC 狀態", en: "MIC state" },
  net_connect: { zh: "網絡連線", en: "Network connect" },
  qr_code: { zh: "QR Code", en: "QR Code" },
  raw: { zh: "原始訊息", en: "Raw message" },
  robot_interrupted: { zh: "機械人被打斷", en: "Robot interrupted" },
  robot_uuid: { zh: "機械人 UUID", en: "Robot UUID" },
  semantic_match: { zh: "語意配對", en: "Semantic match" },
  servo_upgrade_done: { zh: "舵機升級完成", en: "Servo upgrade done" },
  servo_upgrade_progress: { zh: "舵機升級進度", en: "Servo upgrade progress" },
  servo_upgrade_result: { zh: "舵機升級結果", en: "Servo upgrade result" },
  sonar_obstacle: { zh: "聲納障礙", en: "Sonar obstacle" },
  tts_end: { zh: "TTS 完成", en: "TTS end" },
  volume_changed: { zh: "音量改變", en: "Volume changed" },
  vosk_download: { zh: "Vosk 下載", en: "Vosk download" },
  vosk_state: { zh: "Vosk 狀態", en: "Vosk state" },
  wakeup: { zh: "喚醒", en: "Wakeup" },
  wifi_result: { zh: "WiFi 結果", en: "WiFi result" },
  xiaozhi_activation: { zh: "小智啟用", en: "Xiaozhi activation" },
  xiaozhi_alert: { zh: "小智警示", en: "Xiaozhi alert" },
  xiaozhi_custom: { zh: "小智自訂", en: "Xiaozhi custom" },
  xiaozhi_llm: { zh: "小智 LLM", en: "Xiaozhi LLM" },
  xiaozhi_mcp: { zh: "小智 MCP", en: "Xiaozhi MCP" },
  xiaozhi_mic_state: { zh: "小智 MIC 狀態", en: "Xiaozhi mic state" },
  xiaozhi_state: { zh: "小智狀態", en: "Xiaozhi state" },
  xiaozhi_stt: { zh: "小智 STT", en: "Xiaozhi STT" },
  xiaozhi_system: { zh: "小智系統", en: "Xiaozhi system" },
  xiaozhi_tts: { zh: "小智 TTS", en: "Xiaozhi TTS" }
};

/** 取目前語言的 event type 顯示名；未知 type 回原字串。 */
function logTypeLabel(type) {
  const e = LOG_TYPE_LABELS[type];
  if (!e) return type;
  const en = (typeof uiLang !== "undefined" && uiLang === "en");
  return en ? (e.en || e.zh) : (e.zh || e.en);
}

// 已知 chest cmd 的人話解釋（跟 uiLang 切中／英）；raw chest_rcv 顯示時直接取代 "chest_rcv"。
const CHEST_CMD_NAMES = {
  0x01: { zh: "開機握手", en: "Boot handshake" },
  0x02: { zh: "APP 關機（停止）", en: "APP power off (stop)" },
  0x03: { zh: "動作播放", en: "Play action" },
  0x04: { zh: "聲納開關", en: "Sonar switch" },
  0x05: { zh: "單舵機角度", en: "Single servo angle" },
  0x06: { zh: "讀舵機角度", en: "Read servo angle" },
  0x07: { zh: "暫停", en: "Pause" },
  0x08: { zh: "恢復舵機（已棄用）", en: "Resume motor (deprecated)" },
  0x09: { zh: "停止", en: "Stop" },
  0x0A: { zh: "改舵機 ID", en: "Change servo ID" },
  0x0B: { zh: "舵機 LED（已棄用）", en: "Motor LED (deprecated)" },
  0x0C: { zh: "寫舵機 trim", en: "Write servo trim" },
  0x0D: { zh: "讀舵機 trim", en: "Read servo trim" },
  0x0E: { zh: "讀舵機版本", en: "Read servo version" },
  0x10: { zh: "舵機升級開始", en: "Servo upgrade start" },
  0x11: { zh: "舵機升級資料", en: "Servo upgrade data" },
  0x12: { zh: "舵機指令 0xBA（用途未確認）", en: "Servo cmd 0xBA (unknown)" },
  0x13: { zh: "心跳（已棄用）", en: "Heartbeat (deprecated)" },
  0x14: { zh: "WiFi 狀態", en: "WiFi status" },
  0x15: { zh: "動作", en: "Action" },
  0x16: { zh: "藍牙狀態", en: "Bluetooth status" },
  0x17: { zh: "讀舵機實際角度", en: "Read actual servo angle" },
  0x18: { zh: "舵機指令 FC CF 04（用途未確認）", en: "Servo cmd FC CF 04 (unknown)" },
  0x19: { zh: "馬達電源", en: "Motor power" },
  0x1A: { zh: "儲存鬧鐘", en: "Save alarm" },
  0x1B: { zh: "結束鬧鐘", en: "End alarm" },
  0x1C: { zh: "調校時間", en: "Set time" },
  0x1D: { zh: "讀取時間", en: "Read time" },
  0x1E: { zh: "讀取鬧鐘", en: "Read alarm" },
  0x1F: { zh: "熄頭板電源", en: "Head board power off" },
  0x20: { zh: "debug log 開關", en: "Debug log switch" },
  0x21: { zh: "讀舵機硬件", en: "Read servo hardware" },
  0x23: { zh: "22 軸角度", en: "22-servo angles" },
  0x25: { zh: "電池板 raw 透傳", en: "Battery raw passthrough" },
  0x26: { zh: "聲納 debug", en: "Sonar debug" },
  0x27: { zh: "Android 電源控制", en: "Android power control" },
  0x28: { zh: "電池 debug", en: "Battery debug" },
  0x30: { zh: "胸板升級開始", en: "Chest upgrade start" },
  0x31: { zh: "胸板升級分頁", en: "Chest upgrade page" },
  0x32: { zh: "胸板升級完成", en: "Chest upgrade end" },
  0x33: { zh: "胸板固件版本", en: "Chest firmware version" },
  0x34: { zh: "全舵機角度", en: "All servo angles" },
  0x35: { zh: "充電播放設定", en: "Charge-play setting" },
  0x36: { zh: "寫 UUID", en: "Write UUID" },
  0x37: { zh: "讀 UUID", en: "Read UUID" },
  0x38: { zh: "蹲下", en: "Squat" },
  0x39: { zh: "電池查詢", en: "Battery query" },
  0x40: { zh: "省電模式", en: "Power save" },
  0x41: { zh: "舵機指令 FC CF 03（用途未確認）", en: "Servo cmd FC CF 03 (unknown)" },
  0x42: { zh: "讀 boot 版本（已棄用）", en: "Read boot version (deprecated)" },
  0x43: { zh: "讀舵機硬件版本（已棄用）", en: "Read motor hardware version (deprecated)" },
  0x44: { zh: "mute LED", en: "Mute LED" },
  0x45: { zh: "電池升級開始", en: "Battery upgrade start" },
  0x46: { zh: "電池升級分頁", en: "Battery upgrade page" },
  0x47: { zh: "電池升級完成", en: "Battery upgrade end" },
  0x48: { zh: "被動式紅外線開關", en: "PIR switch" },
  0x49: { zh: "關機設定（[01] 禁止關機／[00] 可關機）", en: "Shutdown setting ([01] forbid / [00] allow)" },
  0x4A: { zh: "舵機指令（用途未確認）", en: "Servo cmd (unknown)" },
  0x4B: { zh: "舵機指令 0x13（用途未確認）", en: "Servo cmd 0x13 (unknown)" },
  0x4C: { zh: "舵機指令 0x05（用途未確認）", en: "Servo cmd 0x05 (unknown)" },
  0x50: { zh: "聲納類模式", en: "Sonar-like mode" },
  0x52: { zh: "重設序號", en: "Reset serial number" },
  0x53: { zh: "廣播讀舵機版本", en: "Broadcast servo version" },
  0x55: { zh: "讀電量", en: "Read battery percent" },
  0x5A: { zh: "寫 RTC＋讀回", en: "Write RTC + read back" },
  0x61: { zh: "讀設定頁", en: "Read config page" },
  0x63: { zh: "開 PIR 旗標", en: "Set PIR flag" },
  0x80: { zh: "電量", en: "Battery level" },
  0x81: { zh: "聲納障礙", en: "Sonar obstacle" },
  0x82: { zh: "角度回報", en: "Angle report" },
  0x83: { zh: "關機通知", en: "Shutdown notice" },
  0x84: { zh: "舵機過熱（已棄用）", en: "Motor overheat (deprecated)" },
  0x85: { zh: "未命名上行（原廠 base.3 列為已知但忽略）", en: "Unnamed upstream (known but ignored by stock base.3)" },
  0x86: { zh: "舵機升級結果", en: "Servo upgrade result" },
  0x87: { zh: "鬧鐘通知", en: "Alarm notice" },
  0x88: { zh: "未命名上行（原廠 base.3 列為已知但忽略）", en: "Unnamed upstream (known but ignored by stock base.3)" },
  0x89: { zh: "觸摸板", en: "Touch board" },
  0x8A: { zh: "DC 狀態", en: "DC state" },
  0x8B: { zh: "聲納距離", en: "Sonar distance" },
  0x8C: { zh: "充電播放回應／禁止動作", en: "Charge-play reply / action forbidden" },
  0x8D: { zh: "電池狀態警示", en: "Battery status alert" },
  0x8E: { zh: "未命名上行（原廠 base.3 列為已知但忽略）", en: "Unnamed upstream (known but ignored by stock base.3)" },
  0x8F: { zh: "未命名上行（原廠 base.3 列為已知但忽略）", en: "Unnamed upstream (known but ignored by stock base.3)" },
  0x90: { zh: "未命名上行（原廠 base.3 列為已知但忽略）", en: "Unnamed upstream (known but ignored by stock base.3)" },
  0x91: { zh: "mute 鍵", en: "Mute key" },
  0x92: { zh: "過熱通知（蹲下＋關馬達電）", en: "Overheat notice (squat + motor power off)" },
  0x93: { zh: "被動式紅外線感應", en: "PIR" },
  0x94: { zh: "電池升級結果（param[0]==0＝成功）", en: "Battery update result (param[0]==0 = success)" },
  0x95: { zh: "電池 debug 回覆", en: "Battery debug reply" },
  0x96: { zh: "姿態轉換（兩板互轉）", en: "Pose transition (relayed between boards)" },
  0x97: { zh: "跌倒（原廠無處理）", en: "Fall down (unhandled in stock firmware app)" }
};

// 已知 head cmd 嘅人話解釋（頭板同胸板 cmd 空間獨立：頭 0x83＝跌倒方向，胸 0x83＝關機通知）。
// 來源：docs/legacy-beta3/AIDL_REFERENCE_ALPHA2.md 頭部 MCU 表（原廠 1.1.7.3 StaticValue）。
const HEAD_CMD_NAMES = {
  0x01: { zh: "耳燈（傳統）", en: "Ear LED (legacy)" },
  0x02: { zh: "眼燈（傳統）", en: "Eye LED (legacy)" },
  0x03: { zh: "嘴燈", en: "Mouth LED" },
  0x04: { zh: "紅外線設定", en: "Infrared setting" },
  0x05: { zh: "開機指令", en: "Startup command" },
  0x06: { zh: "暫停", en: "Pause" },
  0x07: { zh: "繼續", en: "Continue" },
  0x08: { zh: "停燈", en: "Stop LED" },
  0x0A: { zh: "語音狀態耳燈（2-mic）", en: "Speech-state ear LED (2-mic)" },
  0x0B: { zh: "語音狀態眼燈（2-mic）", en: "Speech-state eye LED (2-mic)" },
  0x15: { zh: "頭部動作", en: "Head action" },
  0x16: { zh: "頭部關機", en: "Head shutdown" },
  0x19: { zh: "聲音控制／音量放大", en: "Sound control / amp" },
  0x20: { zh: "開藍牙", en: "Bluetooth on" },
  0x21: { zh: "頭部重開機", en: "Head reboot" },
  0x27: { zh: "降噪開關", en: "Noise reduction switch" },
  0x30: { zh: "頭板升級開始", en: "Head upgrade start" },
  0x31: { zh: "頭板升級分頁", en: "Head upgrade page" },
  0x32: { zh: "頭板升級完成", en: "Head upgrade end" },
  0x33: { zh: "頭板版本", en: "Head version" },
  0x80: { zh: "障礙物", en: "Obstacle" },
  0x81: { zh: "頭部按鍵", en: "Head key" },
  0x82: { zh: "聲源方向", en: "Sound direction" },
  0x83: { zh: "跌倒方向", en: "Fall direction" },
  0x84: { zh: "過熱（原廠無處理）", en: "Overheat (unhandled in stock firmware app)" },
  0x96: { zh: "姿態轉換（兩板互轉）", en: "Pose transition (relayed between boards)" }
};

/** 取目前語言的 cmd 解釋；缺 en 就 fallback zh。 */
function chestCmdName(cmd) {
  const e = CHEST_CMD_NAMES[cmd];
  if (!e) return null;
  const en = (typeof uiLang !== "undefined" && uiLang === "en");
  return en ? (e.en || e.zh) : (e.zh || e.en);
}

/** 取目前語言嘅頭板 cmd 解釋；缺 en 就 fallback zh。 */
function headCmdName(cmd) {
  const e = HEAD_CMD_NAMES[cmd];
  if (!e) return null;
  const en = (typeof uiLang !== "undefined" && uiLang === "en");
  return en ? (e.en || e.zh) : (e.zh || e.en);
}

function isEnLang() {
  return typeof uiLang !== "undefined" && uiLang === "en";
}

function formatCmd(cmd) {
  return "0x" + (cmd < 16 ? "0" : "") + cmd.toString(16).toUpperCase();
}

/** 由 raw wire hex 抽 cmd（長式 cmd 在 index 5，短式在 index 3）。 */
function chestCmdFromHex(hex) {
  const parts = String(hex || "").trim().split(/\s+/);
  if (parts.length < 6) return null;
  const b = [];
  for (let i = 0; i < parts.length; i++) {
    const v = parseInt(parts[i], 16);
    if (isNaN(v)) return null;
    b.push(v);
  }
  for (let i = 0; i + 5 < b.length; i++) {
    if (b[i] === 0xF8 && b[i + 1] === 0x8F) {
      if (b[i + 4] === 0 && (b[i + 3] === 0x05 || b[i + 3] === 0x00)) {
        return b[i + 5];
      }
      return b[i + 3];
    }
  }
  return null;
}

/**
 * 0x8D 要睇 param 先知意思（V352 靜態反組譯）：[01 hi lo]＝過熱、[00 hi lo]＝回復正常
 * （溫度單位 0.1°C）、[02]＝胸板收唔到電池板回覆。其他 cmd／格式回 null。
 */
function chestAlertText(hex) {
  const b = String(hex || "").replace(/[()]/g, "").trim().split(/\s+/).map(function (x) { return parseInt(x, 16); });
  if (b[0] !== 0xF8 || b[1] !== 0x8F || b[5] !== 0x8D || b.length < b[2] + 1) return null;
  const p = b.slice(6, b[2] - 1);
  const en = isEnLang();
  if (p[0] === 2) return en ? "Battery board not responding" : "電池板無回應";
  if (p.length < 3 || p[0] > 1) return null;
  const c = " " + (((p[1] << 8) | p[2]) / 10).toFixed(1) + "°C";
  if (p[0] === 1) return (en ? "Battery overheat" : "電池過熱") + c;
  return (en ? "Battery temperature normal" : "電池溫度回復正常") + c;
}

/** Event Log 顯示用 label：解釋型 event 加來源 cmd；raw chest frame 直接顯示 cmd＋解釋。 */
function logLabel(msg) {
  if (msg.type === "chest_rcv" && msg.data && msg.data.hex) {
    const c = chestCmdFromHex(msg.data.hex);
    if (c != null) {
      return formatCmd(c) + " " + (chestAlertText(msg.data.hex) || chestCmdName(c) || t("log_unknown_cmd"));
    }
    return t("log_unknown_frame");
  }
  if (msg.type === "head_rcv" && msg.data && msg.data.hex) {
    const hc = chestCmdFromHex(msg.data.hex);
    if (hc != null) {
      return (isEnLang() ? "Head " : "頭 ") + formatCmd(hc) + " " + (headCmdName(hc) || t("log_unknown_cmd"));
    }
    return t("log_unknown_frame");
  }
  let cmd = LOG_TYPE_CMD[msg.type] || LOG_TYPE_HEAD_CMD[msg.type] && ((isEnLang() ? "Head " : "頭 ") + LOG_TYPE_HEAD_CMD[msg.type]) || null;
  // battery 有機會是 Android fallback，不要扮是 0x80。
  if (msg.type === "battery" && msg.data && msg.data.source === "android") cmd = null;
  return (cmd ? cmd + " " : "") + logTypeLabel(msg.type);
}

/** chest_rcv 直接顯示 raw hex（括號），其他 event 照舊 JSON。 */
function logDataText(msg) {
  if ((msg.type === "chest_rcv" || msg.type === "head_rcv") && msg.data && msg.data.hex) {
    const hex = String(msg.data.hex);
    return hex.charAt(0) === "(" ? hex : "(" + hex + ")";
  }
  return typeof msg.data === "object" ? JSON.stringify(msg.data) : msg.data;
}

/** 用 msg 重畫一條 log line；語言切換時重用，不會重跑 appendLog 的 side effects。 */
function renderLogLine(line, msg) {
  const dataStr = logDataText(msg);
  line.innerHTML = "<span class=\"log-time\">[" + escapeHtml(msg.time) + "]</span> <b>" + escapeHtml(logLabel(msg)) + "</b> " + escapeHtml(dataStr);
}

/** 建一條 log line DOM。 */
function createLogLine(msg) {
  const line = document.createElement("div");
  const safeType = /^[A-Za-z0-9_-]+$/.test(msg.type || "") ? msg.type : "raw";
  line.className = "log-line log-type-" + safeType;
  line._logMsg = msg;
  renderLogLine(line, msg);
  return line;
}

/** 即時 append 一條 line，保持 DOM 最多 MAX_LOG_LINES 行。 */
function appendLogLine(msg) {
  const log = document.getElementById("eventLog");
  if (!log) return;
  log.appendChild(createLogLine(msg));
  while (log.childElementCount > MAX_LOG_LINES) {
    log.removeChild(log.firstChild);
  }
  if (document.getElementById("autoScroll").checked) {
    log.scrollTop = log.scrollHeight;
  }
}

/** 由 logBuffer 重畫整個 Event Log（跟 chestRcvVisible 過濾 chest_rcv）。 */
function renderLogFromBuffer() {
  const log = document.getElementById("eventLog");
  if (!log) return;
  log.innerHTML = "";
  const visible = [];
  for (let i = 0; i < logBuffer.length; i++) {
    const m = logBuffer[i];
    if (m.type === "chest_rcv" && !chestRcvVisible) continue;
    visible.push(m);
  }
  const start = Math.max(0, visible.length - MAX_LOG_LINES);
  for (let i = start; i < visible.length; i++) {
    log.appendChild(createLogLine(visible[i]));
  }
  const auto = document.getElementById("autoScroll");
  if (auto && auto.checked) log.scrollTop = log.scrollHeight;
}

/** 語言切換：用 buffer 重畫 Event Log，令 event type／cmd 解釋跟新語言。 */
function relabelEventLog() {
  renderLogFromBuffer();
}

function appendLog(msg) {
  if (SILENCED_LOG_TYPES.indexOf(msg.type) === -1) {
    // 所有 event（包括 toggle 關住時的 chest_rcv）都入 buffer；
    // 開回 toggle 時可以補顯示，關 toggle 時再重畫全部走 chest_rcv。
    logBuffer.push(msg);
    while (logBuffer.length > MAX_LOG_BUFFER) {
      logBuffer.shift();
    }
    if (msg.type !== "chest_rcv" || chestRcvVisible) {
      appendLogLine(msg);
    }
  }

  // 有幾種事件類型除了捲動日誌之外，還會更新專屬的資訊方塊，因為觸發它們的
  // HTTP 呼叫（requestRobotUUID()、電池接收器）在自己的回應中並不帶回實際
  // 結果。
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
    if (typeof renderOverheat === "function") {
      renderOverheat(d.tempBeyond != null ? d.tempBeyond : 0);
    }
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
        // 後端 LLM 已直接接手（asr_result.handled=true）就唔好再打 semantic_simulate，
        // 否則會多一轉 WebSocket→HTTP 延遲／撞 busy。
        if (!msg.data.handled) triggerSemanticSimulate(cleanAsr, true);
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
  // 本地 LLM 狀態（LocalLlmController.publishState：load／unload／generate 進度狀態）。
  if (msg.type === "llm_state" && msg.data) {
    if (typeof llmRenderStatus === "function") llmRenderStatus(msg.data);
  }
  // 本地 LLM 串流回覆。
  if (msg.type === "llm_reply" && msg.data) {
    if (typeof llmOnReplyEvent === "function") llmOnReplyEvent(msg.data);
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
  // 音量反向同步：機械人那邊改音量（頭頂 +/- 鍵／語音大小聲／第二個分頁條
  // slider）→ LedCenter volume receiver 播 volume_changed → 兩邊 slider
  // 即時跟（見 app-servo.js onVolumeChangedEvent；正向 HTML→機械人經 API
  // 回包同步，不經這裡）。
  if (msg.type === "volume_changed" && msg.data) {
    if (typeof onVolumeChangedEvent === "function") onVolumeChangedEvent(msg.data);
  }
  if (msg.type === "accel" && msg.data) {
    onAccelSample(msg.data);
  }
  // 跌倒後自動起身的開關狀態（FallRecoveryCenter 於狀態改變時發佈；僅用於同步加速度計卡片的開關）。
  if (msg.type === "fall_recovery" && msg.data && typeof fallApplyStatus === "function") {
    try { fallApplyStatus(msg.data); } catch (e) { /* 忽略 */ }
  }
  // 小智 (XiaoZhi) AI 對話 - 全部 xiaozhi_* event type 交給 app-xiaozhi.js 的
  // xiaozhiHandleEvent() 統一處理 (state/stt/llm/tts/mcp/system/alert), 這裡僅
  // 做 dispatch, 不在這個檔案重複寫渲染邏輯。app-xiaozhi.js 雖然在 index.html
  // 排在這個檔案之前 load, 但 appendLog() 本身要等 WebSocket message 才會 call
  // 到, 所以 xiaozhiHandleEvent 這個時候實質上一定已經定義了。
  if (msg.type.indexOf("xiaozhi_") === 0 && msg.data) {
    xiaozhiHandleEvent(msg.type, msg.data);
  }
  // 手柄事件直達手柄頁「最後按鍵」等即時位 (gamepad_key/bt/axis)，不經 Log 先顯示。
  // app-gamepad.js 雖然排在這個檔案之前 load，但這裡是 WS message 到先 call，
  // 實質一定已定義；加 typeof 守衛防舊緩存頁。
  if ((msg.type === "gamepad_key" || msg.type === "gamepad_bt" || msg.type === "gamepad_axis"
      || msg.type === "gamepad_state")
      && msg.data && typeof onGamepadKeyEvent === "function") {
    try { onGamepadKeyEvent(msg.type, msg.data); } catch (e) { /* 忽略 */ }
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
  logBuffer.length = 0;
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
  // 舊 WebView（http 區網）沒有 navigator.clipboard，用 textarea＋execCommand fallback。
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

// ---------------- 初始化 ----------------

// 即時事件 Log 固定喺視窗最底（dock）：預設縮到最細（只有標題列），按標題列放大，再按縮返最細。
function setEventLogOpen(open) {
  const card = document.getElementById("eventLogDock");
  if (!card) return;
  if (open) card.classList.add("open"); else card.classList.remove("open");
  const head = document.getElementById("eventLogHead");
  if (head) head.setAttribute("aria-expanded", open ? "true" : "false");
  if (open) {
    // 縮細時 <pre> 係 display:none（scrollHeight=0）；展開後要自己捲到底。
    const pre = document.getElementById("eventLog");
    const auto = document.getElementById("autoScroll");
    if (pre && (!auto || auto.checked)) pre.scrollTop = pre.scrollHeight;
  }
}
function toggleEventLog() {
  const card = document.getElementById("eventLogDock");
  setEventLogOpen(!(card && card.classList.contains("open")));
}
function eventLogHeadKey(e) {
  if (e.key === "Enter" || e.key === " ") { e.preventDefault(); toggleEventLog(); }
}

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
  // 本地 LLM 卡初始化 (sdcard MNN 模型掃描＋狀態同步，有卡先做)。
  if (document.getElementById("llmModelBtns") && typeof llmRefreshModels === "function") {
    llmRefreshModels();
    llmLoadSettings();
  }
  // 裝置資訊：入頁只自動讀電量／藍牙／MIC 固件（純讀 property／狀態，唔經胸板串口）；
  // UUID／胸板固件／電池固件要按「更新」掣先讀（refreshDeviceExtra），reflash HTML 唔會自動打胸板。
  setEventLogOpen(false);
  refreshDeviceInfo();
  refreshAppVersion();
  // 實驗 tab 面板 token 狀態行（有卡先做；auth/status 永遠開放，不用驚 401）。
  if (typeof panelAuthRefreshStatus === "function") panelAuthRefreshStatus();
  applyUiLanguage();
  refreshVolume();
  if (typeof gamepadInitPage === "function") gamepadInitPage();
  // 按鈕只識推不懂讀那幾組：入頁問回機身真態擺回個按鈕（mapping toggle 改過都會對回）。
  if (typeof syncSonarUi === "function") syncSonarUi();
  if (typeof syncPirUi === "function") syncPirUi();
  if (typeof syncAccelToggle === "function") syncAccelToggle();
  if (typeof fallInit === "function") fallInit();
  const chestRcvToggle = document.getElementById("chestRcvToggle");
  if (chestRcvToggle) chestRcvToggle.checked = chestRcvVisible;
  connectWs();
  musicInit();
  if (typeof radioInit === "function") radioInit();
  if (typeof refreshSupportedSizes === "function") refreshSupportedSizes();
});


