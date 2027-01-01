// Open Alpha2 — client logic (app-core.js)
// 內容: 全局狀態、UI 語言字典、servo 校準表、api()/hwApi() 這些所有其他 app-*.js 都要用的核心 helper。這個檔案要第一個 load。
// 全部檔案共用 window/global scope (沒有用 ES module), 載入順序由 index.html 的
// <script src="..."> 順序決定 - 詳見 index.html 頭那段 comment。

// Open Alpha2 — 用戶端邏輯。
// 透過 /api/* 與機器人上的 HTTP 伺服器（HttpServer.java）通訊，並透過
// /ws 與 WebSocket 事件日誌（WebSocketServer.java）通訊。

const API = "/api/";

// ---------------- 全站字體（Canvas 用） ----------------
// 同 style.css :root --font-sans 一樣嘅雙語字體 stack。Canvas 2D 嘅 ctx.font 唔支援
// CSS var()，所以由 body 嘅 computed font-family 讀一次 cache 住，令圖表／手柄畫布
// 上面嘅中文同英文都同 HTML 用同一款字體。
let __uiFontFamilyCache = "";
function uiFontFamily() {
  if (__uiFontFamilyCache) return __uiFontFamilyCache;
  try {
    const ff = getComputedStyle(document.body).fontFamily;
    if (ff && ff.indexOf("var(") === -1) {
      __uiFontFamilyCache = ff;
      return ff;
    }
  } catch (e) {}
  return '"Noto Sans TC", "Noto Sans CJK TC", "Microsoft JhengHei", "PingFang TC", "Hiragino Sans CNS", "Heiti TC", "Noto Sans CJK SC", "Microsoft YaHei", sans-serif';
}

// ---------------- App / project metadata ----------------
// XIAOZHI_CONSOLE_URL 沒有在這個 web panel 度用 - 版本號/原始碼連結改了擺在
// 機身/手機原生畫面 (MainActivity.java 個 onCreate() 起那個 TextView UI,
// 正在顯示 http://<ip>:8888/ 那版)。
const XIAOZHI_CONSOLE_URL = "https://xiaozhi.me/";

// ---------------- 介面語言（整個面板的中／英翻譯）----------------
//
//整個面板語言的單一事實來源——它同時驅動周圍的 UI 外框（標題、按鈕標籤、
//靜態提示，透過標有 [data-i18n] 的元素），以及動作名稱以哪種語言顯示
//（動作分頁中的標籤——見下方 displayNameOf()）。整個應用程式中只有一個語
//言切換——見 README。
let uiLang = localStorage.getItem("ui_lang") || "zh";

// 鍵 -> {zh, en}。透過 textContent 套用到任何帶有 data-i18n="key" 的元素，
// 但同時帶有 data-i18n-attr 的元素（見 applyUiLanguage）除外，這類元素改
// 為透過屬性（title／placeholder）翻譯。
const I18N = {
  // -- 導覽列 --
  nav_status:             { zh: "📊 狀態",          en: "📊 Status" },
  nav_actions:            { zh: "🕺 動作",          en: "🕺 Actions" },
  nav_servo:              { zh: "⚙️ 舵機",          en: "⚙️ Servo" },
  nav_gamepad:            { zh: "🎮 手柄",          en: "🎮 Gamepad" },
  nav_speech:             { zh: "🗣️ 語音",          en: "🗣️ Speech" },
  nav_led:                { zh: "💡 LED",           en: "💡 LED" },
  nav_camera:             { zh: "📷 相機",          en: "📷 Camera" },
  nav_blockly:            { zh: "🧩 積木編程 ↗",   en: "🧩 Blockly ↗" },
  nav_brand_sub:          { zh: "機械人控制台",    en: "Robot Console" },
  nav_blockly_title:      { zh: "在新分頁開啟 Blockly 積木編程", en: "Open Blockly visual programming in a new tab" },

  // -- 狀態分頁 --
  lang_switch_label:     { zh: "語言：", en: "Language:" },
  volume_heading:        { zh: "🔊 機械人音量",    en: "🔊 Robot Volume" },
  tilt_led_heading:      { zh: "💡 4角度傾側 LED", en: "💡 4-angle Tilt LED" },
  fall_heading:          { zh: "🔄 跌倒自動起身",  en: "🔄 Fall Recovery" },
  device_info_heading:   { zh: "裝置資訊",        en: "Device Info" },
  device_battery:        { zh: "🔋 電池",         en: "🔋 Battery" },
  device_overheat:       { zh: "🔋 電池警示",    en: "🔋 Battery alert" },
  overheat_normal:       { zh: "正常",            en: "Normal" },
  overheat_warning:      { zh: "過熱",            en: "Overheat" },
  battery_diag_btn:      { zh: "🔍 電池診斷",     en: "🔍 Battery diagnostics" },
  battery_diag_item:     { zh: "查詢",            en: "Query" },
  battery_diag_version:  { zh: "版本",            en: "Version" },
  battery_diag_noreply:  { zh: "冇回覆",          en: "no reply" },
  battery_diag_empty:    { zh: "冇資料",          en: "no data" },
  battery_no_reply:      { zh: "電池板無回應",    en: "Battery board not responding" },
  device_bluetooth:      { zh: "🔷 藍牙",         en: "🔷 Bluetooth" },
  device_uuid:           { zh: "🤖 機械人 UUID",  en: "🤖 Robot UUID" },
  device_chest_fw:       { zh: "🧠 胸板固件",    en: "🧠 Chest FW" },
  device_mic_fw:         { zh: "🎙️ MIC 固件",   en: "🎙️ MIC FW" },
  device_battery_fw:     { zh: "🔋 電池固件",    en: "🔋 Battery FW" },
  device_update_btn:     { zh: "🔄 更新",         en: "🔄 Update" },
  device_update_hint:    { zh: "按「更新」先會讀 UUID、胸板固件、電池固件。", en: "Press Update to read UUID, chest FW and battery FW." },
  uuid_query_btn:        { zh: "查詢",            en: "Query" },
  uuid_random_btn:       { zh: "🎲 隨機碼",       en: "🎲 Random" },
  sonar_heading:         { zh: "聲納",            en: "Sonar" },
  accel_heading:         { zh: "加速度計",        en: "Accelerometer" },
  tilt_led_toggle_label: { zh: "4角度傾側點亮頭/眼LED", en: "4-direction tilt lights up head/eye LED" },
  tilt_led_direction_prefix: { zh: "目前傾側方向: ", en: "Current tilt direction: " },
  tilt_led_monitoring_hint: { zh: "監測中… (需先開啟上面的「加速度計」開關才會收到讀數)",
                               en: "Monitoring… (turn on the \u201cAccelerometer\u201d switch above first to receive readings)" },
  accel_turning_on_hint: { zh: "開啟中…", en: "Turning on…" },
  accel_turn_on_failed_hint: { zh: "開啟失敗", en: "Failed to turn on" },
  accel_move_hint:       { zh: "移動／傾斜機身查看數據變化", en: "Move / tilt the robot to see the readings change" },
  uuid_querying_hint:    { zh: "查詢中…", en: "Querying…" },
  uuid_qr_hint:          { zh: "掃描 QR code 綁定設備", en: "Scan the QR code to bind equipment" },
  uuid_write_btn:        { zh: "寫入 EEPROM", en: "Write EEPROM" },
  uuid_write_confirm:    { zh: "確定更改機械人 ID 為：", en: "Confirm changing robot ID to:" },
  uuid_write_invalid:    { zh: "無效 ID — 只限英數/橫底線，1-31 字元", en: "Invalid ID — alnum/-/_ only, 1-31 chars" },
  uuid_write_writing:    { zh: "寫入中…", en: "Writing…" },
  uuid_write_failed:     { zh: "寫入失敗", en: "Write failed" },
  uuid_write_wrote:      { zh: "已寫入：", en: "Written: " },
  uuid_write_done_prefix:{ zh: "目前 ID：", en: "Current ID: " },
  uuid_copy_btn:         { zh: "📋 複製 ID", en: "📋 Copy ID" },
  uuid_copied:           { zh: "已複製 ✓", en: "Copied ✓" },
  uuid_write_restart_hint:{ zh: "已寫入 EEPROM，請用電源卡嘅「重開機」掣重開，再查詢，新 ID 先會生效",
                           en: "Written to EEPROM — use the Reboot button on the Power card, then query again to see it" },
  uuid_manual_reboot_hint:{ zh: "寫入後請用電源卡嘅「重開機」掣（sys.powerctl）重開，新 ID 先會生效。",
                           en: "After writing, use the Reboot button on the Power card (sys.powerctl) for the new ID to take effect." },

  // -- 動作分頁 --
  actions_heading:       { zh: "動作 (Actions)",  en: "Actions" },
  actions_load_btn:      { zh: "取得動作列表",      en: "Load Action List" },
  action_name_placeholder:{ zh: "動作名稱 e.g. ACT0", en: "Action name e.g. ACT0" },
  action_play_btn:       { zh: "播放",            en: "Play" },
  action_speed_label:    { zh: "變速",            en: "Speed" },        
  action_stop_btn:       { zh: "⏹ 停止",          en: "⏹ Stop" },

  // -- gamepad tab (BT 手柄／鍵盤，兩端共用) --
  gamepad_manage_heading:  { zh: "🎮 藍牙＋已接設備", en: "🎮 Bluetooth + Devices" },
  gamepad_last_label:      { zh: "最後按鍵：", en: "Last key:" },
  gamepad_pad_card_heading: { zh: "🎮 手柄", en: "🎮 Gamepad" },
  gamepad_pad_card_hint:    { zh: "直連手柄按鍵即時亮燈（經 WebSocket）；圖上掣可直接撳，搖桿可拖。預設映射：十字步態，A 停止。",
                             en: "Direct pad presses light up live (via WebSocket); on-screen buttons are pressable, sticks draggable. Defaults: D-pad gaits, A stops." },
  gamepad_kb_card_heading: { zh: "⌨️ 鍵盤", en: "⌨️ Keyboard" },
  gamepad_kb_card_hint:    { zh: "直連鍵盤按鍵即時亮燈（經 WebSocket）；圖上鍵可直接撳。字母數字原樣＋控制鍵全覆蓋可映射，a/b/x/y 同手柄同名但獨立值。",
                             en: "Direct keyboard presses light up live (via WebSocket); on-screen keys are pressable. Letters/digits as-is + control keys all mappable; a/b/x/y share names with pad but hold own values." },
  gamepad_reset_btn:       { zh: "↩ 回預設", en: "↩ Defaults" },
  gamepad_save_all_btn:    { zh: "💾 存全部", en: "💾 Save all" },
  gamepad_saving:          { zh: "儲存中…", en: "Saving…" },
  gamepad_nothing_changed: { zh: "無改動，唔使存。", en: "No changes." },
  gamepad_read_failed:     { zh: "讀取失敗", en: "Read failed" },
  gamepad_scan_btn:        { zh: "🔍 掃描", en: "🔍 Scan" },
  gamepad_scanning:        { zh: "掃描中…", en: "Scanning…" },
  gamepad_scan_done:       { zh: "掃完（無想要的？再掃一次）", en: "Done (missing it? scan again)" },
  gamepad_found_empty:     { zh: "（周邊無新設備／已綁定為空——先開藍牙＋手柄入配對模式）", en: "(nothing found — turn BT on + put pad in pairing mode)" },
  gamepad_pair_btn:        { zh: "配對", en: "Pair" },
  gamepad_pairing:         { zh: "配對中…（看 Event Log 的 gamepad_bt）", en: "Pairing… (watch gamepad_bt in Event Log)" },
  gamepad_bonded:          { zh: "已綁定", en: "Bonded" },
  gamepad_bonding:         { zh: "綁定中", en: "Bonding" },
  gamepad_connect_btn:     { zh: "連接", en: "Connect" },
  gamepad_connected:       { zh: "已連接（撳鍵睇圖亮唔亮確認）", en: "Connected (press keys to confirm on the diagram)" },
  gamepad_connecting:      { zh: "連接中…（5 秒後自動重查已接設備）", en: "Connecting… (re-checking devices in 5s)" },
  gamepad_unpair_btn:      { zh: "解除綁定", en: "Unpair" },
  gamepad_unpairing:       { zh: "解綁中…", en: "Unpairing…" },
  gamepad_unpaired:        { zh: "已解綁（4 秒後自動重掃確認）", en: "Unpaired (re-scanning in 4s)" },
  gamepad_taken_no:        { zh: "✗只記錄唔執行", en: "✗logged only" },
  gamepad_bt_toggle:       { zh: "藍牙開關", en: "Bluetooth" },
  gamepad_group_dir:       { zh: "方向", en: "D-pad" },
  gamepad_group_pad:       { zh: "手柄鍵", en: "Pad buttons" },
  gamepad_group_stick_l:   { zh: "左搖桿（未配即唔郁；配咗行映射）", en: "Left stick (unmapped = idle)" },
  gamepad_group_stick_r:   { zh: "右搖桿（未配即轉頭；配咗行映射）", en: "Right stick (unmapped = head)" },
  gamepad_group_kbletter:  { zh: "鍵盤字母", en: "Keyboard letters" },
  gamepad_group_kbdigit:   { zh: "鍵盤數字", en: "Keyboard digits" },
  gamepad_group_kbctrl:    { zh: "鍵盤控制鍵", en: "Keyboard control" },
  gamepad_group_kbsym:     { zh: "鍵盤符號", en: "Keyboard symbols" },
  gamepad_group_kbnav:     { zh: "導航區", en: "Navigation" },
  gamepad_group_kbnum:     { zh: "數字區", en: "Numpad" },
  gamepad_group_fn:        { zh: "功能鍵 F1–F12", en: "Function F1–F12" },
  gamepad_pick_action:     { zh: "選動作", en: "Pick action" },
  gamepad_fullscreen_btn:      { zh: "⛶ 全屏", en: "⛶ Fullscreen" },
  gamepad_exit_fullscreen_btn: { zh: "✕ 退出全屏", en: "✕ Exit fullscreen" },
  gamepad_input_pad_toggle:  { zh: "直連手柄", en: "Direct gamepad" },
  gamepad_input_kb_toggle:  { zh: "直連鍵盤", en: "Direct keyboard" },
  gamepad_mapping_pad_heading: { zh: "🎮 手柄映射", en: "🎮 Gamepad mapping" },
  gamepad_mapping_kb_heading:  { zh: "⌨️ 鍵盤映射", en: "⌨️ Keyboard mapping" },
  gamepad_mapping_show_pad:    { zh: "映射表", en: "Mapping" },
  gamepad_mapping_show_kb:     { zh: "映射表", en: "Mapping" },
  gamepad_mapping_pad_hint:    { zh: "同名鍵兩邊獨立值；每鍵按 + 可加多個動作（一次過順序做晒），IK 用 +／− 撳住連走；改完即存機器人（重啟保留）。", en: "Same names hold separate values per side. Press + per key for multi-action (run in order); hold IK +/- to move. Saved on robot." },
  gamepad_mapping_kb_hint:     { zh: "同名鍵兩邊獨立值；每鍵按 + 可加多個動作（一次過順序做晒），IK 用 +／− 撳住連走；改完即存機器人（重啟保留）。", en: "Same names hold separate values per side. Press + per key for multi-action (run in order); hold IK +/- to move. Saved on robot." },

  // -- gamepad 映射行下拉（種類＋各值，中英齊，免版面又中又英） --
  gamepad_kind_none:   { zh: "無動作", en: "None" },
  gamepad_kind_stop:   { zh: "停止", en: "Stop" },
  gamepad_kind_servo:  { zh: "舵機", en: "Servo" },
  gamepad_kind_ik:     { zh: "IK 動作", en: "IK pose" },
  gamepad_kind_walk:   { zh: "行路", en: "Walk" },
  gamepad_walk_fwd:    { zh: "向前行（按住）", en: "Walk forward (hold)" },
  gamepad_walk_back:   { zh: "向後行（按住）", en: "Walk backward (hold)" },
  gamepad_walk_fast:   { zh: "行路加速", en: "Walk faster" },
  gamepad_walk_slow:   { zh: "行路減速", en: "Walk slower" },
  walk_card_heading:   { zh: "🚶 向前行／向後行（按住）", en: "🚶 Walk forward / backward (hold)" },
  walk_card_hold:      { zh: "按住向前行", en: "Hold to walk forward" },
  walk_card_hold_back: { zh: "按住向後行", en: "Hold to walk backward" },
  walk_card_speed:     { zh: "速度", en: "Speed" },
  walk_state_idle:     { zh: "待命", en: "Idle" },
  walk_state_lead_in:  { zh: "起步中", en: "Starting" },
  walk_state_walking:  { zh: "行緊", en: "Walking" },
  walk_state_standing: { zh: "收步中", en: "Stopping" },
  gamepad_kind_music:  { zh: "音樂", en: "Music" },
  gamepad_kind_radio:  { zh: "電台", en: "Radio" },
  gamepad_kind_ring:   { zh: "鈴聲", en: "Ringtone" },
  gamepad_kind_led:    { zh: "燈效", en: "LED" },
  gamepad_kind_camera: { zh: "相機", en: "Camera" },
  gamepad_kind_sensor: { zh: "傳感器", en: "Sensors" },
  gamepad_kind_voice:  { zh: "語音", en: "Voice" },
  gamepad_kind_action: { zh: "動作", en: "Action" },
  gamepad_mfn_play:    { zh: "播放", en: "Play" },
  gamepad_mfn_next:    { zh: "下一首", en: "Next" },
  gamepad_mfn_prev:    { zh: "上一首", en: "Previous" },
  gamepad_mfn_pause:   { zh: "暫停", en: "Pause" },
  gamepad_mfn_resume:  { zh: "繼續", en: "Resume" },
  gamepad_mfn_toggle:  { zh: "播／停切換", en: "Play/Pause" },
  gamepad_mfn_stop:    { zh: "停止", en: "Stop" },
  gamepad_mfn_random:  { zh: "隨機播", en: "Shuffle" },
  gamepad_mfn_radio:   { zh: "電台", en: "Radio" },
  gamepad_mfn_disco:   { zh: "節奏燈", en: "Rhythm LED" },
  gamepad_mfn_filler:  { zh: "隨機動作", en: "Shuffle moves" },
  gamepad_mfn_volup:   { zh: "音量+", en: "Vol+" },
  gamepad_mfn_voldn:   { zh: "音量-", en: "Vol-" },
  gamepad_mfn_eq:      { zh: "等化器", en: "Equalizer" },
  gamepad_pick_pack:   { zh: "選語言包", en: "Pick pack" },
  gamepad_ring_phone:  { zh: "電話鈴聲", en: "Phone ringtone" },
  gamepad_ring_stop:   { zh: "停鈴聲", en: "Stop ringtone" },
  gamepad_ring_random: { zh: "隨機鈴聲", en: "Random ringtone" },
  gamepad_ring_type_phone: { zh: "電話", en: "Phone" },
  gamepad_ring_type_notification: { zh: "通知", en: "Notifications" },
  gamepad_led_head:    { zh: "頭", en: "Head" },
  gamepad_led_eye:     { zh: "眼", en: "Eye" },
  gamepad_led_mouth:   { zh: "咀", en: "Mouth" },
  gamepad_led_long:    { zh: "長亮", en: "Solid" },
  gamepad_led_flash:   { zh: "閃爍", en: "Flash" },
  gamepad_led_breathe: { zh: "呼吸", en: "Breathe" },
  gamepad_led_chase:   { zh: "追逐", en: "Chase" },
  gamepad_led_dual:    { zh: "雙色", en: "Dual" },
  gamepad_led_stop:    { zh: "停", en: "Stop" },
  gamepad_led_off:     { zh: "關", en: "Off" },
  gamepad_led_breathing: { zh: "呼吸", en: "Breathing" },
  gamepad_led_random:  { zh: "隨機", en: "Random" },
  gamepad_cam_photo:   { zh: "影相", en: "Photo" },
  gamepad_cam_face:    { zh: "人臉追蹤", en: "Face tracking" },
  gamepad_cam_color:   { zh: "顏色追蹤", en: "Color tracking" },
  gamepad_cam_video:   { zh: "錄影", en: "Video" },
  gamepad_sen_sonar:   { zh: "聲納", en: "Sonar" },
  gamepad_sen_pir:     { zh: "PIR", en: "PIR" },
  gamepad_sen_accel:   { zh: "加速度", en: "Accelerometer" },
  gamepad_voice_xiaozhi: { zh: "小智", en: "Xiaozhi" },
  gamepad_voice_vosk:    { zh: "Vosk", en: "Vosk" },
  gamepad_act_basic:   { zh: "基本", en: "Basic" },
  gamepad_act_dance:   { zh: "跳舞", en: "Dance" },
  gamepad_act_story:   { zh: "故事", en: "Story" },
  gamepad_act_yoga:    { zh: "瑜伽", en: "Yoga" },
  gamepad_act_lynx:    { zh: "Lynx", en: "Lynx" },
  gamepad_act_others:  { zh: "其他", en: "Others" },
  gamepad_dual_bg:     { zh: "藍綠", en: "Blue-Green" },
  gamepad_dual_rg:     { zh: "紅綠", en: "Red-Green" },
  gamepad_dual_rb:     { zh: "紅藍", en: "Red-Blue" },

  // -- 舵機分頁 --
  servo_heading:         { zh: "舵機 (Servos, 1–22)", en: "Servos (1–22)" },
  servo_hint:            { zh: "拖動滑桿即時跟隨（約 8Hz），放手用時間欄完成；數值自動限制在安全範圍內。", en: "Drag a slider to follow live (~8 Hz); release finishes with the time value. Values are auto-clamped to a safe range." },
  servo_time_label:      { zh: "時間(ms)：",       en: "Time (ms):" },
  servo_reset_btn:       { zh: "全部回到原位",     en: "Reset All to Home" },
  servo_read_all_btn:    { zh: "📖 讀取全部",       en: "📖 Read all" },
  servo_read_hint:       { zh: "讀指定一顆或一次過讀全部舵機即時角度（0x17 純讀，唔寫回），顯示在對應行右邊；讀不到顯示 -。全部約 1 秒，讀取時請固定好機械人。",
                           en: "Reads one or all live servo angles (0x17 read-only, no write-back) into their rows; unreadable joints show -. All takes ~1s; keep the robot secured." },
  servo_reading_hint:    { zh: "讀取中…",             en: "Reading…" },
  servo_enable_heading:  { zh: "🔌 舵機開關",          en: "🔌 Servo switches" },
  servo_enable_disabled_hint: { zh: "展開後才會顯示舵機開關", en: "Expand to show the servo switches" },
  servo_enable_hint:     { zh: "預設 1–20 為開啟、21–22 為關閉。關閉時會即時發送 cmd6 使該舵機脫力，其後任何指令（包括 .ubx、IK、手柄）都不會再發送至該舵機，舵機分頁的滑桿亦會隱藏；開啟時會讀取目前位置，並以 cmd05 寫回同一位置以恢復上力。狀態會被記錄，重啟後仍然保持。⚠ 腿部或手部舵機關閉後會失去支撐，請先托住機身或將機械人放平。",
                           en: "Default: 1–20 on, 21–22 off. Turning a servo off sends cmd6 immediately to release it; afterwards nothing (.ubx, IK, gamepad included) is sent to it, and its slider on the Servo tab is hidden. Turning it on reads the current position and writes it back with cmd05 to restore torque. The state is saved and persists across restarts. ⚠ A limb loses support when its servos are off - hold the robot or lay it flat first." },
  servo_enable_legend_on: { zh: "🔵 開啟",             en: "🔵 On" },
  servo_enable_legend_off: { zh: "⚪ 關閉（脫力）",    en: "⚪ Off (released)" },
  servo_enable_partial:  { zh: "⚠ 部分舵機沒有回應（已關閉的舵機仍會保持封鎖）：#", en: "⚠ Some servos did not answer (disabled ones remain blocked): #" },
  servo_enable_confirm:  { zh: "部分舵機將會脫力，肢體可能下墜。是否確定？", en: "Some servos will be released and limbs may drop. Continue?" },
  servo_enable_failed:   { zh: "❌ 切換失敗：",          en: "❌ Switch failed: " },
  servo_enable_all_on:   { zh: "全部開啟",             en: "All on" },
  servo_enable_default:  { zh: "預設（1–20 開啟）",    en: "Default (1–20 on)" },
  servo_enable_all_off:  { zh: "全部關閉",             en: "All off" },
  servo_read_done:       { zh: "✅ 已更新",            en: "✅ Updated" },
  servo_read_failed_prefix: { zh: "❌ 讀取失敗：",     en: "❌ Read failed: " },
  // -- 舵機分頁：IK 動作卡片 --
  ik_heading:            { zh: "IK 動作",             en: "IK Actions" },
  ik_direct_label:       { zh: "直接轉移",           en: "Direct transition" },
  ik_squat_lean:         { zh: "蹲仰",               en: "Squat–Lean" },
  ik_squat_split:        { zh: "蹲劈",               en: "Squat–Split" },
  ik_squat:              { zh: "蹲下",               en: "Squat" },
  ik_ysquat:             { zh: "蹲式",               en: "Squat 2" },
  ik_split_lr:           { zh: "左右一字馬",         en: "Left-right split" },
  ik_split_fb:           { zh: "前後一字馬",         en: "Front/back split" },
  ik_laugh:              { zh: "大笑",               en: "Laugh" },
  ik_kick:               { zh: "踢腿",               en: "Kick" },
  ik_sirius:             { zh: "側弓步",             en: "Side lunge" },
  ik_hulu:               { zh: "半蹲",               en: "Half squat" },
  ik_hamlet:             { zh: "屈臂前伸",           en: "Bent-arm reach" },
  ik_reset:              { zh: "↩ 開機企姿",         en: "↩ Boot pose" },
  ik_name_squatlean:     { zh: "蹲仰",               en: "Squat–Lean" },
  ik_name_squatsplit:    { zh: "蹲劈",               en: "Squat–Split" },
  ik_name_squat:         { zh: "蹲下",               en: "Squat" },
  ik_name_ysquat:        { zh: "蹲式",               en: "Squat 2" },
  ik_name_lr:            { zh: "左右一字馬",         en: "Left-right split" },
  ik_name_fb:            { zh: "前後一字馬",         en: "Front/back split" },
  ik_name_laugh:         { zh: "大笑",               en: "Laugh" },
  ik_name_kick:          { zh: "踢腿",               en: "Kick" },
  ik_name_sirius:        { zh: "側弓步",             en: "Side lunge" },
  ik_name_hulu:          { zh: "半蹲",               en: "Half squat" },
  ik_name_hamlet:        { zh: "屈臂前伸",           en: "Bent-arm reach" },
  ik_dir_left:           { zh: "左前",               en: "left-forward" },
  ik_dir_right:          { zh: "右前",               en: "right-forward" },
  // 舊 mapping 遷移前仍可能出現；保留標籤，後端 loadMapping 會轉成 fb。
  ik_name_fsplit:        { zh: "左前一字馬",         en: "Left-forward split" },
  ik_name_fsplit2:       { zh: "右前一字馬",         en: "Right-forward split" },
  ik_status_ready:       { zh: "拖動滑桿",           en: "Drag a slider" },
  ik_status_live:        { zh: "跟隨 {name} {pct}%…", en: "Following {name} {pct}%…" },
  ik_status_live_base:   { zh: "回企姿…",            en: "Returning to boot pose…" },
  ik_status_switching:   { zh: "切換 {name}：回企姿…", en: "Switching to {name}: boot pose…" },
  ik_status_direct:      { zh: "直接過渡到 {name} {pct}%…", en: "Direct to {name} {pct}%…" },
  ik_status_sending:     { zh: "完成中…",            en: "Finishing…" },
  ik_status_sent:        { zh: "✅ 已完成 {name} {pct}%", en: "✅ Done {name} {pct}%" },
  ik_status_base:        { zh: "✅ 已回到開機企姿",   en: "✅ Back to boot pose" },
  ik_status_fail:        { zh: "❌ 送出失敗：{err}",  en: "❌ Send failed: {err}" },
  ik_status_link_lost:   { zh: "⚠ 連線斷開，IK 已停止；重連後請重新拖動。", en: "⚠ Connection lost; IK stopped. Drag again after reconnect." },
  ik_status_manual:      { zh: "手動調整；下次 IK 均速過渡。", en: "Manual change; next IK blends smoothly." },
  ik_status_manual_move: { zh: "由現時 pose → {name} {pct}%…", en: "Current pose → {name} {pct}%…" },
  servo_tuner_heading:   { zh: "🔧 舵機角度調整", en: "🔧 Servo Angle Tuner" },
  servo_tuner_hint:      { zh: "獨立於舵機分頁的進階微調器 — 開啟即自動掃描 22 顆 offset；±1° 精調角度。校準依官方 1.0.0.4 流程：一次過寫 offset → 等 EEPROM → 全部回標準姿勢 → 重掃驗證。與原廠相同佈局（1-20 對應肩/肘/髖/膝/踝/手/頭，21-22 為擴展）。長按 ±1 連發時已禁用系統複製選單。", en: "Standalone tuner — auto-scans all 22 offsets on open; ±1° fine-tune. Calibrate follows factory 1.0.0.4: write offsets in one batch → wait for EEPROM → return all to home → rescan verify. Same layout as factory (1-20: shoulder/elbow/hip/knee/ankle/hand/head, 21-22 extra). Long-press ±1 repeats, copy menu disabled." },
  servo_tuner_standby:   { zh: "復位+掃描",         en: "reset+scan" },
  servo_tuner_calibrate: { zh: "校準",               en: "Calibrate" },
  servo_tuner_angle:     { zh: "角度",               en: "Angle" },
  servo_tuner_offset:    { zh: "偏移",               en: "Offset" },
  servo_tuner_range:     { zh: "範圍",               en: "Range" },
  servo_tuner_disabled_hint: { zh: "展開後才顯示 22ch 微調器（長按 ±1 連發，offset 即時計算，已禁用長按選單）", en: "Expand to show 22ch tuner (long-press ±1 repeats, offset live, copy menu disabled)" },
  servo_tuner_backup:        { zh: "備份 offset",       en: "Backup offsets" },
  servo_tuner_restore:       { zh: "還原 offset",       en: "Restore offsets" },
  servo_tuner_backup_done:   { zh: "已備份 offset",       en: "Backed up offsets" },
  servo_tuner_restore_done:  { zh: "已還原 offset 備份", en: "Offsets restored" },
  servo_tuner_backup_need_scan: { zh: "備份前自動掃描 offset（否則沒有結果）…", en: "Auto-scanning offsets before backup…" },
  servo_tuner_restore_fail:  { zh: "還原失敗",           en: "Restore failed" },
  servo_tuner_restore_empty: { zh: "：無有效數據",       en: ": no valid data" },
  servo_tuner_restore_readerr: { zh: "：讀檔失敗",       en: ": file read error" },
  servo_tuner_restore_detail: { zh: "（offset {off}；逐一在輸入格按 Enter 才會送到舵機）", en: "({off} offsets; press Enter per row to send to servos)" },
  servo_tuner_backup_fail:   { zh: "備份失敗",           en: "Backup failed" },
  servo_tuner_unscanned:     { zh: "（{n}/22 未讀）…",   en: "({n}/22 unread)…" },

  // adv tuner 動態狀態字。
  servo_tuner_ready:         { zh: "tuner {v} 就緒（自動掃描中；加減/輸入只動角度，校準先成組寫 EEPROM）", en: "tuner {v} ready (auto-scanning; +/- and input move only, Calibrate writes EEPROM)" },
  servo_tuner_read_all:      { zh: "一鍵實際讀取全部 trim 1-22（約幾秒）…", en: "Reading all 22 trims (a few seconds)…" },
  servo_tuner_read_done:     { zh: "實際讀取完成 {ok}/22",   en: "Read done {ok}/22" },
  servo_tuner_read_fails:    { zh: "，無回授：{ids}",   en: ", no feedback: {ids}" },
  servo_tuner_read_fail:     { zh: "#{id} 讀失敗",       en: "#{id} read failed" },
  servo_tuner_read_err:      { zh: "讀取錯誤：{e}",      en: "Read error: {e}" },
  servo_tuner_nudge_ok:      { zh: "微調 #{id} → {v}（trim 未儲存，要儲存請按「校準」）", en: "Tuned #{id} → {v} (trim not saved — press Calibrate)" },
  servo_tuner_nudge_fail:    { zh: "微調 #{id} 失敗：{e}", en: "Tune #{id} failed: {e}" },
  servo_tuner_nudge_err:     { zh: "微調 #{id} 錯誤：{e}", en: "Tune #{id} error: {e}" },
  servo_tuner_cal_none:      { zh: "校準：無有效 trim（先復位+掃描）", en: "Calibrate: no valid trims (reset+scan first)" },
  servo_tuner_cal_progress:  { zh: "校準中 {i}/{n}（#{id} {v}）…", en: "Calibrating {i}/{n} (#{id} {v})…" },
  servo_tuner_cal_done:      { zh: "校準完成 {ok}/{n}",  en: "Calibrated {ok}/{n}" },
  servo_tuner_cal_unknown:   { zh: "，未確認：{ids}（重新掃描驗證）", en: ", unconfirmed: {ids} (rescan to verify)" },
  servo_tuner_cal_failed:    { zh: "，失敗：{ids}",     en: ", failed: {ids}" },
  servo_tuner_cal_skipped:   { zh: "（跳過未掃描：{ids}）", en: "(skipped unscanned: {ids})" },
  servo_tuner_cal_writing:   { zh: "校準中：官方流程（寫入 {n} 軸 offset → 等 EEPROM → 回標準姿勢）…", en: "Calibrating (factory flow: write {n} offsets → wait for EEPROM → return home)…" },
  servo_tuner_cal_home_fail: { zh: "校準失敗（回標準姿勢）：{e}", en: "Calibration failed (home pose): {e}" },
  servo_tuner_cal_verify:    { zh: "offset 已寫入，回標準姿勢中；3 秒後重掃驗證…", en: "Offsets written, returning home; rescanning to verify in 3s…" },
  servo_tuner_cal_verify_done: { zh: "校準完成，重掃驗證 {ok}/{n} 一致", en: "Calibration done, rescan verified {ok}/{n}" },
  servo_tuner_cal_verify_bad: { zh: "，未生效：{ids}", en: ", not applied: {ids}" },
  servo_tuner_cal_verify_unread: { zh: "，讀不到：{ids}", en: ", unreadable: {ids}" },
  servo_tuner_cal_verify_fail: { zh: "校準完成，但重掃失敗（請手動再掃描）", en: "Calibrated, but rescan failed (scan manually)" },
  servo_tuner_cal_send_fail: { zh: "校準請求失敗：{e}", en: "Calibrate request failed: {e}" },
  servo_tuner_scanning_wait: { zh: "掃描中，請等完成再操作…", en: "Scanning, please wait…" },
  servo_tuner_reset_sending: { zh: "送復位姿勢中…",      en: "Sending reset pose…" },
  servo_tuner_reset_fail:    { zh: "復位失敗：{e}",      en: "Reset failed: {e}" },
  servo_tuner_reset_done:    { zh: "已復位，3 秒後重新掃描 trim…", en: "Reset done, rescanning trims in 3s…" },
  servo_tuner_no_feedback:   { zh: "讀失敗",             en: "no feedback" },
  servo_tuner_live_suffix:   { zh: " (即時)",            en: " (live)" },
  servo_tuner_err_nofeedback: { zh: "無回授（超時或壞舵機）", en: "no feedback (timeout or faulty servo)" },

  // -- speech tab --
  // 對話界面 (全抄小智 tab 做法, 見 app-speech.js 個
  // appendSpeechChatLine()/sendSpeechChatText() 頂部 comment)。
  speech_chat_heading:        { zh: "💬 對話界面",   en: "💬 Conversation" },
  speech_random_move_heading: { zh: "💃 隨機動作",   en: "💃 Random move" },
  speech_chat_text_placeholder: { zh: "打字模擬 ASR 辨識結果…", en: "Type to simulate an ASR result…" },
  speech_chat_send_btn:       { zh: "送出",           en: "Send" },
  speech_chat_clear_btn:      { zh: "清空",           en: "Clear" },
  speech_chat_thinking:       { zh: "🤖 本地 AI 思考中…", en: "🤖 Local AI is thinking…" },
  // -- 語音分頁：Vosk ASR --
  vosk_heading:             { zh: "🎙️ 語音辨識 (Vosk 離線)", en: "🎙️ Speech Recognition (Vosk offline)" },
  vosk_hint:               { zh: "模型放 sdcard 頂層（如 vosk-model-small-cn-0.22），開啟頁面自動偵測，不跟 App。載入需幾秒＋約 200MB 記憶體，一次一粒。",
                             en: "Put models at sdcard top level (e.g. vosk-model-small-cn-0.22), auto-detected on page load, not bundled. Loading takes seconds + ~200MB RAM, one at a time." },
  vosk_model_label:        { zh: "模型：", en: "Model:" },
  vosk_no_model_hint:      { zh: "❌ 在 sdcard 找不到 Vosk 模型（頂層目錄要有 am/final.mdl 或 final.mdl）", en: "❌ No Vosk model found on sdcard (top-level dir must contain am/final.mdl or final.mdl)" },
  vosk_loading_hint:       { zh: "載入中…", en: "Loading…" },
  vosk_switching_hint:     { zh: "切換中（停舊開新）…", en: "Switching (stopping old, starting new)…" },
  vosk_load_fail_prefix:   { zh: "❌ 載入失敗：", en: "❌ Load failed: " },
  vosk_start_fail_prefix:  { zh: "❌ 開始失敗：", en: "❌ Start failed: " },
  // 語音頁狀態行跟面板語言（voskRenderStatus 用，不懂的 state 跌回原文）。
  vosk_state_idle:         { zh: "閒置", en: "Idle" },
  vosk_state_loading:      { zh: "載入中", en: "Loading" },
  vosk_state_ready:        { zh: "就緒", en: "Ready" },
 vosk_state_starting:     { zh: "啟動中", en: "Starting" },
  vosk_state_listening:    { zh: "聆聽中", en: "Listening" },
  vosk_state_error:        { zh: "錯誤", en: "Error" },
  // -- 語音分頁：本地 LLM（MNN-LLM，見 app-llm.js／LocalLlmController） --
  llm_heading:             { zh: "🧠 本地 AI 對話 (MNN)", en: "🧠 Local AI Chat (MNN)" },
  llm_hint:                { zh: "支援 MNN-Pocket-0.3B-MNN、Qwen2.5-0.5B-Instruct-MNN 等 MNN 模型（經 MNN-LLM CPU 推理，取樣參數跟模型 config.json）。成個模型目錄放 sdcard（例如 /sdcard/MNN/<模型名>/，可用網頁工具箱「安裝 MNN LLM 模型」或 scripts/fetch_mnn_models.py），開啟頁面自動偵測，需 Android 5.0+。載入需幾秒，一次一個模型；模型就緒後自動接管對話，生成完會顯示 token 數同 tok/s 速度。",
                             en: "Supports MNN-Pocket-0.3B-MNN, Qwen2.5-0.5B-Instruct-MNN and other MNN models (MNN-LLM CPU inference; sampling follows model config.json). Put the whole model folder on sdcard (e.g. /sdcard/MNN/<model>/, via the web toolbox \"Install MNN LLM model\" or scripts/fetch_mnn_models.py); auto-detected on page load; Android 5.0+. Loading takes a few seconds; one model at a time. Once ready, the model takes over chat automatically; generated token count and tok/s speed are shown after each reply." },
  llm_model_label:         { zh: "模型：", en: "Model:" },
  llm_no_model_hint:       { zh: "❌ 在 sdcard 找不到 MNN 模型（可將模型目錄放去 /sdcard/MNN/）",
                             en: "❌ No MNN model found on sdcard (put a model folder under /sdcard/MNN/)" },
  llm_unload_btn:          { zh: "卸載", en: "Unload" },
  llm_thinking_toggle_label: { zh: "💭 Thinking mode", en: "💭 Thinking mode" },
  llm_thinking_hint:       { zh: "只對 chat template 支援 enable_thinking 嘅模型有效；開啟時思考內容會喺背景進行，只顯示同朗讀最終答案。輸出 token 上限對所有模型通用，Thinking mode 需要較多 token 時可調高。",
                             en: "Only effective when the model's chat template supports enable_thinking; with it on, reasoning stays internal and only the final answer is shown/spoken. The max output tokens slider applies to all models — raise it if thinking mode needs more tokens." },
  llm_thinking_set_fail_prefix: { zh: "❌ Thinking mode 設定失敗：", en: "❌ Failed to set thinking mode: " },
  llm_command_direct_label: { zh: "語音指令直接執行", en: "Run voice commands directly" },
  llm_talk_gesture_label: { zh: "傾偈手勢", en: "Gestures while talking" },
  llm_clear_history_btn: { zh: "清除對話記憶", en: "Clear chat memory" },
  llm_prompt_hint: { zh: "角色設定（system prompt，最多 300 字）。越長，第一句回覆越慢。", en: "Persona (system prompt, up to 300 characters). Longer prompts slow the first reply." },
  llm_prompt_save_btn: { zh: "儲存角色", en: "Save persona" },
  llm_prompt_reset_btn: { zh: "還原預設", en: "Restore default" },
  llm_settings_saved: { zh: "已儲存", en: "Saved" },
  llm_history_cleared: { zh: "已清除對話記憶", en: "Chat memory cleared" },
  llm_settings_fail_prefix: { zh: "設定失敗：", en: "Setting failed: " },
  llm_auto_load_label: { zh: "開機自動載入上次模型", en: "Load last model at startup" },
  llm_rounds_label: { zh: "記憶輪數", en: "Memory rounds" },
  llm_sampling_hint: { zh: "以下項目每個模型分開記；下次生成生效。", en: "The settings below are saved per model; changes apply from the next reply." },
  llm_repetition_label: { zh: "重複懲罰", en: "Repetition penalty" },
  llm_sampling_reset_btn: { zh: "跟模型預設", en: "Use model defaults" },
  llm_style_hint: { zh: "回覆風格（套用到目前模型）：", en: "Reply style (for the current model):" },
  llm_style_stable: { zh: "穩定", en: "Steady" },
  llm_style_balanced: { zh: "平衡", en: "Balanced" },
  llm_style_lively: { zh: "活潑", en: "Lively" },
  llm_threads_label: { zh: "線程數", en: "Threads" },
  llm_mmap_label: { zh: "用 mmap 慳 RAM", en: "Use mmap to save RAM" },
  llm_mmap_clear_btn: { zh: "清除 mmap cache", en: "Clear mmap cache" },
  llm_hint: { zh: "離線對話。揀模型載入後自動接管語音；模型用網頁工具箱安裝。", en: "Offline chat. A loaded model takes over voice replies; install models with the web toolbox." },
  llm_section_chat: { zh: "💬 對話設定", en: "💬 Chat settings" },
  llm_section_motion: { zh: "🕺 動作", en: "🕺 Motion" },
  llm_section_adv: { zh: "⚙️ 進階", en: "⚙️ Advanced" },
  llm_unlimited: { zh: "不限", en: "No limit" },
  llm_auto: { zh: "自動", en: "Auto" },
  llm_max_tokens_label: { zh: "回覆長度", en: "Reply length" },
  llm_max_tokens_set_fail_prefix: { zh: "❌ 設定輸出 token 失敗：", en: "❌ Failed to set max output tokens: " },
  speech_chat_llm_busy:    { zh: "AI 仲答緊上一句", en: "AI is still answering" },
  llm_loading_hint:        { zh: "載入中…", en: "Loading…" },
  llm_load_fail_prefix:    { zh: "❌ 載入失敗：", en: "❌ Load failed: " },
  llm_unload_fail_prefix:  { zh: "❌ 卸載失敗：", en: "❌ Unload failed: " },
  llm_unloaded_hint:       { zh: "已卸載模型", en: "Model unloaded" },
  llm_state_idle:          { zh: "閒置", en: "Idle" },
  llm_state_loading:       { zh: "載入中", en: "Loading" },
  llm_state_ready:         { zh: "就緒", en: "Ready" },
  llm_state_error:         { zh: "錯誤", en: "Error" },
  llm_gen_placeholder:     { zh: "輸入文字測試本地模型…", en: "Type text to test the local model…" },
  llm_gen_btn:             { zh: "生成", en: "Generate" },
  llm_gen_cancel_btn:      { zh: "停止", en: "Stop" },
  llm_generating_hint:     { zh: "生成中…（CPU 可能需幾秒，完成後顯示 tokens 同 tok/s）", en: "Generating… (CPU may take a few seconds; tokens and tok/s shown when done)" },
  llm_cancelling_hint:     { zh: "取消中…", en: "Cancelling…" },
  llm_empty_reply:         { zh: "（模型沒有輸出）", en: "(empty reply)" },
  llm_err_empty:           { zh: "請先輸入文字", en: "Enter some text first" },
  llm_err_not_ready:       { zh: "請先載入模型", en: "Load a model first" },
  llm_generate_fail_prefix: { zh: "❌ 生成失敗：", en: "❌ Generation failed: " },
  pol_heading: { zh: "🧠 ONNX Policy", en: "🧠 ONNX Policy" },
  pol_disabled_hint: { zh: "展開後才會顯示 ONNX policy 設定", en: "Expand to show the ONNX policy settings" },
  pol_hint: { zh: "實驗功能，未經實機驗證。上載 policy 後預設只排練（dry-run，唔郁舵機）；真機運行前請固定／吊住機身。50Hz policy 要用 fast 模式。", en: "Experimental, not verified on hardware. After upload the default is rehearsal only (dry-run, servos untouched); hold or harness the robot before a real run. 50 Hz policies need fast mode." },
  pol_upload_heading: { zh: "⬆ 上載", en: "⬆ Upload" },
  pol_upload_hint: { zh: "揀一個 .zip（policy.onnx＋ref.json，可含 manifest.json／selftest.json，其他檔會忽略），或者直接揀 .onnx（統一格式同時揀 pack 出嘅 manifest.json；walk／walk_ref／walk_lib／getup policy 同時揀 ref.json）。", en: "Pick one .zip (policy.onnx + ref.json, optionally manifest.json / selftest.json; other files are ignored), or a .onnx directly (for unified policies also pick the manifest.json built by pack; for walk / walk_ref / walk_lib / get-up policies also pick ref.json)." },
  pol_name_ph: { zh: "policy 名（英數開頭，A-Za-z0-9._-）", en: "policy name (start with letter/digit, A-Za-z0-9._-)" },
  pol_obs: { zh: "obs", en: "obs" },
  pol_hz: { zh: "控制頻率 Hz（200ms＝5）", en: "Control rate Hz (200 ms = 5)" },
  pol_speed0: { zh: "速度上限 °/s", en: "Speed cap °/s" },
  pol_scale: { zh: "act_scale", en: "act_scale" },
  pol_axes: { zh: "加速度軸", en: "Accel axes" },
  pol_upload_note: { zh: "以上參數只喺冇 manifest.json 時使用。", en: "These parameters are used only when there is no manifest.json." },
  pol_upload_btn: { zh: "⬆ 上載並載入", en: "⬆ Upload & load" },
  pol_files_picked: { zh: "已揀 {n} 個檔案", en: "{n} file(s) selected" },
  pol_uploading: { zh: "上載中…", en: "Uploading…" },
  pol_upload_ok: { zh: "✅ 已上載並載入", en: "✅ Uploaded and loaded" },
  pol_upload_fail: { zh: "❌ 上載失敗：", en: "❌ Upload failed: " },
  pol_err_nofile: { zh: "請先揀檔案", en: "Pick a file first" },
  pol_err_name: { zh: "policy 名唔合法（英數開頭，A-Za-z0-9._-，最長 48，唔可以有 ..）", en: "Invalid policy name (start with letter/digit, A-Za-z0-9._-, max 48, no ..)" },
  pol_err_mix: { zh: ".zip 要單獨上載，唔可以同其他檔混揀", en: "Upload a .zip on its own; do not mix it with other files" },
  pol_err_onnx_count: { zh: "需要剛好一個 .onnx（或一個 .zip）", en: "Exactly one .onnx (or one .zip) is required" },
  pol_list_heading: { zh: "📂 機上 policy", en: "📂 Policies on the robot" },
  pol_load_btn: { zh: "載入（加入預載）", en: "Load (preload)" },
  pol_bank_heading: { zh: "⚡ 預載組（可運行中即時切換）", en: "⚡ Preloaded set (hot-swap while running)" },
  pol_bank_empty: { zh: "未預載任何 policy：用上面「載入」逐個加入（最多 {max} 個）", en: "Nothing preloaded: add policies with Load above (max {max})" },
  pol_switch_btn: { zh: "切換", en: "Switch" },
  pol_select_btn: { zh: "揀選", en: "Select" },
  pol_unload_btn: { zh: "卸載", en: "Unload" },
  pol_tag_active: { zh: "控制中", en: "active" },
  pol_tag_selected: { zh: "已揀", en: "selected" },
  pol_tag_pending: { zh: "切換中…", en: "switching…" },
  pol_tag_not_in_run: { zh: "不在本次運行（真機需 fast／資格）", en: "not in this run (needs fast / eligibility)" },
  pol_switch_fail: { zh: "❌ 切換失敗：", en: "❌ Switch failed: " },
  pol_unload_fail: { zh: "❌ 卸載失敗：", en: "❌ Unload failed: " },
  pol_switch_count: { zh: "切換次數", en: "switches" },
  pol_delete_btn: { zh: "刪除", en: "Delete" },
  pol_refresh_btn: { zh: "↻", en: "↻" },
  pol_err_nosel: { zh: "請先揀一個 policy", en: "Select a policy first" },
  pol_load_ok: { zh: "✅ 已載入", en: "✅ Loaded" },
  pol_load_fail: { zh: "❌ 載入失敗：", en: "❌ Load failed: " },
  pol_delete_ok: { zh: "✅ 已刪除", en: "✅ Deleted" },
  pol_delete_fail: { zh: "❌ 刪除失敗：", en: "❌ Delete failed: " },
  pol_confirm_delete: { zh: "刪除機上 policy「{name}」？", en: "Delete policy \"{name}\" from the robot?" },
  pol_none_loaded: { zh: "未載入 policy", en: "No policy loaded" },
  pol_hash: { zh: "SHA-256 已驗證", en: "SHA-256 verified" },
  pol_selftest: { zh: "機上 selftest", en: "on-device selftest" },
  pol_no_selftest: { zh: "冇 selftest（未同 onnxruntime 對照過）", en: "no selftest (not cross-checked against onnxruntime)" },
  pol_real_blocked: { zh: "真機被擋：", en: "Real run blocked: " },
  pol_needs_fast: { zh: "真機運行要開 fast（period < 200ms，實驗）", en: "Real run needs fast (period < 200 ms, experimental)" },
  pol_real_ok: { zh: "可真機運行", en: "Real run allowed" },
  pol_no_accel: { zh: "呢部機冇加速度計，policy 無法運行", en: "No accelerometer on this device; the policy cannot run" },
  pol_run_heading: { zh: "▶ 運行", en: "▶ Run" },
  pol_dry: { zh: "排練 dry-run（唔郁舵機）", en: "Rehearsal dry-run (servos untouched)" },
  pol_fast: { zh: "fast（period < 200ms，實驗）", en: "fast (period < 200 ms, experimental)" },
  pol_speed: { zh: "速度上限 °/s（留空＝policy 設定）", en: "Speed cap °/s (blank = policy setting)" },
  pol_start_btn: { zh: "▶ 開始", en: "▶ Start" },
  pol_stop_btn: { zh: "⏹ 停止", en: "⏹ Stop" },
  pol_start_fail: { zh: "❌ 開始失敗：", en: "❌ Start failed: " },
  pol_running: { zh: "運行中", en: "Running" },
  pol_idle: { zh: "已停", en: "Stopped" },
  pol_steps: { zh: "步數", en: "steps" },
  pol_tilt: { zh: "傾角", en: "tilt" },
  pol_stat_period: { zh: "格長", en: "period" },
  pol_infer: { zh: "推論", en: "infer" },
  pol_maxstep: { zh: "單格最長", en: "max step" },
  pol_maxsend: { zh: "送出最長", en: "max send" },
  pol_overruns: { zh: "遲到", en: "overruns" },
  pol_end: { zh: "結束原因：", en: "Ended: " },
  pol_tilt_limit: { zh: "傾角上限 °（留空＝40）", en: "Tilt limit ° (blank = 40)" },
  pol_copy_diag: { zh: "📋 複製診斷", en: "📋 Copy diagnostics" },
  pol_copied: { zh: "✅ 診斷已複製", en: "✅ Diagnostics copied" },
  pol_copy_manual: { zh: "請手動複製下面嘅診斷文字", en: "Copy the diagnostics text below manually" },
  pol_end_stopped: { zh: "已手動停止", en: "stopped" },
  pol_end_lease: { zh: "租約過期（面板冇心跳：分頁背景／斷線／關閉）", en: "lease expired (no panel heartbeat: tab in background / offline / closed)" },
  pol_end_max_run: { zh: "到達最長運行時間", en: "max run time reached" },
  pol_end_fall: { zh: "傾角連續過大（倒／歪）— 睇下面診斷嘅 tilt 同加速度", en: "tilt too large for several steps (fall) — see tilt and accel in the diagnostics below" },
  pol_end_gravity_invalid: { zh: "加速度讀數無效", en: "invalid accelerometer reading" },
  pol_end_bad_action: { zh: "policy 輸出 NaN/Inf", en: "policy produced NaN/Inf" },
  pol_end_pose_unknown: { zh: "舵機位姿未知（先企起身）", en: "servo pose unknown (stand up first)" },
  pol_end_send_failed: { zh: "送出舵機命令失敗", en: "servo command send failed" },
  pol_period: { zh: "決策週期 ms（50–500，留空＝policy 自己嘅）", en: "Decision period ms (50–500, blank = policy's own)" },
  pol_period_apply: { zh: "套用", en: "Apply" },
  pol_period_hint: { zh: "運行中按「套用」或預設值即時改（下一格生效，動作軌跡連續）；未運行時用於下次「開始」。慢過訓練頻率屬分佈外——逐級加大，睇 tilt／診斷嘅穩定性。", en: "While running, Apply or a preset changes it at once (takes effect at the next step, motion stays continuous); when idle it is used by the next Start. Slower than the training rate is out-of-distribution — step it up gradually and watch tilt/diagnostics." },
  pol_period_fail: { zh: "❌ 改週期失敗：", en: "❌ Period change failed: " },
  pol_period_next: { zh: "未運行：已記低，下次「開始」時套用", en: "Not running: saved, used by the next Start" },
  pol_cmd_label: { zh: "速度指令", en: "Velocity command" },
  pol_cmd_stop: { zh: "⏹ 停", en: "⏹ Stop" },
  pol_cmd_hint: { zh: "統一格式 walk／walk_lib policy 嘅速度指令（vx 向前、vy 向左、wz 逆時針）；walk_lib 會按指令揀動作庫入面嘅官方動作（死區內＝企好）。範圍係該 policy 嘅上限。要持續更新——面板會每 0.6 秒重送，離線或超過 1.5 秒冇更新就自動歸零。", en: "Velocity command for unified walk / walk_lib policies (vx forward, vy left, wz counter-clockwise); walk_lib uses it to pick an official action from its library (inside the dead band = stand). Ranges are the policy's limits. It must keep being refreshed — the panel resends every 0.6 s, and it decays to zero after 1.5 s without an update or when offline." },
  pol_cmd_fail: { zh: "❌ 指令失敗：", en: "❌ Command failed: " },
  pol_roles_label: { zh: "角色快速切換：", en: "Switch by role: " },
  pol_role_none: { zh: "未預載呢個角色嘅 policy", en: "no preloaded policy for this role" },
  pol_auto_recover: { zh: "跌倒自動起身（需預載 getup policy；實驗）", en: "Auto get-up after a fall (needs preloaded getup policies; experimental)" },
  pol_fallen: { zh: "🧎 跌低，等穩定後自動起身（唔郁舵機）", en: "🧎 Fallen — waiting to settle, then auto get-up (servos idle)" },
  pol_recoveries: { zh: "自動起身次數", en: "auto get-ups" },
  pol_end_done: { zh: "✅ 起身完成（舵機保持企姿）", en: "✅ get-up finished (servos hold the standing pose)" },
  pol_end_not_lying: { zh: "唔准起身：機身冇躺喺呢個 policy 要求嘅一面（back／front）——真機先查，睇診斷嘅 gravity", en: "Get-up refused: the robot is not lying on the side this policy needs (back/front) — checked on real runs only, see gravity in the diagnostics" },
  pol_end_overrun: { zh: "錯過節拍太多（算或送唔切）", en: "too many missed beats (compute/send too slow)" },

  // -- 跌倒復原（應用層看門狗；獨立於策略工作階段）--
  fall_toggle_label: { zh: "跌倒時放鬆頭同雙手（雙腳保持上力），並自動起身", en: "On a fall, relax the head and both arms (legs stay powered), then get up automatically" },
  fall_axes_label: { zh: "加速度軸映射", en: "Accelerometer axis mapping" },

  tts_heading:           { zh: "語音 / TTS",       en: "Speech / TTS" },
  tts_text_placeholder:  { zh: "要說的文字",       en: "Text to speak" },
  tts_speak_btn:         { zh: "說話 (TTS)",       en: "Speak (TTS)" },
  tts_stop_btn:          { zh: "⏹ 停止 TTS",       en: "⏹ Stop TTS" },
  volume_hint:           { zh: "控制機械人喇叭的媒體音量 (STREAM_MUSIC)，和實體 +/- 按鈕共用同一個音量。",
                            en: "Controls the robot speaker's media volume (STREAM_MUSIC) — shares the same level as the physical +/- buttons." },

  // -- LED 分頁（Alpha2）--
  led_head_heading:      { zh: "頭部 LED",         en: "Head LED" },
  led_eye_heading:       { zh: "眼睛 LED",         en: "Eye LED" },
  led_mouth_heading:     { zh: "嘴部 LED",         en: "Mouth LED" },
  led_color_label:       { zh: "顏色：",           en: "Color:" },
  led_brightness_label:  { zh: "亮度 (1–9)：",     en: "Brightness (1–9):" },
  led_mouth_speed_label: { zh: "速度 (100–1000)：", en: "Speed (100–1000):" },
  led_speed_label:       { zh: "速度 (50–500)：",        en: "Speed (50–500):" },
  led_preset_long:       { zh: "💡 長開",          en: "💡 On" },
  led_preset_flash:      { zh: "⚡ 閃燈",          en: "⚡ Flash" },
  led_preset_breathe:    { zh: "🫧 呼吸燈",        en: "🫧 Breathe" },
  led_preset_chase:      { zh: "🏃 跑馬燈",        en: "🏃 Chase" },
  led_preset_dual:       { zh: "🎨 雙色燈",        en: "🎨 Dual Color" },
  led_preset_stop:       { zh: "⏹ 停止",          en: "⏹ Stop" },
  led_eye_countdown:     { zh: "⏳ 3秒倒數",        en: "⏳ 3s countdown" },
  led_sys_heading:        { zh: "系統指示燈",              en: "System Indicators" },
  led_sys_mute:           { zh: "靜音燈：",                en: "Mute LED:" },
  led_mute_btn_title:     { zh: "靜音燈",                   en: "Mute LED" },
  led_perled_left:        { zh: "左",                en: "L" },
  led_perled_right:       { zh: "右",                en: "R" },

  // -- 相機分頁 --
  camera_heading:        { zh: "相機",             en: "Camera" },
  camera_feature_key:    { zh: "功能鍵",           en: "Feature Key" },
  camera_pad_label:       { zh: "手柄",             en: "Gamepad" },
  camera_zoom_hint:       { zh: "數位變焦 x1–x5（硬件支援時為硬件變焦，否則為軟件裁切；串流由前端即時縮放，拍照存檔由後端裁切）",
                            en: "Digital zoom x1–x5 (hardware zoom when supported, otherwise software crop; the stream is scaled live in the browser, saved photos are cropped by the backend)" },
  camera_zoom_hw:         { zh: "硬件變焦已生效（ratio {ratio}/100）", en: "Hardware zoom active (ratio {ratio}/100)" },
  camera_zoom_sw:         { zh: "軟件變焦（前端即時縮放，拍照由後端裁切） x{z}", en: "Software zoom (scaled live in the browser, photos cropped by the backend) x{z}" },
  err_unknown:            { zh: "未知錯誤", en: "Unknown error" },
  err_prefix:             { zh: "錯誤: {msg}", en: "Error: {msg}" },
  cam_photo_ctx:          { zh: "影相 {w}x{h}", en: "Photo {w}x{h}" },
  cam_record_ctx:         { zh: "錄影", en: "Recording" },
  fullscreen_ctx:         { zh: "全螢幕", en: "Fullscreen" },
  fullscreen_unsupported: { zh: "此瀏覽器不支援 Fullscreen API", en: "This browser does not support the Fullscreen API" },
  speech_ctx:             { zh: "語音", en: "Speech" },
  radio_no_internet_suffix: { zh: "（機械人無外網，前端亦無法連接 radio-browser.info）", en: " (the robot has no internet access and the browser cannot reach radio-browser.info either)" },
  radio_dns_fail:         { zh: "⚠️ 機械人目前無法上網（DNS 失敗），請檢查 WiFi 是否有互聯網。已嘗試瀏覽器直連亦失敗。", en: "⚠️ The robot cannot reach the internet right now (DNS failure). Please check that the WiFi has internet access. A direct browser connection was also tried and failed." },
  loading:                { zh: "載入中…", en: "Loading…" },
  action_play_ctx:        { zh: "播放動作", en: "Play action" },
  action_enter_name:      { zh: "請輸入動作名稱", en: "Please enter an action name" },
  chest_pick_bin:         { zh: "請先選擇一個 .bin 文件", en: "Please choose a .bin file first" },
  chest_uploading:        { zh: "上傳中 {name} ({size} 字節)…", en: "Uploading {name} ({size} bytes)…" },
  chest_upload_fail:      { zh: "❌ 上傳失敗：{msg}", en: "❌ Upload failed: {msg}" },
  chest_upload_err:       { zh: "❌ 上傳錯誤：{msg}", en: "❌ Upload error: {msg}" },
  chest_read_file_fail:   { zh: "讀取文件失敗", en: "Failed to read file" },
  chest_querying:         { zh: "查詢中…", en: "Querying…" },
  chest_upgrade_starting: { zh: "開始升級…", en: "Starting upgrade…" },
  chest_start_fail:       { zh: "啟動失敗", en: "Failed to start" },
  chest_upgrading:        { zh: "升級中…請勿斷電（約需 1–2 分鐘）", en: "Upgrading… do not cut power (about 1–2 minutes)" },
  chest_done:             { zh: "✅ 完成", en: "✅ Done" },
  chest_failed:           { zh: "失敗", en: "Failed" },
  chest_cmd55_fail:       { zh: "❌ 讀取失敗 (chest cmd55 無回覆, 見 logcat)", en: "❌ Read failed (no reply to chest cmd55, see logcat)" },
  battery_pick_bin:       { zh: "請先選擇一個 .bin 文件", en: "Please choose a .bin file first" },
  battery_uploading:      { zh: "上傳中 {name} ({size} 字節)…", en: "Uploading {name} ({size} bytes)…" },
  battery_upload_fail:    { zh: "❌ 上傳失敗：{msg}", en: "❌ Upload failed: {msg}" },
  battery_upload_err:     { zh: "❌ 上傳錯誤：{msg}", en: "❌ Upload error: {msg}" },
  battery_read_file_fail: { zh: "讀取文件失敗", en: "Failed to read file" },
  battery_querying:       { zh: "查詢中…", en: "Querying…" },
  battery_upgrade_starting: { zh: "開始升級…", en: "Starting upgrade…" },
  battery_start_fail:     { zh: "啟動失敗", en: "Failed to start" },
  battery_upgrading:      { zh: "升級中…請勿斷電（約需 1–2 分鐘）", en: "Upgrading… do not cut power (about 1–2 minutes)" },
  battery_done:           { zh: "✅ 完成", en: "✅ Done" },
  battery_failed:         { zh: "失敗", en: "Failed" },
  cam_set_res:            { zh: "設定解像度…", en: "Setting resolution…" },
  cam_set_res_fail:       { zh: "設定解像度失敗: {msg}", en: "Failed to set resolution: {msg}" },
  cam_connecting:         { zh: "連接緊鏡頭串流…", en: "Connecting to camera stream…" },
  cam_read_fail:          { zh: "讀取失敗: {msg}", en: "Read failed: {msg}" },
  cam_read_err:           { zh: "讀取異常: {msg}", en: "Read error: {msg}" },
  cam_shooting:           { zh: "影緊…", en: "Shooting…" },
  cam_mode_picture:       { zh: "單張高清", en: "full-res still" },
  cam_mode_snapshot:      { zh: "快照", en: "snapshot" },
  cam_shoot_status:       { zh: "正在以 {w}x{h} {mode} 影相…", en: "Taking photo at {w}x{h} ({mode})…" },
  cam_saved:              { zh: "✓ 已存 {w}x{h} → {path} ({bytes} bytes)", en: "✓ Saved {w}x{h} → {path} ({bytes} bytes)" },
  cam_shoot_fail:         { zh: "✗ {w}x{h} 失敗: {msg}", en: "✗ {w}x{h} failed: {msg}" },
  cam_dl_photo:           { zh: "⬇ 下載相片", en: "⬇ Download photo" },
  cam_dl_video:           { zh: "⬇ 下載影片", en: "⬇ Download video" },
  power_heading:          { zh: "電源", en: "Power" },
  power_save_on_btn:      { zh: "🌙 進入省電", en: "🌙 Enter power save" },
  power_save_off_btn:     { zh: "☀ 離開省電", en: "☀ Leave power save" },
  power_off_btn:          { zh: "關機", en: "Power off" },
  power_reboot_btn:       { zh: "🔄 重開機", en: "🔄 Reboot" },
  power_reboot_confirm:   { zh: "確定要重開機？\n\n• 先送原廠頭板 cmd 0x21[00]（reset 頭板 MCU），再叫 Android 經 sys.powerctl 真正重開\n• 面板會斷線，部機會自己重開；返嚟之後重新整理面板\n• 重開後會用胸板時鐘自動校時\n• 重開期間舵機可能鬆脫，請先扶穩或者放好機器人", en: "Reboot the robot?\n\n• Sends the original head cmd 0x21[00] first (resets the head MCU), then asks Android to really reboot via sys.powerctl\n• This panel disconnects; the robot reboots by itself — reload the panel when it is back\n• The clock is set from the chest clock after boot\n• Servos may go limp during the reboot — support the robot or lay it down first" },
  power_hint:             { zh: "關機：胸板 0x02[00] → 頭板 0x16[00] → 嘗試 Android 關機（胸板會真正斷電）。省電：同一個掣切換，離開後自動站起。重開機：頭板 0x21[00] → sys.powerctl=reboot。⚠ 關機／重開機時舵機會鬆脫，請先扶穩。", en: "Power off: chest 0x02[00] → head 0x16[00] → Android shutdown attempt (the chest really cuts power). Power save: one button toggles; leaving stands the robot up. Reboot: head 0x21[00] → sys.powerctl=reboot. ⚠ Servos go limp during shutdown/reboot — support the robot first." },
  power_ctx:              { zh: "電源", en: "Power" },
  power_sent:             { zh: "✓ 已送出 {target} cmd 0x{cmd} [{param}]（機身有冇反應請睇實機）", en: "✓ Sent {target} cmd 0x{cmd} [{param}] (check the robot for any reaction)" },
  power_sent_both:        { zh: "✓ 已送出胸板 cmd 0x{cmd} ＋ 頭板 cmd 0x{headCmd}；胸板收到 0x02[00] 會真正斷電（Android 反射只係後備）", en: "✓ Sent chest cmd 0x{cmd} + head cmd 0x{headCmd}; the chest really cuts power on 0x02[00] (the Android reflection is only a fallback)" },
  power_reboot_sent:      { zh: "✓ 已排程真正重開機（sys.powerctl=reboot）；部機會喺幾秒內斷線，等佢自己返嚟再重新整理面板。", en: "✓ Real reboot scheduled (sys.powerctl=reboot); the robot disconnects within seconds — wait for it to come back, then reload this panel." },
  power_send_fail:        { zh: "✗ 命令寫入失敗（串口未開？）{target} cmd 0x{cmd}", en: "✗ Write failed (serial port not open?) {target} cmd 0x{cmd}" },
  power_off_confirm:      { zh: "確定要關機？\n\n• 跟原廠 1.1.7.3 流程：胸板 cmd 0x02[00] → 頭板 cmd 0x16[00] → 嘗試 Android 關機\n• 胸板收到 0x02[00] 會坐低、放舵機、切電源（已實機驗證）\n• 斷電時舵機會即刻鬆脫，請先扶穩或者放好機器人", en: "Power off the robot?\n\n• Follows the original 1.1.7.3 flow: chest cmd 0x02[00] → head cmd 0x16[00] → attempt Android shutdown\n• Chest 0x02[00] sits the robot down, releases the servos and cuts power (verified on the real robot)\n• Servos go limp the moment power is cut — support the robot or lay it down first" },
  album_heading:          { zh: "相簿", en: "Album" },
  album_refresh:          { zh: "🔄 重新整理", en: "🔄 Refresh" },
  album_count:            { zh: "共 {n} 個檔案（機端 /sdcard/DCIM/Alpha2）", en: "{n} files (on robot: /sdcard/DCIM/Alpha2)" },
  album_empty:            { zh: "相簿暫時冇相片或影片，影相／錄影後就會喺度出現", en: "No photos or videos yet — they will appear here after you capture one" },
  album_loading:          { zh: "載入緊…", en: "Loading…" },
  album_load_more:        { zh: "載入更多", en: "Load more" },
  album_load_fail:        { zh: "相簿載入失敗: {msg}", en: "Failed to load album: {msg}" },
  album_ctx:              { zh: "相簿", en: "Album" },
  album_download:         { zh: "⬇ 下載", en: "⬇ Download" },
  album_delete:           { zh: "🗑 刪除", en: "🗑 Delete" },
  album_close:            { zh: "✕ 關閉", en: "✕ Close" },
  album_confirm_delete:   { zh: "永久刪除 {name}？（冇得復原）", en: "Permanently delete {name}? (cannot be undone)" },
  album_deleted:          { zh: "已刪除 {name}", en: "Deleted {name}" },
  album_delete_fail:      { zh: "刪除失敗: {msg}", en: "Delete failed: {msg}" },
  album_full_loading:     { zh: "載入原圖…", en: "Loading full image…" },
  album_zoom_hint:        { zh: "滾輪／雙指縮放・拖曳平移・雙擊 1x/2.5x", en: "Wheel/pinch to zoom · drag to pan · double-tap 1x/2.5x" },
  album_zoom_level:       { zh: "縮放 x{z}・拖曳平移・雙擊還原", en: "Zoom x{z} · drag to pan · double-tap to reset" },
  album_zoom_reset:       { zh: "↺ 重設縮放", en: "↺ Reset zoom" },
  album_kind_all:         { zh: "全部", en: "All" },
  album_kind_photo:       { zh: "📷 相片", en: "📷 Photos" },
  album_kind_video:       { zh: "🎬 影片", en: "🎬 Videos" },
  album_sort_label:       { zh: "排序", en: "Sort" },
  album_sort_newest:      { zh: "新 → 舊", en: "Newest first" },
  album_sort_oldest:      { zh: "舊 → 新", en: "Oldest first" },
  album_sort_name:        { zh: "檔名 A → Z", en: "Name A → Z" },
  album_sort_size:        { zh: "檔案大 → 細", en: "Largest first" },
  album_group_date:       { zh: "按日期分組", en: "Group by date" },
  album_today:            { zh: "今日", en: "Today" },
  album_yesterday:        { zh: "昨日", en: "Yesterday" },
  album_empty_filtered:   { zh: "呢個篩選冇任何檔案", en: "No files match this filter" },
  album_select:           { zh: "☑ 選擇", en: "☑ Select" },
  album_select_done:      { zh: "✔ 完成", en: "✔ Done" },
  album_select_all:       { zh: "全選（已載入）", en: "Select all loaded" },
  album_select_none:      { zh: "取消全選", en: "Clear selection" },
  album_sel_count:        { zh: "已選 {n} 個", en: "{n} selected" },
  album_sel_none_hint:    { zh: "先揀最少一個檔案", en: "Select at least one file first" },
  album_sel_download:     { zh: "⬇ 下載 (zip)", en: "⬇ Download (zip)" },
  album_sel_delete:       { zh: "🗑 刪除所選", en: "🗑 Delete selected" },
  album_zip_started:      { zh: "已開始下載 {n} 個檔案（{k} 個 zip；如果瀏覽器問，請允許多個下載）", en: "Downloading {n} files ({k} zip; allow multiple downloads if your browser asks)" },
  album_zip_big_confirm:  { zh: "所選檔案共約 {size}，打包下載可能要好耐，繼續？", en: "The selected files total about {size}; zipping may take a while. Continue?" },
  album_confirm_delete_n: { zh: "永久刪除 {n} 個檔案？（冇得復原）", en: "Permanently delete {n} files? (cannot be undone)" },
  album_deleting_n:       { zh: "刪除緊 {i}/{n}…", en: "Deleting {i}/{n}…" },
  album_deleted_n:        { zh: "已刪除 {n} 個檔案", en: "Deleted {n} files" },
  album_delete_partial:   { zh: "已刪除 {ok} 個，{fail} 個失敗: {msg}", en: "Deleted {ok}, {fail} failed: {msg}" },
  cam_need_open:          { zh: "請先開啟鏡頭先可以錄影", en: "Open the camera before recording" },
  cam_no_mediarecorder:   { zh: "此瀏覽器不支援錄影 (MediaRecorder)", en: "This browser does not support recording (MediaRecorder)" },
  cam_no_frame:           { zh: "找不到鏡頭畫面", en: "Camera frame not found" },
  cam_rec_stopped:        { zh: "已停止錄影 ✓", en: "Recording stopped ✓" },
  cam_recording:          { zh: "錄影中…", en: "Recording…" },
  cam_rrec_stop_fail:     { zh: "機錄停止失敗：{msg}", en: "Robot recording failed to stop: {msg}" },
  cam_rrec_on:            { zh: "機錄影中…{audio}", en: "Robot recording…{audio}" },
  cam_audio_yes:          { zh: "（有聲）", en: " (with audio)" },
  cam_audio_no:           { zh: "（無聲）", en: " (no audio)" },
  cam_rrec_start_fail:    { zh: "機錄開始失敗：{msg}", en: "Robot recording failed to start: {msg}" },
  cam_rrec_fail:          { zh: "機錄影失敗：{msg}", en: "Robot recording failed: {msg}" },
  cam_rrec_done:          { zh: "機錄完成 ✓ {path}（{secs}s，{audio}）", en: "Robot recording done ✓ {path} ({secs}s, {audio})" },
  cam_audio_yes2:         { zh: "有聲", en: "with audio" },
  cam_audio_no2:          { zh: "無聲", en: "no audio" },
  cam_actual_res:         { zh: "實際解像度: {w}x{h}", en: "Actual resolution: {w}x{h}" },
  cam_stream_retry:       { zh: "鏡頭串流連接失敗,3 秒後重試…", en: "Camera stream connection failed, retrying in 3 s…" },
  face_track_label:      { zh: "人臉追蹤",         en: "Face Tracking" },
  color_track_label:     { zh: "顏色追蹤",         en: "Color Tracking" },
  object_track_label:    { zh: "物件追蹤",         en: "Object Tracking" },
  object_track_hint:     { zh: "拖框揀目標，或點一下揀該點；冇揀就跟畫面正中",
                           en: "Drag a box to pick the target, or tap a point; default is the frame centre" },
  object_track_lost:     { zh: "目標跟丟，搵緊…（可重新框選）", en: "Target lost, searching… (you can re-select)" },
  object_track_low_texture: { zh: "目標紋理太少（純色／白牆），跟唔穩，請框選有花紋嘅位置",
                              en: "Target has little texture (flat colour/wall); pick a patterned area" },
  color_name_red:        { zh: "紅",               en: "Red" },
  color_name_green:      { zh: "綠",               en: "Green" },
  color_name_blue:       { zh: "藍",               en: "Blue" },
  color_name_yellow:     { zh: "黃",               en: "Yellow" },
  color_name_purple:     { zh: "紫",               en: "Purple" },
  color_name_cyan:       { zh: "青",               en: "Cyan" },
  color_name_white:      { zh: "白",               en: "White" },
  walk_follow_label:     { zh: "行走跟隨",         en: "Follow by Walking" },
  walk_follow_tip:       { zh: "機械人會轉向、橫移、前進後退，行去跟住目標（頭追蹤照舊）",
                           en: "The robot turns, side-steps and walks forward/back to follow the target (head tracking stays on)" },
  face_track_hint:       { zh: "自動跟隨畫面入面嘅人臉", en: "Following the face in view" },

  // -- Alpha2 版 PIR card (見 index.html/app-servo.js/app-accel.js 的 comment) --
  // 真機已確認 PIR 觸發正常。
  alpha2_pir_heading:       { zh: "PIR 感應器", en: "PIR Sensor" },
  alpha2_pir_switch_label:  { zh: "感應器開關", en: "Sensor Switch" },
  alpha2_pir_alert_label:   { zh: "警示反應 (LED+鈴聲)", en: "Alert Reaction (LED + Chime)" },

  // -- Alpha2 speech tab (TTS engine/voice buttons) --
  // tts_engine_android_btn 保留 (小智頁 Android 按鈕還正在用)。
  tts_engine_android_btn: { zh: "Android 預設", en: "Android Default" },
  // tts_engine_*_btn 保留 (小智 tab 還正在用)。
  tts_android_engine_label: { zh: "TTS 引擎：", en: "TTS Engine:" },
  tts_android_lang_label: { zh: "語言：", en: "Language:" },
  tts_android_lang_keep_option: { zh: "（沿用引擎目前語言）", en: "(Keep engine's current language)" },
  // Google TTS 每個語言多把聲，選完語言再選聲（無具體語言就整行收起）。
  // 顯示跟足 Google 系統設定：「語音 I、II、III…」編號（英文面板就 "Voice I…"）。
  tts_android_voice_label: { zh: "聲音：", en: "Voice:" },
  tts_pitch_label: { zh: "音高：", en: "Pitch:" },
  tts_rate_label: { zh: "語速：", en: "Rate:" },
  tts_prosody_reset_btn: { zh: "重設", en: "Reset" },
  tts_prosody_hint: { zh: "1.0＝正常。設定會保存，之後「說話」同對話語音都跟呢個值。",
                      en: "1.0 = normal. Saved on the robot; used by Speak and by dialogue TTS." },
  tts_android_voice_name: { zh: "語音", en: "Voice" },
  tts_android_voice_keep_option: { zh: "（預設聲）", en: "(Default voice)" },
  tts_android_voice_loading: { zh: "載入聲音中…", en: "Loading voices…" },
  // TTS 跟隨 Vosk（語音 tab 手動按鈕：開＝手動選擇，關＝自動跟隨，見 TtsCenter 跟隨開關）。
  tts_follow_vosk_label: { zh: "✋ 手動選擇", en: "✋ Manual selection" },
  tts_follow_vosk_hint: { zh: "開＝手動選擇語言／聲音；關＝自動跟 Vosk 語言包走",
                           en: "On = pick language/voice manually; off = auto-follow the Vosk pack" },
  tts_follow_vosk_following: { zh: "自動跟隨中：", en: "Auto-following: " },
  tts_follow_vosk_no_match: { zh: "已開啟跟隨，但引擎無對應語言聲，暫沿用手動選擇",
                               en: "Follow is on but the engine has no matching voice — using manual selection for now" },

  // reboot_confirm/rebooting/
  // reboot_ok/reboot_failed_prefix/suffix 保留 (app-accel.js UUID 卡個獨立
  // 重開機按鈕還正在用)。

  // asr_reset_failed_unknown 保留
  // (app-accel.js/app-speech.js 還正在用做通用「未知錯誤」)。
  asr_reset_failed_unknown: { zh: "未知錯誤", en: "Unknown error" },

  // -- Alpha2 speech tab (對話界面 speech/semantic_simulate 動態字串) --
  speech_chat_simulate_error_prefix: { zh: "配對失敗：", en: "Match failed: " },
  speech_chat_simulate_no_match: { zh: "（1000 條問法裡面找不到對應，沒有回應）",
                                    en: "(No match found among the 1000 phrases — no response)" },
  speech_chat_simulate_action_prefix: { zh: "已觸發動作 ", en: "Triggered action " },

  // -- Alpha2 語音分頁（服務設定＋三合一測試的動態字串）--
  speech_test_enter_text_alert: { zh: "請輸入文字", en: "Please enter some text" },

  // -- xiaozhi (小智 AI 對話) --
  nav_xiaozhi:                { zh: "🤖 小智",              en: "🤖 XiaoZhi" },
  xiaozhi_heading:            { zh: "🤖 小智 AI 對話",       en: "🤖 XiaoZhi AI Chat" },
  xiaozhi_phase4_hint:        { zh: "開關開＝配對／連線／隨時語音對話，關＝斷開。首次要在 xiaozhi.me 輸入機械人讀出的配對碼。",
                                 en: "Switch on = pair/connect/voice chat anytime, off = disconnect. First time, enter the pairing code the robot speaks at xiaozhi.me." },
  xiaozhi_unsupported_hint:   { zh: "這台機器的 Android 版本過舊，語音對話功能將會停用（純文字對話不受影響）。",
                                 en: "This device's Android version is too old for voice chat - it will be disabled (text-only chat is unaffected)." },
  xiaozhi_activation_prompt:  { zh: "請在 <a href=\"https://xiaozhi.me/console/\" target=\"_blank\" rel=\"noopener\">xiaozhi.me</a> 輸入以下配對碼：",
                                 en: "Please enter the pairing code below at <a href=\"https://xiaozhi.me/console/\" target=\"_blank\" rel=\"noopener\">xiaozhi.me</a>:" },
  xiaozhi_activation_code_chat_prefix: { zh: "🔑 配對碼：", en: "🔑 Pairing code:" },
  xiaozhi_activation_modal_prompt: { zh: "請在 <a href=\"https://xiaozhi.me/console/\" target=\"_blank\" rel=\"noopener\">xiaozhi.me</a> 輸入以下配對碼：",
                                 en: "Please enter the pairing code below at <a href=\"https://xiaozhi.me/console/\" target=\"_blank\" rel=\"noopener\">xiaozhi.me</a>:" },
  xiaozhi_activation_modal_dismiss: { zh: "知道了", en: "Got it" },
  xiaozhi_session_toggle_label: { zh: "🤖 小智（開＝連線並隨時語音對話，關＝斷開）", en: "🤖 XiaoZhi (on = connect & voice chat anytime, off = disconnect)" },
  // -- 開機語音模式三選一（實驗 tab 卡，後端 boot_voice/get|set） --
  boot_voice_heading:        { zh: "🔌 開機語音模式", en: "🔌 Voice mode on boot" },
  boot_voice_disabled_hint:  { zh: "展開後才會顯示開機語音設定", en: "Expand to show the boot voice settings" },
  boot_voice_hint:           { zh: "請選擇其中一個：會在下次開啟 App 時自動執行。現在選擇只會儲存設定，不會立刻連線或立刻開始聆聽。",
                               en: "Pick one: runs automatically next time the app starts. Saving only — won't connect or listen right now." },
  boot_voice_opt_off:        { zh: "💤 全部手動", en: "💤 Start nothing automatically" },
  boot_voice_opt_off_desc:   { zh: "開啟 App 後不自動執行任何項目，需要時再手動開啟。", en: "Do nothing on boot; start things manually when needed." },
  boot_voice_opt_xiaozhi:    { zh: "🤖 開機自動連接小智", en: "🤖 Auto-connect XiaoZhi on boot" },
  boot_voice_opt_xiaozhi_desc: { zh: "開啟 App 約 15 秒後自動連接小智，可直接對話（需要網路連線，且已完成配對）。",
                                 en: "Auto-connects XiaoZhi ~15s after app start, ready to chat (needs internet + pairing)." },
  boot_voice_opt_vosk:       { zh: "🗣️ 開機自動啟用 Vosk", en: "🗣️ Auto-start Vosk on boot" },
  boot_voice_opt_vosk_desc:  { zh: "開啟 App 並載入模型後，自動開始離線聆聽，不需要網路（須先在語音頁面載入模型）。",
                               en: "Auto-starts offline listening once the model loads, no internet needed (load a model in the Speech tab first)." },
  boot_voice_saved:          { zh: "✅ 已儲存，將在下次開啟 App 時生效", en: "✅ Saved, takes effect on next app start" },
  boot_voice_failed_prefix:  { zh: "❌ 儲存失敗：", en: "❌ Failed to save: " },
  xiaozhi_status_disconnected:{ zh: "未連接",               en: "Disconnected" },
  xiaozhi_status_checking:    { zh: "檢查中…",              en: "Checking…" },
  xiaozhi_status_awaiting_code: { zh: "等待配對…",          en: "Awaiting pairing…" },
  xiaozhi_status_connecting:  { zh: "連接中…",              en: "Connecting…" },
  xiaozhi_status_connected:   { zh: "已連接",               en: "Connected" },
  xiaozhi_status_error:       { zh: "連接失敗",             en: "Connection failed" },
  xiaozhi_mic_held:           { zh: "🎤 麥克風：已取得（語音對話中）", en: "🎤 Mic: acquired (voice chat active)" },
  xiaozhi_mic_released:       { zh: "🎤 麥克風：已釋放",            en: "🎤 Mic: released" },
  xiaozhi_ota_custom_heading: { zh: "⚙️ 自訂小智 server",     en: "⚙️ Custom XiaoZhi server" },
  xiaozhi_ota_custom_label:   { zh: "使用自架 server（開＝自架，關＝官方 xiaozhi.me）",
                                 en: "Use self-hosted server (on = self-hosted, off = official xiaozhi.me)" },
  xiaozhi_ota_custom_hint:    { zh: "只有 OTA 位址是必填；其餘留空會自動取回來，連接期間不可以更改。",
                                 en: "Only the OTA URL is required; leave the rest blank to fetch automatically. Cannot be changed while connected." },
  device_rtc: { zh: "🕒 胸板時鐘", en: "🕒 Chest clock" },
  clock_wrong: { zh: "⚠️ 機械人時鐘唔啱（機上：{robot}）。小智等 TLS 連線可能失敗，請喺機上「日期與時間」設定校正，再撳「更新」寫入胸板時鐘。", en: "⚠️ The robot clock is wrong (robot: {robot}). TLS connections such as Xiaozhi may fail; set it in the robot's Date & time settings, then press Update to write it to the chest clock." },
  xiaozhi_ota_insecure_label: { zh: "不驗證 TLS 憑證（只限自簽證書，有被竊聽風險）", en: "Skip TLS certificate check (self-signed only; can be intercepted)" },
  xiaozhi_ota_field_ota:      { zh: "OTA 位址",             en: "OTA URL" },
  xiaozhi_ota_field_ws:       { zh: "WebSocket 位址",        en: "WebSocket URL" },
  xiaozhi_ota_field_mac:      { zh: "MAC (Device-Id)",      en: "MAC (Device-Id)" },
  xiaozhi_ota_field_token:    { zh: "Token",                en: "Token" },
  xiaozhi_ota_custom_save:    { zh: "儲存",                  en: "Save" },
  xiaozhi_ota_custom_saved:   { zh: "✅ 已儲存自訂 server 設定",     en: "✅ Custom server settings saved" },
  xiaozhi_ota_custom_error:   { zh: "❌ 儲存失敗",              en: "❌ Failed to save" },
  xiaozhi_ota_custom_url_required: { zh: "請先填寫 OTA 位址",       en: "Please enter an OTA URL first" },
  xiaozhi_mcp_tools_heading:  { zh: "🔧 內置MCP功能列表",       en: "🔧 Built-in MCP Tools" },
  xiaozhi_mcp_tools_hint:     { zh: "控制這台機器向小智暴露哪些工具。和 xiaozhi.me console 的「MCP接入點」是兩回事。",
                                 en: "Control which tools this device exposes to XiaoZhi. Not the same as xiaozhi.me console's \"MCP access point\"." },
  xiaozhi_mcp_tools_expand_label: { zh: "展開",              en: "Expand" },
  xiaozhi_mcp_tools_refresh:  { zh: "重新整理",              en: "Refresh" },
  xiaozhi_mcp_tools_loading:  { zh: "載入中…",               en: "Loading…" },
  xiaozhi_mcp_tools_empty:    { zh: "未有可用工具",          en: "No tools available" },
  xiaozhi_mcp_tools_error:    { zh: "❌ 讀取失敗",              en: "❌ Failed to load" },
  xiaozhi_mcp_call_label:     { zh: "工具呼叫",             en: "Tool call" },
  xiaozhi_console_heading:    { zh: "🌐 小智控制台",          en: "🌐 XiaoZhi Console" },
  xiaozhi_console_open_btn:   { zh: "前往 xiaozhi.me",       en: "Open xiaozhi.me" },

  // -- 音樂分頁 --
  nav_music:                   { zh: "🎵 音樂",                en: "🎵 Music" },
  music_heading:                { zh: "🎵 本地音樂",            en: "🎵 Local Music" },
  music_scan_hint:              { zh: "機身音樂資料夾: /mnt/internal_sd/music/",
                                   en: "Music folder on the robot: /mnt/internal_sd/music/" },
  music_drop_hint:               { zh: "📂 將音樂檔拖過來，或者按這裡選檔案",
                                    en: "📂 Drop music files here, or click to choose" },
  music_refresh_btn:            { zh: "🔄 重新整理清單",        en: "🔄 Refresh list" },
  music_list_empty:             { zh: "未找到音樂檔案",         en: "No music files found" },
  music_rename_title:           { zh: "改名",                   en: "Rename" },
  music_rename_placeholder:     { zh: "新檔名（唔使打副檔名）", en: "New file name (extension optional)" },
  music_rename_ext_hint:        { zh: "副檔名 {ext} 會保留",    en: "Extension {ext} is kept" },
  music_rename_save:            { zh: "✓ 儲存",                 en: "✓ Save" },
  music_rename_cancel:          { zh: "✕ 取消",                 en: "✕ Cancel" },
  music_rename_working:         { zh: "改名中…",                en: "Renaming…" },
  music_rename_done:            { zh: "已改名：{name}",         en: "Renamed: {name}" },
  music_rename_unchanged:       { zh: "檔名冇變",               en: "Name unchanged" },
  music_rename_err_notfound:    { zh: "搵唔到呢個檔案（清單可能過時，請重新整理）", en: "File not found (list may be stale — refresh)" },
  music_rename_err_invalid:     { zh: "檔名無效（唔可以空白、以「.」開頭、含控制字元或超過 200 字）", en: "Invalid name (empty, leading '.', control characters, or over 200 chars)" },
  music_rename_err_ext:         { zh: "唔可以更改副檔名",       en: "The file extension can't be changed" },
  music_rename_err_exists:      { zh: "已經有同名檔案",         en: "A file with that name already exists" },
  music_rename_err_playing:     { zh: "呢首正在播放，請先停止先改名", en: "This track is playing — stop it before renaming" },
  music_rename_err_failed:      { zh: "改名失敗",               en: "Rename failed" },
  music_delete_title:           { zh: "刪除",                   en: "Delete" },
  music_delete_confirm:         { zh: "確定刪除「{name}」？刪咗就冇得復原。", en: "Delete \"{name}\"? This can't be undone." },
  music_delete_btn:             { zh: "🗑 刪除",                en: "🗑 Delete" },
  music_delete_working:         { zh: "刪除中…",                en: "Deleting…" },
  music_delete_done:            { zh: "已刪除：{name}",         en: "Deleted: {name}" },
  music_delete_err_playing:     { zh: "呢首正在播放，請先停止先刪除", en: "This track is playing — stop it before deleting" },
  music_delete_err_failed:      { zh: "刪除失敗",               en: "Delete failed" },
  music_list_loading:           { zh: "載入中…",               en: "Loading…" },
  music_now_playing_heading:    { zh: "播放中",                en: "Now Playing" },
  music_now_playing_none:       { zh: "未選擇歌曲",            en: "No track selected" },
  music_stop_btn:               { zh: "⏹ 全部停止",            en: "⏹ Stop All" },
  music_random_btn:             { zh: "🔀 隨機連播",            en: "🔀 Shuffle" },
  music_playall_btn:            { zh: "▶ 全部",                en: "▶ All" },
  music_play_btn_title:         { zh: "播放",                  en: "Play" },
  music_pause_btn_title:        { zh: "暫停",                  en: "Pause" },
  music_filler_heading:         { zh: "💃 隨機動作",            en: "💃 Random Movement" },
  music_disco_heading:          { zh: "🎵 節奏燈",           en: "🎵 Rhythm LED" },
  vib_card_heading:             { zh: "📳 按鍵震動", en: "📳 Button vibration" },
  vib_strength_off:             { zh: "關", en: "Off" },
  vib_strength_mid:             { zh: "中", en: "Medium" },
  vib_strength_strong:          { zh: "強", en: "Strong" },
  music_eq_heading:             { zh: "🎚️ 等化器",            en: "🎚️ Equalizer" },
  music_eq_preset_normal:       { zh: "標準",                  en: "Normal" },
  music_eq_preset_classical:    { zh: "古典",                  en: "Classical" },
  music_eq_preset_dance:        { zh: "舞曲",                  en: "Dance" },
  music_eq_preset_rock:         { zh: "搖滾",                  en: "Rock" },
  music_eq_preset_jazz:         { zh: "爵士",                  en: "Jazz" },
  music_eq_preset_pop:          { zh: "流行",                  en: "Pop" },
  music_eq_preset_bass:         { zh: "重低音",                en: "Bass Booster" },
  music_eq_preset_treble:       { zh: "高音",                  en: "Treble Booster" },
  music_eq_preset_custom:       { zh: "自定",                  en: "Custom" },
  music_eq_unsupported:         { zh: "呢部機無 EQ",           en: "No EQ on this device" },
  music_eq_global:              { zh: "🌐 全局音質",           en: "🌐 Global" },
  music_eq_global_title:        { zh: "EQ 套用到整部機所有聲音（TTS、鈴聲、動作音效等），唔止音樂", en: "Apply EQ to all device audio (TTS, ringtones, action sounds), not just music" },
  music_eq_global_inactive:     { zh: "呢部機唔支援全局 EQ，已改為只影響音樂", en: "Global EQ not supported on this device; music only" },
  music_upload_uploading:       { zh: "上載中…",               en: "Uploading…" },
  music_upload_done:            { zh: "上載完成",              en: "Upload complete" },
  music_upload_failed:          { zh: "上載失敗",              en: "Upload failed" },
  // -- YouTube Music（音樂分頁）--
  yt_heading:                   { zh: "▶️ YouTube Music",      en: "▶️ YouTube Music" },
  yt_hint:                      { zh: "免登入搜尋 YouTube Music；撳歌即由機械人喇叭播放（無廣告）。",
                                  en: "Search YouTube Music without login; tap a song to play it on the robot speaker (ad-free)." },
  yt_search_placeholder:        { zh: "搜尋歌名、歌手…",         en: "Search songs, artists…" },
  yt_search_btn:                { zh: "🔍 搜尋",               en: "🔍 Search" },
  yt_searching:                 { zh: "搜尋中…",               en: "Searching…" },
  yt_results:                   { zh: "找到 {n} 首",            en: "{n} results" },
  yt_empty:                     { zh: "找不到歌曲",             en: "No songs found" },
  yt_loading:                   { zh: "載入中…",               en: "Loading…" },
  yt_playing:                   { zh: "播放中：",               en: "Playing: " },
  yt_error:                     { zh: "YouTube 播放失敗",       en: "YouTube playback failed" },
  yt_search_error:              { zh: "YouTube 搜尋失敗",       en: "YouTube search failed" },
  yt_credit:                    { zh: "音樂來源：YouTube Music（非官方；部分內容可能受地區／版權限制）",
                                  en: "Source: YouTube Music (unofficial; some content may be region/copyright restricted)" },
  yt_results_summary:           { zh: "歌曲 {songs}・專輯 {albums}・播放清單 {playlists}・歌手 {artists}",
                                  en: "{songs} songs · {albums} albums · {playlists} playlists · {artists} artists" },
  yt_section_songs:             { zh: "歌曲",                  en: "Songs" },
  yt_section_albums:            { zh: "專輯",                  en: "Albums" },
  yt_section_playlists:         { zh: "播放清單",               en: "Playlists" },
  yt_section_artists:           { zh: "歌手",                  en: "Artists" },
  yt_filter_all:                { zh: "全部",                  en: "All" },
  yt_filter_empty:              { zh: "呢個分類無結果",         en: "No results in this category" },
  yt_kind_album:                { zh: "專輯",                  en: "Album" },
  yt_kind_playlist:             { zh: "播放清單",               en: "Playlist" },
  yt_kind_artist:               { zh: "歌手",                  en: "Artist" },
  yt_back:                      { zh: "← 返回",                en: "← Back" },
  yt_browse_loading:            { zh: "載入頁面…",             en: "Loading page…" },
  yt_browse_error:              { zh: "載入頁面失敗",           en: "Could not load page" },
  yt_browse_empty:              { zh: "呢個頁面無歌",           en: "No songs on this page" },
  yt_settings:                  { zh: "⚙️ 語言／地區／音質",     en: "⚙️ Language / region / quality" },
  yt_lang_label:                { zh: "語言",                  en: "Language" },
  yt_region_label:              { zh: "地區",                  en: "Region" },
  yt_lang_value:                { zh: "{hl}（跟隨 Android）",    en: "{hl} (follows Android)" },
  yt_lang_manual:               { zh: "{hl}（手動）",           en: "{hl} (manual)" },
  yt_region_value:              { zh: "{gl}（跟隨 IP）",         en: "{gl} (follows IP)" },
  yt_region_manual:             { zh: "{gl}（手動）",           en: "{gl} (manual)" },
  yt_region_pending:            { zh: "跟隨 IP（偵測中…）",      en: "Follows IP (detecting…)" },
  yt_downloads_btn:             { zh: "💾 已下載",              en: "💾 Downloaded" },
  yt_downloads_title:           { zh: "💾 已下載",              en: "💾 Downloaded" },
  yt_downloads_empty:           { zh: "未有已下載嘅歌，撳歌曲旁邊嘅 ⬇ 下載", en: "No downloaded songs yet — tap ⬇ next to a song" },
  yt_badge_downloaded:          { zh: "已下載",                en: "Downloaded" },
  yt_quality_label:             { zh: "音質",                  en: "Quality" },
  yt_quality_auto:              { zh: "自動",                  en: "Auto" },
  yt_quality_high:              { zh: "高",                    en: "High" },
  yt_quality_medium:            { zh: "中",                    en: "Medium" },
  yt_quality_low:               { zh: "低",                    en: "Low" },
  yt_quality_best:              { zh: "最佳",                  en: "Best" },
  yt_settings_save:             { zh: "💾 儲存",               en: "💾 Save" },
  yt_settings_hint:             { zh: "語言自動跟隨機械人嘅 Android 系統語言，地區自動跟隨上網 IP。音質影響下一次播放；舊機建議「自動」或「高」（AAC），「最佳」可能用 Opus/WebM。",
                                  en: "Language follows the robot's Android system language and region follows your IP automatically. Quality applies to the next playback; on older devices prefer Auto or High (AAC); Best may use Opus/WebM." },
  yt_settings_current:          { zh: "目前：hl={hl}・gl={gl}・音質={quality}",
                                  en: "Current: hl={hl} · gl={gl} · quality={quality}" },
  yt_settings_saving:           { zh: "儲存中…",               en: "Saving…" },
  yt_settings_saved:            { zh: "設定已儲存",             en: "Settings saved" },
  yt_settings_error:            { zh: "設定失敗",               en: "Could not save settings" },
  yt_download:                  { zh: "下載到本地音樂庫",        en: "Download to local library" },
  yt_downloading:               { zh: "下載中…",               en: "Downloading…" },
  yt_download_started:          { zh: "開始下載：",             en: "Download started: " },
  yt_download_done:             { zh: "已下載到本地音樂庫",      en: "Downloaded to local library" },
  yt_download_exists:           { zh: "本地音樂庫已有呢首歌",    en: "Already in local library" },
  yt_download_failed:           { zh: "下載失敗",               en: "Download failed" },
  yt_toggle_thumbs:             { zh: "🖼 縮圖",               en: "🖼 Thumbnails" },
  yt_toggle_lyrics:             { zh: "🎤 歌詞",               en: "🎤 Lyrics" },
  yt_fav_btn:                   { zh: "❤ 我的最愛",            en: "❤ Favorites" },
  yt_fav_title:                 { zh: "❤ 我的最愛",            en: "❤ My favorites" },
  yt_fav_empty:                 { zh: "未有最愛，撳歌曲／專輯／歌手旁邊嘅 ♡ 加入", en: "No favorites yet — tap ♡ next to a song, album or artist" },
  yt_fav_add:                   { zh: "加入我的最愛",           en: "Add to favorites" },
  yt_fav_remove:                { zh: "移出我的最愛",           en: "Remove from favorites" },
  yt_fav_error:                 { zh: "更新最愛失敗",           en: "Could not update favorites" },
  yt_download_all:              { zh: "⬇ 下載全部",            en: "⬇ Download all" },
  yt_download_all_title:        { zh: "下載成張專輯／清單到本地音樂庫", en: "Download the whole album / playlist to the local library" },
  yt_download_all_done:         { zh: "已全部下載",              en: "All downloaded" },
  yt_download_all_started:      { zh: "加入下載隊列（{n} 首）：{title}", en: "Queuing {n} tracks: {title}" },
  yt_download_all_summary:      { zh: "下載隊列：新增 {queued}・已有／進行中 {skipped}・失敗 {failed}", en: "Download queue: {queued} added · {skipped} already queued/done · {failed} failed" },
  yt_download_all_empty:        { zh: "冇可以下載嘅歌曲",        en: "No downloadable tracks" },
  yt_toggle_autonext:           { zh: "⏭ 自動續播",            en: "⏭ Auto-play next" },
  yt_download_cancel:           { zh: "✕ 取消下載",             en: "✕ Cancel downloads" },
  yt_download_cancelled:        { zh: "已取消 {n} 個下載",       en: "Cancelled {n} download(s)" },
  yt_lyrics_loading:            { zh: "歌詞載入中…",            en: "Loading lyrics…" },
  yt_lyrics_none:               { zh: "搵唔到呢首歌嘅歌詞",      en: "No lyrics found for this song" },
  yt_lyrics_error:              { zh: "歌詞載入失敗",           en: "Could not load lyrics" },
  yt_lyrics_instrumental:       { zh: "純音樂（無歌詞）",        en: "Instrumental (no lyrics)" },
  // -- 電台（radio-browser.info）--
  radio_heading:                { zh: "📻 網絡電台",           en: "📻 Internet Radio" },
  radio_browser_hint:          { zh: "全球公開電台：搜尋即列出 50 個隨機結果，點擊名稱即播", en: "Worldwide public stations: search lists 50 random results, tap a name to play" },
  radio_search_placeholder:     { zh: "搜尋電台名稱、國家、標籤…", en: "Search station name, country or tag…" },
  radio_search_btn:             { zh: "🔍 搜尋",               en: "🔍 Search" },
  radio_search_empty_hint:      { zh: "請先輸入關鍵字",         en: "Enter a keyword first" },
  radio_search_loading:         { zh: "搜尋中…",               en: "Searching…" },
  radio_search_no_result:       { zh: "未找到相關電台，試試其他關鍵字", en: "No stations found — try another keyword" },
  radio_search_found_prefix:    { zh: "找到 ",                  en: "Found " },
  radio_search_found_suffix:    { zh: " 個電台，點擊即播",      en: " stations — tap to play" },
  radio_list_empty_hint:        { zh: "輸入關鍵字後按搜尋",      en: "Enter a keyword and hit Search" },
  radio_now_playing_none:       { zh: "未播放電台",             en: "No radio playing" },
  radio_playing_prefix:         { zh: "正在連接：",             en: "Connecting: " },
  radio_play_ok_prefix:         { zh: "已開始播放：",           en: "Playing: " },
  radio_stopped:                { zh: "已停止電台",             en: "Radio stopped" },
  radio_fav_heading:            { zh: "⭐ 我的收藏",            en: "⭐ My Favorites" },
  radio_fav_refresh_btn:        { zh: "🔄 重新整理",            en: "🔄 Refresh" },
  radio_fav_empty_hint:         { zh: "未收藏任何電台，在下面搜尋結果按 ☆ 即可收藏", en: "No favorites yet — tap ☆ in the search results below to save one" },
  radio_fav_count_suffix:       { zh: " 個收藏，點擊即播",      en: " saved — tap to play" },
  radio_fav_add_btn:            { zh: "收藏此電台",             en: "Save to favorites" },
  radio_fav_remove_btn:         { zh: "取消收藏",               en: "Remove from favorites" },
  xiaozhi_text_placeholder:   { zh: "打字與小智聊天…",       en: "Type a message to XiaoZhi…" },
  xiaozhi_send_text:          { zh: "送出",                 en: "Send" },
  xiaozhi_clear_btn:          { zh: "清空",                 en: "Clear" },
  xiaozhi_send_text_error:    { zh: "送出失敗",             en: "Failed to send" },
  xiaozhi_stop_all_btn:       { zh: "⏹ 全部停止",           en: "⏹ Stop All" },
  xiaozhi_tts_engine_label:      { zh: "語音輸出：",         en: "Voice output:" },
  xiaozhi_filler_heading:        { zh: "💃 隨機動作",         en: "💃 Random move" },
  xiaozhi_tts_engine_xiaozhi_btn: { zh: "小智",              en: "XiaoZhi" },

  // -- 進階分頁 --
  nav_advanced:              { zh: "🧪 實驗",              en: "🧪 Experimental" },
  advanced_uuid_heading:     { zh: "🤖 機械人 ID 變更器",   en: "🤖 Robot ID Changer" },
  uuid_card_disabled_hint:   { zh: "展開先會顯示機械人 ID 變更功能", en: "Expand to show the robot ID changer" },
  uuid_preview_hint_short:   { zh: "預覽新 QR（未寫入 EEPROM）",
                                en: "Previewing new QR (not yet written to EEPROM)" },
  uuid_preview_invalid:      { zh: "❌ 格式不正確（1-31 字元，英數/-/_）", en: "❌ Invalid format (1-31 chars, alnum/-/_)" },
  servo_id_heading:         { zh: "🔢 更改舵機 ID", en: "🔢 Change Servo ID" },
  servo_id_disabled_hint:  { zh: "展開後才會顯示更改舵機 ID 功能", en: "Expand to show the servo ID changer" },
  servo_id_hint:            { zh: "透過胸板命令 10 [舊 ID][新 ID]，經舵機碼 205 寫入舵機 EEPROM，掉電保持。同一總線不可有兩顆相同 ID；完成後請至舵機頁面試動新 ID 驗證。",
                               en: "Chest cmd 10 [old ID][new ID], written to servo EEPROM via servo code 205, persists across power cycles. No two servos on the same bus may share an ID; verify by moving the new ID in the Servo tab afterwards." },
  servo_id_bus_hint:      { zh: "⚠️ 胸板左右兩個舵機接口不可混插：1,2,3,7,8,9,10,11,17,19,20,21 僅可連接右側接口；4,5,6,12,13,14,15,16,18,22 僅可連接左側接口——接錯一側將無法識別。若新 ID 與舊 ID 分屬不同側，更改後須先拔線改插，否則將立即失去連接！只能在斷電情況下接駁舵機，通電後不可插拔，否則會燒板！",
                               en: "⚠️ The chest left/right servo ports are not interchangeable: IDs 1,2,3,7,8,9,10,11,17,19,20,21 must use the right port; IDs 4,5,6,12,13,14,15,16,18,22 must use the left port — the wrong side is not recognised. If the new ID is on the other side, move the plug after the change or contact is lost immediately! Only connect or disconnect servos while powered off — never plug or unplug while powered on, or the board will burn!" },
  servo_id_bus_right:      { zh: "右側接口", en: "right port" },
  servo_id_bus_left:       { zh: "左側接口", en: "left port" },
  servo_id_bus_info:       { zh: "舊 ID 屬於{sideOld}，新 ID 屬於{sideNew}", en: "Old ID: {sideOld}, new ID: {sideNew}" },
  servo_id_bus_cross:      { zh: "⚠️ 跨側更改！完成後請將連接線改插至{sideNew}，否則將失去連接", en: "⚠️ Cross-side! Move the plug to the {sideNew} afterwards or contact is lost" },

  servo_id_old_label:       { zh: "舊 ID：", en: "Old ID:" },
  servo_id_new_label:       { zh: "新 ID：", en: "New ID:" },
  servo_id_change_btn:      { zh: "✏️ 更改 ID", en: "✏️ Change ID" },
  servo_id_confirm:         { zh: "確定將舵機 #{id} 改為 #{newId}？將寫入舵機 EEPROM（掉電保持），同一總線不可有兩顆相同 ID！", en: "Change servo #{id} to #{newId}? Written to servo EEPROM (persists); no two servos on one bus may share an ID!" },
  servo_id_same_error:      { zh: "❌ 新舊 ID 不可相同", en: "❌ Old and new IDs must differ" },
  servo_id_range_error:     { zh: "❌ ID 必須為 1–22", en: "❌ IDs must be 1–22" },
  servo_id_sending:         { zh: "正在傳送 #{id}→#{newId}…", en: "Sending #{id}→#{newId}…" },
  servo_id_done:            { zh: "✅ 已將 #{id} 改為 #{newId}，請至舵機頁面試動新 ID 驗證", en: "✅ Changed #{id} to #{newId} — verify by moving the new ID in the Servo tab" },
  servo_id_fail_prefix:     { zh: "❌ 更改失敗：", en: "❌ Change failed: " },
  servo_fw_heading:         { zh: "🔌 舵機固件", en: "🔌 Servo Firmware" },
  servo_fw_disabled_hint:  { zh: "展開後才會顯示舵機固件功能", en: "Expand to show servo firmware" },
  servo_fw_hint:            { zh: "透過胸板命令 14 逐顆讀取韌體版本，只讀取、不寫入。版本格式尚未完全驗證，僅供參考。全部約需十幾秒。",
                               en: "Reads each servo firmware version via chest command 14, read-only. The version format is not fully verified \u2014 for reference only. Reading all takes ~10+ seconds." },
  servo_fw_read_all_btn:    { zh: "📖 一鍵讀取全部 1–22", en: "📖 Read all 1–22" },
  servo_fw_reading:         { zh: "讀取中…（約需十幾秒，請勿觸碰機械人）", en: "Reading… (~10+s, please do not touch the robot)" },
  servo_fw_done:            { zh: "✅ 已更新", en: "✅ Updated" },
  servo_fw_unreadable:      { zh: "無法讀取", en: "Unreadable" },
  servo_fw_fail_prefix:     { zh: "❌ 讀取失敗：", en: "❌ Read failed: " },
  servo_fw_legend_8kg:      { zh: "🔵 8kg（2,3,5,6,17,18,19,20）", en: "🔵 8kg (2,3,5,6,17,18,19,20)" },
  servo_fw_legend_20kg:     { zh: "🟠 20kg（1,4,7,8,9,10,11,12,13,14,15,16）", en: "🟠 20kg (1,4,7,8,9,10,11,12,13,14,15,16)" },
  servo_fw_legend_unknown:  { zh: "⚪ 21–22 擴展（未知）", en: "⚪ 21–22 extra (unknown)" },
  servo_up_heading:         { zh: "🔥 舵機固件升級", en: "🔥 Servo Firmware Upgrade" },
  servo_up_hint:            { zh: "高危操作，可能變磚。流程：上載恰好 7168 bytes 無 bootloader 固件 → 雙重確認 → 經胸板命令 16/17 逐頁燒錄（112 頁）→ 等上行 134 結果。燒錄期間請勿斷電、請勿觸碰機械人。",
                               en: "Dangerous — may brick the servo. Flow: upload an exactly-7168-byte bootloader-free image → confirm twice → flash 112 pages via chest cmds 16/17 → wait for uplink 134. Do not power off or touch the robot while flashing." },
  servo_up_id_label:        { zh: "舵機 ID：", en: "Servo ID:" },
  servo_up_upload_btn:      { zh: "上載", en: "Upload" },
  servo_up_start_btn:       { zh: "開始升級", en: "Start Upgrade" },
  servo_up_abort_btn:       { zh: "中止", en: "Abort" },
  servo_up_no_file:         { zh: "請先選擇一個 .bin 固件檔", en: "Select a .bin firmware file first" },
  servo_up_bad_size:        { zh: "❌ 固件必須恰好 7168 bytes（現為 {n}），未上載", en: "❌ Firmware must be exactly 7168 bytes (got {n}), not uploaded" },
  servo_up_uploading:       { zh: "上載中…", en: "Uploading…" },
  servo_up_file_ok:         { zh: "機上固件 ✅ {n} bytes，可按「開始升級」", en: "Firmware on robot ✅ {n} bytes — press Start Upgrade" },
  servo_up_file_missing:    { zh: "機上未有固件檔，請先上載 7168 bytes .bin", en: "No firmware file on robot yet — upload a 7168-byte .bin first" },
  servo_up_file_bad:       { zh: "❌ 機上固件大小不符（{n} bytes，必須 7168），請重新上載", en: "❌ Firmware on robot has wrong size ({n} bytes, need 7168) — re-upload" },
  servo_up_confirm1:        { zh: "確定燒錄舵機 #{id}？中途斷電／中止可能變磚！全程約 1 分鐘，唔好掂機械人。", en: "Flash servo #{id}? Power loss/abort mid-flash may brick it! Takes ~1 minute, do not touch the robot." },
  servo_up_confirm2:        { zh: "最後確認：目標為舵機 #{id}，固件與型號（8kg/20kg）必須匹配，錯配即磚。真的要燒錄嗎？", en: "Final check: target is servo #{id}, and the image must match its model (8kg/20kg) — mismatch bricks it. Really flash?" },
  servo_up_started:        { zh: "已開始燒錄 #{id}，請勿斷電…", en: "Flashing #{id} started, do not power off…" },
  servo_up_done_ok:         { zh: "✅ 燒錄完成（舵機 #{id}），請去固件版本卡重新讀取驗證", en: "✅ Flash done (servo #{id}) — re-read versions in the firmware card to verify" },
  servo_up_fail_prefix:     { zh: "❌ 失敗：", en: "❌ Failed: " },

  // -- 胸板韌體 --
  chest_title:           { zh: "胸板固件",         en: "Chest Firmware" },
  chest_hint_disabled:   { zh: "展開後顯示胸板固件版本與升級", en: "Expand to show chest firmware version and upgrade" },
  chest_current_version: { zh: "當前版本：",       en: "Current version:" },
  chest_hint_upload:     { zh: "選擇 ≤112KB 的 app 小鏡像（256KB 完整鏡像包含 bootloader，不適用），選擇後將自動上傳至 /sdcard/AlphaII_CHEST_kernel.bin，再按「開始升級」：", en: "Select an app-only small image (≤112KB; a 256KB full image contains the bootloader and is not supported). It will be uploaded automatically to /sdcard/AlphaII_CHEST_kernel.bin, then press Start Upgrade:" },
  chest_btn_upgrade:     { zh: "開始升級",         en: "Start Upgrade" },
  chest_upload_bad_size: { zh: "❌ 文件大小不符合要求（需要 1..114688 字節 的 app 小鏡像；256KB 完整鏡像不適用，當前為 {n} 字節），尚未上傳", en: "❌ Invalid file size (an app-only small image of 1..114688 bytes is required; 256KB full image is not supported; got {n} bytes), not uploaded" },
  chest_file_missing:    { zh: "設備上尚無固件文件，請先上傳 .bin（app 小鏡像）", en: "No firmware file on the robot yet — please upload a .bin first (app-only small image)" },
  chest_file_bad:        { zh: "❌ 設備上的固件不正確（{n} 字節，要求 1..114688 ；256KB 完整鏡像不適用），請重新上傳", en: "❌ Firmware on the robot is invalid ({n} bytes; 1..114688 bytes is required; 256KB full image is not supported) — please re-upload" },
  chest_file_ok:         { zh: "設備上的固件 ✅ {n} 字節（{p} 頁），可以按「開始升級」", en: "Firmware on the robot ✅ {n} bytes ({p} pages) — press Start Upgrade" },
  chest_need_fresh_upload: { zh: "請先選擇 .bin 文件並等待上傳完成，方可開始升級（系統不會自動沿用設備上的舊文件）", en: "Select a .bin file and wait for the upload to finish before starting the upgrade (a stale file on the robot is never reused automatically)" },
  chest_file_stale:      { zh: "設備上存在舊固件（{n} 字節，共 {p} 頁），如需升級，請重新選擇 .bin 文件並上傳（系統不會自動沿用舊文件）", en: "A stale firmware file exists on the robot ({n} bytes, {p} pages). To upgrade, please re-select a .bin file and upload it (the stale file is never reused automatically)" },
  chest_file_mismatch:   { zh: "❌ 設備上的固件（{n} 字節）與本次上傳的文件（{m} 字節）不一致，可能已被其他頁面覆蓋，請重新上傳", en: "❌ Firmware on the robot ({n} bytes) does not match this session's upload ({m} bytes) — it may have been overwritten by another tab, please re-upload" },
  chest_upgrade_confirm: { zh: "確定要燒錄胸板固件嗎？燒錄期間如遇斷電或重新啟動，設備將無法使用！電量須維持在 50% 或以上，全程約需 1–2 分鐘（小鏡像所需時間較短），期間請勿觸碰機器人。燒錄完成後，請關機後再重新開機，系統將開始寫入固件：電源鍵指示燈將依序顯示藍色 → 紅色 → 綠色；當綠燈持續亮起，即表示固件更新完成，此時方可再次關機並重新開機，系統將正常啟動。注意：僅重新啟動 Android 系統並不會寫入固件。", en: "Flash the chest firmware? Power loss or reboot during flashing will brick the device! Battery must be at least 50%. It takes about 1–2 minutes (a small image is faster). Do not touch the robot during the process. After flashing completes, power off and then power on again to start writing the firmware: the power button LED will change in the sequence blue → red → green. When the green light stays on, the firmware update is complete. You may then power off and power on again, and the system will boot normally. Note: rebooting Android alone does not write the firmware." },
  chest_upgrade_done_power: { zh: "✅ 燒錄完成！請先長按電源鍵關機斷電，然後重新開機，系統將開始寫入固件。電源鍵指示燈將依序顯示藍色 → 紅色 → 綠色；當綠燈持續亮起，即表示固件更新完成，此時方可再次關機並重新開機，系統將正常啟動。注意：僅重新啟動 Android 系統無效。", en: "✅ Flashing completed! Long-press the power button to power off first, then power on again to start writing the firmware. The power button LED will change in the sequence blue → red → green. When the green light stays on, the firmware update is complete. You may then power off and power on again, and the system will boot normally. Note: rebooting Android alone does not apply the update." },

  // -- 電池韌體（胸板 cmds 0x45/0x46/0x47，官方 BatteryModuleUpgradeTaskTask 協議） --
  battery_title:           { zh: "🔋 電池固件", en: "🔋 Battery Firmware" },
  battery_hint_disabled:   { zh: "展開後顯示電池固件版本與升級", en: "Expand to show battery firmware version and upgrade" },
  battery_current_version: { zh: "當前版本：", en: "Current version:" },
  battery_hint_upload:     { zh: "選擇恰好 45056 bytes（44KB，0xB000）的電池固件 .bin（例如 battery-V2.3.bin），選擇後將自動上傳至 /sdcard/AlphaII_BATTERY_fw.bin，再按「開始升級」：", en: "Select a battery firmware .bin of exactly 45056 bytes (44KB, 0xB000; e.g. battery-V2.3.bin). It will be uploaded automatically to /sdcard/AlphaII_BATTERY_fw.bin, then press Start Upgrade:" },
  battery_btn_upgrade:     { zh: "開始升級", en: "Start Upgrade" },
  battery_upload_bad_size: { zh: "❌ 文件大小不符合要求（電池固件須恰好 45056 bytes / 0xB000，當前為 {n} 字節），尚未上傳", en: "❌ Invalid file size (battery firmware must be exactly 45056 bytes / 0xB000; got {n} bytes), not uploaded" },
  battery_file_missing:    { zh: "設備上尚無電池固件文件，請先上傳 .bin", en: "No battery firmware file on the robot yet — please upload a .bin first" },
  battery_file_bad:        { zh: "❌ 設備上的電池固件不正確（{n} 字節，要求恰好 {w} 字節），請重新上傳", en: "❌ Battery firmware on the robot is invalid ({n} bytes; exactly {w} bytes is required) — please re-upload" },
  battery_file_ok:         { zh: "設備上的電池固件 ✅ {n} 字節（{p} 頁），可以按「開始升級」", en: "Battery firmware on the robot ✅ {n} bytes ({p} pages) — press Start Upgrade" },
  battery_need_fresh_upload: { zh: "請先選擇 .bin 文件並等待上傳完成，方可開始升級（系統不會自動沿用設備上的舊文件）", en: "Select a .bin file and wait for the upload to finish before starting the upgrade (a stale file on the robot is never reused automatically)" },
  battery_file_stale:      { zh: "設備上存在舊電池固件（{n} 字節，共 {p} 頁），如需升級，請重新選擇 .bin 文件並上傳（系統不會自動沿用舊文件）", en: "A stale battery firmware file exists on the robot ({n} bytes, {p} pages). To upgrade, please re-select a .bin file and upload it (the stale file is never reused automatically)" },
  battery_file_mismatch:   { zh: "❌ 設備上的電池固件（{n} 字節）與本次上傳的文件（{m} 字節）不一致，可能已被其他頁面覆蓋，請重新上傳", en: "❌ Battery firmware on the robot ({n} bytes) does not match this session's upload ({m} bytes) — it may have been overwritten by another tab, please re-upload" },
  battery_upgrade_confirm: { zh: "確定要燒錄電池固件嗎？燒錄期間如遇斷電或重新啟動，電池模組可能損壞／無法使用！電量須維持在 50% 或以上，全程約需 1–2 分鐘（共 352 頁），期間請勿斷電、請勿觸碰機器人。燒錄完成後如版本未更新，請重新啟動機械人。", en: "Flash the battery firmware? Power loss or reboot during flashing may damage the battery module! Battery must be at least 50%. It takes about 1–2 minutes (352 pages). Do not cut power or touch the robot during the process. If the version does not update afterwards, restart the robot." },
  battery_upgrade_done_ok: { zh: "✅ 電池固件燒錄完成！可重新展開本卡查看版本；如版本未更新，請重新啟動機械人。", en: "✅ Battery firmware flashing completed! Reopen this card to check the version; if it has not updated, restart the robot." },

  // -- 實驗 tab 面板 token 認證（見 PanelAuth.java，後端 system/auth/*） --
  // 按鈕語意：未啟用＝「啟用」，已啟用＝「解鎖」，關閉認證＝「停用」。
  panel_auth_heading:    { zh: "🔐 面板認證",      en: "🔐 Panel Token" },
  panel_auth_card_disabled_hint: { zh: "展開後才會顯示設定，唔代表啟用／停用", en: "Expand to show settings only — it does not enable auth" },
  panel_auth_hint:       { zh: "預設已啟用：首次啟動時機械人會自動產生 token 並顯示在機身畫面。啟用後，整個面板（全部 API＋上載，含其他分頁）都要帶 token。未啟用時輸入新 token 按「啟用」；已啟用時輸入目前 token 按「解鎖」；按「停用」即關閉認證（未解鎖就先輸入目前 token）。要換 token：先停用，再用新 token 啟用。Token 記在瀏覽器，同一個面板地址跨 tab 共用。",
                           en: "Enabled by default: on first launch the robot generates a token and shows it on its own screen. When enabled, the whole panel (all APIs + uploads, incl. other tabs) needs the token. While disabled, type a new token and press Enable. While enabled, type the current token and press Unlock. Press Disable to turn auth off (if still locked, type the current token first). To change the token, disable first, then enable with the new one. Stored in this browser, shared across tabs of the same panel URL." },
  panel_auth_token_placeholder: { zh: "新 token（8–64 字元英數/-/_）", en: "New token (8–64 chars A-Za-z0-9/-/_)" },
  panel_auth_token_current_placeholder: { zh: "目前 token（見機身畫面）", en: "Current token (shown on the robot screen)" },
  panel_auth_enable_btn: { zh: "啟用",             en: "Enable" },
  panel_auth_unlock_btn: { zh: "解鎖",             en: "Unlock" },
  panel_auth_clear_btn:  { zh: "停用",             en: "Disable" },
  panel_auth_disabled:   { zh: "已停用（同網段任何人可直接操作）", en: "Disabled (anyone on the LAN can operate directly)" },
  panel_auth_enabled_locked: { zh: "已啟用，未解鎖（面板操作會回 401）", en: "Enabled, locked (panel ops return 401)" },
  panel_auth_enabled_unlocked: { zh: "已啟用，已解鎖（成個面板會自動帶 token）", en: "Enabled, unlocked (whole panel auto-attaches the token)" },
  panel_auth_need_token: { zh: "請先輸入 Token",   en: "Enter a token first" },
  panel_auth_enable_ok:  { zh: "✅ 已啟用（已記住此 token，成個面板可直接用）", en: "✅ Enabled (token remembered, whole panel now works)" },
  panel_auth_unlock_ok:  { zh: "✅ 已解鎖（已記住此 token，成個面板可直接用）", en: "✅ Unlocked (token remembered, whole panel now works)" },
  panel_auth_disable_ok: { zh: "✅ 已停用（認證已關閉，同網段任何人可直接操作）", en: "✅ Disabled (auth off, anyone on the LAN can operate directly)" },
  panel_auth_failed_prefix: { zh: "❌ 失敗：",     en: "❌ Failed: " },
  panel_lock_fail:       { zh: "❌ Token 不正確，請再試", en: "❌ Wrong token, try again" },
  panel_pw_show:         { zh: "顯示輸入",         en: "Show input" },
  panel_pw_hide:         { zh: "隱藏輸入",         en: "Hide input" },

  // -- 群控鏡像（實驗 tab 新卡，見 app-group.js；開總開關先展開，Mirror 按鈕在內） --
  group_heading:         { zh: "👯 群控鏡像",      en: "👯 Group Mirror" },
  group_card_disabled_hint: { zh: "展開後才會顯示群控鏡像設定", en: "Expand to show group mirror settings" },
  group_mirror_label:    { zh: "開＝自動搜尋＋跟隨，關＝停止", en: "On = auto-find + follow, Off = stop" },
  group_hint:            { zh: "開啟後會自動搜尋同一網段內的機械人，完成後在本機執行的操作，其他機械人將同步執行（動作／舵機／LED／語音／音樂等）；查詢、韌體升級、下載、ID 寫入、拍照及錄影不會跟隨。關閉即停止。",
                             en: "When enabled, robots on the same subnet are discovered automatically; operations performed on this robot are then mirrored to the followers (actions / servos / LEDs / speech / music, etc.). Queries, firmware upgrades, downloads, ID writes, photo and video capture are never mirrored. Turning it off stops mirroring." },
  group_subnet_label:    { zh: "子網：",           en: "Subnet:" },
  group_subnet_placeholder: { zh: "例如 192.168.1.", en: "e.g. 192.168.1." },
  group_manual_placeholder: { zh: "手動新增（如設有口令）：192.168.1.105 token",
                              en: "Add manually (token if set): 192.168.1.105 token" },
  group_manual_add_btn:  { zh: "加入",             en: "Add" },
  group_status_on:       { zh: "開（跟隨 {n} 部）", en: "On ({n} followers)" },
  group_status_off:      { zh: "關",               en: "Off" },
  group_scan_invalid:    { zh: "請輸入子網，例如 192.168.1.", en: "Please enter a subnet, e.g. 192.168.1." },
  group_scanning:        { zh: "正在掃描 {subnet}0/24…（{done}/254，已找到 {found} 部）",
                             en: "Scanning {subnet}0/24… ({done}/254, {found} found)" },
  group_scan_found:      { zh: "已找到 {n} 部機械人", en: "Found {n} robot(s)" },
  group_scan_failed:     { zh: "搜尋失敗：{err}",  en: "Scan failed: {err}" },
  group_empty_list:      { zh: "跟隨名單為空——開啟鏡像後將自動搜尋",
                             en: "Follower list is empty — turning the mirror on will auto-scan" },
  group_checking:        { zh: "正在檢測…",        en: "Checking…" },

  // -- 事件日誌 --
  event_log_heading:     { zh: "WebSocket", en: "WebSocket" },
  clear_log_btn:         { zh: "清空 Log",         en: "Clear Log" },
  copy_log_btn:          { zh: "複製 Log",         en: "Copy Log" },
  log_copied:            { zh: "已複製 ✓",         en: "Copied ✓" },
  auto_scroll_label:     { zh: "自動捲動",         en: "Auto-scroll" },
  chest_rcv_toggle_label:{ zh: "胸板原始回報", en: "Chest raw frames" },
  log_unknown_cmd:       { zh: "未知 cmd",        en: "Unknown cmd" },
  log_unknown_frame:     { zh: "未知 frame",      en: "Unknown frame" },

  // -- 原生 <input type=file> 的「選擇檔案／未選擇檔案」字樣跟瀏覽器語言，不跟面板語言，
  //    所以隱藏原生 input，改用下面兩條 key 畫自己的按鈕＋檔名（見 enhanceFilePickers）。
  file_choose_btn:       { zh: "📁 選擇檔案",       en: "📁 Choose file" },
  file_none_chosen:      { zh: "未選擇檔案",         en: "No file chosen" },
  file_n_chosen:         { zh: "已選擇 {n} 個檔案",  en: "{n} files selected" },

  // -- 網絡電台／其餘補漏 --
  radio_via_browser_suffix: { zh: "（經瀏覽器直連）", en: " (direct from browser)" },
  radio_quick_hk:        { zh: "香港",             en: "Hong Kong" },
  sonar_threshold_label: { zh: "門檻 {n} cm",      en: "Threshold {n} cm" },
  actions_empty_hint:    { zh: "(沒有動作 / 服務未初始化)", en: "(No actions / service not initialised)" },
  cam_current_label:     { zh: "當前",             en: "Current" },
  walk_follow_confirm:   { zh: "{label}：機械人會行去跟住目標（轉向、橫移、前進、後退）。平地、清空、有人睇住先好開。確定？",
                           en: "{label}: the robot will walk to follow the target (turn, side-step, forward, back). Only enable on flat, clear ground with someone watching. Continue?" },
  ws_connected:          { zh: "已連接 (WebSocket live)", en: "Connected (WebSocket live)" },
  ws_disconnected_retry: { zh: "已斷線，3秒後重連…", en: "Disconnected, reconnecting in 3 s…" },
  battery_charging:      { zh: "⚡充電中",          en: "⚡ Charging" },
  status_read_failed:    { zh: "讀取失敗",          en: "Read failed" },
  bt_unnamed:            { zh: "(未命名)",          en: "(unnamed)" },
  bt_on:                 { zh: "已開啟",            en: "On" },
  bt_off:                { zh: "已關閉",            en: "Off" },
  bt_unsupported:        { zh: "不支援",            en: "Not supported" },
  speech_error_label:    { zh: "語音",              en: "Speech" },
  led_wifi_slot_title:   { zh: "#5 wifi 位（熄未必熄到）", en: "#5 WiFi slot (may not turn fully off)" },
  about_version_heading: { zh: "ℹ️ Open Alpha2 版本", en: "ℹ️ Open Alpha2 Version" },

  // -- 按鈕／控件 tooltip（data-i18n-title） --
  tip_vol_plus:          { zh: "音量+",            en: "Volume +" },
  tip_vol_minus:         { zh: "音量-",            en: "Volume -" },
  tip_mouth:             { zh: "咀",               en: "Mouth" },
  tip_joystick_auto_return: { zh: "自動回中",       en: "Auto-centre" },
  tip_robot_video:       { zh: "機端錄影 mp4",      en: "On-robot recording (mp4)" },
  tip_llm_thinking:      { zh: "只對 chat template 支援 enable_thinking 嘅模型有效；模型唔支援就停用",
                           en: "Only effective when the model's chat template supports enable_thinking; disabled otherwise" },
  tip_speech_random_move: { zh: "開啟的話，離線對話閒聊答完機械人會做一個隨機動作（明講要做的動作不受影響）",
                            en: "When on, the robot performs a random action after offline chit-chat replies (explicitly requested actions are unaffected)" },
  tip_xiaozhi_random_action: { zh: "開啟的話，小智每次開口講嘢機械人會做一個隨機動作",
                               en: "When on, the robot performs a random action each time Xiaozhi speaks" },
  tip_music_filler:      { zh: "開啟的話，播歌/播電台期間機械人會不定時自己動，停止才停",
                           en: "When on, the robot moves on its own from time to time while music/radio plays, until stopped" },
  tip_music_disco:       { zh: "開啟的話，播歌期間頭做水位錶、眼跟人聲轉色、嘴跟大細聲呼吸",
                           en: "When on, while music plays the head shows a level meter, the eyes change colour with vocals and the mouth breathes with volume" },
  tip_music_prev:        { zh: "上一首",            en: "Previous" },
  tip_music_next:        { zh: "下一首",            en: "Next" },
  tip_music_random:      { zh: "隨機連播（播完自動再隨機）", en: "Shuffle play (reshuffles automatically when finished)" },

  // -- Xiaozhi 覆寫欄 placeholder --
  xz_ph_ws_url:          { zh: "ws://your-server:8000/xiaozhi/v1/（留空自動）", en: "ws://your-server:8000/xiaozhi/v1/ (leave empty for auto)" },
  xz_ph_device_id:       { zh: "aa:bb:cc:dd:ee:ff（留空自動）", en: "aa:bb:cc:dd:ee:ff (leave empty for auto)" },
  xz_ph_token:           { zh: "Access Token（留空自動）", en: "Access Token (leave empty for auto)" },

  // -- P1 UI：進階分組標題 --
  adv_group_general:      { zh: "一般設定",             en: "General" },
  adv_group_servo:        { zh: "舵機維護",             en: "Servo maintenance" },
  adv_group_experimental: { zh: "實驗與高危操作",       en: "Experimental & high-risk" },

  // -- P0 UI：無障礙 label／badge／開關標籤 --
  lang_toggle_title:     { zh: "中文 / English",     en: "中文 / English" },
  theme_toggle_title:    { zh: "黑/白主題",          en: "Dark/Light theme" },
  fullscreen_enter:      { zh: "全螢幕",             en: "Fullscreen" },
  fullscreen_exit:       { zh: "退出全螢幕",         en: "Exit fullscreen" },
  sonar_switch_label:    { zh: "聲納開關",           en: "Sonar switch" },
  accel_switch_label:    { zh: "加速度計開關",       en: "Accelerometer switch" },
  badge_high_risk:       { zh: "高危",               en: "High risk" },
  cam_live_start_title:  { zh: "開始相機直播",       en: "Start camera live view" },
  cam_live_stop_title:   { zh: "停止相機直播",       en: "Stop camera live view" },
  cam_photo_btn_title:   { zh: "拍照存檔",           en: "Capture photo" },
  cam_record_btn_title:  { zh: "開始／停止瀏覽器錄影", en: "Start/stop browser recording" },
  mic_listen_btn_title:  { zh: "監聽麥克風",         en: "Listen to microphone" },
  pol_refresh_title:     { zh: "重新整理",           en: "Refresh" },
  music_play_pause_label:{ zh: "播放／暫停",         en: "Play/Pause" },
};

/** 查詢目前 uiLang 的翻譯字串，若缺少鍵或語言則退回 zh。用於不屬於靜態
 * [data-i18n] 元素的動態（由 JS 設定的）文字——例如事件處理器透過
 * el.textContent = "..." 寫入的狀態訊息。靜態元素的對應做法見下方
 * applyUiLanguage()。 */
function t(key, params) {
  const entry = I18N[key];
  // 缺 key 即 warn。
  if (!entry) {
    if (typeof console !== "undefined" && console.warn) console.warn("i18n missing: " + key);
    return key;
  }
  let s = entry[uiLang] || entry.zh;
  // {name} 參數替換（舊調用 t(key) 不受影響）。
  if (params) {
    for (const k in params) {
      s = s.split("{" + k + "}").join(String(params[k]));
    }
  }
  return s;
}

/** 寫入動態狀態訊息（.status）並加上語意色 kind：info／ok／warn／err。
 *  靜態說明用 .hint，唔好再混入狀態。text 傳 undefined 即只改色。 */
function setStatusMessage(el, text, kind) {
  if (typeof el === "string") el = document.getElementById(el);
  if (!el) return;
  el.classList.add("status");
  el.classList.remove("status-info", "status-ok", "status-warn", "status-err");
  if (kind) el.classList.add("status-" + kind);
  if (text !== undefined && text !== null) el.textContent = text;
}

// ---------------- 全螢幕（整頁控制面板） ----------------
// 用原生 Fullscreen API（HTML root）；唔支援（舊 WebView／iOS Safari）就跌落
// CSS fallback（body.page-fs-fallback 固定蓋滿整個 viewport），與 Blockly 頁一致。
function pageFullscreenNativeEl() {
  try { return document.fullscreenElement || document.webkitFullscreenElement || null; } catch (e) { return null; }
}
function pageIsFullscreen() {
  if (pageFullscreenNativeEl()) return true;
  try { return !!(document.body && document.body.classList.contains("page-fs-fallback")); } catch (e) { return false; }
}
function refreshPageFullscreenLabel() {
  const btn = document.getElementById("pageFsBtn");
  if (!btn) return;
  const on = pageIsFullscreen();
  const key = on ? "fullscreen_exit" : "fullscreen_enter";
  let label = "";
  try { label = t(key); } catch (e) { label = ""; }
  if (!label) label = on ? "退出全螢幕" : "全螢幕";
  btn.title = label;
  btn.setAttribute("aria-label", label);
  if (btn.classList) {
    if (on) btn.classList.add("is-fs"); else btn.classList.remove("is-fs");
  }
  btn.setAttribute("aria-pressed", on ? "true" : "false");
}
function pageRedrawFullscreenCharts() {
  try { if (typeof drawSonarChart === "function") drawSonarChart(); } catch (e) {}
  try { if (typeof drawAccelChart === "function") drawAccelChart(); } catch (e) {}
}
function pageSetFullscreenFallback(on) {
  try {
    if (document.body) {
      if (on) document.body.classList.add("page-fs-fallback");
      else document.body.classList.remove("page-fs-fallback");
    }
  } catch (e) {}
  refreshPageFullscreenLabel();
  pageRedrawFullscreenCharts();
}
function pageFullscreenChanged() {
  refreshPageFullscreenLabel();
  pageRedrawFullscreenCharts();
}
function togglePageFullscreen() {
  if (pageIsFullscreen()) {
    if (pageFullscreenNativeEl()) {
      const exit = document.exitFullscreen || document.webkitExitFullscreen;
      if (exit) {
        try {
          const p = exit.call(document);
          if (p && p.catch) p.catch(function () {});
        } catch (e) {}
      }
    } else {
      pageSetFullscreenFallback(false);
    }
    return;
  }
  const root = document.documentElement;
  const req = root.requestFullscreen || root.webkitRequestFullscreen;
  if (!req) {
    pageSetFullscreenFallback(true);
    return;
  }
  try {
    const p = req.call(root);
    if (p && p.then) {
      p.then(function () { pageFullscreenChanged(); }, function () {
        pageSetFullscreenFallback(true);
      });
    }
  } catch (e) {
    pageSetFullscreenFallback(true);
  }
}
window.togglePageFullscreen = togglePageFullscreen;
window.refreshPageFullscreenLabel = refreshPageFullscreenLabel;
function initPageFullscreenUi() {
  const btn = document.getElementById("pageFsBtn");
  if (!btn) return;
  const onError = function () {
    // 原生全螢幕要求失敗（權限／唔支援）就轉用 CSS fallback。
    if (!pageFullscreenNativeEl()) pageSetFullscreenFallback(true);
  };
  try { document.addEventListener("fullscreenchange", pageFullscreenChanged); } catch (e) {}
  try { document.addEventListener("webkitfullscreenchange", pageFullscreenChanged); } catch (e) {}
  try { document.addEventListener("fullscreenerror", onError); } catch (e) {}
  try { document.addEventListener("webkitfullscreenerror", onError); } catch (e) {}
  refreshPageFullscreenLabel();
}
document.addEventListener("DOMContentLoaded", function () { initPageFullscreenUi(); });

/** 將 uiLang 套用到目前 DOM 中每個標有 [data-i18n] 的元素。標有
 * data-i18n-attr="placeholder"（等）的元素，其翻譯會寫入該屬性而非
 * textContent——這是 <input placeholder="..."> 所需要的，因為文字不是子文
 * 字節點。data-i18n-attr="html" 是特例：改寫入 innerHTML 而非屬性，用於
 * 少數包含行內 <b>/<code> 標記且翻譯後必須保留的長提示區塊（此情況下
 * I18N 條目的 zh/en 值含有字面的 HTML，而非純文字）。 */
function applyUiLanguage() {
  document.documentElement.lang = uiLang === "en" ? "en" : "zh-Hant"; // 輔助技術／瀏覽器翻譯靠這個判斷頁面語言
  // 先將原生 file input 換成 i18n 按鈕（新生的按鈕自帶 data-i18n，下面一併翻譯）。
  try { enhanceFilePickers(); } catch (e) { if (typeof console !== "undefined") console.warn("enhanceFilePickers:", e); }
  document.querySelectorAll("[data-i18n]").forEach(function (el) {
    const entry = I18N[el.dataset.i18n];
    if (!entry) return;
    const text = entry[uiLang] || entry.zh;
    const attr = el.dataset.i18nAttr;
    if (attr === "html") {
      el.innerHTML = text;
    } else if (attr) {
      el.setAttribute(attr, text);
    } else {
      el.textContent = text;
    }
  });
  // data-i18n-title：只翻 title（tooltip），不動元素本身文字——給已經有 data-i18n 管文字的元素用。
  document.querySelectorAll("[data-i18n-title]").forEach(function (el) {
    const entry = I18N[el.dataset.i18nTitle];
    if (entry) el.setAttribute("title", entry[uiLang] || entry.zh);
  });
  syncUiLangToggle();
  if (typeof refreshPageFullscreenLabel === "function") refreshPageFullscreenLabel();
  refreshFilePickers();
  // 動態清單（YouTube Music 分組／browse）不在 data-i18n 管轄，語言一轉要重畫。
  if (typeof ytRenderResults === "function") {
    try { ytRenderResults(true); } catch (e) { if (typeof console !== "undefined") console.warn("ytRenderResults:", e); }
  }
}

/** 原生 <input type="file"> 的「選擇檔案／未選擇任何檔案」字樣由瀏覽器按自己的介面語言畫，
 *  面板選了英文都會見到中文。凡帶 data-file-picker 的 file input：隱藏原生控件（仍然留在 DOM，
 *  .files／change 事件／onchange 照舊），在它後面加一個 i18n 按鈕＋檔名文字。冪等，可重複呼叫。 */
function enhanceFilePickers() {
  document.querySelectorAll('input[type="file"][data-file-picker]').forEach(function (inp) {
    if (inp.dataset.filePickerReady) return;
    inp.dataset.filePickerReady = "1";
    inp.style.display = "none";
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "secondary file-picker-btn";
    btn.setAttribute("data-i18n", "file_choose_btn");
    btn.textContent = t("file_choose_btn");
    btn.onclick = function () { inp.click(); };
    const name = document.createElement("span");
    name.className = "hint file-picker-name";
    name.style.marginLeft = "8px";
    name.style.wordBreak = "break-all";
    inp.parentNode.insertBefore(btn, inp.nextSibling);
    inp.parentNode.insertBefore(name, btn.nextSibling);
    inp._filePickerName = name;
    inp.addEventListener("change", refreshFilePickers);
  });
}

/** 按目前選了的檔案與 uiLang 重寫所有自製 file picker 的檔名文字。 */
function refreshFilePickers() {
  document.querySelectorAll('input[type="file"][data-file-picker]').forEach(function (inp) {
    const el = inp._filePickerName;
    if (!el) return;
    const f = inp.files;
    el.textContent = (!f || f.length === 0) ? t("file_none_chosen")
      : (f.length === 1 ? f[0].name : t("file_n_chosen", { n: f.length }));
  });
}

/** 語言單鍵切換掣：顯示下一個目標語言（中文模式→EN、英文模式→中）。 */
function syncUiLangToggle() {
  const btn = document.getElementById("langBtn");
  if (!btn) return;
  btn.textContent = uiLang === "zh" ? "EN" : "中";
}

/** 中／英互換（單鍵切換用）。 */
function toggleUiLanguage() {
  setUiLanguage(uiLang === "zh" ? "en" : "zh");
}
window.toggleUiLanguage = toggleUiLanguage;

function setUiLanguage(lang) {
  if (lang !== "zh" && lang !== "en") return;
  uiLang = lang;
  localStorage.setItem("ui_lang", lang);
  applyUiLanguage();
  // 類別分頁標籤（基本／跳舞／... 與 全部）是由
  // ACTION_CATEGORIES 動態建立的，沒有標 data-i18n，因此單靠 applyUiLanguage() 不會
  // 更新它們——若動作清單已載入，請重新執行建構函式。
  if (allActions.length > 0) {
    buildActionSubTabs();
    renderActionList();
  }
  // 舵機群組／滑桿標籤同樣是動態建立的（沒有標 [data-i18n]）——就地重新標示，
  // 而不是再次呼叫 buildServoGrid()，因為完整重建會把每個滑桿重設回其校準
  // 後的原位，並失去使用者目前轉好的任何角度。
  relabelServoGrid();
  try { if (typeof buildServoEnablePanel === "function") buildServoEnablePanel(); } catch (e) {}
  // 網絡電台：狀態行／收藏／搜尋結果／播放中全部動態起，轉語言就地重畫。
  try { if (typeof radioApplyUiLanguage === "function") radioApplyUiLanguage(); } catch (e) {}
  // LED 色點 tooltip 與聲納圖上的「門檻」字都是 JS 畫出來。
  try { if (typeof buildHeadColorPicker === "function") buildHeadColorPicker(); } catch (e) {}
  try { if (typeof buildEyeColorPicker === "function") buildEyeColorPicker(); } catch (e) {}
  try { if (typeof drawSonarChart === "function") drawSonarChart(); } catch (e) {}
  // 電池／藍牙狀態字由後端數據拼出，重讀一次就帶住新語言。
  try { if (typeof refreshDeviceInfo === "function") refreshDeviceInfo(); } catch (e) {}
  // Event Log 的 cmd 解釋跟語言重畫（用記住的 raw msg，不重跑 side effects）。
  try { if (typeof relabelEventLog === "function") relabelEventLog(); } catch (e) {}
  // 音樂清單（空清單提示）與面板驗證狀態行都是 JS 寫入，轉語言要重畫；兩者都不會重 build 清單。
  try { if (typeof musicRenderList === "function") musicRenderList(); } catch (e) {}
  // YouTube Music：帶數量的工具列／browse 列／歌詞面板都是 JS 寫入，轉語言即重寫。
  try { if (typeof ytApplyUiLanguage === "function") ytApplyUiLanguage(); } catch (e) {}
  try { if (typeof panelAuthRefreshStatus === "function") panelAuthRefreshStatus(); } catch (e) {}
  // 進階 Tuner 同步重建以更新每格中英對照（範圍/角度/偏移）
  try {
    const advBody = document.getElementById("advTunerBody");
    if (advBody && !advBody.hidden && typeof buildAdvTuner === "function") {
      const scrollPos = document.getElementById("advServoTunerGrid").scrollTop;
      buildAdvTuner();
      // 保留捲動位置
      document.getElementById("advServoTunerGrid").scrollTop = scrollPos;
    }
  } catch(e) {}
  // Vosk 模型鍵＋狀態行都是動態起（名跟 uiLang），重畫一次就一併轉換語言。
  try {
    if (typeof voskApplyUiLanguage === "function") voskApplyUiLanguage();
  } catch(e) {}
  // 本地 LLM 模型鍵＋狀態行同樣動態起，轉語言即重畫。
  try {
    if (typeof llmApplyUiLanguage === "function") llmApplyUiLanguage();
  } catch(e) {}
  // IK 卡狀態行也是動態起（跟 slider 操作），轉語言即重畫。
  try {
    if (typeof ikApplyUiLanguage === "function") ikApplyUiLanguage();
  } catch(e) {}
  // 舵機 ID 卡左右接口提示行一樣動態起（跟輸入＋語言），轉語言即重畫（不必再按）。
  try { if (typeof servoIdBusUpdate === "function") servoIdBusUpdate(); } catch(e) {}
  // TTS 跟隨狀態行一樣動態起，重畫一次就轉語言（不用再問後端）。
  try {
    if (typeof ttsFollowApplyUiLanguage === "function") ttsFollowApplyUiLanguage();
  } catch(e) {}
  // ONNX policy 卡狀態字一樣動態起，重畫一次就轉語言（不用再問後端）。
  try {
    if (typeof polApplyUiLanguage === "function") polApplyUiLanguage();
  } catch(e) {}
  // 群控鏡像狀態字一樣動態起，重畫一次就轉語言（不用再問後端）。
  try {
    if (typeof groupApplyUiLanguage === "function") groupApplyUiLanguage();
  } catch(e) {}
  // 音樂 EQ preset 藍按鈕＋播放中行隨機動作／節奏燈狀態字一樣動態起，就地重標
  // （不 rebuild，推桿位／開關狀態不動）。
  try {
    if (typeof musicEqApplyUiLanguage === "function") musicEqApplyUiLanguage();
  } catch(e) {}
  // 手柄映射表動態下拉一樣動態起，就地重標（不 rebuild，未存改動保留，不問後端）。
  try {
    if (typeof gamepadApplyUiLanguage === "function") gamepadApplyUiLanguage();
  } catch(e) {}
}

/** 為目前的 uiLang 重新套用舵機群組標題與 #id-name 滑桿標籤，不觸碰滑桿位
 * 置／數值（為何不重建，見上方 setUiLanguage()）。 */
function relabelServoGrid() {
  document.querySelectorAll(".servo-group").forEach(function (groupEl, idx) {
    const group = SERVO_GROUPS[idx % SERVO_GROUPS.length];
    if (!group) return;
    const title = groupEl.querySelector(".servo-group-title");
    if (title) {
      title.innerHTML = "<span class=\"servo-group-icon\">" + group.icon + "</span>" + (uiLang === "en" ? group.labelEn : group.label);
    }
    groupEl.querySelectorAll(".servo-slider-label").forEach(function (labelEl) {
      const m = /^#(\d+)/.exec(labelEl.textContent);
      if (!m) return;
      const id = parseInt(m[1], 10);
      labelEl.textContent = "#" + id + " " + servoNameOf(id);
    });
  });
  // 進階 Tuner 同步中英對照
  document.querySelectorAll(".servo-tuner-cell").forEach(function (cell) {
    const label = cell.querySelector("div");
    if (!label) return;
    const m = /^#(\d+)/.exec(label.textContent);
    if (!m) return;
    const id = parseInt(m[1], 10);
    label.textContent = "#" + id + " " + servoNameOf(id);
  });
}

// ---------------- Backend ----------------
// currentBackend 保留：app-camera.js/app-mic.js 有 "if (currentBackend !== 'alpha2') return;" guard，留常數等它們照樣 work。
const currentBackend = "alpha2";

// 將任何未捕捉的 JS 例外輸出到 console.error，MainActivity 的
// WebChromeClient.onConsoleMessage() 會將其轉送到 logcat（標籤
// 「WebViewConsole」）。沒有這個的話，頁面初始化期間拋出的例外——例如
// connectWs() 在較舊 WebView 的 WebSocket 實作上失敗——會完全無聲地失敗，
// 任何地方都不留痕跡。
window.onerror = function (message, source, lineno, colno, error) {
  console.error("Uncaught: " + message + " at " + source + ":" + lineno + ":" + colno);
  return false; // 同時仍讓瀏覽器自己的預設錯誤處理也發生
};

// ---------------- Servo calibration ----------------
// 於實體機器人上量測（原位點取自官方「二代舵機校準軟件
// 1.0.0.4」，最小／最大行程由機器人上實測）。這些「不是」SDK 的
// 協定預設值——它們是每台個別的硬體校準，另一台
// 機器人可能不同。用於限制輸入，使打錯字或超出範圍的值不會被送到
// 舵機而迫使它頂到機械極限。
// 原位點的值已由使用者直接對照機器人確認。
// 手柄 jog／搖桿／觸控板行同一套（見 ApiValidator SERVO_CAL_*，一字不差 copy；
// 改一邊記得改另一邊＋跑 test-apivalidator.py）。
const SERVO_CALIBRATION = {
  1:  { min: 5,   max: 235, home: 120 },
  2:  { min: 50,  max: 210, home: 120 },
  3:  { min: 55,  max: 185, home: 120 },
  4:  { min: 5,   max: 235, home: 120 },
  5:  { min: 30,  max: 190, home: 120 },
  6:  { min: 55,  max: 185, home: 120 },
  7:  { min: 100, max: 200, home: 120 },
  8:  { min: 20,  max: 220, home: 65  },
  9:  { min: 35,  max: 230, home: 145 },
  10: { min: 35,  max: 215, home: 140 },
  11: { min: 100, max: 190, home: 120 },
  12: { min: 40,  max: 140, home: 120 },
  13: { min: 20,  max: 220, home: 175 },
  14: { min: 10,  max: 205, home: 95  },
  15: { min: 25,  max: 205, home: 100 },
  16: { min: 50,  max: 140, home: 120 },
  17: { min: 95,  max: 125, home: 120 },
  18: { min: 95,  max: 125, home: 120 },
  19: { min: 75,  max: 165, home: 120 },
  20: { min: 105, max: 155, home: 120 },
  21: { min: 5,   max: 235, home: 120 },
  22: { min: 5,   max: 235, home: 120 },
};

/** 將值限制在指定舵機 id 的 [min,max] 內；若該 id 不在校準表中（1-22 不應
 * 發生），則原樣回傳原始值。 */
function clampServoAngle(id, value) {
  const cal = SERVO_CALIBRATION[id];
  if (!cal) return value;
  return Math.max(cal.min, Math.min(cal.max, value));
}

// 官方舵機名稱，依使用者的對應。
const SERVO_NAMES = {
  1:  { zh: "右肩上下", en: "R Shoulder Pitch" },
  2:  { zh: "右肩左右", en: "R Shoulder Roll" },
  3:  { zh: "右肘",     en: "R Elbow" },
  4:  { zh: "左肩上下", en: "L Shoulder Pitch" },
  5:  { zh: "左肩左右", en: "L Shoulder Roll" },
  6:  { zh: "左肘",     en: "L Elbow" },
  7:  { zh: "右股左右", en: "R Hip Roll" },
  8:  { zh: "右股上下", en: "R Hip Pitch" },
  9:  { zh: "右膝",     en: "R Knee" },
  10: { zh: "右腳掌上下", en: "R Ankle Pitch" },
  11: { zh: "右腳掌左右", en: "R Ankle Roll" },
  12: { zh: "左股左右", en: "L Hip Roll" },
  13: { zh: "左股上下", en: "L Hip Pitch" },
  14: { zh: "左膝",     en: "L Knee" },
  15: { zh: "左腳掌上下", en: "L Ankle Pitch" },
  16: { zh: "左腳掌左右", en: "L Ankle Roll" },
  17: { zh: "右指",     en: "R Hand" },
  18: { zh: "左指",     en: "L Hand" },
  19: { zh: "頭左右",   en: "Head Yaw" },
  20: { zh: "頭上下",   en: "Head Pitch" },
  21: { zh: "擴展21",    en: "Extra 21" },
  22: { zh: "擴展22",    en: "Extra 22" },
};

/** 取回一個 servo 的顯示名, 跟主 UI 語言 (uiLang)。 */
function servoNameOf(id) {
  const entry = SERVO_NAMES[id];
  if (!entry) return String(id);
  return uiLang === "en" ? (entry.en || entry.zh) : (entry.zh || entry.en);
}

// 舵機面板的身體部位分組，依使用者的對應：頭部 19/20、右臂 1/2/3/17、左
// 臂 4/5/6/18、右腿 7/8/9/10/11、左腿 12/13/14/15/16。
const SERVO_GROUPS = [
  { key: "head",       label: "頭",  labelEn: "Head",      icon: "🧠", ids: [19, 20] },
  { key: "right-arm",  label: "右手", labelEn: "R Arm",     icon: "💪", ids: [1, 2, 3, 17] },
  { key: "left-arm",   label: "左手", labelEn: "L Arm",     icon: "💪", ids: [4, 5, 6, 18] },
  { key: "right-leg",  label: "右腳", labelEn: "R Leg",     icon: "🦵", ids: [7, 8, 9, 10, 11] },
  { key: "left-leg",   label: "左腳", labelEn: "L Leg",     icon: "🦵", ids: [12, 13, 14, 15, 16] },
  { key: "extra",      label: "擴展", labelEn: "Extra",     icon: "🧩", ids: [21, 22] },
];

// ---------------- 全域錯誤呈現 ----------------
// 任何未捕捉的 JS 錯誤過去都會無聲地失敗（按鈕的 onclick 處理器就此停止
// 執行，頁面上看不到任何東西）。現在全域處理器與每個 api() 呼叫都會把失
// 敗導向這裡，使 UI 永遠會顯示「某些」內容。

function showError(context, err) {
  // 鎖屏中：後面 init 的 API 401 是預期之內，不洗版（浮層已經講明要解鎖）。
  if (typeof window !== "undefined" && window.__panelLocked) return;
  const banner = document.getElementById("errorBanner");
  const msg = (err && err.message) ? err.message : String(err);
  banner.textContent = "⚠ " + context + ": " + msg;
  banner.style.display = "block";
  console.error(context, err);
}

function clearError() {
  const banner = document.getElementById("errorBanner");
  banner.style.display = "none";
  banner.textContent = "";
}

window.addEventListener("error", function (e) {
  showError("JavaScript error", e.error || e.message);
});
window.addEventListener("unhandledrejection", function (e) {
  showError("Unhandled promise rejection", e.reason);
});

function api(path, params) {
  clearError();
  // 鏡像模式（群控 tab，見 app-group.js）：開了按鈕就將這次寫入同步去跟隨名單，其他機與做。
  // fire-and-forget，跟隨失敗靜默略過，本機回傳不變。typeof guard 保證 app-group.js 未 load 都不爆。
  try { if (typeof mirrorFanout === "function") mirrorFanout("alpha2", path, params); } catch (e) {}
  const qs = apiQuery(params);
  return fetch(API + "alpha2/" + path + qs, { headers: panelAuthHeaders(params) }).then(function (res) {
    return res.json().catch(function (e) {
      return { ok: false, error: "invalid response (status " + res.status + ")" };
    }).then(function (json) {
      if (!json.ok) {
        showError("API /" + path, new Error(json.error || json.code || "request failed"));
      }
      return json;
    });
  }).catch(function (networkErr) {
    // fetch() 本身在網路失敗時（機器人無法連線、CORS 等）會拋出例外。在這個
    // catch 存在之前，這會悄悄中止呼叫它的函式，按鈕看起來會完全沒有反應。
    showError("Network error calling /" + path, networkErr);
    return { ok: false, error: String(networkErr) };
  });
}

// 相機與 audio-testtone/volume/play 是普通的 Android 硬體存取，不由 AIDL
// 後端自己實作——不論機器人 SDK 版本為何，都是同一個實體相機／麥克風／喇
// 叭，因此這實際上只是 api() 的別名。
function hwApi(path, params) {
  return api(path, params);
}

// Namespaced fetch helpers - 與 api() 一樣形狀, 僅前綴不同, 對應
// MainActivity 三個獨立路由 (見開頭 dispatch): sysApi() -> /api/system/*
// (handleSystemApi), directApi() -> /api/direct/* (handleDirectApi)。
// xiaozhiApi() 住在 app-xiaozhi.js (它要跟小智 UI 狀態, 不放這裡)。
// api-client.js (Alpha2Api.*) 會按 OpenAPI path 自動選中的一個, 直接用
// api('system/...') 會打去 /api/alpha2/system/... 而 404, 不要這麼做。
function sysApi(path, params) {
  clearError();
  try { if (typeof mirrorFanout === "function") mirrorFanout("system", path, params); } catch (e) {}
  const qs = apiQuery(params);
  return fetch(API + "system/" + path + qs, { headers: panelAuthHeaders(params) }).then(function (res) {
    return res.json().catch(function (e) {
      return { ok: false, error: "invalid response (status " + res.status + ")" };
    }).then(function (json) {
      if (!json.ok) {
        showError("API /system/" + path, new Error(json.error || json.code || "request failed"));
      }
      return json;
    });
  }).catch(function (networkErr) {
    showError("Network error calling /system/" + path, networkErr);
    return { ok: false, error: String(networkErr) };
  });
}

function directApi(path, params) {
  clearError();
  try { if (typeof mirrorFanout === "function") mirrorFanout("direct", path, params); } catch (e) {}
  const qs = apiQuery(params);
  return fetch(API + "direct/" + path + qs, { headers: panelAuthHeaders(params) }).then(function (res) {
    return res.json().catch(function (e) {
      return { ok: false, error: "invalid response (status " + res.status + ")" };
    }).then(function (json) {
      if (!json.ok) {
        showError("API /direct/" + path, new Error(json.error || json.code || "request failed"));
      }
      return json;
    });
  }).catch(function (networkErr) {
    showError("Network error calling /direct/" + path, networkErr);
    return { ok: false, error: String(networkErr) };
  });
}

// ---------------- Panel token（實驗 tab 認證，見 PanelAuth.java） ----------------
//
// 範圍：預設啟用（首次啟動自動生成，顯示在機身畫面）；停用＝全開。啟用後整個面板上鎖
// （全部 /api/*＋/upload/*＋/stream/*＋/ws 要帶 token；僅 auth/*＋靜態頁開放），
// 其他 tab／Blockly 照跟同一個 token（下面自動帶）。
// token 放 localStorage（同一個 browser＋同一個面板地址跨 tab 共用，關 browser 都還記得；
// 要忘記就按「停用」）。
// 傳遞：/api／upload 行 Authorization: Bearer header（不入 URL／logcat，見 panelAuthHeaders）；
// 設不到 header 的 <img>／WebSocket 先用 ?panel_token= query fallback（見 withPanelToken）。
// 舊 ?token= 別名已移除（與小智 ota token 撞名，見 PanelAuth），curl 請用 header 或 panel_token。
function panelTokenGet() {
  try { return localStorage.getItem("panel_token") || ""; } catch (e) { return ""; }
}

function panelTokenSet(t) {
  try {
    if (t) localStorage.setItem("panel_token", t);
    else localStorage.removeItem("panel_token");
  } catch (e) { /* private mode 等寫不入就當無記住，不阻操作 */ }
}

/** 記住的 token 轉 Authorization header（無 token 即 {}，fetch 照發）。
 *  params 顯式帶 panel_token 時優先用它（舊調用位向後兼容；query 本身會經 strip 剝走）。 */
function panelAuthHeaders(params) {
  const tok = (params && params.panel_token) ? params.panel_token : panelTokenGet();
  if (!tok) return {};
  return { "Authorization": "Bearer " + tok };
}

/** 去掉 params 裡面的 panel_token 認證 key（轉了行 header，不再放 URL；token／current
 *  業務參數不動——auth/set 新值、ota token、current 證明照行 query）。 */
function stripPanelToken(params) {
  if (!params) return params;
  if (params.panel_token == null) return params;
  const out = {};
  for (const k in params) { if (k !== "panel_token") out[k] = params[k]; }
  return out;
}

/** /api query string（panel_token 剝走行 header，見上）。 */
function apiQuery(params) {
  const clean = stripPanelToken(params);
  return clean ? "?" + new URLSearchParams(clean).toString() : "";
}

/** 將記住的 token 混入 params query（只給設不到 header 的 <img>／WebSocket／舊調用位用；
 *  /api／upload 新 code 請用 panelAuthHeaders()＋apiQuery()，不經這裡。
 *  無 token 即原樣；已有 panel_token 不覆寫）。 */
function withPanelToken(params) {
  const tok = panelTokenGet();
  if (!tok) return params;
  const out = {};
  if (params) { for (const k in params) { out[k] = params[k]; } }
  if (out.panel_token == null) out.panel_token = tok;
  return out;
}

// ---------------- Disclosure 通用 helper（P0） ----------------
// 展開／收起一律用 button[aria-expanded]＋body[hidden]；有 hintId 就展開時收起提示。
// 回傳切換後是否展開，方便呼叫者做 lazy load。
function toggleDisclosure(btn, bodyId, hintId) {
  const body = typeof bodyId === "string" ? document.getElementById(bodyId) : bodyId;
  const open = btn ? btn.getAttribute("aria-expanded") !== "true" : !!(body && body.hidden);
  if (btn) btn.setAttribute("aria-expanded", open ? "true" : "false");
  if (body) body.hidden = !open;
  if (hintId) {
    const hint = typeof hintId === "string" ? document.getElementById(hintId) : hintId;
    if (hint) hint.hidden = open;
  }
  return open;
}

// ---------------- 認證卡開關（disclosure，與 UUID 卡一致做法） ----------------
// 預設收起詳情，用戶揭開先看到／用到；不記狀態，每次入頁預設關。
function panelAuthCardToggle(btn) {
  return toggleDisclosure(btn, "panelAuthCardBody", "panelAuthDisabledHint");
}

// 最近一次 auth/status 結果：決定動作按鈕是「啟用」定「解鎖」。
let panelAuthEnabledState = false;

function panelAuthElements() {
  return {
    status: document.getElementById("panelAuthStatus"),
    input: document.getElementById("panelAuthInput"),
    msg: document.getElementById("panelAuthMsg"),
    action: document.getElementById("panelAuthAction"),
  };
}

/** 未啟用＝啟用；已啟用＝解鎖（同一個輸入框，見 panelAuthSet）。 */
function panelAuthActionKey(enabled) {
  return enabled ? "panel_auth_unlock_btn" : "panel_auth_enable_btn";
}

function panelAuthSay(key, extra, kind) {
  const els = panelAuthElements();
  if (!els.msg) return;
  const k = kind || (/_ok$/.test(key) ? "ok" : "err");
  setStatusMessage(els.msg, t(key) + (extra ? " " + extra : ""), k);
}

/** Page load／操作後刷新狀態行（未啟用／已啟用未解鎖／已啟用已解鎖）。 */
function panelAuthRefreshStatus() {
  const els = panelAuthElements();
  if (!els.status) return;
  Alpha2Api.systemAuthStatus({}).then(function (res) {
    if (!res || !res.ok) return;
    panelAuthEnabledState = !!res.enabled;
    if (els.action) {
      els.action.setAttribute("data-i18n", panelAuthActionKey(panelAuthEnabledState));
      els.action.textContent = t(panelAuthActionKey(panelAuthEnabledState));
    }
    if (els.input) {
      const phKey = panelAuthEnabledState
        ? "panel_auth_token_current_placeholder" : "panel_auth_token_placeholder";
      els.input.setAttribute("data-i18n", phKey);
      els.input.placeholder = t(phKey);
    }
    if (!panelAuthEnabledState) {
      setStatusMessage(els.status, t("panel_auth_disabled"), "info");
      return;
    }
    const has = panelTokenGet();
    if (!has) {
      setStatusMessage(els.status, t("panel_auth_enabled_locked"), "warn");
      return;
    }
    // 有記住 token 都要 verify（可能在另一 tab 清了／改了）。
    Alpha2Api.systemAuthVerify({}).then(function (v) {
      const ok = !!(v && v.ok && v.valid);
      setStatusMessage(els.status, t(ok ? "panel_auth_enabled_unlocked" : "panel_auth_enabled_locked"), ok ? "ok" : "warn");
    });
  });
}

/** 啟用（未啟用時）／解鎖（已啟用時）。單一輸入框：
 * 送 token（新值）＋current（舊值證明，同一個值）：未啟用→後端忽略 current，
 * 直接啟用；已啟用＋相符現有值→後端當無改（set 與值）回 ok，前端記住＝解鎖；
 * 已啟用＋打錯→401。要換新值就先停用再啟用。成功即記住（localStorage）。 */
function panelAuthSet() {
  const els = panelAuthElements();
  const token = els.input ? (els.input.value || "").trim() : "";
  if (!token) { panelAuthSay("panel_auth_need_token"); return; }
  const wasEnabled = panelAuthEnabledState;
  Alpha2Api.systemAuthSet({ token: token, current: token }).then(function (res) {
    if (res && res.ok) {
      panelTokenSet(token);
      panelAuthSay(wasEnabled ? "panel_auth_unlock_ok" : "panel_auth_enable_ok");
    } else {
      panelAuthSay("panel_auth_failed_prefix", res && res.error ? res.error : "?");
    }
    panelAuthRefreshStatus();
  });
}

/** 停用（清除 token）。單一輸入框：打現有值證明擁有權（防與網段人亂停用）；
 * 已解鎖時可留空（自動用記住的 token 做 Bearer 證明）。 */
function panelAuthClear() {
  const els = panelAuthElements();
  const current = els.input ? (els.input.value || "").trim() : "";
  Alpha2Api.systemAuthClear(current ? { current: current } : {}).then(function (res) {
    if (res && res.ok) {
      panelTokenSet(null);
      if (els.input) els.input.value = "";
      panelAuthSay("panel_auth_disable_ok");
    } else {
      panelAuthSay("panel_auth_failed_prefix", res && res.error ? res.error : "?");
    }
    panelAuthRefreshStatus();
  });
}

/** 中英雙語（鎖屏浮層＋眼仔 title 用：語言按鈕收起在面版後面，不知正在看哪種文，兩種一次性 show）。 */
function tBoth(key) {
  const entry = (typeof I18N !== "undefined" && I18N[key]) || null;
  if (!entry) return key;
  if (!entry.en || entry.en === entry.zh) return entry.zh;
  return entry.zh + " / " + entry.en;
}

/** 密碼框「眼仔」開關：按一下看到正在打什麼，再按收到（token 輸入框用，見 index.html）。 */
function togglePwVisibility(inputId, btn) {
  const el = document.getElementById(inputId);
  if (!el) return;
  const show = el.type !== "text";
  el.type = show ? "text" : "password";
  if (btn) {
    btn.textContent = show ? "🙈" : "👁️";
    btn.title = tBoth(show ? "panel_pw_hide" : "panel_pw_show");
    btn.setAttribute("aria-label", btn.title);
  }
}

// ---------------- 面板鎖屏浮層（見 index.html #panelLockOverlay） ----------------
// auth 啟用＋記住的 token 驗不過→開浮層蓋住整個面版不 show 內容。浮層解鎖與儲存
// 同一個語義（token＋current 與值），得即記住＋reload，成頁用正常流程重行。
// 注意：HTML／JS 靜態檔本身擋不住下載（瀏覽器要載入先行到），真正敏感數據靠後端
// 全面板閘口（未解鎖 API 一律 401）；浮層只是不 show 操作面。
function panelLockCheck() {
  if (typeof Alpha2Api === "undefined" || !Alpha2Api.systemAuthStatus) return;
  Alpha2Api.systemAuthStatus({}).then(function (res) {
    if (!res || !res.ok || !res.enabled) return;  // 停用＝全開，什麼都不做
    const open = function () {
      window.__panelLocked = true;  // 壓住 showError：後面 init 的 401 不洗版
      const ov = document.getElementById("panelLockOverlay");
      if (ov && ov.classList) ov.classList.add("open");
    };
    if (!panelTokenGet()) { open(); return; }  // 記住都無，直接鎖
    // 有記住都要 verify（可能在另一 tab 清了／改了）。
    Alpha2Api.systemAuthVerify({}).then(function (v) {
      if (!(v && v.ok && v.valid)) open();
    });
  });
}

/** 浮層解鎖按鈕（＋Enter）：得即記住＋reload；不得留在鎖屏 show 錯。 */
function panelLockUnlock() {
  const input = document.getElementById("panelLockInput");
  const msg = document.getElementById("panelLockMsg");
  const say = function (key, extra) {
    setStatusMessage(msg, tBoth(key) + (extra ? " " + extra : ""), "err");
  };
  const token = input ? (input.value || "").trim() : "";
  if (!token) { say("panel_auth_need_token"); return; }
  Alpha2Api.systemAuthSet({ token: token, current: token }).then(function (res) {
    if (res && res.ok) {
      panelTokenSet(token);
      location.reload();
    } else if (res && res.error && /too many/i.test(res.error)) {
      // 被節流（HTTP 429）：照實顯示要等幾耐，不要誤報「Token 不正確」。
      say("panel_auth_failed_prefix", res.error);
    } else {
      say("panel_lock_fail");
    }
  });
}



// ---------------- 按鍵震動回饋（手機） ----------------
// 全面板統一：撳任何按鍵／灰藍開關鍵／分頁／toggle 都輕震一下。
// Android（Chrome／Firefox／WebView）：navigator.vibrate。
// iOS Safari 17.4+ 冇 vibrate API：用隱藏 <input type=checkbox switch> 嘅 label.click() 觸發系統開關觸覺。
// 事件委派，動態生成嘅按鍵（EQ preset、歌單等）都包。範圍／輸入框唔震。
(function () {
  var hasVibrate = (typeof navigator !== "undefined" && typeof navigator.vibrate === "function");
  var iosLabel = null;
  function ensureIosHaptic() {
    if (iosLabel) return iosLabel;
    try {
      var lab = document.createElement("label");
      lab.setAttribute("aria-hidden", "true");
      lab.style.cssText = "position:fixed;left:-100px;top:0;width:1px;height:1px;overflow:hidden;opacity:0.01;pointer-events:none";
      var inp = document.createElement("input");
      inp.type = "checkbox";
      inp.setAttribute("switch", "");
      inp.tabIndex = -1;
      lab.appendChild(inp);
      document.body.appendChild(lab);
      iosLabel = lab;
    } catch (e) { iosLabel = null; }
    return iosLabel;
  }
  function buzz(ms) {
    if (!(ms > 0)) return;
    if (hasVibrate) { navigator.vibrate(ms); return; }
    var l = ensureIosHaptic();
    if (l) l.click();
  }
  // 強度（ms）：0＝關；存 localStorage，預設 40（太短嘅脈衝好多手機馬達感覺唔到）。
  window.hapticMs = 40;
  try {
    var saved = localStorage.getItem("hapticMs");
    var sv = (saved === null) ? NaN : parseInt(saved, 10);
    if (sv === 0 || sv === 40 || sv === 80) window.hapticMs = sv; // 舊版 20ms 等其他值 → 預設中（40）
  } catch (e) {}
  window.hapticSet = function (ms) {
    window.hapticMs = ms;
    try { localStorage.setItem("hapticMs", String(ms)); } catch (e) {}
    hapticRefreshUi();
    buzz(ms); // 即時預覽新強度
  };
  window.hapticRefreshUi = function () {
    var btns = document.querySelectorAll("[data-haptic-ms]");
    for (var i = 0; i < btns.length; i++) {
      var on = parseInt(btns[i].getAttribute("data-haptic-ms"), 10) === window.hapticMs;
      btns[i].classList.toggle("active", on);
      btns[i].setAttribute("aria-pressed", on ? "true" : "false");
    }
  };
  document.addEventListener("DOMContentLoaded", function () { window.hapticRefreshUi(); });
  // 撳落（pointerdown）即刻震，唔等手指放開／click，反應先夠即時。
  // 範圍：button／連結／label／select／summary／有 onclick 或 role 嘅元素／
  // checkbox・radio・range 等 input，加上 cursor:pointer 嘅可撳元素（向上搵 5 層）。
  // 唔用 getComputedStyle 查 cursor：每次 pointerdown 查 computed style 會強制
  // 同步 style recalc，手機上（尤其大 CSS）好貴；改用 class／onclick 直接配對。
  var SEL = "button, a[href], label, select, summary, [onclick], [role=button], [role=tab], [role=switch], " +
            "input[type=range], input[type=checkbox], input[type=radio], input[type=button], input[type=submit], " +
            "input[type=file], input[type=color], " +
            ".tab-btn, .tab-action-btn, .card-collapse-btn, .radio-card, .segmented-btn, .chip, .pad-tri, " +
            ".perled-mouth-arc, .perled-dot, .color-dot, .fab-btn, .album-tile, .album-viewer-btn, .album-viewer-nav, " +
            ".switch-label, .music-drop-zone, .music-track-row, .music-rename-btn, .yt-row, .yt-suggest-item, " +
            ".radio-row, .radio-fav-btn, .gp-sh, .gp-btn, .kb-key, .servo-sw, .event-log-head, .toggle-btn";
  function pickTarget(t0) {
    var el = t0, n = 0;
    while (el && el.nodeType === 1 && el !== document.body && n < 5) {
      if (el.disabled) return null;
      if (el.matches(SEL)) return el;
      if (typeof el.onclick === "function") return el;
      if (el.style && el.style.cursor === "pointer") return el;
      el = el.parentElement; n++;
    }
    return null;
  }
  document.addEventListener("pointerdown", function (ev) {
    try {
      if (ev.button > 0) return; // 只理主鍵／觸控
      if (ev.pointerType === "mouse") return; // 桌面滑鼠唔使震，亦唔使做配對
      var ms = window.hapticMs;
      if (!(ms > 0)) return;
      var el = pickTarget(ev.target);
      if (!el) return;
      // 強度揀緊嗰排掣自己會即時預覽，唔重複震。
      if (el.hasAttribute("data-haptic-ms")) return;
      buzz(el.classList.contains("danger-btn") ? Math.round(ms * 1.5) : ms);
    } catch (e) {}
  }, { capture: true, passive: true });
  // Slider：拖動期間每變一格輕震一下（節流 60ms，免得狂震／塞住）。
  var lastTick = 0;
  document.addEventListener("input", function (ev) {
    try {
      var el = ev.target;
      if (!el || el.tagName !== "INPUT" || el.type !== "range") return;
      var ms = window.hapticMs;
      if (!(ms > 0)) return;
      var now = Date.now();
      if (now - lastTick < 60) return;
      lastTick = now;
      buzz(Math.max(10, Math.round(ms / 2)));
    } catch (e) {}
  }, { capture: true, passive: true });
})();

// ---------------- 按鍵震動卡（進階 tab）：開關＝展開／收起 ----------------
function vibCardToggle(btn) {
  toggleDisclosure(btn, "vibCardBody");
  if (typeof hapticRefreshUi === "function") hapticRefreshUi();
}
