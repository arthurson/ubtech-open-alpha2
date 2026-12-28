> ⚠ ARCHIVED：此文件只適合 beta3；beta4（pure-direct）起已無用，詳見同目錄 README.md。
>
# Alpha2Services AIDL 參考手冊

`com.ubtechinc.alpha2serverlib.aidlinterface` 這個 package 底下的 **17 個 AIDL interface**（+1 個自訂 Parcelable：`ASRRecord`）的完整用法，專門對應機身實際安裝的 **Alpha2Services v1.1.7.3.20（20170918171435-5mic）**。全部方法順序和簽名已經對照這個版本反編譯出來的 `Stub.onTransact()` 驗證過。當中 `disableActionPlay`、`isActioning`、整個 `IAlpha2BlueToothSerialPortService`、`ISpeechInterface` 裡面的 `setStartEarLed`／`startSpeechNoWakeup`／`disableTTSPause`／`startLocalFunction`／`registerReplayContentListener` 這幾個是 v1.1.7.3.20 專屬方法（下文個別標註 ⭐）。

> **AIDL 基本規則**：方法在 `.aidl` 裡面的**宣告順序**決定了 Binder transaction id（由 0 開始逐個編號）。順序錯了、少了、或者參數個數錯了，call 不會立刻報錯，而是會**靜靜地讀錯位**（讀多了/少了 bytes），讓之後所有欄位都讀錯——這是最危險的 bug 類型，所以千萬不要自己憑感覺改順序或者刪方法。

---

## 目錄

按用途分成 7 組：

1. [語音（Speech）](#1-語音-speech) —— `ISpeechInterface` 和它的 6 個 callback/data interface
2. [動作（Action）](#2-動作-action) —— `IAlphaActionService` 和它的 2 個 callback interface
3. [序列埠 / LED / 藍牙](#3-序列埠--led--藍牙) —— `IAlpha2SerialPortService`、`IAlpha2BlueToothSerialPortService`、`IAlpha2SerialPortRcvClient`
4. [自訂訊息（XMPP）](#4-自訂訊息-xmpp) —— `IAlpha2XmppListener`、`IAlpha2XmppCallBack`
5. [`sendCommand` 序列埠 Command Byte 完整表](#5-sendcommand-序列埠-command-byte-完整表) —— 胸口／頭部 MCU 用的底層 command byte，`sendCommand()` 這個 AIDL method 之下再一層的 wire protocol
6. [`Alpha2RobotApi` 高層 wrapper 行為備忘](#6-alpha2robotapi-高層-wrapper-行為備忘) —— error code 語意、bind 時序、engine 切換的已知後果等，call 這份 SDK 之前要知道的實戰細節
7. [相關但不是 AIDL 的普通 Broadcast Intent](#7-相關但不是-aidl-的普通-broadcast-intent) —— PIR／sonar／mute 鍵等事件實際上是經 `Context.sendBroadcast()`／`registerReceiver()`，不是 Binder call，看這裡才不會和 AIDL 混淆


---

## 1. 語音（Speech）

### 1.1 `ISpeechInterface` —— 主介面

**Bind action**（`Intent` + `setPackage("com.ubtechinc.alpha2services")`）：

| Action 常數 | 字串值 | 用途 |
|---|---|---|
| `Alpha2Intent.ALPHA_SPEECH_MAIN_SERVER` | `com.ubtechinc.services.SpeechServices` | 通用別名，由機身韌體決定實際綁去邊個引擎 |
| `Alpha2Intent.ALPHA_NUANCE_SPEECH_MAIN_SERVER` | `com.ubtechinc.services.NuanceSpeeckServices` | 直接綁 Nuance 引擎（英文） |
| `Alpha2Intent.ALPHA_IFLYTEK_SPEECH_MAIN_SERVER` | `com.ubtechinc.services.IflytekSpeeckServices` | 直接綁 iFlytek（訊飛）引擎（中文） |

SDK 裡面 `Alpha2SpeechMainServiceUtil` 已經包裝了這個 bind 流程，一般不用自己叫 `bindService`。

**完整方法清單**（依 `.aidl` 宣告順序 = transaction id 順序）：

| # | 方法 | 參數 | 用途 |
|---|---|---|---|
| 0 | `registerSpeechCallBackListener` | `ISpeechCallBackListener callBack` | 註冊接收 ASR 結果／TTS 播放完畢通知的 listener。回傳 session id（`int`） |
| 1 | `unRegisterSpeechCallBackListener` | `ISpeechCallBackListener callBack` | 取消註冊 |
| 2 | `onSpeech` | `listener, String text` | ⚠️ **2026-08 logcat 覆核推翻舊結論**：之前以為「文字直接注入到語意理解層，不經真正麥克風／ASR」，但實測（`logcat_2026-08-01_13-19-46.txt`，經 `Alpha2RobotApi.speech_startRecognized()` 呼叫）顯示 `SpeechServiceImpl.onSpeech()` 在這台機的實際行為是**直接將傳入的 `text` 用 TTS 讀出來**——logcat 見到 call 完立刻 `SpeechManager` 印 `ttsIsSpeaking:false language: text = stand up`，接著 `start tts play` → `IflytekTTS` 真的讀出「stand up」這句話，全程沒有任何辨識/語意理解相關的 callback 或 event 觸發。也就是說這個 method 在這個 firmware 版本上根本不是「假裝聽到某句話」的辨識模擬入口，而是一個側門 TTS：**傳入的文字會被讀出來，而不是被拿去辨識**。SDK 標這個 method `@Deprecated` 很可能就是因為這個名不副實的行為。想測試「辨識」相關功能（ASR/NLU/grammar），這個 method 不可靠，應該用 `initSpeechGrammar`/`startSpeechGrammar`（第 9、10 項，要切去 iFlytek binding）或者 `onTextUnderstand`（第 8 項，已知打不通，見下） |
| 3 | `onStopSpeech` | `listener` | 停止上面第 2 項 `onSpeech` 觸發的東西（實測是停止 TTS 讀出，不是停止「模擬輸入辨識」——見第 2 項 2026-08 覆核） |
| 4 | `onPlay` | `listener, String text, String strVoiceName, String language, int priority` | 播 TTS，**低優先級**（不會打斷正在播放的東西）。`priority` **恆用 `0`**——`Alpha2SpeechMainServiceUtil.onPlay()` 內部無論 `isTip` 是 true/false 都寫死傳 `0`，這是機身側 `SpeechServiceImpl` 自己內部 boolean-flag call 傳過來那個預設值，未見過任何 caller 傳其他數值，可以當它是固定安全值，不用自己另外試 |
| 5 | `onPlayHigh` | 同 `onPlay` | 播 TTS，**高優先級**（會打斷正在播放的東西）。`priority` 同上，恆用 `0` |
| 6 | `onStopPlay` | `listener` | 停止 TTS 播放 |
| 7 | `setWakeState` | `boolean onWake` | ⚠️ **不是「開始聆聽」**！這個只是將 mic 擁有權在 app 和 alpha2services 之間轉手：`true` = **app 拿回 mic**（釋放給 app），`false` = **交還給機械人**。內部行為是將 ASR 引擎設為 idle 和 destroy 現有 recognition session，**不會主動觸發辨識**（詳見下面「重要行為」） |
| 8 | `onTextUnderstand` | `String strText, IAlphaTextUnderstandListener listener` | 對一段文字做語意理解（NLU），不經語音 |
| 9 | `initSpeechGrammar` | `String strGrammar, ISpeechGrammarInitListener listener` | 初始化語法式（受限詞彙）辨識規則。**引擎分野**：`NuanceServiceImpl.initSpeechGrammar()`／`startSpeechGrammar()` 兩個都是完全未實作的空 stub（method body 只有一句 `return-void`），Nuance binding 之下這兩個 call **必然靜靜地打不通**；`IflytekServiceImpl` 的同名 method 有真身實作，會真正建立 `com.iflytek.cloud.SpeechRecognizer`。要試這組 API 必須先用 `speech_switchEngine()` 切去 iFlytek binding，否則注定打不通。`strGrammar` 的期望格式（JSON？純文字詞彙表？逗號分隔？）在 `IflytekServiceImpl` 反編譯出來的 code 見到只是被存成一個字串再傳入 `SpeechRecognizer` 初始化流程，確實語法格式未反查到 |
| 10 | `startSpeechGrammar` | `ISpeechGrammarListener listern` | 開始語法式辨識（注意：原廠 `.aidl` 這個參數名就是打錯字 `listern`，不要自己「修正」它，會撞到 codegen）。同上，Nuance binding 底下是空 stub。SDK 側 `Alpha2SpeechMainServiceUtil.startSpeechGrammar()` 實際傳 `null` 做 AIDL listener，結果改由 grammar 結果轉發經 `registerSpeechCallBackListener` 那條 `onCallBack` callback 送回（見 1.2 `onCallBack` 的 `type` 用途說明），不是直接用這個方法傳入的 listener |
| 11 | `stopSpeechGrammar` | — | 停止語法式辨識 |
| 12 | `stopSpeechAndEnterIdleMode` | — | 停止所有語音活動，入 idle |
| 13 | `setRecognizedLanguage` | `String strLanguage` | 設定辨識語言，`"zh_cn"` / `"en_us"`。⚠️ **這是 advisory-only**：在這台機的 firmware 上，不會真正切換 active engine（見下面「引擎選擇」段落）——`zh_cn`/`en_us` 只是傳給 active engine 的語言提示，不保證 active engine 本身是不是 iFlytek/Nuance |
| 14 | `setVoiceName` | `String strVoiceName` | 設定 TTS 聲音（只有 iFlytek 命名聲音才有效） |
| 15 | `onEnglishUnderstand` | `IAlphaEnglishUnderstandListener listener` | 註冊英文語意理解 listener |
| 16 | `setEnglishOfflineListener` | `IAlphaEnglishOfflineUnderstandListener listener` | 註冊離線英文語意理解 listener |
| 17 | `setSelfInterrupt` | `boolean isInterrupt` | 開關「自我打斷」（機械人說話中途被人講話打斷，中文限定） |
| 18 | `setStartEarLed` | — | ⭐ **1.1.7.3.20 專屬方法**——觸發耳朵 LED 的 wake 效果（無參數） |
| 19 | **`startSpeechNoWakeup`** | `ISpeechCallBackListener listener` | ⭐ **1.1.7.3.20 專屬方法**。⚠️ **名不副實**：實測（`logcat_2026-07-02_13-38-32.txt`）顯示這個只是將 speech engine 撥入內部 `SPEECH_STATE_WAKEUP` 狀態（`SpeechManager "what:3"`, `IflytekWakeUp5mic.startRecording`），**真正的辨識**（`IflyteckASR5mic "startSpeechASR type:0"`, `"Listening..."`）**還要等硬體 `MicArray wakeup` 獨立觸發，實測相隔 ~20 秒**。結果經傳入的 `listener`（一般就傳回 `registerSpeechCallBackListener` 那個）的 `onCallBack` 送回來。這個測試是在 Nuance binding 底下做的，iFlytek binding 底下行為未同步驗證 |
| 20 | `disableTTSPause` | `boolean disable` | ⭐ **1.1.7.3.20 專屬方法**——控制 TTS 播放中途暫停行為 |
| 21 | `startLocalFunction` | `String strFunction` | ⭐ **1.1.7.3.20 專屬方法**——觸發機身本地功能（具體接受什麼字串未反查） |
| 22 | `registerReplayContentListener` | `IReplaySpeechCallback listener` | ⭐ **1.1.7.3.20 專屬方法**——註冊接收「回放」語音記錄（`ASRRecord`），見 [1.7](#17-ireplayspeechcallback--asrrecord) |

**重要行為**：

`speech_SetMIC(true)`（對應 `setWakeState(true)`）**不會觸發辨識**——它只是轉 mic 擁有權，不會讓機械人自己開始聆聽。用 `startSpeechNoWakeup` 可以更早將 engine 撥入 wake-word-receptive 狀態，但都不是「立刻聽到」（見上面 #19）。

`setWakeState` 的 `onWake` 參數方向（實測 logcat 驗證，非憑參數名推斷）：app 自己開 `AudioRecord`/`AudioTrack` 之前一定要先 call `setWakeState(true)`，不然就會撞到 `status -38`（`AudioPolicyManager: "startInput failed: other input already started"`）和 `AudioTrack` `STATE_UNINITIALIZED`——也就是說 `alpha2services` 那時還握著 mic/audio hardware，`setWakeState(true)` 才是將硬體**釋放給 app** 的 call；`false` 才是交還給機械人。

**引擎選擇（Nuance／iFlytek）**：

這台機透過通用別名 `ALPHA_SPEECH_MAIN_SERVER`（由機身韌體自己決定路由）綁定的時候，預設走到 Nuance。`Alpha2SpeechMainServiceUtil` 提供一個 5 參數 constructor，可以直接傳 `Alpha2Intent.ALPHA_NUANCE_SPEECH_MAIN_SERVER` 或 `Alpha2Intent.ALPHA_IFLYTEK_SPEECH_MAIN_SERVER`，強制綁到指定引擎，繞過通用別名的自動路由。`Alpha2RobotApi` 對應暴露 `initSpeechApi(..., String speechServiceAction)` 這個 overload、和 `speech_switchEngine(...)`（runtime 重新綁定），App 側有 `speech/set_asr_engine` API 和 UI「切換引擎」鍵，可以直接綁 iFlytek 觸發中文辨識。

**⚠️ Direct-engine binding 會讓 TTS session 壞死**：`speech_switchEngine()` 直接綁 `ALPHA_NUANCE_SPEECH_MAIN_SERVER`／`ALPHA_IFLYTEK_SPEECH_MAIN_SERVER`，**一 rebind 就會讓機身系統進程（`com.ubtechinc.alpha2services`）裡面的 TTS session 啞掉**——`onPlay`/`onPlayHigh` 仍然回 `API_ERROR_SUCCEED`（Binder call 本身沒拋 `RemoteException`），但完全看不到後續的 `SpeechServiceImpl`/`IflytekTTS`/`onTTsStart` log，也就是說這個 call 打到一個已經死掉的 session, 一直要重開機才能回到正常。

因為這個原因，`Alpha2RobotApi` 將 TTS 和 ASR 分開兩條**獨立**的 binding：TTS 永遠只用 `mSpeechServiceUtil`（一開機用通用 `ALPHA_SPEECH_MAIN_SERVER` 綁一次，永遠不再 release/rebind）；`speech_switchEngine()` 用另一個獨立欄位 `mAsrServiceUtil` 做 direct-engine binding，`startSpeechNoWakeup`/`setRecognizedLanguage`/grammar 三類 ASR 專屬 call 會跟著 `currentAsrTarget()`（未切換過用 `mSpeechServiceUtil`，切換了就用 `mAsrServiceUtil`）自動選。**引擎切換之後，TTS 不會啞**（因為 TTS binding 一早已經和 ASR binding 分開）；`mAsrServiceUtil` 這條 binding 本身如果撞到同一種病灶，只會影響到 ASR 這邊的 call，不會連累到 TTS。

`speech_resetToIdle()`（call AIDL transaction #12 `stopSpeechAndEnterIdleMode`，用回沒壞過的 `mSpeechServiceUtil` binding 去 call）是試驗性的重置入口，想看看叫不叫得回那個死掉的 session、不用整台機重開機——**這個方法本身未在真機驗證過是否真的解決得到問題**，如果沒效就還要重開機。

**典型用法（觸發一次手動辨識）**：

```java
// 1. 揀語言／引擎
robot.speech_setRecognizedLanguage("zh_cn");   // iFlytek，或 "en_us" 用 Nuance

// 2. 直接開始聆聽（不用等 wake word）
robot.speech_startSpeechNoWakeup();

// 3. 結果經 IAlpha2SpeechClientListener.onServerCallBack(String text) 送回來
//    （這個已經在 Alpha2RobotApi.initSpeechApi() 那時 wire 好）
```

---

### 1.2 `ISpeechCallBackListener` —— ASR／TTS 結果 callback

由 app 實作，傳給 `registerSpeechCallBackListener` / `startSpeechNoWakeup`。

| 方法 | 參數 | 用途 |
|---|---|---|
| `onCallBack` | `int type, String text` | 辨識結果／中間狀態回報，`text` 是辨識出來的文字。`type` 的用途：`Alpha2SpeechMainServiceUtil.SpeechCallBackListenerImpl.onCallBack()` 裡面，如果目前有一個 grammar listener 已註冊（也就是剛剛 call 過 `startSpeechGrammar`），這個 callback 會直接當**語法辨識結果**處理，將 `type`／`text` 轉發成 `onSpeechGrammarResult(strResultType, strResult)` 的兩個對應參數（`type`→`strResultType`、`text`→`strResult`）；沒有 grammar listener 時才當普通 ASR 結果，`text` 轉發去 `onServerCallBack`。也就是說 `onCallBack` 這一個 callback 同時擔任「普通 ASR 結果」和「grammar 辨識結果」兩種用途，由呼叫端有沒有註冊著 grammar listener 決定怎麼解讀，不是由 `type` 數值本身決定 |
| `onPlayEnd` | `boolean isEnd` | TTS 播放完畢通知 |

---

### 1.3 `IAlpha2SpeechClientListener` —— app 對外暴露的 speech listener

SDK 裡面 `Alpha2RobotApi.initSpeechApi()` 接受這個 listener，將 `ISpeechCallBackListener.onCallBack` 轉發過來。

| 方法 | 參數 | 用途 |
|---|---|---|
| `onServerCallBack` | `String text` | ASR 辨識結果文字（最終落到你手上那個） |
| `onServerPlayEnd` | `boolean isEnd` | TTS 播放完畢 |

**用法**：

```java
robot.initSpeechApi(new IAlpha2RobotClientListener() {
    @Override
    public void onServerCallBack(String text) {
        // 呢度攞到辨識文字
    }
    @Override
    public void onServerPlayEnd(boolean isEnd) { ... }
});
```

---

### 1.4 `IAlphaTextUnderstandListener` —— 文字語意理解結果

配合 `ISpeechInterface.onTextUnderstand()` 用。

| 方法 | 參數 | 用途 |
|---|---|---|
| `onAlpha2UnderStandError` | `int nErrorCode` | 理解失敗 |
| `onAlpha2UnderStandTextResult` | `String strResult` | 理解結果（通常係 JSON） |

---

### 1.5 `IAlphaEnglishUnderstandListener` / `IAlphaEnglishOfflineUnderstandListener`

配合 `onEnglishUnderstand()` / `setEnglishOfflineListener()` 用，兩個 interface 結構一樣，分別對應線上／離線英文理解引擎。

| 方法 | 參數 | 用途 |
|---|---|---|
| `onAlpha2EnglishUnderstandResult` / `onAlpha2EnglishOfflineUnderstandResult` | `String strResult` | 理解結果 |

---

### 1.6 `ISpeechGrammarInitListener` / `ISpeechGrammarListener`

配合語法式（受限詞彙）辨識用（`initSpeechGrammar` / `startSpeechGrammar`）。

**`ISpeechGrammarInitListener`**：

| 方法 | 參數 | 用途 |
|---|---|---|
| `speechGrammarInitCallback` | `String grammarID, int nErrorCode` | 語法初始化完成回報 |

**`ISpeechGrammarListener`**：

| 方法 | 參數 | 用途 |
|---|---|---|
| `onSpeechGrammarResult` | `String strResultType, String strResult` | 語法辨識命中結果 |
| `onSpeechGrammarError` | `int nErrorCode` | 辨識錯誤 |

---

### 1.7 `IReplaySpeechCallback` + `ASRRecord`

配合 `ISpeechInterface.registerReplayContentListener()` 用——⭐ 1.1.7.3.20 專屬（`.aidl` + `ASRRecord.java`）。用途看名字應該是接收機械人內部記錄下的語音辨識歷史記錄（「回放」）。

**`IReplaySpeechCallback`**：

| 方法 | 參數 | 用途 |
|---|---|---|
| `onRelpayContent` | `in ASRRecord record`（注意方法名本身是原廠打錯字 `Relpay`，不是 `Replay`，不要自己改） | 送一筆歷史語音記錄過來 |

**`ASRRecord`**（自訂 Parcelable，7 個欄位，順序和型別已由 `writeToParcel`/`readFromParcel` bytecode 驗證）：

| 欄位（getter/setter） | 型別 | 語意來源 |
|---|---|---|
| `getExtra1()` / `setExtra1()` | `String` | ⚠️ 沒找到語意來源，字面順序上是第一個欄位 |
| `getRecordId()` / `setRecordId()` | `String` | 對應機身內部 `ReplaySpeechRcord.getRecordId()` |
| `getMsgLanguage()` / `setMsgLanguage()` | `String` | 對應 `ReplaySpeechRcord.getMsgLanguage()` |
| `getContent()` / `setContent()` | `String` | 對應 `ReplaySpeechRcord.getContent()`——這個應該就是辨識出來的文字內容 |
| `getContentLinks()` / `setContentLinks()` | `String` | 對應 `ReplaySpeechRcord.getContentLinks()` |
| `getLabelId()` / `setLabelId()` | `int` | 對應 `ReplaySpeechRcord.getLabelId()` |
| `getExtra2()` / `setExtra2()` | `String` | ⚠️ 沒找到語意來源，字面順序上是最後一個欄位 |

> `extra1`／`extra2` 這兩個名是中性佔位命名，不是原廠語意。Wire format（順序／型別）保證和機身一致，但這兩個欄位實際裝著什麼要留意實測。

---

## 2. 動作（Action）

### 2.1 `IAlphaActionService` —— 主介面

**Bind action**：`Alpha2Intent.ALPHA_ACTION_SERVER` = `com.ubtechinc.services.AlphaActionServices`

| # | 方法 | 參數 | 用途 |
|---|---|---|---|
| 0 | `registerActionClient` | `IAlphaActionClient client` | 註冊接收「動作播放完畢」通知的 listener，回傳 session id |
| 1 | `unRegisterActionClient` | `client` | 取消註冊 |
| 2 | `playActionFile` | `String strActionFile` | 播放一個動作檔案（`.act` 之類，看檔案路徑） |
| 3 | `playActionName` | `String strActionName` | 用名稱播放一個內建動作 |
| 4 | `stopActionPlay` | — | 停止當前動作播放 |
| 5 | `onEventHandlerTrigger` | `int nEventType, in byte[] param` | 觸發某個事件處理（具體事件類型未反查） |
| 6 | `isCompleted` | — | 查詢動作是否播放完畢 |
| 7 | `getActionList` | `IAlphaActionListListener listener` | 取回機身內建動作清單（透過 callback 送回） |
| 8 | `disableActionPlay` | `boolean disable` | ⭐ **1.1.7.3.20 專屬方法**——開關動作播放功能 |
| 9 | `isActioning` | — | ⭐ **1.1.7.3.20 專屬方法**——查詢機械人是否正在做動作 |

---

### 2.2 `IAlphaActionClient`

| 方法 | 參數 | 用途 |
|---|---|---|
| `onActionStop` | `String strActionFileName` | 通知某個動作檔案播放完畢／停止 |

### 2.3 `IAlphaActionListListener`

| 方法 | 參數 | 用途 |
|---|---|---|
| `onGetActionList` | `String list` | 動作清單（單一編碼字串——格式見下） |

**Wire format**：整個 `list` 用 `"##"` 分隔成一串扁平的欄位，**每 4 個欄位一組**，對應一個動作：

```
id##type##中文名##英文名##id##type##中文名##英文名## ...
```

也就是 `fields.length % 4 == 0`，第 `i` 個動作的四個欄位在 `fields[4*i]`（id）、`fields[4*i+1]`（type）、`fields[4*i+2]`（中文名）、`fields[4*i+3]`（英文名）。這個 parser 已經在 `AlphaActionServiceUtil.ActionListListenerImpl.onGetActionList()` 實作了（`.split("##")` + 逐 4 個一組讀），`app_client` 側的 `IAlpha2ActionListListener.onGetActionList(ArrayList<ArrayList<String>>)` 拿到的已經是拆好的結果，不用自己再 parse 一次。如果 `fields.length % 4 != 0`（也就是收到的字串損壞或者格式不符預期），這個 parser 會直接回傳一個空 list，不會拋例外，但也不會硬解讀部分資料。

---

## 3. 序列埠 / LED / 藍牙

### 3.1 `IAlpha2SerialPortService` —— 胸口／頭部序列埠（含 5-mic LED）

**Bind action**：
- 胸口：`Alpha2Intent.ALPHA_SERIAL_SERVER` = `com.ubtechinc.services.AlphaSerialPortServices`
- 頭部：`Alpha2Intent.ALPHA_SERIAL_HEADER_SERVER` = `com.ubtechinc.services.AlphaSerialPortHeaderServices`

| # | 方法 | 參數 | 用途 |
|---|---|---|---|
| 0 | `registerSerialPortRcvListener` | `IAlpha2SerialPortRcvClient cb` | 註冊接收序列埠回傳資料的 listener |
| 1 | `unRegisterSerialPortRcvListener` | `cb` | 取消註冊 |
| 2 | `sendCommand` | `byte nSessionID, byte nCmd, in byte[] nParam, int nLen` | 送一個封裝好的序列埠命令幀。這個方法之下的 cmd byte 完整表見 [第 5 節](#5-sendcommand-序列埠-command-byte-完整表) |
| 3 | `sendRawData` | `in byte[] data, int nLen` | 送原始 byte data（不經 `sendCommand` 的封裝） |
| 4 | `stop5MicEyeLED` | — | 熄眼部 5-mic LED |
| 5 | `stop5MicEarLED` | — | 熄耳部 5-mic LED |
| 6 | `ledSetEye5Mic` | `int p1..p8` | 設定眼部 5-mic LED（8 個 int 參數，語意見下面「5-mic LED 參數表」） |
| 7 | `ledSetHead5Mic` | `int p1..p8` | 設定頭部 5-mic LED（同上） |
| 8 | `getRobotSerialNumber` | — | 取機身序號 |

**5-mic LED 存在原因**：`Alpha2SerialHeaderServiceUtil` 的 comment 確認，在 5mic 頭板（1.1.7.3 這一代）上，`sendCommand` 傳統的 `LED_EAR`／`LED_EYE` command byte（見第 5 節）雖然可以送到頭部序列埠（不會拋 `RemoteException`，`bindReady` 都是 `true`），但**頭部 5mic MCU 已經不再回應這些舊 command**——只有 `ledSetEye5Mic`／`ledSetHead5Mic` 這兩個獨立 AIDL 方法才有效。這兩個方法**不經 `sendCommand` 的序列幀封裝**，直接到機身側 `com.ubtechinc.mic5.LedControl` 原生驅動。

**5-mic LED 參數表**（`p1`..`p8`，在這台機真機測試確認）：

| 位置 | 意義 | 已知數值 |
|---|---|---|
| `p1` | 顏色 (colorType) | 1=紅 2=綠 3=藍 4=黃 5=紫 6=青 7=白，其他數值無效 |
| `p2` | 亮度 (brightness) | 1=最暗 .. 9=最光，其他數值無效 |
| `p3`／`p4` | 右／左 LED 選擇器 | 這個 app 沒有獨立分開兩邊控制，一律一起送同一個值 |
| `p5` | upTime (ms) | 配合所選模式塑造這個循環時序 |
| `p6` | downTime (ms) | 同上 |
| `p7` | runTime (ms) | 效果維持多久；`Integer.MAX_VALUE` = 長開（一直維持） |
| `p8` | 模式 (mode) | **頭／耳和眼睛用的數值範圍不一樣**：頭／耳 0=閃(flash) 1=呼吸燈(breathing) 3=跑馬燈(chase) 5=雙色燈(dual-colour)；眼 0=閃(flash) 1=跑馬燈(chase) 3=雙色燈(dual-colour)（沒有呼吸燈模式） |

已確認的 `(p5,p6)` preset 組合：長開 `p5=MAX,p6=0`；跑馬燈 `p5=100,p6=0`；閃 `p5=100,p6=100`；呼吸燈（只限頭／耳）`p5=5,p6=20`；雙色燈 `p5=500,p6=0`。

**⚠️ 兩個獨立、不矛盾的真機結果，看清楚哪個是哪個**：

1. `led/head/set`／`led/eye/set`（主控制面板 UI 用那組固定 preset）——**在這台機已經真機確認生效**，用的正正就是上面這張參數表。
2. `applyObstacleIndicator()`（sonar／PIR 觸發的指示燈，另一個獨立 code path，一樣是 call `header_ledSetHead5Mic`／`header_ledSetEye5Mic`，但用的不是 UI 那組 preset 參數）——**在這台機實測全部 preset 都回 `API_ERROR_FAILED`**（`bindReady:true`，也就是不是還沒 ready，是機身這一刻真的不接受）。

兩者用的是**同一組 AIDL 方法**，在**同一台機**上，結果卻不一樣——目前未查到確實原因（可能和觸發時機、參數組合細節、或者當刻機身內部狀態有關），但已經排除了「這台機頭板不支援 5-mic LED」這個猜測（因為第 1 點已經證實生效）。`applyObstacleIndicator()` 失敗時不會拋例外中斷流程，同時會 fallback 去閃 Mouth LED（見下面 Mouth LED 獨立段落）。

另外要留意：alpha2services 內部 wake-word／mic 邏輯本身有一個**持續運作的「假熄燈」循環**——`AlphaMainSeviceImpl` 每隔約 0.8~2 秒左右就會自己 call 一次 `header_ledSetHead5Mic(color=3,brightness=2,...,p5=400,p6=9000,p8=2)` 這組固定參數來做「熄燈」效果（本質是設一個很暗的圖案，不是真正斷電）。這個內部循環會和任何自己想長期維持的頭／眼 LED 狀態相撞，肉眼看到就是「亮一下又熄」。這個 app 的做法是開一條低延遲（80ms 間隔）的背景 thread 持續補發自己想要的顏色，蓋過這個內部循環的效果，不是徹底停止它。

### 3.2 `IAlpha2SerialPortRcvClient`

| 方法 | 參數 | 用途 |
|---|---|---|
| `onListenSerialPortRcvData` | `in byte[] bytes, int len` | 收到序列埠回傳原始資料 |

### 3.3 `IAlpha2BlueToothSerialPortService` ⭐ 1.1.7.3.20 專屬 interface

**Bind action**：`Alpha2Intent.ALPHA_BLUETOOTHSERIAL_SERVER` = `com.ubtechinc.services.AlphaBlueToothSerialPortServices`

和 `IAlpha2SerialPortService` 結構很相似，但是走藍牙而不是機身內部序列埠，**沒有** 5-mic LED 那部分：

| # | 方法 | 參數 | 用途 |
|---|---|---|---|
| 0 | `registerSerialPortRcvListener` | `IAlpha2SerialPortRcvClient cb` | 註冊 listener（和 3.1 共用同一個 `IAlpha2SerialPortRcvClient`） |
| 1 | `unRegisterSerialPortRcvListener` | `cb` | 取消註冊 |
| 2 | `sendCommand` | `byte nSessionID, byte nCmd, in byte[] nParam, int nLen` | 送封裝好的藍牙序列命令幀 |
| 3 | `sendATCMD` | `String cmd` | 送 AT 指令（藍牙模組常見控制方式） |

---

## 4. 自訂訊息（XMPP）

### 4.1 `IAlpha2XmppListener` —— 主介面

**Bind action**：`Alpha2Intent.ALPHA_XMPP_SERVER` = `com.ubtechinc.services.Alpha2XmppServices`

| # | 方法 | 參數 | 用途 |
|---|---|---|---|
| 0 | `registerXmppCallBackListener` | `String appID, IAlpha2XmppCallBack callBack` | 用 app 識別碼註冊接收訊息的 listener，回傳 session id |
| 1 | `unRegisterXmppCallBackListener` | `callBack` | 取消註冊 |
| 2 | `sendCustomXmppMessage` | `int type, String appID, String message` | 送一個自訂訊息（`type` 用途未反查，估計係訊息分類） |

### 4.2 `IAlpha2XmppCallBack`

| 方法 | 參數 | 用途 |
|---|---|---|
| `onReceiveMessage` | `String message` | 收到自訂訊息 |

---

## 5. `sendCommand` 序列埠 Command Byte 完整表

`IAlpha2SerialPortService.sendCommand(byte nSessionID, byte nCmd, in byte[] nParam, int nLen)`（第 3.1 節 transaction #2）本身只是一個通用的信封——真正做事的是 `nCmd` 這個 byte，決定了胸口／頭部微控制器（MCU）實際執行哪個動作。這張表來自 `com.ubtechinc.constant.StaticValue` 這個常數類（和 SDK 一起派發，並非反編譯估計），是胸口／頭部 MCU 全部已知 command byte 的完整清單。**「Hex」欄新增；「狀態」欄已按 open-alpha2 beta 8.7 源碼（`DirectChestController`／`DirectHeadController`／`RobotWire`／`ChestQuery`／`MainActivity` 等所有 call site）重新核對，並對照 APK 內 `app-log.js` 嘅 `CHEST_CMD_NAMES`；原有 `StaticValue` 常數名保持不變，與源碼衝突處（`0x36`／`0x37`）已改正並註明。**標示「✅ 已用」的是這個 App 已經實際 call 著、有實測結果的；只列在表裡但沒標示的，是 SDK 派發但這個 App 沒用過、未經驗證的常數。

**胸口 MCU（chest，經 `Alpha2Intent.ALPHA_SERIAL_SERVER` bind）**：

| Byte（十進位） | Hex | 常數名 | 用途 | 狀態 |
|---:|---:|---|---|---|
| 1 | `0x01` | `CHEST_CMD_START` | 開始 | ✅ 已用——`sendStart()` 無 payload：開機握手第一條（`ActionDirect` 開機企姿後約 2.2 秒送），回 `0x01` ACK ＋ `0x8A` DC 狀態 **V352 firmware（靜態反組譯，未上機）**：回 ACK `[00]`；旗標成立時再發 `0x8A [01]`，另一旗標成立時再發 `0x8D [01][hi][lo]`（3 byte，hi/lo 係內部 16-bit 變數，意義待實測）。 |
| 2 | `0x02` | `CHEST_CMD_STOP` | 停止（SDK 名）；firmware 實際語意＝「APP power off」 | ✅ 已用（原廠 1.1.7.3 同本 App 關機 handshake）——`processPowerOff()` 喺 Android 斷電前送 `sendCommand((byte) 2, null, 0)`。V142 firmware 收到會叫機械人坐低（`"Sit down."`）、放鬆舵機、切頭部電源，再 log `APP Power off ok.`；V352 行為見下方反組譯註解（未證實）。**唔係普通「停止播放」** **V352 firmware（靜態反組譯，未上機）**：handler 讀 `payload[0]`：`==0` 且冇進行中嘅關機流程 → 回 ACK 並啟動關機流程（呼叫 `0x0800FAA8(9)`、狀態旗標=6、500 tick 倒數）；非 0 → 完全冇回覆。**注意**：原廠 `sendCommand((byte)2, null, 0)` 經 `Alpha2SerialPortService.f.b()` 組幀時會補一個 `0x00`（LEN=8、cmd 後 `00`），所以 firmware 讀到嘅 `payload[0]` 係 `0`，唔係 checksum；本 App 已跟隨送 `[00]`。 |
| 3 | `0x03` | `CHEST_CMD_SENDMOTOR` | 送馬達指令 | ✅ 已用——動作播放幀（.ubx／跳舞，`playAllServos()`）固定 cmd 3，payload `[20 軸 angle byte][time BE16]`；5-mic 嘅 `setAllServos()` 亦用 cmd 3（2-mic 用 `0x34`）；22 軸時 21／22 另各補一發 `0x05`；有舵機被關閉時改為逐粒 `0x05` **V352 firmware（靜態反組譯，未上機）**：payload 固定 22 byte（20 軸＋time BE16），checksum 驗 `sp[0x50]`；寫入播放緩衝 A（`0x2000009E`）；禁止動作時回 `0x8C [03 00]`；ID 17／18 有專屬分支（角度鉗 ≤ `0x7D`、time 欄最少 5，單位未確認）。 |
| 4 | `0x04` | `CHEST_CMD_SETTING` | 聲納開關 | ✅ **已確認（真機）＝聲納開關（含門檻）**——`configureSonar(cm)` payload `[0x0A, cm]`（sub-cmd `0x0A`，cm 鉗 0–255，API 限 0–100；`0`＝關）。`/api/servo/sonar`、`/api/direct/sonar/config`、toggle、MCP `set_sonar_threshold` 共用；ACK 為 `04 00`；**原廠 alpha2services（alexa 版）**：`factory.test` 廣播發 `[0x0A, 40]`（開）／`[0x0A, 0]`（關），同 open-alpha2 真機結論（sub-cmd `0x0A`＋cm）一致 **V352 firmware（靜態反組譯，未上機）**：firmware 側冇按 sub-cmd 分派（真機結論 `[0x0A, cm]` 照用）：`payload[0]` 存入 `0x200000B1`（1–2 會被改成 3），`payload[1]` 存入 `0x200000E5`（**1–29 會被鉗到 30**，`0`＝停 TIM3＝關）。即 V352 最細有效門檻係 30cm；`payload[1]>0` 會啟動 TIM3（`0x40000400`）。`0x26`、`0x50` 共用同一組聲納狀態變數。**本 App 已修**：`DirectChestController.effectiveSonarCm()` 將 1–29 鉗成 30（0＝關），狀態、API、MCP、UI 滑桿（min 30）全部用實際生效值。 |
| 5 | `0x05` | `CHES_CMD_MOTORANGLE` | 單一伺服角度 | ✅ 已用——`setSingleServo(id, angle, time)`，payload `[id][angle BE16][time BE16]`；angle 鉗 0–255、time 鉗 20–32767；舵機被關閉或低電量運動鎖時不發 |
| 6 | `0x06` | `CHES_CMD_READANGLE` | 讀伺服角度 | ✅ 已用——`[id]` 讀即時角度（`ChestQuery.queryServoAbsAngle`），**同時令嗰粒舵機脫力**；舵機開關 OFF／跌倒保護嘅逐顆放鬆（`relaxAllNoWait`）都係逐顆打 `0x06`；raw 幀 `f8 8f 08 00 00 06 <id> <sum> ed`（00 00 頭）。「廣播放鬆全部」只係預設關閉嘅實驗常數，未驗證；**原廠 alpha2services（alexa 版）**：`alpha2alexa` `MainActivity` 嘅回覆 layout 係 `[0x06, status, id, ?, 角度]`（`status==1` 即忙，200ms 後重讀；聲源轉頭固定讀 `[19]`，新角度＝`(角度+目前角度)&0xFF`） **V352 firmware（靜態反組譯，未上機）**：servo-bus handler：ID 白名單 1–22，分兩條 bus（見下「V352 逐 cmd 對照」）；模板 hdr `0xFA`，(aa,ab)＝(6,0)；`0x17`、`0x4B`、`0x4C` 模板相同。 |
| 7 | `0x07` | `CHES_CMD_PAUSE` | 暫停 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：`PlayMotorBlockData.pausePlay()` 發，無 payload **V352 firmware（靜態反組譯，未上機）**：落 dispatcher default（`0x0801B3BA`）：完全唔理，連 ACK 都冇。 |
| 8 | `0x08` | `CMD_RESUME_MOTOR` | 恢復舵機（已棄用） | 未用過（open-alpha2 源碼無 call site）；**原廠 upgrade.base.2.003** `ChestCmds` 常數，已棄用，冇 caller **V352 firmware（靜態反組譯，未上機）**：落 dispatcher default：完全唔理，連 ACK 都冇。 |
| 9 | `0x09` | `CHES_CMD_STOP` | 停止 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：亦無 sender **V352 firmware（靜態反組譯，未上機）**：有 handler，只回 ACK `[00]`（62 byte，冇副作用）。 |
| 10 | `0x0A` | `CMD_MODIFY_ID` | 改單顆舵機 ID | ✅ 已用——`modifyServoId(old,new)` payload `[舊 id][新 id]`，胸板經 servo 碼 205 寫舵機 EEPROM（`/api/servo/modify-id`）；單發唔重試；範圍 1–22，被關閉舵機不發 |
| 11 | `0x0B` | `CMD_SET_MOTORLED` | 設定舵機 LED（已棄用） | 未用過（open-alpha2 源碼無 call site）；**原廠 upgrade.base.2.003** `ChestCmds` 常數，已棄用，冇 caller **V352 firmware（靜態反組譯，未上機）**：**唔係 no-op**：V352 有 1.1KB servo-bus handler（hdr `0xFA`，(aa,ab)＝(5,0)）。 |
| 12 | `0x0C` | `CMD_SET_ADJUST_ANGLE` | 寫舵機 trim（偏差）入 chest EEPROM | ✅ 已用——`writeServoTrim(id, trim)` payload `[id][trim signed BE16]`，掉電保持；回覆 `09 05 00 0c 00 <id>`＝OK、`01 <id>`＝該軸無回授（`/api/servo/one` 帶 trim、`/api/servo/calibrate`） |
| 13 | `0x0D` | `CMD_READ_ADJUST_ANGLE` | 讀舵機 trim（偏差原值） | ✅ 已用——`readServo(id)` payload `[id]`，讀 **trim／偏差**（源碼 javadoc 寫「角度」係舊稱）；正常回覆 `[00 id hi lo]`，壞舵機（如 5／6 號）回 `[0d 01 id]`（無值，唔好當角度解析） |
| 14 | `0x0E` | `CMD_READ_MOTOR_VERSION` | 讀舵機韌體版本 | ✅ 已用——`readMotorVersion(id)` payload `[id]`，胸板經 `FC CF` 轉發 servo 碼 1；純讀（`/api/servo/version`） |
| 16 | `0x10` | `CMD_UPGRADE_MOTOR_START` | 舵機韌體升級開始 | ✅ 已用（**高危**）——`startMotorUpdate(id, len)` payload `[id][len BE32]`；格式係推斷，官方 upgrade APK 無舵機升級實現，真機未驗證（`ServoUpgrade`） |
| 17 | `0x11` | `CMD_UPGRADE_MOTOR_PAGE` | 舵機韌體升級資料頁 | ✅ 已用（**高危**）——`updateMotorPage(id, seq, 64B)` payload `[id][01][seq BE16][64B]`（共 68 byte）；112 頁＝7168 B app 區；上行結果見 `0x86` |
| 19 | `0x13` | `CMD_HEARTBEAT` | 心跳（已棄用） | 未用過（open-alpha2 源碼無 call site）；**原廠 upgrade.base.2.003** `ChestCmds` 常數，已棄用，冇 caller **V352 firmware（靜態反組譯，未上機）**：落 dispatcher default：完全唔理。 |
| 20 | `0x14` | `CHES_CMD_WIFISTATUS` | WiFi 狀態 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：`Alpha2Connection.sendStatus2SerialBoard` 同 `WifiRomoteConfigure` 發 1 byte：`0`＝斷線、`1`＝已連、`2`＝連線中／配網中 |
| 21 | `0x15` | `CHES_CMD_ACTION` | 動作 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：亦無 sender **V352 firmware（靜態反組譯，未上機）**：2-byte 空 stub（直接跳去出口），冇回覆。 |
| 22 | `0x16` | `CHES_CMD_BTSTATUS` | 藍牙狀態 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：收到藍牙連線 broadcast（`com.ubtechinc.services.bluetooth`）後發 `[BT_FLAG]`（`Alpha2BlueToothPacket.sendBlueToothConnectionBroadcast`） **V352 firmware（靜態反組譯，未上機）**：2-byte 空 stub，冇回覆。 |
| 23 | `0x17` | `CMD_READ_BACK_MOTOR_ANGLE` | 讀舵機實際角度（PC 工具「讀角度 6」） | ✅ 已用——`[id]` 讀回讀角度（`ChestQuery.queryServoBackAngle`／`UbxApi`，PC 工具「讀角度 6」同款）；純讀唔寫回，會唔會令舵機脫力源碼註解標示「未知」（`0x06` 會）；raw 幀 `f8 8f 08 00 00 17 <id> <sum> ed` **V352 firmware（靜態反組譯，未上機）**：servo-bus handler，模板同 `0x06` 一樣（hdr `0xFA`，(aa,ab)＝(6,0)）；兩者分別（脫力與否）未逐項解碼。 |
| 24 | `0x18` | `CMD_ADJUST_PRESSZERO_VALUE` | 壓力感應歸零校正（已棄用） | 未用過（open-alpha2 源碼無 call site）；**原廠 upgrade.base.2.003** `ChestCmds` 常數，已棄用，冇 caller **V352 firmware（靜態反組譯，未上機）**：**唔係 no-op**：V352 有 720 byte handler，冇 ID 白名單（似廣播類），hdr `0xFC`，(aa,ab)＝(5,0)。 |
| 25 | `0x19` | `CHES_CMD_MOTOR_POWER` | 馬達電源 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：`AlphaActonServiceUtil.DetectCompletedThread` 於動作播完（且已 `setmIsClosePowerAfterCompleted(true)`，即 0x92 蹲下流程）後發 `[0]` 關馬達電 |
| 26 | `0x1A` | `CHES_CMD_SAVE_ALARM` | 儲存鬧鐘 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：XMPP／Socket handler 有發（儲存鬧鐘） **V352 firmware（靜態反組譯，未上機）**：2-byte 空 stub，冇回覆；「鬧鐘」喺 V352 冇實作。 |
| 27 | `0x1B` | `CHES_CMD_END_ALARM` | 結束鬧鐘 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：`AlarmManager`／`StandardAlarmListener` 發（結束鬧鐘） **V352 firmware（靜態反組譯，未上機）**：2-byte 空 stub，冇回覆；「鬧鐘」喺 V352 冇實作。 |
| 28 | `0x1C` | `CHES_CMD_AJUST_TIME` | 調校時間 | ✅ 已用——open-alpha2 `ChestQuery.writeRtc`（`/api/chest/rtc/set`）；**原廠 1.1.7.3**：`setRTCTime()`、XMPP `onAjustTimeRES`、Socket handler 發，7 byte `[年-2000, 月, 日, 星期, 時, 分, 秒]` **V352 firmware（靜態反組譯）**：讀 7 byte payload 寫入 RTC（I²C 地址 `0xA2`），完成後回 ACK payload `[0x00]`（strip 後 `[0x1C, 0x00]`）；open-alpha2 `ChestQuery.writeRtc` 送 05 00 頭 `f8 8f 0e 05 00 1c … SUM ED`（LEN=14、SUM 包 LEN），收到 status=0 ACK 才算成功。⚠ 2026-12-27 logcat 曾見舊版 APK 送 LEN=`0x0f`（少 1）且 SUM 漏計 LEN 嘅壞幀→MCU 唔回 ACK，parser 等緊第 16 byte 仲會吞埋緊接嘅 0x37 讀 UUID 請求。open-alpha2 星期用 0＝星期日（韌體定義未核實）。 |
| 29 | `0x1D` | `CHES_CMD_READ_TIME` | 讀取時間 | ✅ 已用——open-alpha2 `ChestQuery.readRtc`（`/api/chest/rtc`）；**原廠 1.1.7.3**：`getRTCTime()` 無 payload；回覆 7 byte 同上排列，`isRobot` 為真時 `setSystemTime` **V352 firmware（靜態反組譯）**：讀 RTC（I²C `0xA3`）後回覆。**實機（open-alpha2，2026-12-27）：讀取成功**；熄機後保唔保到時間未測。 |
| 30 | `0x1E` | `CHES_CMD_READ_ALARM` | 讀取鬧鐘 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：XMPP／Socket handler 有發（讀鬧鐘） **V352 firmware（靜態反組譯，未上機）**：落 dispatcher default：完全唔理（V352 冇「讀鬧鐘」）。 |
| 33 | `0x21` | `CMD_MOTOR_HARDWARE_VERSION` | 讀舵機硬件資訊 | ✅ 已用——`readMotorHardware(id)` payload `[id]`，servo 碼 18；純讀（`/api/servo/hardware`）。⚠ 與頭部表嘅 `33`（`HEADER_SYSTEM_REBOOT`）同值但屬不同 MCU |
| 48 | `0x30` | `CHES_CMD_START_UPDATE` | 開始韌體更新 | ✅ 已用（**危險**）——`ChestUpgrade`：`startUpdate` payload `[fileLen BE32]`。升級幀用 `01 <index>` 頭（index 1..127 滾動），**唔係** `05 00` |
| 49 | `0x31` | `CHES_CMD_UPDATE_PAGE` | 更新分頁 | ✅ 已用（**危險**）——`updatePage` payload `[pageLen BE16][page data]`，`01 <index>` 頭 |
| 50 | `0x32` | `CHES_CMD_UPDATE_END` | 更新結束 | ✅ 已用（**危險**）——`endUpdate` payload `[MD5 16 B]`，`01 <index>` 頭 |
| 51 | `0x33` | `CHEST_READ_VERSION` | 讀取版本 | ✅ 已用——`readVersion()` 無 payload，raw 幀 `f8 8f 07 00 00 33 3a ed`；回覆 ASCII（實測 `ALPHA2Q-CHEST-A-V352-PATCHED`），`/api/chest/version` |
| 52 | `0x34` | `CHEST_SET_ALL_ANGLE` | 全部 20 顆伺服角度 | ✅ 已用（僅 2-mic）——`setAllServos()` 在 2-mic 用 `0x34`（官方 `sendFreeAngle`／`robotStandup` 原文），payload `[20 軸][time BE16]`；5-mic 實測 `0x34` 有 ACK 但唔郁，改用 `0x03` **V352 firmware（靜態反組譯，未上機）**：同 `0x03` 一樣係 22 byte payload，但寫入緩衝 B（`0x200000A0`），並要求緩衝 A、B 都係空先接受，兩者並唔等價。 |
| 53 | `0x35` | `CHEST_CHANGE_PLAY` | 切換播放 | ✅ 已用——`queryChargePlay()` payload `[2]`：官方開機問「充電時播放」設定，開機握手第二條；MCU 順帶觸發 servo 掃描（模式 11） |
| 54 | `0x36` | `CHEST_WRITE_SID_EEPROM` | 寫 EEPROM（**機械人 UUID**，非舵機 ID） | ✅ 已用——寫機械人 UUID（`/api/misc/set_uuid`）：payload `[len][SN ASCII]`（無 terminator／padding），源碼手砌 raw 幀（00 00 頭）。⚠ 舊表寫成「寫伺服 ID EEPROM」，與源碼不符；改舵機 ID 係 `0x0A` |
| 55 | `0x37` | `CHEST_READ_SID_EEPROM` | 讀 EEPROM（**機械人 UUID**） | ✅ 已用——`readSidEeprom()` 送 payload `[0x20]`（V352 firmware 將 `payload[0]` 當讀取長度並鉗 ≤`0x20`，原廠 base.3.002 同樣送 `[0x20]`；舊版無 payload 靠 checksum 位 >32 巧合鉗成 32）；回覆 cmd `0x37`，payload＝`[flag 00][SN ASCII][00 padding]`（`/api/misc/request_uuid`；舊「讀伺服 ID EEPROM」說法不符源碼） |
| 56 | `0x38` | `CHEST_SQUAT` | 蹲下 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：亦無 sender（蹲下靠 action 檔＋0x92 流程） **V352 firmware（靜態反組譯，未上機）**：落 dispatcher default：完全唔理。 |
| 57 | `0x39` | `CHEST_POWER_INFO` | 電池資訊／版本（V352 POWER_INFO） | ✅ 已用——`readBatteryVersion()` payload `[3]`；回覆 payload `[57,00,03,"V1.5"]`（`/api/battery/version`） **V352 firmware（靜態反組譯，未上機）**：最多讀 9 byte payload，經 byte-stuffing（`0xF0`／`0xF1` 轉義，`0x0800F9E4`）透傳去電池 MCU，唔止 `[3]`。 **電池韌體對照（靜態）**：透傳 frame 格式同指令見「附錄：電池 MCU 協議」。payload `[3]` 組成嘅 `F1 03 F2` 唔符合 V2.3 韌體嘅 frame 格式，回覆 `V1.5` 嘅來源待實機確認。 |
| 64 | `0x40` | `CHEST_POWER_SAVE` | 省電模式 | ✅ 已用——`PowerControl.powerSaveResponse()` 經 `/api/misc/power_save` 按**原廠 `robotTakeARest()`** 送 **2 byte** payload：進入 `[01 01]`、離開 `[00 00]`（流程見下方「省電模式」）；**原廠 1.1.7.3**：`AlphaMainSeviceImpl.robotTakeARest()` 同 `Alpha2FirstimeBoot` 發，payload 同為 2 byte `{1,1}`／`{0,0}`（單 byte `[on?1:0]` 係舊估計，已更正） |
| 65 | `0x41` | `CMD_READ_HAND_VERSION` | 讀手部版本（已棄用） | 未用過（open-alpha2 源碼無 call site）；**原廠 upgrade.base.2.003** `ChestCmds` 常數，已棄用，冇 caller **V352 firmware（靜態反組譯，未上機）**：**唔係 no-op**：V352 有 2.3KB handler（hdr `0xFC`，(aa,ab)＝(0x19,0)）。 |
| 66 | `0x42` | `CMD_READ_BOOT_VERSION` | 讀 boot 版本（已棄用） | 未用過（open-alpha2 源碼無 call site）；**原廠 upgrade.base.2.003** `ChestCmds` 常數，已棄用，冇 caller **V352 firmware（靜態反組譯，未上機）**：有 handler 並會回覆（用途同名稱未逐項核實）。 |
| 67 | `0x43` | `CMD_READ_MOTOR_HARDWARE_VERSION` | 讀舵機硬件版本（已棄用） | 未用過（open-alpha2 源碼無 call site）；**原廠 upgrade.base.2.003** `ChestCmds` 常數，已棄用，冇 caller **V352 firmware（靜態反組譯，未上機）**：有 handler 並會回覆（用途同名稱未逐項核實）。 |
| 68 | `0x44` | `CMD_SET_MUTE_KEY` | 胸口 mute LED 開／熄 | ✅ 已用——胸口 mute LED `[1]`亮／`[0]`熄，raw 幀 `f8 8f 08 00 00 44 <d> <sum> ed`；**單發一次**（舊 openapi 註解「連發三次」已過期）。用處：`/api/led/mute/set`、小智連線狀態（`XiaozhiBridge`）、電量 <5% 全鎖時熄燈 |
| 69 | `0x45` | `CHEST_BATTERY_UPDATE_START` | 電池模組升級開始 | ✅ 已用（**高危**）——`BatteryUpgrade`／`DirectChestController.startBatteryUpdate`：payload 同 0x30：`[檔案長度 4 byte 大端]`；`ID=1`＋滾動 index 1..127，回覆 status 0 先接受；硬閘機上固件恰好 45056 bytes（0xB000，`/sdcard/AlphaII_BATTERY_fw.bin`）＋電量 ≥50%；WS 事件 `battery_upgrade_progress`／`battery_upgrade_done`。**原廠 upgrade.base.2.003** `ChestCmds` 常數，`BatteryModuleUpgradeTaskTask` 使用；**電池韌體對照（靜態）**：電池 app 收 `B0 C3 3C` 會重啟入更新模式；胸板之後用 `AA 55` 開頭嘅協議（未完整解碼）。 |
| 70 | `0x46` | `CHEST_BATTERY_UPDATE_PAGE` | 電池模組升級分頁 | ✅ 已用（**高危**）——`BatteryUpgrade`／`DirectChestController.updateBatteryPage`：payload 同 0x31：`[長度 2 byte 大端, 資料 ≤128 byte]`；每頁最多重試 3 次（每次新 index）；WS 事件 `battery_upgrade_progress`。**原廠 upgrade.base.2.003** `ChestCmds` 常數，`BatteryModuleUpgradeTaskTask` 使用 |
| 71 | `0x47` | `CHEST_BATTERY_UPDATE_END` | 電池模組升級完成 | ✅ 已用（**高危**）——`BatteryUpgrade`／`DirectChestController.endBatteryUpdate`：payload 同 0x32：`[MD5 16 byte]`（原始 16 byte，非 ASCII hex）；status 0＝成功，WS 事件 `battery_upgrade_done`。**原廠 upgrade.base.2.003** `ChestCmds` 常數，`BatteryModuleUpgradeTaskTask` 使用 |
| 72 | `0x48` | *(沒有對應常數名)* | 被動式紅外線開關 | ✅ **已確認（真機）＝被動式紅外線（PIR）開關**——`setPirEnabled(on)` payload `[1]`開／`[0]`關。開機時 `SonarCenter` 預設送一次關（最多重試 10 秒）；`/api/pir/set`、MCP `set_pir_enabled`、手柄映射共用。觸發事件見 `0x93` |
| 73 | `0x49` | `CHEST_SHUTDOWN_SETTING` | 關機設定：`[01]`＝禁止關機、`[00]`＝可以關機 | 未用過（open-alpha2 源碼無 call site）；**原廠 upgrade.base.2.003**：升級開始前 `forbidPowerOFF(true)` 發 `[01]`，全部升級完成後發 `[00]`；**原廠 base.3.002**：`MainService` 首次開機（`FORBIT_INSTALL` 未設）發一次 `[00]`。1.1.7.3 冇呢條；**原廠 alpha2services（alexa 版）**：開機站起（`action_stand_up`）完成後發 `[00]` |
| 18 | `0x12` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：servo-bus handler（ID 白名單 1–22，分兩條 bus），hdr `0xFA`，(aa,ab)＝(5,1)；用途未解碼 |
| 31 | `0x1F` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：讀 `payload[0..1]`，經 GPIO 輔助函數 `0x08005D76`（同 `0x44` mute LED 同一個）動作；用途待確認 |
| 32 | `0x20` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：讀 `payload[0]`，5 個 log 分支；用途待確認（頭板同值係開藍牙） |
| 35 | `0x23` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：**一發全部 22 軸**：payload `[22 個角度（ID 1–22）][time BE16]`，checksum 驗 `sp[0x52]`；唔使另補 21／22 嘅 `0x05`；禁止動作回 `0x8C`／`0x8D` |
| 37 | `0x25` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：逐 byte 複製收到嘅幀直到 `0xED`，似原始幀透傳；用途待確認 |
| 38 | `0x26` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：開 TIM3，距離預設 `0x19`（25cm），共用 `0x04` 嘅聲納狀態變數；另一個聲納啟動模式 |
| 39 | `0x27` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：**Android 電源控制**：`[00]`＝log `Power off android.`，設內部旗標，並主動上報 `0x83 [00]`；`[01]`＝log `Power on android.`。頭板同值 `0x27` 係降噪，唔好混淆 |
| 40 | `0x28` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：`payload[0]==0` 設旗標 `0x20000163=1`；`==1` 時再按 `payload[1]` 分支（`0` 清一組旗標）；用途待確認 |
| 74 | `0x4A` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：servo-bus handler（ID 白名單 1–22，分兩條 bus），模板未見 hdr 寫入；用途未解碼 |
| 75 | `0x4B` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：servo-bus handler（ID 白名單 1–22，分兩條 bus），hdr `0xFA`，(aa,ab)＝(6,0)；用途未解碼 |
| 76 | `0x4C` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：servo-bus handler（ID 白名單 1–22，分兩條 bus），hdr `0xFA`，(aa,ab)＝(6,0)、a9＝0；用途未解碼 |
| 80 | `0x50` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：`payload[0]==1`：設旗標 `0x20000114`、距離 `0x1E`（30cm）、啟 TIM3（聲納類模式）；其他值清旗標；回 ACK `[00]` |
| 82 | `0x52` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：回 `[00 01]`；呼叫同 `0x36`／`0x37` 一樣嘅 EEPROM 輔助函數（`0x0801BF70`），疑似同序號／資料區有關；用途待確認 |
| 83 | `0x53` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：hdr `0xFC` 類 handler（無 ID 白名單）；用途未解碼 |
| 85 | `0x55` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：回 `[00][變數 0x200000B4]`；用途待確認 |
| 86 | `0x56` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：設旗標 `0x20000138=0x64`，**回 cmd `0x5D [00]`**（回覆 cmd 同請求唔同，同 `0x5D` 成對） |
| 89 | `0x59` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：hdr `0xFC` 類 handler（無 ID 白名單）；用途未解碼 |
| 90 | `0x5A` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：讀 7 byte payload 寫 RTC，再回 `[00]`＋讀回嘅 RTC 結構（`0x200002D8`）；似 `0x1C` 嘅「設定＋讀回」版本（模式推斷） |
| 93 | `0x5D` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：清旗標 `0x20000138`／`0x20000139`，**回 cmd `0x56 [00]`**（同 `0x56` 成對） |
| 94 | `0x5E` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：純 ACK echo `[00]`，冇副作用 |
| 96 | `0x60` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：純 ACK echo `[00]`，冇副作用 |
| 97 | `0x61` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：讀 flash `0x0803F800` 一頁入 RAM（`0x20008518`）並回覆 `[00]…`；呢個 bin 嗰頁而家全 `0xFF` |
| 99 | `0x63` | *(沒有對應常數名)* | V352 firmware 新增（MD 舊表無） | **V352 firmware（靜態反組譯，未上機）**：設旗標 `0x2000016B=1`，回 ACK `[00]` |
| -128 | `0x80` | `CHEST_SEND_POWER` | 電量回報（接收方向） | ✅ 已用——解析 `[80][01][電量%][充電flag]` → `DeviceStatus.onChestPower`（胸板每 ~6.2 秒主動上報）；**原廠 1.1.7.3**：`param[0]==0`（低電，且之前係充足）→ 停動作＋隨機播 `offline_power_lower` TTS，記 `PowerState.Low`；`param[0]==1` → 回 `Enough`；`param[1]` 係電量值，5-mic `param[2]==1` 係充電中。每 5 幀或充電狀態變化先 `sendPowerValue` |
| -127 | `0x81` | `CHES_SEND_OBSTACLE` | 障礙物／聲納（接收方向） | ⚠ 源碼仍處理（`SonarCenter.handleChestObstacleFrame`：`payload[1]≠0`＝觸發，發 `sonar_obstacle` 事件＋紫燈），但註解稱本機實測未收過；保留俾其他機身／韌體；**原廠 1.1.7.3**：`onEventHandlerTrigger(1, ...)`（可配置事件處理），工廠測試時再 `testSonar(param[0])` |
| -126 | `0x82` | `CHES_SEND_ANGLEINFO` | 角度回報（接收方向） | 未用過（只會原樣 publish 做 `chest_rcv`）；**原廠 1.1.7.3**：主 dispatcher 冇 case，只 log `ches cmd = -126` |
| -125 | `0x83` | `CHES_SEND_SHUTDWON` | 胸板通知 Android 關機（接收方向） | ✅ 已用（原廠 1.1.7.3 同本 App）——收到後行 `processPowerOff(true)`：停動作／播 `robotManualShutDown` TTS、2 秒後送胸板 0x02＋頭板 0x16、再 500ms 反射 `IPowerManager.shutdown(false,true)`。⚠ 頭板同值 `0x83` 係 `HEADER_FALL_DERECTION`（跌倒方向），唔好混淆 **V352 firmware（靜態反組譯，未上機）**：胸板收到 cmd `0x27 [00]` 時亦會主動上報 `0x83 [00]`。 |
| -124 | `0x84` | `CHES_MOTOR_TEMP_BEYOND` | 舵機過熱（接收方向，已棄用） | 未用過；**原廠 base.3.002** dispatcher 列為已知但忽略（no-op case）；1.1.7.3 冇 case |
| -123 | `0x85` | *(沒有對應常數名，0x85)* | 未命名上行 | 未用過；**原廠 base.3.002** 已知但忽略（no-op case） |
| -122 | `0x86` | `CHES_MOTOR_UPGRADE` | 舵機韌體升級結果（接收方向） | ✅ 已用——`ServoUpgrade` 認領，payload `[status][id]`（`status 0`＝成功）；WS 事件 `servo_upgrade_result` |
| -121 | `0x87` | `CHES_SEND_ALARM` | 鬧鐘通知（接收方向） | 未用過（只會原樣 publish 做 `chest_rcv`）；**原廠 1.1.7.3**：有 `case -121` 但 body 只係 `packet.getmParam();`，no-op |
| -120 | `0x88` | *(沒有對應常數名，0x88)* | 未命名上行 | 未用過；**原廠 base.3.002** 已知但忽略（no-op case） |
| -119 | `0x89` | `CHEST_TOUCH_BOARD` | 觸摸板（接收方向） | 未用過（只會原樣 publish 做 `chest_rcv`）；**原廠 1.1.7.3**：`isHardWareVersion`（預設 `true`）時行 `testChestTouchBoard`：`param[1]` 0＝左手壓力、1＝右手壓力，轉成 `HardwareTestData(cmd=4)` |
| -118 | `0x8A` | `CHES_DC_STATE` | 直流電狀態（接收方向） | ✅ 已實測——`0x01` START 之後回 `f8 8f 08 00 00 8a 01 93 ed`（param[0]=1 插電中）；源碼只 publish `chest_rcv`，冇專用解析；**原廠 1.1.7.3**：**兩個方向都有**——`param[0]==0`（拔電）時，若開咗充電播放就停動作，並回發 `0x8A [00]`；`param[0]!=0`（插電）時，若開咗充電播放就停動作並觸發 `action_stand_up` **V352 firmware（靜態反組譯，未上機）**：V352 胸板亦會**接收** `0x8A`（Android→胸板）：呼叫 `0x08004B40(10)`、清兩個旗標，冇回覆。 |
| -117 | `0x8B` | `CHES_SONAR_DISTANCE` | 聲納距離 telemetry（接收方向） | ✅ 已實測 telemetry（sonar 開啟後 ~1Hz，`EA 04` = 1258 mm little-endian）；⚠ 源碼只喺 logcat 靜音計數同 `chest_rcv` 出現，**冇見到將 `0x8B` 轉成距離嘅解析**——`sonar_obstacle` 距離事件而家只由舊 `SONAR_DISTANCE_ACTION` broadcast 觸發；**原廠 alpha2services（alexa 版）**：broadcast `sonar.distance`（extra `sonar_distance`＝`param[0]` 單 byte）；base.3.002 則解析為 `param[0]` ＋ short(`param[1]`,`param[2]`) |
| -116 | `0x8C` | `CHES_CHARGE_PLAY_RSP` | 充電播放（0x35）回應／禁止動作通知（接收方向） | **原廠 1.1.7.3 專有，之前漏寫**——`param[0]==3`，或 `param[0]==5 && param[1]<=18`，即判為禁止動作：`stopActionPlay()` 再播 TTS `forbid_action_hint`。open-alpha2 已移植（見「收到 cmd 後原廠會自己做嘅動作」表） |
| -115 | `0x8D` | `CHES_DC_TEMP_BEYOND` | 胸板回報過熱警示（接收方向；量度對象未證實，多數係電池／充電溫度） | ✅ 已用——`payload[1]` 過熱 level → `DeviceStatus.onChestTempBeyond`（~5 秒一幀，30 秒無新幀回落 0；實測 `f8 8f 08 00 00 8d 02 97 ed`）。`StaticValue` 標 -110 同實機 -115 唔一致，以實測為準；**原廠 1.1.7.3**：`param[0]==1` 時播 TTS `tempreture_too_high`（zh：機器人溫度有點高，請先讓我休息冷卻一下吧。）；實測 level=2 唔會觸發 |
| -114 | `0x8E` | *(沒有對應常數名，0x8E)* | 未命名上行 | 未用過；**原廠 base.3.002** 已知但忽略（no-op case） |
| -113 | `0x8F` | *(沒有對應常數名，0x8F)* | 未命名上行 | 未用過；**原廠 base.3.002** 已知但忽略（no-op case） |
| -112 | `0x90` | *(沒有對應常數名，0x90)* | 未命名上行 | 未用過；**原廠 base.3.002** 已知但忽略（no-op case） |
| -111 | `0x91` | `CHES_MUTE_KEY_STATE` | 心口 mute 鍵按下 | ✅ 已用——mute 鍵：`payload[1]` 1＝按下／0＝放開 → `chest_mute_key` 事件＋`onMuteKeyEvent`（XiaozhiBridge）；raw 幀 `f8 8f 08 00 00 91 01 9a ed`／`… 91 00 99 ed`；**原廠 alpha2services（alexa 版）**：`param[0]!=0` 行按下流程，`param[0]==0` 只 log「OPEN THE MIC」 |
| -110 | `0x92` | `CHES_SEND_TEMPBEYOND` | 過熱通知（接收方向） | 未用過（只會原樣 publish 做 `chest_rcv`）；**原廠 1.1.7.3**：`param[0]==1` 時 `createEvent` 播「蹲下」（`action_squat`）並 `setmIsClosePowerAfterCompleted(true)`，動作播完後由 0x19 `[0]` 關馬達電 |
| -109 | `0x93` | `CHES_PIR_STATE` | 被動式紅外線感應（"PIR HUMON DETECT"） | ✅ 已用——PIR 觸發：`payload[1]` 1＝進入／0＝離開 → `alpha2_pir_state` 事件＋`onPirStateReceived`；**原廠 alpha2services（alexa 版）**：PIR 感應狀態開啟時 broadcast `com.ubtech.securityCamera.pirStatus`（extra `pirStatus`＝`param[0]`，1 進入／0 離開），進入時觸發 Alexa `SurveillanceVideo_TriggeredByMonitors` |
| -108 | `0x94` | `CHES_BATTERY_UPGRADE` | 電池升級通知（接收方向） | ✅ 已用——`ChestHeadReactions`：`param[0]==0`（成功）publish WS 事件 `chest_battery_update`；升級進度／完成另見 `battery_upgrade_progress`／`battery_upgrade_done`（`BatteryUpgrade`，0x45–0x47）。**原廠 base.3.002**：`param[0]==0` 時 publish 內部事件 `ku`，冇訂閱者；**upgrade.base.2.003** 只有常數、冇 handler。**原廠 alpha2services（alexa 版）**：常數名 `StaticValue.CHES_BATTERY_UPDATE_SUCCESS`，`param[0]==0`＝電池升級成功，broadcast `function.master`（`get_command=5`、`get_parameter=成功?`）。1.1.7.3 冇 case |
| -107 | `0x95` | *(沒有對應常數名，0x95)* | 未命名上行 | 未用過；**原廠 base.3.002** 已知但忽略（no-op case） **V352 firmware（靜態反組譯，未上機）**：疑似 V352 `0x28` handler 會回此 cmd（未逐項核實）。 |
| -106 | `0x96` | `CHES_SEND_TRANSFORM` | 姿態轉換通知（接收方向） | 未用過（只會原樣 publish 做 `chest_rcv`）；**原廠 1.1.7.3**：**兩個方向都有**——chest 收到即原樣轉發去 header 板（`mHeaderSerialService.sendCommand(0x96)`），header 收到亦原樣轉發去 chest 板，即兩板之間嘅透明橋 **V352 firmware（靜態反組譯，未上機）**：**V352 胸板本身唔係透明橋**：收到 `0x96` 且 `payload[0]==3` 會回 `[03]`＋ASCII `Oct 31 2017 10:18:11`（韌體 build 日期時間）；其他 payload 冇回覆。透明橋係原廠 Android 層行為。 |
| -105 | `0x97` | `CHES_SEND_FALLDOWN` | 跌倒通知（接收方向） | 未用過（只會原樣 publish 做 `chest_rcv`）；**原廠 1.1.7.3**：亦無 handler（只 log `ches cmd = -105`）；跌倒偵測靠頭板 0x83 |

**`chest_setPirSensorEnabled()` 送出的 payload**：`sendCommand(72, [enabled ? 1 : 0], 1)`（cmd `0x48`，payload `01`／`00`）——單一 byte，1=開 0=關。**已在真機確認為被動式紅外線（PIR）開關。**

**`chest_configureSonar()` 送出的 payload（cmd=4／`CHEST_CMD_SETTING`）**：`sendCommand(4, [10, distanceCm], 2)`（hex：cmd `0x04`，payload `0A <distanceCm>`）——第一個 byte 是 sub-command（`10`），第二個 byte 是觸發距離（cm）。這是讓 `SONAR_DISTANCE_ACTION`（見第 7 節）開始有讀數的正確 config command。**已在真機確認 cmd `0x04` 係聲納開關／門檻（`0` 關）。**

**聲納讀數不走 AIDL rcv 這條路**：直覺上會估計 `chest_configureSonar()` 之後的聲納讀數會經 `IAlpha2SerialPortService.onListenSerialPortRcvData()`（transaction #0 註冊那個 callback）以 `-127`／`CHES_SEND_OBSTACLE` 做 cmd byte 送回來——**這個假設實測完全沒撞中**：`onListenSerialPortRcvData()` 只有收到 `chest_configureSonar()` 這個 config command 自己那個 2-byte ack（`"04 00"`），從未見過 `-127` 開頭的幀。真正的聲納讀數是經完全獨立、不屬於這個 AIDL interface 的 broadcast `SONAR_DISTANCE_ACTION` 送出，見第 7 節。

**胸口／頭部序列幀格式（ttyS1／ttyS3）——據 `SerialFrameCodec.java`（官方 PC 動作編輯器 logcat 651 個胸幀逐條驗證）**：

`F8 8F <LEN> <SRC> <DST> <CMD> <PARAM…> <SUM> ED`

- `LEN` ＝ 7 ＋ PARAM 字節數（總幀長 ＝ LEN＋1）；`SUM` ＝ (`LEN`＋`SRC`＋`DST`＋`CMD`＋ΣPARAM) & 0xFF。
- **發送**：`encode()` 一律用 `SRC=05 DST=00`（同官方 App 逐 byte 一致）。例：`0x37` 讀 UUID 即 `f8 8f 07 05 00 37 43 ed`。手寫 raw 幀（mute LED、cmd 6／23、set_uuid、版本 fallback）用舊 `00 00` 頭，MCU 照食，SUM 不變。
- **MCU 主動事件**（`0x80`／`0x8B`／`0x8D`／`0x91`／`0x93` 等）用 `00 00` 頭；MCU 回覆沿用發送嘅 `05 00` 頭。
- **升級幀**（`0x30`～`0x32`）用 `01 <index>` 頭（index 1..127 滾動，回覆按 id／cmd／index 配對），**唔好**同 `05 00` 混用。
- 短式舊格式 `F8 8F LEN CMD … SUM ED`（SUM＝LEN＋ΣPAYLOAD）解碼時仍兼容。
- 上面「Hex」欄對負數係**無符號 byte**（例：`-115`＝`0x8D`），即 wire 上實際見到嘅值。

以下實測幀已用公式驗算（`00 00` 事件頭，SRC＋DST＝0）：

| 實測幀 | CMD | payload | SUM 驗算 |
|---|---|---|---|
| `f8 8f 08 00 00 8a 01 93 ed` | `0x8A` DC 狀態 | `01` | 08+8A+01 = `93` ✓ |
| `f8 8f 08 00 00 8d 02 97 ed` | `0x8D` 過熱警示 | `02` | 08+8D+02 = `97` ✓ |
| `f8 8f 08 00 00 91 01 9a ed` | `0x91` mute 鍵 | `01` | 08+91+01 = `9A` ✓ |
| `f8 8f 0a 00 00 8b ea 04 7d 00 ed` | `0x8B` 聲納距離 | `EA 04 7D` | 0A+8B+EA+04+7D = 0x200 → `00` ✓ |
| `f8 8f 0c 05 00 05 03 00 7b 00 64 f8 ed` | `0x05` 官方單舵機 | `03 00 7B 00 64` | 0C+05+00+05+03+00+7B+00+64 = 0x1F8 → `F8` ✓ |

**全部收到嘅胸幀都會原樣 publish 成 `chest_rcv`（頭幀 `head_rcv`）WS 事件**；下表狀態欄嘅「未用過」係指源碼冇為該 cmd 做專用解析或發送。`debug/serial/send` 可透傳任意 raw 幀，所以「未用過」唔等於發唔到。

**表內「原廠 1.1.7.3」註解**：係對照 `Alpha2Services-v1.1.7.3_20_unobfuscated.apk`（jadx，`com/ubtechinc` 全部 `sendCommand`、兩個 broadcast switch、`onListenSerialPortRcvData`）補上；狀態欄「未用過」仍然只指 open-alpha2 源碼。注意 jadx 將 byte 常數 inline，例如 `0x87`／`0x91` 出現喺全身角度 `dataMsg` 內係角度值，唔係 cmd。

**關機 handshake（原廠 1.1.7.3 `AlphaMainSeviceImpl.processPowerOff()`）**：

```text
0x83 胸板 → App      胸板通知「我要斷電」
        App 停動作／播 robotManualShutDown TTS
        等 2000ms
0x02  App → 胸板      CHEST_CMD_STOP [00]，firmware 當「APP power off」
0x16  App → 頭板      HEAD_SHUTDOWN [00]
        等 500ms
        App 反射 IPowerManager.shutdown(false, true)
```

- `0x02` 喺 `StaticValue` 叫 `CHEST_CMD_STOP`，但 V142 firmware 收到會 `"Sit down."`＋servo release＋切頭部電源＋log `APP Power off ok.`；V352 反組譯：`payload[0]==0` 先動作。**原廠 `sendCommand((byte)2, null, 0)` 經 `Alpha2SerialPortService.f.b()` 組幀時會補一個 `0x00`（LEN=8、cmd 後 `00`），所以線上其實係 `[00]`，唔係空 payload**；本 App 已跟隨送 `[00]`。佢嘅真正語意係「Android 要關機，你做收尾」，唔係普通停止。
- `0x83` 只喺胸板有意義；頭板同值 `0x83` 係跌倒方向。
- 最後一步同原廠一樣要 system／priv-app 權限。普通 sideload App 會 `SecurityException`；但實機驗證胸板收到 `0x02[00]` 已經會真正斷電，反射只係後備。重開機唔用反射：本機 property service 准 app UID 寫 `sys.powerctl`，見下面「重開機」。

**省電模式（原廠 1.1.7.3 `AlphaMainSeviceImpl.robotTakeARest(boolean)`）**：

```text
進入（觸發：語音辨識逾時 IflytekProcess／語音指令「SLEEP」）
  stopEyeLED()                 2-mic：頭板 0x0B [00 00]；5-mic：LedControl.ledSetOFF(0)
  停動作、停 TTS、語音進 idle
  isInSavePower = true
  broadcast STOPTTS (type 2)
  0x40 App → 胸板  [01 01]

離開（觸發：頭鍵 6、播動作、語音喚醒；checkPowerSave() 之後 sleep 100ms）
  stopEyeLED()
  isInSavePower = false
  若 mOpenChargePlay：0x35 App → 胸板 [01]
  0x40 App → 胸板  [00 00]
```

- `mOpenChargePlay` 來自胸板對 `0x35 [02]` 查詢嘅回覆（`payload[2]!=0`＝開）。
- 兩個 payload byte 原廠實際永遠同值（`{1,1}`／`{0,0}`）。base.3.002 嘅 `or(boolean z, boolean z2)`（`bArr[0]=z?1:0`、`bArr[1]=z2?1:0`）證實係兩個獨立 boolean，不過全部 caller（`ic.a(boolean)`）只傳 `(true,true)`／`(false,false)`，第二個 flag 嘅語意仍然不明。

**重開機（原廠 1.1.7.3 `startRebootSystem()`）**：XMPP／Socket msgID 48 → 頭板 `0x21`（`HEADER_SYSTEM_REBOOT`），caller 傳 len=0，但 serial service 組幀時補 `0x00`（LEN=8），線上 payload 係 `[00]`，之後只回覆 msgID 48 俾 caller。原廠**冇**先停動作、**冇**送胸板命令、**冇**走 Android reboot。實機驗證：頭板 `0x21[00]` 只 reset 頭板 MCU，**唔會**重開 Android；真正重開要另外叫 Android 做。open-alpha2 會先送 `0x21[00]`（硬體 parity），再以 app UID 執行 `setprop sys.powerctl reboot`（本機 Android 5.1 property service 准許，已實機驗證），init 收到就 `android_reboot(ANDROID_RB_RESTART)` 真正重開。`IPowerManager.reboot` 反射仍受簽名級 `REBOOT` 權限限制，唔用。

**收到 cmd 後原廠會自己做嘅動作，同 open-alpha2 移植狀況**（`ChestHeadReactions`；表內「param」係 cmd 之後嘅 payload，`param[0]` 即 `payload[1]`）：

| 來源 | cmd | 條件 | 原廠動作 | open-alpha2 |
|---|---|---|---|---|
| 胸 | `0x8A` DC 狀態 | `param[0]==0`（拔電） | 開咗「充電時播放」就停動作；回發 `0x8A [0]` | ✅ 已移植（充電播放狀態來自 `0x35` 回覆） |
| 胸 | `0x8A` | `param[0]!=0`（插電） | 開咗「充電時播放」就停動作＋播 `action_stand_up`（蹲下站起） | ✅ 已移植（`stopActionWithRecovery`） |
| 胸 | `0x8C` | `param[0]==3`，或 `5` 且 `param[1]<=18` | 停動作＋TTS `forbid_action_hint` | ✅ 已移植＋WS 事件 `chest_forbid_action`；提示文字用繁中翻譯（原廠 zh 冇此字串） |
| 胸 | `0x8D` | `param[0]==1` | TTS `tempreture_too_high` | ✅ 已移植（60 秒節流） |
| 胸 | `0x92` | `param[0]==1` | 播 `action_squat`（蹲下站起）＋播完 `0x19 [0]` 關馬達電 | ✅ 已移植＋WS 事件 `chest_overheat_squat`；動作起唔到就唔關馬達電；60 秒節流 |
| 胸 | `0x89` | `param[1]` 0／1 | 工廠測試左／右手壓力 | ✅ 只 publish `chest_touch_board` |
| 胸 | `0x83` | — | `processPowerOff(true)` | ✅ 早已移植（見關機 handshake） |
| 胸 | `0x80` | `param[0]==0`（Enough→Low 轉換）；`param[0]==1` 回復 Enough | 停動作＋低電 TTS（base.3.002 另要求未充電） | ✅ 已移植＋WS 事件 `chest_low_battery`：未充電先停動作（低電運動鎖已接管就唔停）並播警告；警告字句自擬。open-alpha2 原有 ≤10% 蹲下／<5% 全停（`DeviceStatus`）照舊 |
| 胸 | `0x80`（2-mic） | `[低電旗標, 電量]` 只有 2 個 param；電量 byte `0xCC` ＝充電中 | 原廠以 `powerValue==-52` 判斷充電狀態變化 | ✅ 已移植（`DeviceStatus.onChestPower2Mic`）；充電中冇電量值，沿用上次胸板電量。之前 `plen>=4` 先解析，2-mic 嘅 0x80 會被直接略過 |
| 胸 | `0x91` 咪鑰匙 | `param[0]==1` 按下 | base.3.002：短按切換咪靜音＋`0x44 [0/1]`；按住 3 秒開始／觸發配網 | ⚠ 短按切換靜音 LED 已有（`toggleChestMuteLed`）；3 秒長按配網未移植 |
| 胸 | `0x81` | — | `onEventHandlerTrigger(1, ...)` | ❌ 未移植（open-alpha2 有自己嘅 `SonarCenter`） |
| 胸 | `0x35` 回覆 | `payload[2]!=0` | 更新 `mOpenChargePlay` | ✅ 已移植（`PowerControl.onChestFrame`） |
| 胸 | `0x1D` 回覆 | 7 byte RTC | `setSystemTime` | ✅ open-alpha2 開機時讀取並寫入 Android 時鐘（實機確認：裝喺 `/data/app` 都得） |
| 胸／頭 | `0x96` | — | 原樣轉發去另一塊板 | ✅ 已移植（100ms 內相反方向同內容視為回聲丟棄） |
| 頭 | `0x81` | `param[0]` 4／5／6／7 | 音量＋／音量－／總停（先離開省電） | ✅ 已移植（`GestureCenter.onHeadMcuKey`，同 `HeadKeyPoller` 總停 1 秒去重） |
| 頭 | `0x83` 跌倒方向 | `param[0]==1` 仰躺，否則趴住 | 播「躺着起来」／「趴着起来」 | ✅ 跌倒看門狗已開時自動起身（`BackStand`／`FrontStand`），否則只 publish `head_fall_direction` |
| 頭 | `0x82` 聲源方向 | 距上次 >1 秒、角度差 >5 | 向胸板發 `0x06 [19]` 讀 servo 19，再 `sendSpeechAngle` 轉頭 | ⚠ 只 publish `head_sound_direction`（轉頭未移植） |
| 頭 | `0x80` | — | `onEventHandlerTrigger(0, ...)` | ❌ 未移植 |
| 頭 | `0x84` | — | 冇 case | — |

### V352 firmware 逐 cmd 對照（靜態反組譯）

來源：`ALPHA2Q-CHEST-A-V352-PATCHED.bin`（256KB；`0x0000–0x2FFF` bootloader，`0x3000` 起 µC/OS-II 應用，`0x3F000` SN 區，`0x3F800` 設定頁全 `0xFF`）。全部係靜態反組譯，未上機；標「待確認／未解碼」嘅項目冇猜。

**dispatcher**（`0x080115B0`）：收幀後以 `sp[0x39]` 作 cmd，payload 由 `sp[0x3A]` 起。checksum＝`LEN`、`SRC`、`DST`、`CMD`、payload 逐 byte 相加取低 8 bit（`0x0800F1E4`），同上面幀格式公式一致；唔對時走 `0x0801B3BE` 路徑（以 `[01]` 回覆）。ACK 慣例＝回同 cmd、payload `[00]`。cmd 查表：`0x00–0x30`、`0x32–0x49`、`0x4B–0x59` 三張 `tbh` 跳表，加 `0x31`、`0x4A`、`0x5A`、`0x5D`、`0x5E`、`0x60`、`0x61`、`0x63`、`0x8A`、`0x96` 嘅 if 鏈。

**有 handler**：`0x01–0x06`、`0x09–0x0E`、`0x10–0x12`、`0x14`、`0x17–0x19`、`0x1C`、`0x1D`、`0x1F`、`0x20`、`0x21`、`0x23`、`0x25–0x28`、`0x30–0x37`、`0x39`、`0x40–0x4C`、`0x50`、`0x52`、`0x53`、`0x55`、`0x56`、`0x59`、`0x5A`、`0x5D`、`0x5E`、`0x60`、`0x61`、`0x63`、`0x8A`、`0x96`。

**空 stub（無回覆）**：`0x15`、`0x16`、`0x1A`、`0x1B`。**落 default（無回覆）**：`0x00`、`0x07`、`0x08`、`0x0F`、`0x13`、`0x1E`、`0x22`、`0x24`、`0x29–0x2F`、`0x38`、`0x3A–0x3F`、`0x4D–0x4F`、`0x51`、`0x54`、`0x57`、`0x58`，以及上表 `>0x63` 嘅其他值。

**舵機雙 bus**：servo-bus 類 handler（`0x06`、`0x0A–0x0E`、`0x12`、`0x17`、`0x21`、`0x4A–0x4C` 等）用 ID 白名單分兩組：bus A＝`1,2,3,7,8,9,10,11,17,19,20,21`；bus B＝`4,5,6,12,13,14,15,16,18,22`。每個舵機一個 172 byte（`0x2B×4`）狀態結構，基址 `0x200063DE`，byte 0 係幀頭（`0xFA` 或 `0xFC`）。bus A／B 各對應邊個 UART 未能從靜態分析確定。

**共用 helper**：`0x0800D840` 發幀（src,dst,cmd,len,data）；`0x0800D3C8` 經 USART1（`0x40013800`）逐 byte 送出；`0x0800F9E4` 電池 UART 用嘅 byte-stuffing；`0x0801C2A4`／`0x0801C3EA` RTC（I²C `0xA2`／`0xA3`）寫／讀。

**未解碼**：`0x4A`、`0x4B`、`0x4C`、`0x53`、`0x59` 嘅實際用途，以及 servo-bus 模板 (aa,ab) 兩個 byte 嘅語意；`0x0A`、`0x0C`、`0x0D`、`0x0E`、`0x21` 嘅 servo 子碼，本表只記錄 firmware 側觀察，冇同上面真機結論逐個覆核。

### 原廠 base.3.002（ubtech-open-lynx）對照

來源：`com.ubtechinc.alpha2services_base.3.002.apk`（jadx，3121 個 class 入面 4927 個 Java 檔，已混淆，主要邏輯喺 `defpackage/*`）。以下全部係靜態分析，未上機。

**架構同 1.1.7.3 唔同嘅地方**

- **只有胸板串口**：`qv`（SerialPortOp）開 `/dev/ttySAC0`（`ro.front.serial`），115200。串口 facade `rd` 只收 `board==0`，頭板會報 `Unsupported head command!!!`。`qv` 雖然有頭板（`ttySAC1`）分支，但全 APK 冇任何 `new rc(ctx, 1)`，所以 `tl.a(lr)` 嘅頭幀分發（0x81 頭鍵、0x82 聲源）係**死碼**。頭鍵經 `libhead_key_mgr.so`（`HeadkeyManager`）、頭燈經 `libhead_led.so`（`LedControl`）JNI，唔走串口。
- **封包格式**同 1.1.7.3 一樣：`F8 8F len dst idx cmd params checksum ED`（`qx`）。上行判定：`cmd>=0x80`，或 `dst==0 && idx==0`，就當主動上報，以 `NotificationCenter` 發 `lr` 事件交 `tl` 分發；下行 `cmd<0x80 && dst==1` 就按 (dst, cmd, idx) 配對回覆，回覆 `param[0]!=0` 當失敗並可重發。
- **發送行為**：`cmd==0x96` 唔等回覆（fire-and-forget）；胸板 `0x03` 只等 10ms，其餘等 2 秒。錯誤碼：`-1003` 逾時、`-1004` 中斷、`-1005` 配對唔到（`qv`），`-1001` 取唔到 index（`rc`）。
- **冇嘅功能**：關機 handshake（0x02／0x19／0x16）、RTC／鬧鐘（0x1A–0x1E）、升級（0x30–0x32）、0x07／0x09／0x15／0x38、全部頭板命令。

**base.3.002 實際會發嘅胸板 cmd（23 個 `io` 子類，全部掃到）**

| cmd | 類別／op | payload | 備註 |
|---|---|---|---|
| `0x03` | `is`／`oc` | `[舵機資料..., 時間 short]` | 動作播放（`SENDMOTOR`） |
| `0x05` | `jg`／`nv` | `[id, 角度 short, 時間 short]` 5 byte | 單舵機轉動 |
| `0x06` | `ix`／`nx` | `[id]` | 讀角度（`e==true`，轉動前先讀） |
| `0x17` | `ix`／`nz` | `[id]` | 讀角度（`e==false`）；聲源轉頭讀 servo 19 用呢條，唔係 0x06 |
| `0x0A` | `ir`／`nu` | `[id, 新 id]` | 改舵機 ID |
| `0x0C` | `jc`／`od` | `[id, 值 short]` | 寫舵機偏差 |
| `0x0D` | `iw`／`ny` | `[id]` | 讀舵機偏差 |
| `0x0E` | `iz`／`ob` | `[id]` | 讀舵機韌體版本（`EnterMototInfoMsgHandler`） |
| `0x14` | `jk`／`og` | `[狀態]` | WiFi 狀態 |
| `0x21` | `iy`／`oa` | `[id]` | 讀舵機硬件 |
| `0x33` | `jb`／`ol`、`ju`／`om` | `[00]` | 讀胸板版本（兩個 op 同 payload） |
| `0x34` | `jd`／`nw` | `[20 個角度, 時間 short]` 22 byte | 設全身角度 |
| `0x35` | `je`／`oj`、`oo` | 查詢 `[02]`；設定 `[開?1:0]` | 充電時播放 |
| `0x36` | `jm`／`ot` | `[長度+2, 資料..., 0x79 'y']` | 寫 SID EEPROM（序號） |
| `0x37` | `ja`／`on` | `[0x20]` | 讀 SID EEPROM |
| `0x39` | `iv`／`ok` | `[03]` | `VersionCollector` 讀電源資訊 |
| `0x40` | `jj`／`or` | `[z?1:0, z2?1:0]` | 省電模式 |
| `0x44` | `jh`／`op` | `[0/1]` | 咪鑰匙 LED／靜音 |
| `0x48` | `ji`／`oq` | `[開?1:0]` | PIR 開關 |
| `0x49` | `jl`／`os` | `[00]` | `CHEST_SHUTDOWN_SETTING`：`[00]`＝可以關機；首次開機寫一次（upgrade APK 嘅 `forbidPowerOFF` 用 `[01]` 禁止關機） |
| `0x8A` | `iq`／`oi` | `[00]` | 回應 DC 狀態 |

**base.3.002 收到上行 cmd 後做嘅動作**（`tl.b(lr)` switch + 各訂閱者）

| cmd | 條件／解析 | 動作 |
|---|---|---|
| `0x80` | `param[0]==0` 低電；`param[1]` 電量；5-mic `len==3` 時 `param[2]==1` 充電中；2-mic `param[1]==0xCC` 當充電中 | 低電、未充電、未警告過：停動作＋隨機播 `offline_power_lower` TTS，記低已警告；之後更新電量 |
| `0x83` | — | 發 `li`：停動作、停語音、`AppManager` 收尾、`TXAIAudioPlayerControl.pause()`，播 `robotManualShutDown` TTS（結束後原廠關機流程）；只做一次 |
| `0x86` | `ld{a=param[1], b=param[0]==0}` | 訂閱者係空 handler，冇動作 |
| `0x8A` | `inserted = param[0]==1` | 插電且「充電時播放」已開：播 `action_stand_up`（type 4）；否則：充電播放已開就先停動作，再回發 `0x8A [00]`（拔電，或者插電但冇開充電播放都會回發） |
| `0x8B` | `lu{a=param[0], b=short(param[1],param[2])}` | 聲納距離；冇訂閱者 |
| `0x8C` | `forbid = param[0]==3 \|\| (param[0]==5 && param[1]<=18)` | 更新「可播動作」旗標；`forbid` 時播 `forbid_action_hint` TTS。**唔會停動作**（1.1.7.3 會） |
| `0x8D` | `param[0]==1` | 播 `tempreture_too_high` TTS |
| `0x91` | 咪鑰匙；`param[0]` 1＝按下、其餘＝放開 | 先 `sendMuteKeyIntent`；`mute_key_state` 開時：按下記時並 3 秒後觸發 `e()`（未連 WiFi 就開始配網，已連就 `b(true)`）；3 秒內放開：已連 WiFi 就 `b(true)`，否則切換靜音（發 `0x44 [0/1]`＋5-mic 咪 LED `START/END_MUTE`） |
| `0x93` | `lg{a=param[0]==1}` | 轉 `sendMuteKeyIntent`；冇訂閱者 |
| `0x94` | `ku{a=param[0]==0}` | 冇訂閱者 |
| `0x81`／`0x82`／`0x84`／`0x85`／`0x87`／`0x88`／`0x89`／`0x8E`／`0x8F`／`0x90`／`0x92`／`0x95`／`0x96` | — | 全部係 dispatcher 明列嘅 no-op case（已知但忽略） |

### 原廠 alexaservices 系列對照

來源：ubtech-open-alexaservices release `1.0` 三個 APK（jadx）。靜態分析，未上機。

- **`com.ubtechinc.alpha2services.apk`**：1.1.x 系列嘅 alexa 版（部分混淆，`service/g/a.java` 係主 dispatcher，冇獨立常數類，cmd 數值直接內嵌）。胸板 switch 係 `-127 -125 -121 -119 -118 -117 -116 -115 -111 -109 -108 -106 48 49 50`：**冇 `0x92`（過熱蹲下）**；`0x8A` 只停動作＋回發 `[00]`，**插電唔會播站起**；`0x8C` 停動作＋播提示；`0x8D` `param[0]==1` 播過熱提示；`0x94` 有名（見上表）。會發嘅胸板 cmd：`0x01 0x02 0x04 0x06 0x16 0x1C 0x1D 0x33 0x35 0x36 0x37 0x39 0x40 0x49 0x8A 0x96`；頭板：`0x16 0x20 0x27 0x33 0x96`。
- **回覆解析**：`0x33` 胸板版本、`0x39` 電池模組版本（`RobotVersion.BATTERY_VERSION`）、`0x35` 回覆 `bArr[2]`＝充電播放、`0x37` 回覆由 index 2 起 32 byte，遇 `'y'` 結尾取序號（`Robot_SerialNumber`）；`0x1D` 回覆 7 byte，有網絡時間時回寫胸板 RTC（`0x1C`）。
- **`com.ubtrobot.leen.alpha2alexa.apk`**：Alexa 應用，自己唔開串口，經 `alpha2serverlib` AIDL：只發 `0x06 [19]`（讀 servo 19，聲源轉頭）同 `0x34`（站姿 20 byte＋時間 short）；收 `0x06` 回覆（layout 見上表）；頭板幀 `onListenSerialPortHeaderRcvData` 只 log。硬件版本以 `ro.hardware.version` 判斷：`alpha2_10005`＝5-mic、`alpha2_10002`＝2-mic（同 open-alpha2 `HardwareVersion` 一致）。
- **`com.ubt.lynxupdate.apk`**：OTA 更新（Volley＋bsdiff `PatchUtils`、`UpdateAidlService`），**冇任何串口 cmd**。

### 原廠 upgrade APK（`com.ubt.alpha2.upgrade_base.2.003.apk`）對照

來源：ubtech-open-lynx release `1.0`（jadx，3732 個 Java 檔，**未混淆**）。`com.ubt.alpha2.upgrade.serial.ChestCmds` 係一份有名嘅胸板 cmd 總表，已用嚟補返上表缺嘅常數名。靜態分析，未上機。

**升級 app 嘅串口做法**

- 升級前 `SysApi.enterUpgradeMode()`（請主服務放開串口），自己開串口（胸板 `ro.front.serial`，預設 `/dev/ttySAC0`；頭板 `/dev/ttySAC1`），115200，完事後 `exitUpgradeMode()`。
- 封包格式同其他 APK 一樣（`F8 8F len sid idx cmd params checksum ED`，checksum＝由 `len` 起逐 byte 相加取低 8 bit）。下行 `sid=1`；上行回讀 `sid=0 idx=0`。
- 錯誤碼：`-1001` 忙（取唔到 index）、`-1002` 寫入失敗、`-1003` IO、`-1004` 未知、`-1005` 配對唔到（UNDO）、`-1006` 逾時。同 base.3.002 嘅碼唔同，唔好混用。

**韌體升級協議（`EmbeddedModelUpgradeTask`）**

| 步驟 | 胸板 | 電池模組 | payload |
|---|---|---|---|
| 開始 | `0x30` | `0x45` | `[檔案長度 4 byte 大端]` |
| 分頁（每次 ≤128 byte，逐頁等回覆） | `0x31` | `0x46` | `[本頁長度 2 byte 大端, 資料...]` |
| 完成 | `0x32` | `0x47` | `[檔案 MD5 16 byte]` |

- 每步都等同 cmd 回覆，`error==0` 先行下一步；分頁失敗即中止並 `closeSerialPort`。
- 完成成功後記 `needReboot`：`ScheduleManager` 發 `android.intent.action.REBOOT`（`nowait=1`）重啟 Android；`UpgradeManager` 另有路徑殺 `com.ubtechinc.alpha2services` 再重啟主服務。
- 升級前後用 `0x49`：`forbidPowerOFF(true)` 發 `[01]`（禁止關機），全部完成發 `[00]`。
- `UpgradeModel` 有 `embedded-head`、`embedded-motor` 模組名，`SerialType` 亦有 `TYPE_HEADER`，但實際只有 `ChestModuleUpgradeTaskTask`（0x30–0x32）同 `BatteryModuleUpgradeTaskTask`（0x45–0x47）兩個任務；**頭板、舵機（0x10／0x11）升級 task 呢個 APK 冇實作**（舵機只有常數＋上行通知 `0x86`）。1.1.7.3 `RobotSoftWareUpdate` 係咪真係升級頭板仍然要睇其 payload，未驗證。
- open-alpha2 已實作兩個任務：胸板 `ChestUpgrade`（0x30–0x32）同電池 `BatteryUpgrade`（0x45–0x47，兩者共用胸板串口，`ApiDispatcher` 擋同時啟動）；電池固件只收恰好 45056 bytes（0xB000 app 區，例如 `battery-V2.3.bin`），寫 `/sdcard/AlphaII_BATTERY_fw.bin`，上載後／開始前雙重驗大小，電量 ≥50%，每頁重試 3 次；API `/api/battery/upgrade`、`/api/battery/upgrade/status`、`/api/battery/upgrade/abort`、`/upload/battery`，WS 事件 `battery_upgrade_progress`／`battery_upgrade_done`。

**`ChestCmds` 標示 `@Deprecated` 嘅 cmd**：`0x07`、`0x08`、`0x09`、`0x0B`、`0x13`、`0x15`、`0x16`、`0x18`、`0x38`、`0x41`–`0x43`；上行 `0x81`、`0x82`、`0x84`、`0x87`、`0x89`、`0x97`。（`0x92`、`0x85`、`0x88`、`0x8E`、`0x8F`、`0x90`、`0x95` 喺呢份表冇出現。）

**同 1.1.7.3 比較**

- `0x92` 同 `0x89`：base.3.002 係 no-op；1.1.7.3 先會「過熱蹲下＋關馬達電」同工廠測試觸摸板。
- `0x8C`：base.3.002 只播提示，1.1.7.3 另外會停動作。
- `0x8A`：插電但「充電時播放」冇開，base.3.002 照樣回發 `[00]`，1.1.7.3 唔回發。
- 省電（`ic.a(boolean)`）：進入 ＝ 停動作 → `qs.a().b()`（疑似停語音，未反查）→ `TXAIAudioPlayerControl.pause()` → `0x40 [1,1]` → 設 `qi` 省電旗標 → broadcast `ACTION_CHANGE_SAVEPOWER_MODE=true`；離開 ＝（充電播放已開就先 `0x35 [1]`）→ `0x40 [0,0]` → 清旗標 → broadcast `false`。冇頭燈步驟（冇頭板串口）。頭鍵 6 喺省電中會先 `ic.a(false)` 再播 `action_wakeup_0`。
- 聲源轉頭（死碼，邏輯仍可參考）：`to` 以 `nz(19,false)`＝`0x17 [19]` 讀 servo 19 角度，2-mic 距上次 >1 秒且角度差 >5 先轉；5-mic 將角度映射到 -90..90；最後 `nv` 發 `0x05 [19, 角度 short, 500ms]`。




**頭部 MCU（head，經 `Alpha2Intent.ALPHA_SERIAL_HEADER_SERVER` bind）**：

| Byte（十進位） | Hex | 常數名 | 用途 | 狀態 |
|---:|---:|---|---|---|
| 1 | `0x01` | `LED_EAR` | 傳統耳朵 LED | ✅ 已用（**僅 2-mic**）——`setEarLed2Mic` payload `[FF FF 09 up BE16 down BE16 run BE16]`（9 B，bright 官方寫死 9）；5-mic 頭板已失效，改用 `libhead_led.so` JNI |
| 2 | `0x02` | `LED_EYE` | 傳統眼睛 LED | ✅ 已用（**僅 2-mic**）——`setEyeLed2Mic` payload `[FF FF 09 color up BE16 down BE16 run BE16]`（10 B）；5-mic 已失效 |
| 3 | `0x03` | `LED_MOUTH` | 嘴部 LED | 未用過（嘴部 LED 走 JNI `LedControl.ledSetMouth`，唔經串口） |
| 4 | `0x04` | `INFRARED_SETTING` | 紅外線設定 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：`EventHandlerConfigureInfrared` 發（紅外線設定） |
| 5 | `0x05` | `STARTUP_CMD` | 開機指令 | ✅ 已用（**僅 2-mic**）——`init2Mic()` 開機頭板初始化第一條，無 payload（`HEAD_CMD_INIT_2MIC`） |
| 6 | `0x06` | `HEAD_PAUSE_CMD` | 暫停 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：Ears／Eyes／Mouth LED block 嘅 `pausePlay` 發，無 payload |
| 7 | `0x07` | `HEAD_CONTINUE_CMD` | 繼續 | 未用過（源碼無 call site）；**原廠 1.1.7.3**：Ears／Mouth LED block 嘅繼續播放發，無 payload |
| 8 | `0x08` | `STOP_CMD` | 停止 LED | ✅ 已用（**僅 2-mic**）——停燈：payload `[1]`＝耳、`[0]`＝眼 |
| 10 | `0x0A` | `HEAD_CMD_EAR_LED` | 語音狀態耳燈（2-mic） | **原廠 1.1.7.3 專有，之前漏寫**——`Alpha2SpeechStateIndication.startEarLED()` 僅 `sAlpha2HardwareVertion==0`（2-mic）時發，例 `01 03 00 40`（4 byte；jadx 會將最後嘅 0x40 顯示成 `CHEST_POWER_SAVE`，係常數巧合）。5-mic 改行 `LedControl.ledSetHead`。open-alpha2 源碼無 call site |
| 11 | `0x0B` | `HEAD_CMD_EYE_LED` | 語音狀態眼燈（2-mic） | **原廠 1.1.7.3 專有，之前漏寫**——`Alpha2SpeechStateIndication.stopEyeLED()` 於 2-mic 發 `[00 00]`（進／離省電、關機前都會先行）；5-mic 改行 `LedControl.ledSetOFF(0)`。open-alpha2 省電流程用到（見下方「省電模式」） |
| 21 | `0x15` | `HEAD_ACTION` | 頭部動作 | 未用過（源碼無 call site） |
| 22 | `0x16` | `HEAD_SHUTDOWN` | 頭部關機 | ✅ 已用（原廠 1.1.7.3 同本 App 關機 handshake）——`processPowerOff()` 送完胸板 0x02 後即刻送 `sendCommand((byte) 22, null, 0)`，serial service 組幀時補 `0x00`（線上 payload `[00]`）；同胸板 `0x16`（藍牙狀態）同值但屬不同 MCU |
| 25 | `0x19` | `SOUND_CONTROL`／`HEADER_SEND_AMP` | 聲音控制／音量放大 | 未用過（源碼無 call site） |
| 32 | `0x20` | `HEAD_BLUETOOTH_OPEN` | 開藍牙 | ✅ 已用（**僅 2-mic**）——`init2Mic()` 第二條，payload `[1]`（源碼常數名 `HEAD_CMD_READY_2MIC`，官方 `HeadStartThread` 同款）；**原廠 alpha2services（alexa 版）**：`services.bluetooth.open` 廣播發 `[00]` |
| 39 | `0x27` | `HEAD_CONTROL_BYPASS`／`HEADER_SEND_NOISE` | 頭部降噪開關 | ✅ 已用——`setNoiseReduction(open)` payload `[open ? 0 : 1]`（`0`＝開降噪，同直覺相反）；開機預設送 `[0]`；降噪開關 API 共用；**原廠 alpha2services（alexa 版）**：語音引擎係 `SPEECH_NUANCE` 時發 `[01]`，其他引擎發 `[00]`；`com.ubt.alpha2.digital.decode` 廣播時發 `[01]` |
| 48 | `0x30` | `HEAD_CMD_START_UPDATE` | 開始韌體更新 | 未用過（頭部無升級實現）；**原廠 1.1.7.3**：`RobotSoftWareUpdate` 對頭板同胸板都發（48／49／50），即 1.1.7.3 有對頭板發升級 cmd，「頭部無升級實現」只係指 open-alpha2；不過 upgrade.base.2.003 只實作胸板同電池模組，頭板升級未證實 |
| 49 | `0x31` | `HEAD_CMD_UPDATE_PAGE` | 更新分頁 | 未用過（頭部無升級實現）；**原廠 1.1.7.3**：同上 |
| 50 | `0x32` | `HEAD_CMD_UPDATE_END` | 更新結束 | 未用過（頭部無升級實現）；**原廠 1.1.7.3**：同上；回報 `0x32` 兩塊板都處理（POST XMPP event 61） |
| 51 | `0x33` | `HEADER_READ_VERSION` | 讀取版本 | 未用過（`RobotWire.HEADER_READ_VERSION` 只有常數，無 call site）；**原廠 1.1.7.3**：`AlphaMainSeviceImpl:3398/3405`、XMPP、Socket handler 對頭板同胸板一齊發，payload `param` |
| 33 | `0x21` | `HEADER_SYSTEM_REBOOT` | 頭部重開機 | ✅ 已用——`PowerControl.rebootResponse()` 經 `/api/misc/reboot` 先送原廠頭板 0x21（原廠 len=0 經 serial service 補 `0x00`，線上 payload `[00]`；只 reset 頭板 MCU），再排程以 app UID 執行 `setprop sys.powerctl reboot` 真正重開 Android（本機已實機驗證）；**原廠 1.1.7.3**：XMPP／Socket msgID 48 → 頭板 0x21 |
| -128 | `0x80` | `HEADER_SEND_OBSTACLE` | 障礙物（接收方向） | 未用過（頭幀只 publish `head_rcv`，源碼完全不解析）；**原廠 1.1.7.3**：`onEventHandlerTrigger(0, ...)` 事件觸發 |
| -127 | `0x81` | `HEADER_SEND_KEY` | 按鍵（接收方向） | 未用過（頭幀只 publish `head_rcv`，源碼完全不解析）；**原廠 1.1.7.3**：按鍵：`param[0]`==5 音量－、4 音量＋；6 或 7 ＝停動作／語音／鬧鐘＋`checkPowerSave()` 離開省電＋播 `action_wakeup_0`（蹲下站起），7 另外喺未進配網時開始 QR code 配網；之後 `sendHeadKeyEvent`（頭鍵經 `handleHeadKeyEvent` 嘅路徑則 7 係進／出配網切換）；**原廠 alpha2services（alexa 版）**：`param[0]` 另有 key 10（已知但冇動作）；4／5 按 `playingMode` 切換播放模式音量；每次按鍵 broadcast `key`（extra `param[0]`）。`alpha2alexa` 拍頭（key 6）有 3 秒去抖，3 秒內再拍忽略 |
| -126 | `0x82` | `HEADER_SOUND_DIRECTION` | 聲源方向（接收方向） | 未用過（頭幀只 publish `head_rcv`，源碼完全不解析）；**原廠 1.1.7.3**：`param[1]` 角度；距上次超過 1 秒、冇喺 QR code、冇停聲源定位、角度差大過 5 時，向胸板發 `0x06 [19]`（讀 servo 19）再 `sendSpeechAngle` |
| -125 | `0x83` | `HEADER_FALL_DERECTION` | 跌倒方向（接收方向） | 未用過（頭幀只 publish `head_rcv`，源碼完全不解析）。⚠ 同數值嘅胸板 `0x83` 係關機通知，兩者不同義；**原廠 1.1.7.3**：`param[0]==1` 觸發「躺著起來」，否則「趴著起來」 |
| -124 | `0x84` | `HEADER_HIGHT_TEMP` | 過熱（接收方向） | 未用過（頭幀只 publish `head_rcv`，源碼完全不解析）；**原廠 1.1.7.3**：亦無 case，冇人處理 |
| -106 | `0x96` | `HEADER_SEND_TRANSFORM` | 姿態轉換（接收方向） | 未用過（頭幀只 publish `head_rcv`，源碼完全不解析）；**原廠 1.1.7.3**：**兩個方向都有**——頭板收到原樣轉發去胸板（見胸板 0x96） |

**Mouth LED 不屬於 AIDL**：這個 App 的嘴部 LED 功能（`MouthLedData` class）雖然看起來好像和 `LED_MOUTH`（cmd byte 3／`0x03`）有關，但**實際上完全不走 AIDL／`sendCommand` 這條路**——它直接 JNI call `com.ubtechinc.mic5.LedControl.ledSetMouth(int,int,int,int,int)`（原生方法，在 `libhead_led.so` 裡面實作），這個 class 來自另一個獨立的官方 demo APK（`alpha2demo`），不是 `com.ubtechinc.alpha2serverlib.aidlinterface` package 底下的任何 interface。實測發現全部 5 個參數裡面，只有 2 個有確認效果（`breatheSpeedMs`、`offDurationMs`），其餘意義未明。詳細參數語意見 `MouthLedData.java` 的 class javadoc。

---

## 6. `Alpha2RobotApi` 高層 wrapper 行為備忘

`Alpha2RobotApi` 是包住整整 17 個 AIDL interface 的單一 facade，真正用這份 SDK 的時候通常不會直接碰 AIDL Stub，而是用這層 wrapper。以下是幾個對正確使用這層 wrapper 很關鍵、但純看方法簽名看不出的行為。

**Error code 語意**（`UbxErrorCode.API_ERROR_CODE`）：

| 值 | 意義 |
|---|---|
| `API_ERROR_SUCCEED` | Call 已被接受／轉發給機械人（不代表機械人實際做了事——`sendCommand` 這類 fire-and-forget call 只代表送出成功） |
| `API_ERROR_NOT_INIT` | 對應的 service 未初始化（沒 call 過對應的 `init*Api`）或者 binder 未連接好 |
| `API_ERROR_APPID_NOT_ACTIVE` / `API_ERROR_AUTHORIZE_ERROR` | 舊有 store 授權失敗的遺留 code——這個 open SDK 不再做授權門檻，正常運作下不會見到 |
| `API_ERROR_FAILED` | Binder 連接好、call 都送到了，但底層 AIDL 方法本身回 `false`（例如 5mic LED 那組方法，它們不像 `sendCommand` 那樣 fire-and-forget，會真正回報 native driver 的執行結果） |

**Bind 是 async，不可以以為 constructor 一 return 就立刻可以用**：`init*Api()` 只是 call `bindService()`，`ServiceConnection.onServiceConnected()` 什麼時候觸發完全看 Android 排程，不保證 constructor return 那一刻就已經連接好。`isChestAvailable()`／`isHeaderAvailable()`／`isBlueToothSerialAvailable()` 這類方法**只是 check 這個 `*ServiceUtil` object 有沒有被建構過，不是 check 這個 bind 真的完成了**——在 bind 完成之前送出的 command 會用一個未設定／預設值的 session id，而且 `sendCommand()` 的 boolean 結果在不少高層 wrapper 裡面（例如 `header_start*`/`chest_Send*` 這類）**沒被檢查**（只 catch `RemoteException`），所以太早 call 可能會在機身側靜靜地沒反應，但 app 這層仍然會見到 `API_ERROR_SUCCEED`。要避免這個 race，在 `initChestSerialApi()`／`initHeaderSerialApi()`／`initBlueToothSerialApi()` 之後、送第一個 servo／LED 指令之前，應該在背景 thread 先 call `waitChestReady(timeoutMs)`／`waitHeaderReady(timeoutMs)`／`waitBlueToothSerialReady(timeoutMs)`（這幾個 wait 方法在主 thread 上 call 會立刻 return，不會 block；`timeoutMs` 現在已經真正生效，不會再被忽略）。

**TTS 和 ASR 引擎綁定已經分開了，不要將兩者混為一談**：`Alpha2RobotApi` 內部有兩個獨立的 `Alpha2SpeechMainServiceUtil` 欄位——`mSpeechServiceUtil`（一開機用通用 `ALPHA_SPEECH_MAIN_SERVER` 別名綁定一次，TTS 永遠只用這個，不會再 release/rebind）和 `mAsrServiceUtil`（`speech_switchEngine()` 專用，可以直接綁到 `ALPHA_NUANCE_SPEECH_MAIN_SERVER`／`ALPHA_IFLYTEK_SPEECH_MAIN_SERVER`）。這個分野的原因、和 direct-engine binding 已知會讓 TTS session 壞死的真機證據，見第 1.1 節「引擎選擇」段落，不在這裡重複。`startSpeechNoWakeup`／`setRecognizedLanguage`／grammar 三類 ASR call 會經內部 `currentAsrTarget()` 自動選用著哪個 binding，call 方不用自己判斷。

**動作清單的 blocking wait 有 5 秒上限**：`Alpha2RobotApi.action_getActionList()` 本身是 async（結果經 `IAlphaActionListListener` callback 送回），但這個 App 的 HTTP `action/list` endpoint 用了一個 `CountDownLatch` 將它包成 blocking、最多等 5 秒。如果機械人服務初始化很慢，第一次取列表可能會 timeout 回空列表——可以再取一次。

**藍牙／XMPP 沒有對應的高層驗證方法**：`bluetooth_sendCommand()` 的 `nCmd` 值未經任何真機驗證（不像 chest/header serial 那樣有對應的 `chest_configureSonar()`／`header_setNoise()` 這類已知安全的固定值封裝），暴露成一個薄薄的 passthrough，用的人要自己試。`Alpha2XmppServiceUtil` 是 process-wide singleton（`getInstance()`），`sendCustomXmppMessage` 的 `type` 參數用途未反查，保留純粹做 API 完整性，在這台機的韌體未經驗證。

**原廠 1.1.7.3 藍牙 cmd（`AlphaMainSeviceImpl:1539-1567`）**：App 經 `mAlphaBlueToothServer.sendCommand` 發 `0x00`、`0x0A`、`0x02`；`Alpha2BlueToothCallBinderManager` 收 `0x01`、`0x02`、`0x11`、`0x1D` 四個 case。payload 語意未反查。

**`getServerVersion()` 是寫死字串，不是真正查詢**：`Alpha2RobotApi.getServerVersion()` 底層 call `AlphaMainServiceUtil.getVersion()`，而這個方法**直接回一個寫死在 code 裡面的常數字串 `"2.0.0.1"`**，不會 bind service 去問機械人實際版本，不可以當它是機身即時狀態的可靠來源。

---

## 7. 相關但不是 AIDL 的普通 Broadcast Intent

以下這些**不是 Binder call**，是普通 Android `Context.sendBroadcast()`／`registerReceiver()`——也就是說打不通都不會影響任何 AIDL binder 連接，也不受 transaction id 順序規則管，但因為和上面幾個 AIDL 方法（尤其是 `chest_configureSonar()`／`chest_setPirSensorEnabled()`）關係密切、容易混淆，在這裡一併記錄，讓人不會誤將這些當做 AIDL 的一部分。

| Broadcast action | Extra | 意義 | 狀態 |
|---|---|---|---|
| `com.ubtechinc.services.chest`（`StaticValue.CHEST_ACTION`）| `"value"`（`byte[]`）| 胸口 MCU raw command byte 的全域轉發，**心口 mute 鍵（`-111`）和 PIR 觸發（`-109`）兩個都經這條路送出**——不是經第 3.1 節那個 `IAlpha2SerialPortService.onListenSerialPortRcvData()` AIDL rcv callback | ✅ `-111`（心口 mute 鍵）和 `-109`（PIR）已在真機確認會觸發，用「掃描整個 `byte[]` 陣列找目標值」的做法讀取，不靠固定 index（因為 SDK 有沒有拆掉 wire frame header 未 100% 確認）。**PIR 觸發的穩定性有保留**：官方 `AlphaMainSeviceImpl` 自己的 log 顯示它持續、密集地收到 `-109`，但這個 App 自己的 `RobotEventReceiver` 實測有一次一直只收到過一次（還是 `-115` 不是 `-109`）——也就是說這個 broadcast 本身可能有 gate／rate-limit 讓不是每次都轉發給第三方 app，不是一個保證穩定的事件源 |
| `com.ubtechinc.sonar.distance`（`StaticValue.SONAR_DISTANCE_ACTION`）| `"sonar_distance"`（`int`，`StaticValue.SONAR_DISTANCE_EXTRA`）| 聲納實際距離讀數（cm，未 100% 確認單位，但 config command 的 threshold byte 看起來單位一致）| ✅ 這台機確認是聲納讀數的真正來源，要先 call `chest_configureSonar()`（cmd=4, sub-cmd=10）才會開始收到 |
| `com.ubtech.securityCamera.pirStatus` | `"pirStatus"`（`byte`，1=有人進入 0=無人離開）| PIR 通知（和 `CHEST_ACTION` 那條不同的獨立 action，經官方 `SecurityCameraUtil.isMonitoringEnabled()` gate 才會轉發）| ⚠️ **未經真機驗證，這台機上這個 gate 一直沒 fire 過**——反編譯確認 `SecurityCameraUtil` 這個 class 在這台機的韌體版本根本不存在，理論上這個 broadcast 不會被送出。保留純粹做向後相容，等將來換了支援的韌體版本時兩條路都餵去同一個前端事件 |
| `com.ubtechinc.key` | `"key"`（`Byte`）| 頭部按鍵 | ⚠️ 反編譯 `alpha2services_base` 3.0.0.2 整個 APK 找不到任何 `sendBroadcast("com.ubtechinc.key")` 出處——在這個韌體版本實際上是死 code，永遠不會觸發，保留純粹向後相容 |
| `come.ubt.alpha2.gesture` | `"getstureDirection"`（拼字是原廠錯字，`Integer` 非 `String`）| 頭頂 `+/-` pad 按鍵事件（非視覺手勢）—— `NativeClassJni` 輪詢 `/dev/input/event*` `rk29-keypad` 經 `com.example.t01.nativeClass.onNativeCallback(I)` 轉發。實測值為 `Integer` `raw = (eventCode << 8) | 0x01`，低位恆 `0x01`，高位 `eventCode` 才是事件：`0x5a(90) "-" 按住`→`23041`、`0x5b(91) "-" 放開`→`23297`、`0x5c(92) "+" 按住`→`23553`、`0x5d(93) "+" 放開`→`23809`、`0x5e(94) 雙鍵齊按`→`24065`、`0x5f(95) 雙鍵齊放`→`24321`（`MainActivity.java:850` 已實測對照）。用 `getStringExtra()` 會拋 `ClassCastException`，須用 `Bundle.get()`/`getIntExtra()` 讀 |
| `com.ubtechinc.services.Action.ACTION_STOP` | 沒有 extra | 機身側動作播放被外部打斷停止（全域，不限於自己 call 著那個 session）| 反編譯確認 `AlphaUtils.sendActionStopIntent()` 發出 |
| `com.ubtechinc.services.Action.ROBOT_INTERRUPTED` | 沒有 extra | 機械人整體被打斷（通常和 TTS／動作一起停）| 反編譯確認 `AlphaUtils.sendInterruptIntent()` 發出 |
| `com.ubtechinc.services.ABOUT_TTS`、`ALPHA_SOCKET_ASR_OK`、`SPEECH_ANGLE_5MIC`、`LED_ACTION`、`IFLY_OFFLINE_CMD`、`NUANCE_OFFLINE_CMD`、`POWER_SAVE`、`ALPHA_NOTIFY_POWER` | 未定 | 由 `SpeechServiceImpl`／`SpeechManager`／`AlphaMainSeviceImpl` 發出，看名字和 TTS／ASR／mic／電源狀態有關 | ⚠️ 純粹反編譯 bytecode 看不到「什麼時候會實際觸發」，只知道 action 字串和 `putExtra()` key 名／型別。全部先 register 著、統一經 `mic_broadcast_debug` 事件轉送去 log，等收集到實際觸發的 payload 之後才決定哪幾個要拆成獨立事件 |

**`LED_ACTION`（`com.ubtechinc.services.LED_ACTION`）這個 broadcast 值得特別留意**：`setWakeState(true)`（第 1.1 節 transaction #7）觸發機身拿回 mic 那一刻，`alpha2services` 內部會自己發這個 broadcast 去停耳朵 LED，作為側面效應。如果自己的 app 剛好在這一刻也想設 LED 狀態，會和這個內部 broadcast 相撞（見第 3.1 節「持續運作的假熄燈循環」段落的類似問題）。解法是將自己的 LED 指令延後到 `releaseMicForAudioIo()`（和它那 300ms 等待）完成之後才送，或者像頭部 5mic LED 那樣做持續補發。

---

## 附錄：全部 Bind Action 一覽（`Alpha2Intent.java`）

這些字串（包括打錯字的 `"Speeck"`）是機械人實際註冊的 action name，是 wire contract 的一部分，不可以「修正」錯字：

```java
ALPHA_SERIAL_SERVER            = "com.ubtechinc.services.AlphaSerialPortServices"
ALPHA_SERIAL_HEADER_SERVER     = "com.ubtechinc.services.AlphaSerialPortHeaderServices"
ALPHA_SOCKET_SERVER            = "com.ubtechinc.services.Alpha2SocketServices"      // 未有對應.aidl
ALPHA_ACTION_SERVER            = "com.ubtechinc.services.AlphaActionServices"
ALPHA_BLUETOOTHSERIAL_SERVER   = "com.ubtechinc.services.AlphaBlueToothSerialPortServices"
ALPHA_MAIN_SERVER              = "com.ubtechinc.services.MainService"               // 未有對應.aidl
ALPHA_NUANCE_SPEECH_MAIN_SERVER  = "com.ubtechinc.services.NuanceSpeeckServices"
ALPHA_IFLYTEK_SPEECH_MAIN_SERVER = "com.ubtechinc.services.IflytekSpeeckServices"
ALPHA_SPEECH_MAIN_SERVER       = "com.ubtechinc.services.SpeechServices"
ALPHA_XMPP_SERVER              = "com.ubtechinc.services.Alpha2XmppServices"
```

`ALPHA_SOCKET_SERVER`（`Alpha2SocketServices`）和 `ALPHA_MAIN_SERVER`（`MainService`）這兩個 action 有註冊常數，但它們對應的 AIDL interface **未在這次 17 個之內**，也就是說這兩個 service 綁了之後用哪個 interface 溝通還沒反查。如果後續要用這兩個 service，要再對照 APK 找回它們各自的 `Stub` class。

---

## 反編譯方法

這份文件全部數據都來自用 `androguard` 直接讀取 `alpha2services` v1.1.7.3.20 這隻 APK 的 `ISomeInterface$Stub.onTransact()` bytecode，抽取那個 `sparse-switch` 裡面實際 call 著哪個方法、幾個參數、什麼型別——這是 transaction id 的 ground truth，比起靠 class/method 名或者 `TRANSACTION_*` 常數的名字來推斷更可靠（後者順序未必反映真實 declaration order）。

---

## 附錄：電池 MCU 協議（胸板 ↔ 電池）

來源：`battery-V2.3.bin`（release `beta2`，SHA-256 `77fe69893d809e7cb099a2fcd3b62293b04e09263d9aba8a9006f3f4de7f3ad3`）同胸板 V352 嘅**靜態反組譯，未上機**。

呢度嘅 cmd 同上面胸板 cmd 係**兩個獨立編號空間**，號碼相同唔代表意思相同。

### 硬件

- MCU：MSP430G2855（板上絲印）；app 由 `0x4000` 起，向量表 `0xEFE0`，`0xF000` 以上嘅 bootloader 唔喺呢個 bin。
- 板號 `SUN-INTE-44-01`；測試點 `TX`/`RX`（UART）、`GND`/`TEST`/`RST`/`V3.3`（Spy-Bi-Wire）。
- 電量計：TI，經 SMBus（地址 `0x0B`）；型號未確認（bq30z55／bq40z50 系列）。

### Frame

```
胸板 → 電池:  F1 ID CMD LEN DATA… SUM F2     原廠胸板 ID = 02
電池 → 胸板:  F2 01 CMD LEN DATA… SUM F1
SUM = ID 至 DATA 尾嘅 8-bit 加總（escape 之前計）
Escape: F0→F0 02，F1→F0 01，F2→F0 00
```

9600 baud。電池韌體似乎唔檢查 ID。多 byte 數值係 big-endian（ASCII 除外）。

### 讀取指令

| CMD | 內容 | 回覆 data | Request frame |
|---|---|---|---|
| `0x30` | 生產日期 | 4B BCD | `F1 02 30 00 32 F2` |
| `0x32` | 韌體版本 | 4B ASCII（`V2.3`） | `F1 02 32 00 34 F2` |
| `0x33` | 廠商名 | 10B ASCII | `F1 02 33 00 35 F2` |
| `0x40` | 總電壓 mV | 4B | `F1 02 40 00 42 F2` |
| `0x41` | Cell 1–3 電壓 mV | 每個 4B | `F1 02 41 00 43 F2` |
| `0x42` | 電流絕對值 mA | 2B | `F1 02 42 00 44 F2` |
| `0x60` | 溫度，0.1°C（`61` 相同） | 2B | `F1 02 60 00 62 F2` |
| `0x80` | 狀態旗標 | 2B | `F1 02 80 00 82 F2` |
| `0x90` | 電量 % | 1B | `F1 02 90 00 92 F2` |
| `0xA1` | 滿充容量 | 2B | `F1 02 A1 00 A3 F2` |
| `0xA2` | 循環次數 | 2B | `F1 02 A2 00 A4 F2` |
| `0xA3` | 設計容量 | 2B | `F1 02 A3 00 A5 F2` |
| `0xA4` | 設計電壓 | 2B | `F1 02 A4 00 A6 F2` |
| `0xA5` | 序號 | 2B | `F1 02 A5 00 A7 F2` |
| `0xA6` | 電量計型號第 3–7 個字 | 5B ASCII | `F1 02 A6 00 A8 F2` |
| `0xA7` | 平均電流絕對值 | 2B | `F1 02 A7 00 A9 F2` |
| `0x31` | 讀 Info Flash C | 8B | `F1 02 31 00 33 F2` |
| `0xA9` | 讀 Info Flash B | 不定長 | `F1 02 A9 00 AB F2` |

容量、電壓單位按電量計預設（mAh／mV）推斷。

### 控制／寫入（危險）

| CMD | 作用 |
|---|---|
| `0x74` | 設內部旗標，回覆冇 data；胸板會定期發，用途未確認 |
| `0x99` | P1.5 係 high 就關斷輸出 |
| `0xA8` | erase 後寫 Info Flash B |
| `0xE1` | erase 後寫 Info Flash C（8B） |
| `0xB0` + `C3 3C` | 重啟，入更新模式：`F1 02 B0 02 C3 3C B3 F2` |

冇 unseal、清 PF、讀 PFStatus 嘅指令。

### `0x80` 旗標（按 TI 標準 SafetyStatus 位序推斷）

| Byte | Bit | 意思 |
|---|---|---|
| 0 | 2 | CUV 欠壓 |
| 1 | 2 | OCC 充電過流 |
| 1 | 3 | COV 過壓 |
| 1 | 4 | OTC／OTD 過溫 |
| 1 | 7 | OCD 放電過流 |

### 經胸板 `0x39` 透傳（未驗證）

payload 放 `ID CMD LEN DATA SUM`，胸板加 `F1`/`F2` 同 escape。回覆會唔會轉返 Android 未確認。

```
A6: f8 8f 0b 00 00 39 02 a6 00 a8 94 ed
41: f8 8f 0b 00 00 39 02 41 00 43 ca ed
```

透傳如果成立，`B0`／`A8`／`E1` 一樣會直達電池，唔好亂掃指令。
