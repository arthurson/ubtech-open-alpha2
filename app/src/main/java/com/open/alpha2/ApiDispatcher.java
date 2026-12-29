package com.open.alpha2;

import android.content.Context;

import com.ubtechinc.alpha.hardware.DirectLedController;
import com.ubtechinc.alpha.hardware.HardwareDirectManager;
import com.ubtechinc.alpha.hardware.LocalAlpha2Services;
import com.ubtechinc.alpha.hardware.ubx.UbxPlayer;

import java.util.Map;

/**
 * /api/alpha2/* dispatcher：薄 delegate switch，body 在各 center。
 *
 * 跨域 core 經下面 Host 縫調回：
 * - speech/tts、speech/stop 由 SpeechCenter 直實現（MainActivity 不再 implements Host）
 * （speech/set_mic、set_mic_keep_held 經下面 micCenter 直調。）
 * （servo/sonar 經下面 sonarCenter 直調——discover 的
 * sensors 三值繼續經 sensorState 照讀，正在轉交同一個 SonarCenter。）
 * directChestReady/directHeaderReady 是內聯副本
 * （與 UbxApi/LedCenter/ChestQuery/XiaozhiBridge 一樣做法）。
 * walkie testtone/diagnose/play 經下面 micCenter 直調。
 * handleSystemApi（discover＋music/*，要 UbxPlayer pose＋MusicController＋deviceStatus.getWifiIp()）與
 * handleDirectApi（servo/led/sonar/ubx 直驅，要 LocalAlpha2Services＋
 * UbxPlayer notePose）。
 */
public final class ApiDispatcher {

    /**
     * 宿主縫：speech/tts、speech/stop 由 SpeechCenter 直實現。
     */
    public interface Host {
        HttpServer.ApiResponse handleSpeechTts(Map<String, String> query);
        HttpServer.ApiResponse handleSpeechStop();
    }

    private final Context appContext;
    private final Host host;
    private final XiaozhiBridge.HostState sensorState;
    private final ActionDirect actionDirect;
    private final UbxApi ubxApi;
    private final ChestQuery chestQuery;
    private final ChestUpgrade chestUpgrade;
    private final ServoUpgrade servoUpgrade;
    private final BatteryUpgrade batteryUpgrade;
    private final TtsCenter ttsCenter;
    private final VoskApi voskApi;
    private final LlmApi llmApi;
    private final LedCenter ledCenter;
    private final SemanticCenter semanticCenter;
    private final DeviceStatus deviceStatus;
    private final CameraApi cameraApi;
    private final AudioCenter audioCenter;
    private final RingtoneCenter ringtoneCenter;
    private final MicCenter micCenter;
    private final RobotStub robot;
    private final UbxPlayer ubxPlayer;
    private final MusicController musicController;
    private final YouTubeMusicController youTubeMusic;
    private final LocalAlpha2Services localServices;
    // servo/sonar 直調這裡 (放最尾，慣例)。
    private final SonarCenter sonarCenter;
    private final ActionsPackController actionsPackController;
    private final ApkDownloadController apkDownloadController;
    private final GamepadCenter gamepadCenter;
    private final WalkCenter walkCenter;
    private final PolicyCenter policyCenter;
    private final FallRecoveryCenter fallRecoveryCenter;

    public ApiDispatcher(Context context, Host host, XiaozhiBridge.HostState sensorState,
            ActionDirect actionDirect, UbxApi ubxApi, ChestQuery chestQuery,
            ChestUpgrade chestUpgrade, ServoUpgrade servoUpgrade, BatteryUpgrade batteryUpgrade, TtsCenter ttsCenter, VoskApi voskApi,
            LlmApi llmApi,
            LedCenter ledCenter, SemanticCenter semanticCenter, DeviceStatus deviceStatus,
            CameraApi cameraApi, AudioCenter audioCenter, RingtoneCenter ringtoneCenter,
            MicCenter micCenter, RobotStub robot,
            UbxPlayer ubxPlayer, MusicController musicController,
            LocalAlpha2Services localServices, SonarCenter sonarCenter,
            ActionsPackController actionsPackController, ApkDownloadController apkDownloadController,
            GamepadCenter gamepadCenter, WalkCenter walkCenter, PolicyCenter policyCenter,
            FallRecoveryCenter fallRecoveryCenter) {
        this.appContext = context.getApplicationContext();
        this.host = host;
        this.sensorState = sensorState;
        this.actionDirect = actionDirect;
        this.ubxApi = ubxApi;
        this.chestQuery = chestQuery;
        this.chestUpgrade = chestUpgrade;
        this.servoUpgrade = servoUpgrade;
        this.batteryUpgrade = batteryUpgrade;
        this.ttsCenter = ttsCenter;
        this.voskApi = voskApi;
        this.llmApi = llmApi;
        this.ledCenter = ledCenter;
        this.semanticCenter = semanticCenter;
        this.deviceStatus = deviceStatus;
        this.cameraApi = cameraApi;
        this.audioCenter = audioCenter;
        this.ringtoneCenter = ringtoneCenter;
        this.micCenter = micCenter;
        this.robot = robot;
        this.ubxPlayer = ubxPlayer;
        this.musicController = musicController;
        this.youTubeMusic = new YouTubeMusicController(context, audioCenter);
        this.localServices = localServices;
        this.sonarCenter = sonarCenter;
        this.actionsPackController = actionsPackController;
        this.apkDownloadController = apkDownloadController;
        this.gamepadCenter = gamepadCenter;
        this.walkCenter = walkCenter;
        this.policyCenter = policyCenter;
        this.fallRecoveryCenter = fallRecoveryCenter;
    }

    /** 同一個 YouTubeMusicController 實例（proxy／最愛／下載工作／playSeq 都是單例狀態）：
     *  MainActivity 建好 dispatcher 後交給 XiaozhiBridge，等 MCP tool 與面板 HTTP 共用。 */
    public YouTubeMusicController youTubeMusic() {
        return youTubeMusic;
    }

    // directChestReady() 內聯：經 appContext 不用 Activity（各 center 自帶副本）。
    private boolean directChestReady() {
        return directReady(true);
    }

    // directHeaderReady() 內聯：同上（handleSystemApi discover＋handleDirectApi status 用）。
    private boolean directHeaderReady() {
        return directReady(false);
    }

    /** 胸／頭串口就緒二合一（實現見 {@link DirectProbes}，這裡僅留薄 delegate 保 call site 不變）。 */
    private boolean directReady(boolean chest) {
        return chest ? DirectProbes.isChestReady(appContext) : DirectProbes.isHeadReady(appContext);
    }

    /** music/* 六連發共用形（err != null 即 500，否則 {"ok":true}）。 */
    private static HttpServer.ApiResponse musicOp(MusicOp op) {
        String err = op.run();
        if (err != null) return HttpServer.ApiResponse.error(err);
        return HttpServer.ApiResponse.okTrue();
    }

    private interface MusicOp { String run(); }

    /** 三個 404 共用形（訊息前綴不變，免 drift／前端字串比對斷）。 */
    private static HttpServer.ApiResponse unknown(String kind, String path) {
        String prefix = kind == null || kind.isEmpty() ? "unknown endpoint: "
                : "unknown " + kind + " endpoint: ";
        return new HttpServer.ApiResponse(404, "application/json; charset=utf-8",
                "{\"ok\":false,\"error\":\"" + JsonUtil.esc(prefix + path) + "\"}");
    }

    /**
     * 將「/api/<name>」呼叫路由到對應的 Alpha2RobotApi 方法。在 HttpServer
     * 工作執行緒（非主執行緒）上執行——此處用到的每個 SDK 呼叫都可安全地在主
     * 執行緒之外呼叫（*ServiceUtil 類別只負責封送 Binder 呼叫），與 SDK 自己
     * 的 AGENTS.md 對綁定／呼叫安全性的描述一致。
     */

    /** 胸板 RTC 回覆：payload 係 cmd-prefixed（[0x1D, 7 bytes] 或
     *  [0x1D, 0x00, 7 bytes]），年月日由 offset = length - 7 開始；rawHex 方便核對。 */
    private static HttpServer.ApiResponse rtcResponse(byte[] t) {
        if (t == null) return HttpServer.ApiResponse.error("chest did not reply to 0x1D");
        if (t.length != 8 && t.length != 9) {
            return HttpServer.ApiResponse.error("invalid chest RTC reply");
        }
        if ((t[0] & 0xFF) != ChestRtc.CMD_READ || (t.length == 9 && t[1] != 0)) {
            return HttpServer.ApiResponse.error("invalid chest RTC reply");
        }
        int o = t.length - 7;
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"year\":" + (2000 + (t[o] & 0xFF))
                + ",\"month\":" + (t[o + 1] & 0xFF) + ",\"day\":" + (t[o + 2] & 0xFF)
                + ",\"weekday\":" + (t[o + 3] & 0xFF) + ",\"hour\":" + (t[o + 4] & 0xFF)
                + ",\"minute\":" + (t[o + 5] & 0xFF) + ",\"second\":" + (t[o + 6] & 0xFF)
                + ",\"rawHex\":\"" + MainActivity.toHex(t, t.length) + "\"}");
    }

    public HttpServer.ApiResponse handleApi(String path, Map<String, String> query, String method, String body) {
        switch (path) {
            // -- 健康狀態聚合 (body 在 DeviceStatus；薄 delegate，不要在這裡加 logic) --
            case "status":
                return deviceStatus.statusResponse();

            case "chest/version": {
                // 只回 chest MCU 真實韌體版本 (sendCommand 51)
                long timeoutMs = ApiValidator.optionalLong(query, "timeout", 1500L);
                String v = chestQuery.queryFirmwareVersion(timeoutMs);
                if (v != null) {
                    return HttpServer.ApiResponse.ok("{\"ok\":true,\"version\":\"" + MainActivity.jsonSafe(v) + "\"}");
                } else {
                    return HttpServer.ApiResponse.ok("{\"ok\":false,\"version\":\"not found\"}");
                }
            }
            case "chest/rtc": {
                return rtcResponse(chestQuery.readRtc(1500L));
            }
            case "chest/rtc/set": {
                byte[] time7;
                if (query.get("year") == null) {
                    // 冇帶時間參數（面板「更新」掣）→ 寫 Android 系統時間。
                    java.util.Calendar c = java.util.Calendar.getInstance();
                    int year = c.get(java.util.Calendar.YEAR);
                    if (year < ChestRtc.MIN_YEAR) {
                        return HttpServer.ApiResponse.error("Android clock not set, chest RTC unchanged");
                    }
                    time7 = new byte[]{(byte) (year - 2000),
                            (byte) (c.get(java.util.Calendar.MONTH) + 1),
                            (byte) c.get(java.util.Calendar.DAY_OF_MONTH),
                            (byte) (c.get(java.util.Calendar.DAY_OF_WEEK) - 1),  // 0=星期日
                            (byte) c.get(java.util.Calendar.HOUR_OF_DAY),
                            (byte) c.get(java.util.Calendar.MINUTE),
                            (byte) c.get(java.util.Calendar.SECOND)};
                } else {
                    time7 = new byte[]{
                            (byte) (ApiValidator.requireIntRange(query, "year", 2000, 2099) - 2000),
                            (byte) ApiValidator.requireIntRange(query, "month", 1, 12),
                            (byte) ApiValidator.requireIntRange(query, "day", 1, 31),
                            (byte) ApiValidator.requireIntRange(query, "weekday", 0, 7),
                            (byte) ApiValidator.requireIntRange(query, "hour", 0, 23),
                            (byte) ApiValidator.requireIntRange(query, "minute", 0, 59),
                            (byte) ApiValidator.requireIntRange(query, "second", 0, 59)};
                }
                if (!chestQuery.writeRtc(time7, 1500L)) {
                    return HttpServer.ApiResponse.error("chest did not reply to 0x1C");
                }
                return rtcResponse(chestQuery.readRtc(1500L));
            }
            case "mic/version": {
                // MIC 固件版本：原廠系統信息畫面同名欄位（getprop ro.hardware.version，
                // Alpha2Services 內部叫 ALPHA_MIC_HARDWARE_VERSION；alpha2_10005 =
                // Lynx 5mic，alpha2_10002 = 舊款）。純讀，即回。
                String v = SysProps.hardwareVersion();
                return HttpServer.ApiResponse.ok("{\"ok\":true,\"version\":\"" + MainActivity.jsonSafe(v)
                        + "\",\"is5Mic\":" + "alpha2_10005".equals(v)
                        + ",\"is2Mic\":" + "alpha2_10002".equals(v) + "}");
            }
            case "battery/diag": {
                // 唯讀：逐個查 0x39 [1..6]。電池板瞓咗就頭一項冇回覆，之後唔再等。
                StringBuilder sb = new StringBuilder("{\"ok\":true,\"items\":[");
                long wait = 4000L;
                for (int sel = 1; sel <= 6; sel++) {
                    byte[] d = chestQuery.queryBatteryInfo(sel, wait);
                    wait = 1000L;
                    if (sel > 1) sb.append(',');
                    sb.append("{\"sel\":").append(sel).append(",\"hex\":");
                    if (d == null) sb.append("null}");
                    else sb.append('"').append(MainActivity.toHex(d, d.length)).append("\"}");
                }
                return HttpServer.ApiResponse.ok(sb.append("]}").toString());
            }
            case "battery/version": {
                // 電池固件版本：原廠系統信息同名欄位（胸 cmd 57 [3] POWER_INFO，
                // 智能電池 UART 協議；官方 VersionCollector 同款問法）。
                // 智能電池閒置會睡：輕睡（~90s 內）poke 3-5 下會醒，所以
                // default 4000 ≈ 4-5 下 poke；深睡靠開機 warm-up 叫醒。
                long timeoutMs = ApiValidator.optionalLong(query, "timeout", 4000L);
                String v = chestQuery.queryBatteryVersion(timeoutMs);
                if (v != null) {
                    return HttpServer.ApiResponse.ok("{\"ok\":true,\"version\":\"" + MainActivity.jsonSafe(v) + "\"}");
                } else {
                    return HttpServer.ApiResponse.ok("{\"ok\":false,\"version\":\"not found\"}");
                }
            }
            // -- 電池韌體升級（body 在 BatteryUpgrade；胸板 cmds 0x45/0x46/0x47，薄 delegate）--
            // 三個升級共用胸板串口：擋住同胸板／舵機升級同時啟動（否則兩邊 ID=1／index
            // 會互搶 ACK）。檔案上載見 MainActivity handleUpload 的 "battery" 分支。
            case "battery/upgrade": {
                if (chestUpgrade.isInProgress()) {
                    return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"chest upgrade in progress\"}");
                }
                if (servoUpgrade.isInProgress()) {
                    return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"servo upgrade in progress\"}");
                }
                String err = batteryUpgrade.startBatteryUpgrade();
                if (err == null) {
                    return HttpServer.ApiResponse.ok("{\"ok\":true,\"started\":true}");
                } else {
                    return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(err) + "\"}");
                }
            }
            case "battery/upgrade/status": {
                return HttpServer.ApiResponse.ok("{\"ok\":true," + batteryUpgrade.getBatteryUpgradeStatusJson().substring(1));
            }
            case "battery/upgrade/abort": {
                batteryUpgrade.abort();
                return HttpServer.ApiResponse.ok("{\"ok\":true,\"aborted\":true}");
            }
            case "chest/upgrade": {
                // 觸發胸口升級：讀 /sdcard/AlphaII_CHEST_kernel.bin 經 48/49/50 協議升級
                if (batteryUpgrade.isInProgress()) {
                    return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"battery upgrade in progress\"}");
                }
                String err = chestUpgrade.startChestUpgrade();
                if (err == null) {
                    return HttpServer.ApiResponse.ok("{\"ok\":true,\"started\":true}");
                } else {
                    return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(err) + "\"}");
                }
            }
            case "chest/upgrade/status": {
                return HttpServer.ApiResponse.ok("{\"ok\":true," + chestUpgrade.getChestUpgradeStatusJson().substring(1));
            }
            case "chest/upgrade/resume": {
                int from = ApiValidator.optionalInt(query, "from", 0);
                String err = chestUpgrade.startChestUpgradeFrom(from);
                if (err == null) return HttpServer.ApiResponse.ok("{\"ok\":true,\"resumed\":true,\"from\":"+from+"}");
                else return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(err) + "\"}");
            }
            case "chest/upgrade/abort": {
                chestUpgrade.abort();
                return HttpServer.ApiResponse.ok("{\"ok\":true,\"aborted\":true}");
            }
            // -- 升級鏡像讀頁 (body 在 ChestUpgrade；薄 delegate，不要在這裡加 logic) --
            case "chest/page":
                return chestUpgrade.chestPageResponse(query);

            // -- Actions (pure-direct: actionInfo.txt + UbxPlayer，機身已無 alpha2services，
            // 舊 AIDL action_* 一律 NOT_INIT，此處不再經過 RobotStub) --------------
            case "action/list":
                return actionDirect.actionListDirect();
            case "action/play":
                return actionDirect.actionPlayDirect(ApiValidator.require(query, "name"));
            case "action/stop": {
                // 用戶要求「停止」要連帶做「蹲下站起」回位動作：與手勢總停/MCP 共用
                // stopActionWithRecovery()，回位播不播到不影響停止本身回 true。
                return MainActivity.codeResponse(actionDirect.stopActionWithRecovery());
            }
            // -- 動作包下載＋替換（實驗 tab 動作包卡用；body 在 ActionsPackController，
            // 薄 delegate，不要在這裡加 logic）--
            // 固定 URL（見 ActionsPackController.PACK_URL），後端直落 zip＋自動
            // unzip 到 sdcard，舊 /sdcard/actions 改名 /sdcard/actions-backup。
            case "action/pack/download": {
                if (actionsPackController == null) {
                    return HttpServer.ApiResponse.error("actions pack not initialised");
                }
                String err = actionsPackController.startDownload();
                if (err != null) {
                    // 正在下載中都回現狀等前端跟進度（與 vosk/download 一致）。
                    if (err.startsWith("already downloading")) {
                        return HttpServer.ApiResponse.ok(actionsPackController.statusJson());
                    }
                    return HttpServer.ApiResponse.error(err);
                }
                return HttpServer.ApiResponse.ok(actionsPackController.statusJson());
            }
            case "action/pack/status": {
                if (actionsPackController == null) {
                    return HttpServer.ApiResponse.error("actions pack not initialised");
                }
                return HttpServer.ApiResponse.ok(actionsPackController.statusJson());
            }
            case "action/pack/cancel": {
                if (actionsPackController == null) {
                    return HttpServer.ApiResponse.error("actions pack not initialised");
                }
                String err = actionsPackController.cancelDownload();
                if (err != null) return HttpServer.ApiResponse.error(err);
                return HttpServer.ApiResponse.ok(actionsPackController.statusJson());
            }
            // -- APK 下載（實驗 tab 資源下載卡 Google TTS 區用；body 在
            // ApkDownloadController，薄 delegate，不要在這裡加 logic）--
            // 固定 URL（見 ApkDownloadController.APK_URL），後端直落 apk 到
            // sdcard，落完自動開系統安裝器等人手確認。
            case "apk/download": {
                if (apkDownloadController == null) {
                    return HttpServer.ApiResponse.error("apk download not initialised");
                }
                String err = apkDownloadController.startDownload();
                if (err != null) {
                    // 正在下載中都回現狀等前端跟進度（與 vosk/download 一致）。
                    if (err.startsWith("already downloading")) {
                        return HttpServer.ApiResponse.ok(apkDownloadController.statusJson());
                    }
                    return HttpServer.ApiResponse.error(err);
                }
                return HttpServer.ApiResponse.ok(apkDownloadController.statusJson());
            }
            case "apk/status": {
                if (apkDownloadController == null) {
                    return HttpServer.ApiResponse.error("apk download not initialised");
                }
                return HttpServer.ApiResponse.ok(apkDownloadController.statusJson());
            }
            case "apk/cancel": {
                if (apkDownloadController == null) {
                    return HttpServer.ApiResponse.error("apk download not initialised");
                }
                String err = apkDownloadController.cancelDownload();
                if (err != null) return HttpServer.ApiResponse.error(err);
                return HttpServer.ApiResponse.ok(apkDownloadController.statusJson());
            }

            // -- Ubx 直播（供前端動作 tab：api() 只發 /api/alpha2/*，故在此挂一份；
            // /api/direct/ubx/* 那份調同一 helper，行為一致；/api/ubx/* 裸路徑經
            // fallthrough 亦到此）--------------
            case "ubx/list":
                return ubxApi.ubxListResponse();
            case "ubx/play":
                return ubxApi.ubxPlayResponse(ApiValidator.optionalNullable(query, "name"),
                        ApiValidator.optionalNullable(query, "path"));
            case "ubx/stop":
                return ubxApi.ubxStopResponse();
            case "ubx/status":
                return ubxApi.ubxStatusResponse();
            case "ubx/speed":
                // 枚舉校驗在 ubxSpeedResponse 內經 ApiValidator.parseUbxSpeedValue 統一做,
                // 這裡只保證必填 (缺席即 400), 避免兩次 parse。
                return ubxApi.ubxSpeedResponse(ApiValidator.require(query, "value"));

            // -- 按住向前行／向後行（步態＝.ubx；租約守護，見 WalkCenter）-------------------------
            case "walk/start":
                return walkCenter.startResponse(query);
            case "walk/stop":
                return walkCenter.stopResponse(query);
            case "walk/speed":
                return walkCenter.speedResponse(query);
            case "walk/status":
                return walkCenter.statusResponse();

            // -- ONNX policy（Microduck 式部署；見 PolicyCenter、docs/onnx-policy.md）--------------
            case "policy/list":
                return policyCenter.listResponse();
            case "policy/load":
                return policyCenter.loadResponse(query);
            case "policy/start":
                return policyCenter.startResponse(query);
            case "policy/stop":
                return policyCenter.stopResponse();
            case "policy/beat":
                return policyCenter.beatResponse();
            case "policy/delete":
                return policyCenter.deleteResponse(query);
            case "policy/switch":
                return policyCenter.switchResponse(query);
            case "policy/unload":
                return policyCenter.unloadResponse(query);
            case "policy/period":
                return policyCenter.periodResponse(query);
            case "policy/role":
                return policyCenter.roleResponse(query);
            case "policy/command":
                return policyCenter.commandResponse(query);
            case "policy/status":
                return policyCenter.statusResponse();

            // -- 跌倒自己起身看門狗（app 層，獨立於 policy 會話；見 FallRecoveryCenter）----------
            case "fall/status":
                return fallRecoveryCenter.statusResponse();
            case "fall/set":
                return fallRecoveryCenter.setResponse(query);
            case "fall/recover":
                return fallRecoveryCenter.recoverResponse(query);
            case "fall/reset":
                return fallRecoveryCenter.resetResponse();

            // -- Speech / TTS -----------------------------------------------------------
            // 引擎：僅限 android（唯一會發聲的引擎）。nuance/iflytek
            // 已死 (alpha2services binder 不存在，robot.speech_startTTS 恆回 NOT_INIT)：
            // ApiValidator 直接拒收非 "android" 值。
            case "speech/tts":
                return host.handleSpeechTts(query);
            case "speech/stop":
                return host.handleSpeechStop();

            // Android TTS 語言選擇 - engine 現在只有 android，lang 由 speech/tts_languages
            // 提供的清單選。ui_lang ("zh"/"en") 控制的是 displayName 用哪種語言顯示。
            case "speech/tts_languages":
                return ttsCenter.ttsLanguages(query);

            // Android TTS 引擎選擇 - 機身可能裝了不只一個系統 TTS 引擎 (例如出廠
            // 內建 + Google TTS + SVOX Pico), 這三個 endpoint 供 speech tab 選擇
            // speech/tts 實際用哪個發音。
            case "speech/tts_engines":
                return ttsCenter.ttsEngines();

            case "speech/set_tts_engine":
                return ttsCenter.setTtsEngine(query);

            case "speech/cur_tts_engine":
                return ttsCenter.curTtsEngine();

            // TTS 卡語言選擇的後端 pref (BCP-47 tag，空=沿用引擎
            // 目前語言)。前端 setAndroidTtsLang() 同步寫入；對話管線
            // speakAndroidTts() 優先讀它——一選即時跟。
            case "speech/set_tts_lang":
                return ttsCenter.setTtsLang(query);

            case "speech/cur_tts_lang":
                return ttsCenter.curTtsLang();

            // TTS 卡聲音選擇 (Google TTS 每個語言多把聲)。
            // tts_voices?lang=<BCP-47> 列該語言把聲 (name/locale/network/quality)；
            // set/cur_tts_voice 讀寫選擇 (空=該語言預設聲)。轉引擎/轉語言會清
            // 舊聲。speech/tts 帶 voice 參數即用該聲讀；對話管線自動跟 pref。
            case "speech/tts_voices":
                return ttsCenter.ttsVoices(query);

            case "speech/set_tts_voice":
                return ttsCenter.setTtsVoice(query);

            case "speech/cur_tts_voice":
                return ttsCenter.curTtsVoice();

            // TTS 音高／語速預設值 (1.0＝正常，範圍 0.5–2.0)。speech/tts 無帶
            // pitch／rate 時用；對話管線亦跟。body 在 TtsCenter。
            case "speech/tts_prosody/get":
                return ttsCenter.getTtsProsody();

            case "speech/tts_prosody/set":
                return ttsCenter.setTtsProsody(query);

            // TTS 跟隨 Vosk 開關（語音 tab 手動／自動選擇；body 在 TtsCenter；
            // 薄 delegate，不要在這裡加 logic）。
            case "speech/cur_tts_follow_vosk":
                return ttsCenter.curTtsFollowVosk();

            case "speech/set_tts_follow_vosk":
                return ttsCenter.setTtsFollowVosk(query);

            case "speech/set_mic":
                return micCenter.setMic(query);
            case "speech/set_mic_keep_held":
                return micCenter.setMicKeepHeld(query);
            // 已移除（死 binder）：speech/reset、speech/start_asr、speech/set_voice、
            // speech/set_language、speech/self_interrupt、speech/inject。舊 .xml
            // 程式有用過這幾個的話，匯入那顆會 load 不到，要手動刪了它。
            // -- 語義模擬 (body 在 SemanticCenter；薄 delegate，不要在這裡加 logic) --
            case "speech/semantic_simulate":
                return semanticCenter.semanticSimulateResponse(query);
            // 離線對話「隨機動作」開關（body 在 SemanticCenter；薄 delegate）。
            case "speech/semantic_random_move/get":
                return semanticCenter.randomMoveGet();
            case "speech/semantic_random_move/set":
                return semanticCenter.randomMoveSet(query);
            // 已移除（死 binder）：speech/stop_inject、speech/init_grammar、
            // speech/start_grammar、speech/stop_grammar（iFlytek 離線文法，
            // 恆回 NOT_INIT），以及 speech/get_default_grammar、speech/offline_auto_switch。
            // -- Vosk 離線 ASR (body 在 VoskApi；薄 delegate，不要在這裡加 logic) --
            case "vosk/models":
                return voskApi.voskModels();
            case "vosk/load":
                return voskApi.voskLoad(query);
            case "vosk/status":
                return voskApi.voskStatus();
            case "vosk/start":
                return voskApi.voskStart();
            case "vosk/stop":
                return voskApi.voskStop();
            case "vosk/unload":
                return voskApi.voskUnload();
            case "vosk/download":
                return voskApi.voskDownload(query);
            case "vosk/download_status":
                return voskApi.voskDownloadStatus();
            case "vosk/download_cancel":
                return voskApi.voskDownloadCancel();
            case "vosk/catalog":
                return voskApi.voskCatalog();
            // -- 本地 LLM (MNN-LLM；body 在 LlmApi，薄 delegate) --
            case "llm/models":
                return llmApi.llmModels();
            case "llm/load":
                return llmApi.llmLoad(query);
            case "llm/status":
                return llmApi.llmStatus();
            case "llm/unload":
                return llmApi.llmUnload();
            case "llm/cancel":
                return llmApi.llmCancel();
            case "llm/generate":
                return llmApi.llmGenerate(query);
            case "llm/settings/get":
                return llmApi.llmSettingsGet();
            case "llm/settings/set":
                return llmApi.llmSettingsSet(query);
            case "llm/history/clear":
                return llmApi.llmHistoryClear();
            case "llm/max_tokens/get":
                return llmApi.llmMaxTokensGet();
            case "llm/max_tokens/set":
                return llmApi.llmMaxTokensSet(query);
            case "llm/thinking/get":
                return llmApi.llmThinkingGet();
            case "llm/thinking/set":
                return llmApi.llmThinkingSet(query);
            // -- 舵機 -----------------------------------------------------------------
            case "servo/one":
                return ubxApi.servoOneResponse(query);
            case "servo/all":
                return ubxApi.servoAllResponse(query);
            case "servo/calibrate":
                return ubxApi.servoCalibrateResponse(query);
            case "servo/enable":
                return ubxApi.servoEnableSetResponse(query);
            case "servo/enable/get":
                return ubxApi.servoEnableGetResponse();
            // threshold state 經 sonarCenter 直調。
            case "servo/sonar":
                return sonarCenter.servoSonarResponse(query);
            case "servo/sonar/get":
                return sonarCenter.servoSonarGet();
            case "servo/read":
                return ubxApi.servoReadResponse(query);
            case "servo/read-all":
                return ubxApi.servoReadAllResponse();
            // 絕對角度實際讀取 (cmd 6，與 servo/one 與單位；read/read-all 那個是 trim/偏差)。
            case "servo/angle":
                return ubxApi.servoAngleResponse(query);
            case "servo/angle-restore":
                return ubxApi.servoAngleRestoreResponse(query);
            case "servo/angle-all":
                return ubxApi.servoAngleAllResponse();
            // 回讀角度實際讀取 (cmd 23 / 0x17，PC 工具「讀角度 6」同款；純讀不寫回，實測中)。
            case "servo/back-angle":
                return ubxApi.servoBackAngleResponse(query);
            case "servo/back-angle-all":
                return ubxApi.servoBackAngleAllResponse();
            case "servo/modify-id":
                return ubxApi.servoModifyIdResponse(query);
            case "servo/version":
                return ubxApi.servoVersionResponse(query);
            case "servo/version-all":
                return ubxApi.servoVersionAllResponse();
            case "servo/hardware":
                return ubxApi.servoHardwareResponse(query);
            case "servo/hardware-all":
                return ubxApi.servoHardwareAllResponse();
            // -- 舵機韌體升級（body 在 ServoUpgrade；薄 delegate，不要在這裡加 logic）--
            case "servo/upgrade":
                if (batteryUpgrade.isInProgress()) {
                    return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"battery upgrade in progress\"}");
                }
                return servoUpgrade.servoUpgradeResponse(query);
            case "servo/upgrade/status":
                return servoUpgrade.servoUpgradeStatusResponse();
            case "servo/upgrade/abort":
                servoUpgrade.abort();
                return HttpServer.ApiResponse.ok("{\"ok\":true,\"aborted\":true}");

            // -- PIR (body 在 LedCenter；薄 delegate，不要在這裡加 logic) --
            case "pir/set":
                return ledCenter.pirSetResponse(query);
            case "pir/alert_enabled":
                return ledCenter.pirAlertEnabledResponse(query);
            case "pir/get":
                return ledCenter.pirGetResponse();

            // -- LED（僅限 5 麥克風硬體路徑——伺服器端預設對應） --------------
            // 顏色／亮度／模式值已在真實 5 麥克風硬體上經使用者確認：
            //   color: 1=紅 2=綠 3=藍 4=黃 5=紫 6=青 7=白
            //   brightness: 1 (dimmest) .. 9 (brightest)
            //   preset -> (p5 upTime, p6 downTime, p7 runTime, p8 mode) mapping below.
            //   頭部與眼睛的模式代碼不同——參見 Alpha2RobotApi 的 javadoc。
            case "led/head/set":
                return ledCenter.ledHeadSet(query);
            case "led/eye/set":
                return ledCenter.ledEyeSet(query);
            case "led/head/raw":
                return ledCenter.ledHeadRaw(query);
            case "led/eye/raw":
                return ledCenter.ledEyeRaw(query);
            case "led/state/get":
                return ledCenter.ledStateGet();
            case "led/wifi/set":
                return ledCenter.ledWifiSet(query);
            case "led/pad/set":
                return ledCenter.ledPadSet(query);
            case "led/mute/set":
                return ledCenter.ledMuteSet(query);
            case "led/mouth/set":
                return ledCenter.ledMouthSet(query);
            case "debug/jni/led":
                return ledCenter.debugJniLed(query);
            case "debug/serial/send":
                return ledCenter.debugSerialSend(query);

            // -- 頭部／其他 ---------------------------------------------------------------
            case "head/noise": {
                boolean on = ApiValidator.requireBoolean(query, "on");
                boolean sent = HardwareDirectManager.get(appContext).head().setNoiseReduction(on);
                return MainActivity.codeResponse(MainActivity.directCode(sent));
            }
            // -- 省電／關機（body 在 PowerControl；經胸板／頭板串口，省電跟原廠 robotTakeARest、重開機跟 startRebootSystem，見其 javadoc） --
            case "misc/power_save":
                return PowerControl.powerSaveResponse(appContext, query);
            case "misc/power_off":
                return PowerControl.powerOffResponse(appContext, query);
            case "misc/reboot":
                return PowerControl.rebootResponse(appContext, query);
            // -- UUID (body 在 ChestQuery；薄 delegate，不要在這裡加 logic) --
            case "misc/request_uuid":
                return chestQuery.requestUuidResponse();
            case "misc/set_uuid":
                return chestQuery.setUuidResponse(query);

            // -- 相機：標準 Android 舊版 Camera API，不受 SDK 限制（前後鏡頭索引的特
            // 殊情況見 CameraController）。即時影像透過 GET /stream/camera 以 MJPEG
            // 提供（見 handleStream()），而非經由此 JSON api/ 路徑——持續的 multipart
            // 回應不符合單一 JSON 主體的 ApiResponse 結構。此單張快照端點只會啟動相
            // 機（若尚未在串流），並回傳最近一幀預覽影像，供只想取得一張靜態圖片而不
            // 開啟串流的呼叫端使用。-----------------------
            case "camera/snapshot":
                return cameraApi.snapshot();
            case "camera/snapshot_save":
                return cameraApi.snapshotSave(query);
            case "camera/take_photo_save":
                return cameraApi.takePhotoSave(query);
            // 相簿：/sdcard/DCIM/Alpha2 嘅列表／讀取（可要縮圖）／刪除（網頁相機 tab 相簿 card）
            case "camera/photos":
                return cameraApi.photos(query);
            case "camera/photo":
                return cameraApi.photo(query);
            case "camera/photo_delete":
                return cameraApi.photoDelete(query);
            // 播放機器人自身喇叭發出的「Sirrah」快門提示音（見 playShutterCue() 的
            // javadoc）——由瀏覽器在相機／快照成功後立即呼叫，而不是在瀏覽器內合成點
            // 擊音效。
            case "camera/shutter_sound":
                return cameraApi.shutterSound();
            case "camera/info":
                return cameraApi.info();
            case "camera/fps":
                return cameraApi.fps();
            case "camera/supported_sizes":
                return cameraApi.supportedSizes();
            case "camera/resolution":
                return cameraApi.resolution(query);
            case "camera/zoom":
                return cameraApi.zoom(query);
            // -- 機端錄影 mp4（body 在 VideoCenter，經 CameraApi 薄 delegate；
            // 有聲優先，搶不到麥克風自動轉純畫面；使用者按停為止，不設時長上限）--
            case "camera/video/start":
                return cameraApi.videoStart(query);
            case "camera/video/stop":
                return cameraApi.videoStop();
            case "camera/video/status":
                return cameraApi.videoStatus();
            // -- Android 內置人臉追蹤（body 在 FaceTrackCenter，經 CameraApi 薄 delegate；
            // 純 framework android.media.FaceDetector，零額外依賴，見該類 javadoc）--
            case "face/track/start":
                return cameraApi.faceTrackStart(query);
            case "face/track/stop":
                return cameraApi.faceTrackStop();
            case "face/track/status":
                return cameraApi.faceTrackStatus();
            case "face/track/config":
                return cameraApi.faceTrackConfig(query);
            case "face/track/probe":
                return cameraApi.faceTrackProbe();
            // -- 純 Java 顏色追蹤（body 在 ColorTrackCenter，經 CameraApi 薄 delegate；
            // HSV 閾值＋最大 blob，零額外依賴；與人臉追蹤互斥，start 即停另一邊）--
            case "color/track/start":
                return cameraApi.colorTrackStart(query);
            case "color/track/stop":
                return cameraApi.colorTrackStop();
            case "color/track/status":
                return cameraApi.colorTrackStatus();
            case "color/track/config":
                return cameraApi.colorTrackConfig(query);
            // -- 純 Java 物件追蹤（body 在 ObjectTrackCenter，經 CameraApi 薄 delegate；
            // 用戶框選目標＋模板匹配，零額外依賴；與人臉／顏色追蹤互斥，start 即停另外兩邊）--
            case "object/track/start":
                return cameraApi.objectTrackStart(query);
            case "object/track/stop":
                return cameraApi.objectTrackStop();
            case "object/track/status":
                return cameraApi.objectTrackStatus();
            case "object/track/config":
                return cameraApi.objectTrackConfig(query);
            // -- Walkie-talkie (body 在 MicCenter；薄 delegate，不要在這裡加 logic) --
            case "audio/testtone":
                return micCenter.testTone();
            case "audio/diagnose":
                return micCenter.diagnoseAudio();
            case "audio/play/start":
                return micCenter.playStart();
            case "audio/play/stop":
                return micCenter.playStop();

            // -- 系統鈴聲／通知音效：列出 Android 所知的所有鈴聲（透過
            // RingtoneManager，與上方 findRingtoneByTitle() 以名稱查找「Proxima」／
            // 「Sirrah」所用的機制相同），並編成有編號的清單，讓 Blockly 頁面無需寫
            // 死標題即可提供下拉選單，因為標題會因 OEM／Android 版本而異。「list」回
            // 傳標題與類型；「play」接收編號索引，並透過與 playRingtoneUri() 相同的
            // STREAM_MUSIC MediaPlayer 路徑播放（因此跟隨媒體音量滑桿，而非另外的鈴
            // 聲／通知音量）。-------------------
            case "audio/ringtones/list":
                return ringtoneCenter.ringtonesList(query);
            case "audio/ringtones/play":
                return ringtoneCenter.ringtonesPlay(query);

            // 用 title 查找鈴聲, 不再用 audio/ringtones/list 的 numbered
            // index (見上面 findRingtoneByTitle() 的 javadoc: cursor position 不保證
            // 跨機一致, 因為 RingtoneManager 內部排序邏輯不一定和 adb content query
            // 手動加 --sort 那個排序一樣)。Blockly 頁面現在內嵌一份靜態 title 清單
            // (由實機 adb content query 執行一次抓回來, 見 blockly-actions-data.js
            // 旁邊的 blockly-ringtone-data.js), 選了 title 直接送這個 API, 沿用
            // findRingtoneByTitle() 這個已經被 playStopCue()/playShutterCue() 使用、
            // 驗證過穩健的「查 title 轉 Uri」機制, 完全不用理會 index 排序這個問題。
            case "audio/ringtones/play_by_title":
                return ringtoneCenter.ringtonesPlayByTitle(query);

            // 停止目前正在播放的系統鈴聲/通知聲 (play / play_by_title 兩個
            // endpoint 播放的那個), 對應 Blockly「範例 5」的「停止播放」按鈕。
            case "audio/ringtones/stop":
                return ringtoneCenter.ringtonesStop();

            // -- Local music (/mnt/internal_sd/music/): 用戶自己放在機身的音樂檔,
            // 和上面 audio/ringtones/* 那些系統鈴聲是兩回事, 各自獨立一套 endpoint/
            // MediaPlayer, 詳見 listLocalMusicFiles()/playLocalMusicFile() 的
            // javadoc。"list" 沒有 index (檔案清單會隨用戶自己增減歌曲而變, 不像
            // ringtone 那些系統清單那麼穩定), "play" 直接用檔名 (含副檔名) 選取。
            case "audio/local_music/list":
                return audioCenter.localMusicList();
            case "audio/local_music/play":
                return audioCenter.localMusicPlay(query);
            case "audio/local_music/rename":
                return audioCenter.localMusicRename(query);
            case "audio/local_music/delete":
                return audioCenter.localMusicDelete(query);
            case "audio/local_music/stop":
                youTubeMusic.cancelPendingPlay(); // 仍在 resolve 的 YouTube play 不可以在 stop 之後才開聲
                return audioCenter.localMusicStop();
            case "audio/local_music/status":
                return audioCenter.localMusicStatus();
            case "audio/local_music/seek":
                return audioCenter.localMusicSeek(query);
            case "audio/local_music/volume":
                return audioCenter.localMusicVolume(query);
            case "audio/local_music/spectrum":
                return audioCenter.localMusicSpectrum();
            case "audio/local_music/pause":
                return audioCenter.localMusicPause();
            case "audio/local_music/resume":
                return audioCenter.localMusicResume();

            // -- YouTube Music (免登入 InnerTube search/player；播放重用同一個
            // currentMusicPlayer，所以 status/seek/pause/resume/spectrum/EQ 全部
            // 照用 audio/local_music/*。解析＋loopback proxy 在
            // YouTubeMusicController，這裡只做薄 delegate。) --
            case "audio/youtube/search":
                return youTubeMusic.searchResponse(query);
            case "audio/youtube/browse":
                return youTubeMusic.browseResponse(query);
            case "audio/youtube/settings":
                return youTubeMusic.settingsResponse();
            case "audio/youtube/settings/set":
                return youTubeMusic.settingsSetResponse(query);
            case "audio/youtube/play":
                return youTubeMusic.playResponse(query);
            case "audio/youtube/download":
                return youTubeMusic.downloadResponse(query);
            case "audio/youtube/download/status":
                return youTubeMusic.downloadStatusResponse(query);
            case "audio/youtube/download/cancel":
                return youTubeMusic.downloadCancelResponse(query);
            case "audio/youtube/suggest":
                return youTubeMusic.suggestResponse(query);
            case "audio/youtube/favorites":
                return youTubeMusic.favoritesResponse();
            case "audio/youtube/favorites/toggle":
                return youTubeMusic.favoritesToggleResponse(query);
            case "audio/youtube/lyrics":
                return youTubeMusic.lyricsResponse(query);
            case "audio/youtube/stop":
                return youTubeMusic.stopResponse();
            case "audio/youtube/status":
                return audioCenter.localMusicStatus();

            case "audio/local_music/filler_action/get":
                return audioCenter.fillerActionGet();
            case "audio/local_music/filler_action/set":
                return audioCenter.fillerActionSet(query);

            case "audio/local_music/disco/get":
                return audioCenter.discoGet();
            case "audio/local_music/disco/set":
                return audioCenter.discoSet(query);

            // -- 共用播放器 EQ（body 在 AudioCenter；Equalizer 綁 MediaPlayer
            // session，與 Visualizer 同一生死，本地＋電台共用；薄 delegate）--
            case "audio/local_music/eq/get":
                return audioCenter.musicEqGet();
            case "audio/local_music/eq/set":
                return audioCenter.musicEqSet(query);

            // -- FM/網絡電台 (經 Radio Browser API, radio-browser.info, 動態搜全
            // 世界公開電台 - 見 searchRadioStations()/resolveRadioStation() 的
            // javadoc, 這台機器不再內建任何寫死的電台清單) - "search" 對應
            // self.media.search_radio, "play" 用 resolveRadioStation() 做人類
            // 語言名比對 (先比對 lastRadioSearchResults, 比對不到就直接當新搜尋詞打
            // API)。多加一個 "status" 供前端面板顯示「目前正在播哪個台」用 (電台沒有
            // 檔名那麼直觀, 用戶自己按「轉台」之後有需要知道結果)。這兩個 endpoint
            // 內部會打網路, 和 MCP tool 那邊不與 (那邊有外層 try/catch(Exception)
            // 包住整個 switch), handleApi() 沒有, 所以這裡自己要包一層 try/catch
            // 把 IOException/JSONException 轉成正常的 {"ok":false,...} 回應,
            // 不可以讓 exception 直接飛出 handleApi()。
            case "audio/radio/search":
                return audioCenter.radioSearch(query);
            case "audio/radio/play":
                return audioCenter.radioPlay(query);
            case "audio/radio/play_url":
                return audioCenter.radioPlayUrl(query);
            case "audio/radio/stop":
                return audioCenter.radioStop();
            case "audio/radio/status":
                return audioCenter.radioStatus();
            // -- 網絡電台收藏（機身 SharedPreferences 持久化，見 AudioCenter radioFavorites*） --
            case "audio/radio/favorites/list":
                return audioCenter.radioFavoritesList();
            case "audio/radio/favorites/add":
                return audioCenter.radioFavoritesAdd(query);
            case "audio/radio/favorites/remove":
                return audioCenter.radioFavoritesRemove(query);

            // -- Media volume (body 在 AudioCenter；薄 delegate，不要在這裡加 logic) --
            case "audio/volume/get":
                return audioCenter.systemVolumeGet();
            case "audio/volume/set":
                return audioCenter.systemVolumeSet(query);

            // -- Battery (body 在 DeviceStatus；薄 delegate，不要在這裡加 logic) --
            case "battery/status":
                return deviceStatus.batteryStatus();

            // -- Wi-Fi／藍牙：標準 Android 框架，不受 SDK 限制。-----------
            case "wifi/status":
                return deviceStatus.wifiStatus();
            case "bt/status":
                return deviceStatus.btStatus();

            // -- BT 手柄／鍵盤（body 在 GamepadCenter；薄 delegate，不要在這裡加 logic）--
            // A 端＝機器人直連 HID（物理鍵經 MainActivity 截獲）；gamepad/key／axis
            // 是腳本直調注入（B 端瀏覽器遙控已移除）。全部行同一套分邊映射。
            case "gamepad/status":
                return gamepadCenter.statusResponse();
            case "gamepad/config/get":
                return gamepadCenter.configGetResponse(query);
            case "gamepad/config/set":
                return gamepadCenter.configSetResponse(query);
            case "gamepad/key":
                return gamepadCenter.keyResponse(query);
            case "gamepad/axis":
                return gamepadCenter.axisResponse(query);
            case "gamepad/bt":
                return gamepadCenter.btResponse(query);
            case "gamepad/scan":
                return gamepadCenter.scanResponse();
            case "gamepad/pair":
                return gamepadCenter.pairResponse(query);
            case "gamepad/connect":
                return gamepadCenter.connectResponse(query);
            case "gamepad/unpair":
                return gamepadCenter.unpairResponse(query);
            case "gamepad/input/get":
                return gamepadCenter.inputGetResponse();
            case "gamepad/input/set":
                return gamepadCenter.inputSetResponse(query);

            // -- 帶有簡單布林額外值的機器人服務廣播。--------------------
            // 已移除（假活）：舊 broadcast 版 misc/power_save 與 misc/charge_play ——
            // 純粹發 broadcast 給已不存在的 alpha2services, 回 ok:true 但實際
            // 無效。（misc/power_save 已改為胸板串口 0x40 重新實現，見 PowerControl。）

            // -- Accelerometer (body 在 DeviceStatus；薄 delegate，不要在這裡加 logic) --
            case "accelerometer/set":
                return deviceStatus.accelerometerSet(query);
            case "accelerometer/get":
                return deviceStatus.accelerometerGet();

            // 已移除：service_config/get|set（alpha2services 專用 config，機身已無此
            // 服務，對 open alpha2 無用）。reboot 亦已
            // 移除：App 無 REBOOT 權限 (uid 無 grant，實機 verified 永遠
            // SecurityException)，改做手動重開機提示。
            // （Android 層 reboot 仍不可行；misc/reboot 係另一條路：頭板串口 0x21，跟原廠 startRebootSystem，見 PowerControl。）

            default:
                return unknown("", path);
        }
    }

    // -- /api/system/* + /api/direct/* --

    /**
     * 一個小型命名空間（「/api/system/...」），用於與機器人 AIDL 介面本身無
     * 關的事項。
     */
    public HttpServer.ApiResponse handleSystemApi(String path, Map<String, String> query, String method, String body,
            Map<String, String> headers) {
        switch (path) {
            // 一次搜齊機器資料（lynx 年代 sys/* 七連發的 pure-direct 版，一個回包齊完，
            // 慢 query 各 1.5s 上限）。batteryFw 讀胸 cmd 57（V352 POWER_INFO；
            // 沒有回覆時 null，如實缺席）；電量/充電走胸板 0x80 CHEST_SEND_POWER
            // （Android battery 只作 fallback，見 DeviceStatus）。micFw（原廠叫
            // 「MIC 固件」，其實是 ro.hardware.version）一起帶埋——alpha2_10005 =
            // Lynx 5mic／alpha2_10002 = 舊款。
            case "discover": {
                String appVer = "?";
                try {
                    appVer = appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0).versionName;
                } catch (Exception ignored) {
                }
                String chestFw;
                try {
                    chestFw = chestQuery.queryFirmwareVersion(1500);
                } catch (Exception e) {
                    chestFw = null;
                }
                String batteryFw;
                try {
                    batteryFw = chestQuery.queryBatteryVersion(1500);
                } catch (Exception e) {
                    batteryFw = null;
                }
                String chestUuid;
                try {
                    chestUuid = chestQuery.queryRobotUuid(1500);
                } catch (Exception e) {
                    chestUuid = null;
                }
                int[] pose = ubxPlayer.pose();
                StringBuilder sb = new StringBuilder("{\"ok\":true,");
                sb.append("\"app\":{\"package\":\"").append(MainActivity.jsonSafe(appContext.getPackageName())).append("\",")
                        .append("\"version\":\"").append(MainActivity.jsonSafe(appVer)).append("\",")
                        .append("\"panel\":\"http://").append(MainActivity.jsonSafe(deviceStatus.getWifiIp())).append(":")
                        .append(HttpServer.PORT).append("/\"},");
                sb.append("\"robot\":{\"micFw\":\"").append(MainActivity.jsonSafe(SysProps.hardwareVersion())).append("\",")
                        .append("\"chestFw\":").append(chestFw != null ? "\"" + MainActivity.jsonSafe(chestFw) + "\"" : "null").append(",")
                        .append("\"batteryFw\":").append(batteryFw != null ? "\"" + MainActivity.jsonSafe(batteryFw) + "\"" : "null").append(",")
                        .append("\"chestUuid\":").append(chestUuid != null ? "\"" + MainActivity.jsonSafe(chestUuid) + "\"" : "null").append(",")
                        .append("\"chestAvailable\":").append(directChestReady()).append(",")
                        .append("\"headerAvailable\":").append(directHeaderReady()).append("},");
                sb.append("\"power\":{\"level\":").append(deviceStatus.getBatteryLevel()).append(",")
                        .append("\"scale\":").append(deviceStatus.getBatteryScale()).append(",")
                        .append("\"charging\":").append(deviceStatus.isBatteryCharging()).append(",")
                        .append("\"status\":\"").append(MainActivity.jsonSafe(deviceStatus.getBatteryStatus())).append("\",")
                        .append("\"tempBeyond\":").append(deviceStatus.getTempBeyond()).append(",")
                        .append("\"source\":\"").append(MainActivity.jsonSafe(deviceStatus.getBatterySource())).append("\"},");
                sb.append("\"sensors\":{\"sonarCm\":").append(sensorState.getSonarDistanceCm()).append(",")
                        .append("\"sonarThresholdCm\":").append(sensorState.getSonarThreshold()).append(",")
                        .append("\"pir\":").append(sensorState.getPirTriggeredState()).append("},");
                sb.append("\"servo\":{\"poseKnown\":").append(pose != null);
                if (pose != null) {
                    sb.append(",\"angles\":[");
                    for (int i = 0; i < pose.length; i++) {
                        if (i > 0) sb.append(',');
                        sb.append(pose[i]);
                    }
                    sb.append("]");
                }
                sb.append("}}");
                return HttpServer.ApiResponse.ok(sb.toString());
            }
            // -- 實驗 tab 面板 token 認證（見 PanelAuth：opt-in，預設關＝全開；
            // status/verify 永遠開放，set/clear 啟用中要舊值證明（current 或 Bearer）） --
            case "auth/status":
                return PanelAuth.status(appContext);
            case "auth/set":
                return PanelAuth.set(appContext, query, headers);
            case "auth/clear":
                return PanelAuth.clear(appContext, query, headers);
            case "auth/verify":
                return PanelAuth.verify(appContext, query, headers);
            // ---------------- 本地音樂播放 ----------------
            // "/api/system/music/..." - 播放機身 SD 卡裡面 (/sdcard/Music 等) 已有的
            // 音樂檔, 經由 MusicController (standard android.media.MediaPlayer,
            // STREAM_MUSIC 由機器人了叭輸出) 播放, 和 AIDL 機器人 API 完全無關,
            // 所以放在 system 這個 namespace 底下, 和 camera/audio-testtone 那類
            // 純硬體功能看齊。

            case "music/list": {
                java.util.List<MusicController.Track> tracks = musicController.listTracks();
                StringBuilder sb = new StringBuilder();
                sb.append("{\"ok\":true,\"tracks\":[");
                for (int i = 0; i < tracks.size(); i++) {
                    if (i > 0) sb.append(",");
                    MusicController.Track t = tracks.get(i);
                    sb.append("{\"path\":\"").append(MainActivity.jsonSafe(t.path)).append("\",")
                      .append("\"name\":\"").append(MainActivity.jsonSafe(t.name)).append("\",")
                      .append("\"sizeBytes\":").append(t.sizeBytes).append("}");
                }
                sb.append("]}");
                return HttpServer.ApiResponse.ok(sb.toString());
            }

            case "music/play": {
                final String p = ApiValidator.require(query, "path");
                return musicOp(new MusicOp() { @Override public String run() { return musicController.play(p); } });
            }

            case "music/pause": {
                return musicOp(new MusicOp() { @Override public String run() { return musicController.pause(); } });
            }

            case "music/resume": {
                return musicOp(new MusicOp() { @Override public String run() { return musicController.resume(); } });
            }

            case "music/stop": {
                return musicOp(new MusicOp() { @Override public String run() { return musicController.stop(); } });
            }

            case "music/seek": {
                final int ms = ApiValidator.requireInt(query, "ms");
                return musicOp(new MusicOp() { @Override public String run() { return musicController.seekTo(ms); } });
            }

            case "music/volume": {
                final int pct = ApiValidator.requireVolumePercent(query, "percent");
                return musicOp(new MusicOp() { @Override public String run() { return musicController.setVolume(pct); } });
            }

            case "music/status": {
                MusicController.Status s = musicController.status();
                return HttpServer.ApiResponse.ok("{\"ok\":true,"
                        + "\"hasTrack\":" + s.hasTrack + ","
                        + "\"playing\":" + s.playing + ","
                        + "\"prepared\":" + s.prepared + ","
                        + "\"path\":" + (s.path != null ? "\"" + MainActivity.jsonSafe(s.path) + "\"" : "null") + ","
                        + "\"positionMs\":" + s.positionMs + ","
                        + "\"durationMs\":" + s.durationMs + "}");
            }

            default:
                return unknown("system", path);
        }
    }

    public HttpServer.ApiResponse handleDirectApi(String path, Map<String, String> query, String method, String body) {
        if (localServices == null) {
            return HttpServer.ApiResponse.error("direct not initialized");
        }
        switch (path) {
            case "status": {
                boolean direct = localServices.isDirectActive();
                boolean chest = false, head = false;
                try { chest = localServices.isDirectActive() && HardwareDirectManager.get(appContext).chest().isAvailable(); } catch (Exception ignore) {}
                try { head = HardwareDirectManager.get(appContext).head().isAvailable(); } catch (Exception ignore) {}
                return HttpServer.ApiResponse.ok("{\"ok\":true,\"direct\":" + direct + ",\"chest\":" + chest + ",\"head\":" + head + "}");
            }
            case "servo/one": {
                int id = ApiValidator.requireIntRange(query, "id", ApiValidator.SERVO_ID_MIN, ApiValidator.SERVO_ID_MAX);
                int angle = ApiValidator.requireIntRange(query, "angle", ApiValidator.SERVO_ANGLE_MIN, ApiValidator.SERVO_ANGLE_MAX);
                int time = ApiValidator.optionalIntRange(query, "time", ApiValidator.SERVO_TIME_MIN_MS, ApiValidator.SERVO_TIME_MAX_MS, 500);
                // cmd05 單發（官方 tuner 實測本機可動），見 servoSendOneCode。
                return ubxApi.servoSendOne(id, angle, time);
            }
            case "servo/all": {
                int[] arr = ApiValidator.requireAngles20(query);
                int time = ApiValidator.optionalIntRange(query, "time", ApiValidator.SERVO_TIME_MIN_MS, ApiValidator.SERVO_TIME_MAX_MS, 500);
                // setAllServos 按版本：2-mic 官方 cmd52／5-mic cmd03。
                boolean sent = HardwareDirectManager.get(appContext).chest().setAllServos(arr, (short) time);
                if (!sent) return HttpServer.ApiResponse.error("direct not ready");
                ubxPlayer.notePose(arr);
                return HttpServer.ApiResponse.okTrue();
            }
            case "sonar/config": {
                int cm = ApiValidator.requireIntRange(query, "distance", 0, 100);
                // V352 下限 30cm：狀態同送出值都用實際生效值，同 servo/sonar 一致。
                int effectiveCm = com.ubtechinc.alpha.hardware.DirectChestController.effectiveSonarCm(cm);
                sensorState.applySonarThreshold(effectiveCm);
                boolean ok = HardwareDirectManager.get(appContext).chest().configureSonar(effectiveCm);
                return HttpServer.ApiResponse.okBool(ok);
            }
            case "led/head": {
                int color = ApiValidator.optionalInt(query, "color", 3);
                Integer modeOpt = ApiValidator.optionalInteger(query, "mode");
                int mode = modeOpt != null ? modeOpt.intValue() : 0;
                boolean ok = localServices.ledHead(color);
                // 也嘗試以模式直接處理
                if (modeOpt != null) ok = DirectLedController.setHead5Mic(color, 9, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, mode);
                return HttpServer.ApiResponse.okBool(ok);
            }
            case "led/off": {
                boolean ok = localServices.ledOff();
                return HttpServer.ApiResponse.okBool(ok);
            }
            case "led/mouth": {
                int sp = ApiValidator.optionalInt(query, "breathe", 500);
                boolean ok = localServices.ledMouthBreathe(sp);
                return HttpServer.ApiResponse.okBool(ok);
            }
            // Ubx 直播（與 /api/alpha2/ubx/* 與 helper；搶佔式：播新自動停舊）。
            case "ubx/list":
                return ubxApi.ubxListResponse();
            case "ubx/play":
                return ubxApi.ubxPlayResponse(ApiValidator.optionalNullable(query, "name"),
                        ApiValidator.optionalNullable(query, "path"));
            case "ubx/speed":
                return ubxApi.ubxSpeedResponse(ApiValidator.require(query, "value"));
            case "ubx/stop":
                return ubxApi.ubxStopResponse();
            case "ubx/status":
                return ubxApi.ubxStatusResponse();
            default:
                return unknown("direct", path);
        }
    }

    /** Activity 收工：關掉 YouTube audio proxy 的 loopback server／worker threads。 */
    public void shutdown() {
        try {
            youTubeMusic.shutdown();
        } catch (Throwable ignored) {
        }
    }

}



