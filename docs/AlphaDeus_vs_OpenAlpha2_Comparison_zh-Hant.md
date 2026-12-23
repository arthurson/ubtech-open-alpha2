# Alpha Deus Revival 與 Open Alpha2 全面比較

## 功能、安全性、代碼完整度

**製作日期：** 2026-12-22  
**本地套件：** `C:\Users\user\Desktop\alpha2\Program-Arthur\Program`  
**GitHub 專案：** `https://github.com/arthurson/ubtech-open-alpha2`  
**分析版本：** `main` 分支 commit `250a349`，beta 8.9，2026-12-22（release 2026-12-22）

> 本文根據本地安裝腳本、APK manifest、PDF 手冊，以及 GitHub 上的公開源碼（main `250a349`）、README、OpenAPI、CI workflow 與 release metadata 進行靜態分析。並未在實機上做硬件測試。  
> 符號：✅ 有／原生　🟡 部分／未驗證　❌ 未見／沒有　❓ 文件未提／無法確認

---

## 1. 摘要

這兩者**不是同一個專案的兩個版本**，而是用完全不同的方法解決同一個問題。

| | Alpha Deus Revival | Open Alpha2 |
|---|---|---|
| 本質 | 付費、閉源 Windows 安裝包，會 root 機械人，並安裝一個用個人憑證重新簽名、經 smali 修改嘅原廠 UBTECH `com.ubtechinc.alpha2services` APK；未獲 UBTECH 授權或認可 | 獨立開源 Android App `com.open.alpha2`，直接控制機械人硬件 |
| 安裝方式 | Windows 管理員權限 + ADB root + `/system` remount + 修改 `services.jar`——因為重新簽名後個 APK 已經唔可以再以 UID 1000／`android.uid.system` 身分運行 | 單一 APK，普通 `adb install`；或瀏覽器版 **Open Alpha2 Toolbox**（WebUSB ADB，裝 App 免 root） |
| 系統改動 | 有：停用簽名校驗、system UID、persistent 系統 App | 無：普通 sideload App，免 root、免改 system |
| 控制介面 | 瀏覽器 console，installer 指示 port 8080 | 瀏覽器面板 port 8888，10 個分頁＋Blockly＋Swagger |
| 源碼 | 沒有；付費閉源 binary APK（非官方 smali 修改）＋閉源 `patcher.exe`；無法排除隱藏或惡意行為 | 完整 Gradle 專案、GPL-3.0、3 個 CI workflow、25 個 Java 測試類、OpenAPI 268 paths |
| 適合 | 保留原廠 UBTECH 語音／行為、Sleep／Wake、Virtual Input、簡單本地復活 | 安全長期使用、API 自動化、Blockly、小智 AI、Lynx 5-mic 與 2-mic／4.4 支援、完整相機／音樂／電源控制 |

**結論：** Open Alpha2 在功能、可維護性、安全性與代碼完整度上都明顯較強。Alpha Deus Revival 只在需要保留原廠 UBTECH service stack，或者需要一個會改寫 `/system` 嘅方案時才有優勢，而且必須接受 root、改 system，以及信任一個無法驗證、可能藏有惡意程式嘅未授權閉源 binary 嘅風險。佢要 root 係為咗解決自己造成嘅問題：原廠 APK 一經修改再重新簽名，就唔可以再以 UID 1000 身分運行，所以 installer 索性停用簽名校驗，而唔係提供一個正常可安裝嘅 App。由於 APK 同 `patcher.exe` 都閉源，無法排除 malware。Open Alpha2 beta 8.9 已**預設啟用 panel token**、下載改用嚴格 TLS、加入 YouTube Music、物件追蹤、相簿、逐軸舵機開關、ONNX policy（實驗性）、跌倒自救（實驗性）、低電量保護，以及真正關機／重開機（胸板 `0x02[00]`、`setprop sys.powerctl reboot`，作者稱已實機驗證），大幅收窄 Alpha Deus 的優勢。

---

## 2. 分析範圍與證據

### 2.1 本地套件證據

| 項目 | 發現 |
|---|---|
| 安裝器 | `install.bat`，標題為 **ALPHA DEUS REVIVAL - SYSTEM INSTALLER** |
| 安裝流程 | `adb root`、`adb remount`、備份 `/system/framework/services.jar`、apktool 反編譯、`patcher.exe`、重新編譯、推回 patched JAR、卸載 UBTECH 內建 App、推送 actions／Vosk、安裝三個 APK、改寫 Wi-Fi 設定、重啟 |
| 主 APK | `APKs/output.apk` = `com.ubtechinc.alpha2services`，versionName `1.1.7.3`，versionCode `20`，`sharedUserId="android.uid.system"`，`persistent="true"`；用個人憑證自行簽名（唔係 UBTECH 簽名）——係原廠官方 APK 嘅非官方 smali 修改版（工作 folder 另有 `1.1`／`1.4` 等額外版本 APK 與 `alpha2-local.jks`） |
| 來源／授權 | 付費第三方修改原廠 UBTECH APK 嘅 smali；由個人重新簽名；未見 UBTECH 授權或認可 |
| 為何要 root | 重新簽名後同原廠簽名不符，Android 唔會再畀佢 `android.uid.system`（UID 1000）身分，亦唔會接受佢作為官方 App 更新；installer 因此要 root 機械人、改 `services.jar` 停用簽名校驗，再推個 APK 做 system App |
| Malware 風險 | 未授權第三方嘅閉源 APK＋閉源 `patcher.exe`；冇源碼、冇可重現 build；無法排除惡意或未公開行為 |
| 其他 APK | `alp.apk` = `com.ubtechinc.alphaenglishchat` 1.0.3；`googletts.apk` |
| Console | `install.bat` 指示開啟 `http://<robot-ip>:8080` |
| Recovery | `Recovery.bat` 可從 `/system/framework/services.jar.bak`、`saved/services.jar` 或 `saved/lynx/services.jar` 還原 |
| 文件 | 8 頁 `Alpha Deus Manual and Release Notes.pdf` |
| 官網 | `https://nexarobot.com.ar/`（西文）及 `/indexen`（英文）：Sebastián Lozano 嘅個人「Nexa Robot」網站；只有英文版有「Revive Your Own Robot / Request NEXA Software」區塊（Alpha 2 5-mic／Rockchip／Android 5.1 及 Lynx；明言 Android 4.4 不支援）；未見軟件價錢、授權、使用條款、隱私政策、退款或 UBTECH 授權／認可聲明 |
| 申請／啟動 | 申請表經 formsubmit.co 送去 `krausernexa@gmail.com`，收集姓名、email、型號、序號、Android 版本及備註；`AlphaSN.zip`（3.98 MB）內有 adb／fastboot 及 `Alphacheck.bat`，只讀 `ro.serialno` 同 `ro.build.version.release`，寫入 `AlphaDeus_Identity.txt`，再叫用戶 send 畀 Sebastian 換取「Alpha Deus Activation Key」；唔會驗證 chipset、mic 數量或 Lynx。唯一附帶嘅授權檔係 Android platform-tools 嘅 Apache-2.0 NOTICE |
| 源碼 | 沒有。只有 batch／sh 安裝腳本與預編譯 binary |
| 授權 | 根目錄 `LICENSE` 是 Oracle JDK 17 授權，不是專案授權；APK 本身係付費、閉源、修改自 UBTECH 專有 App，未見再散布授權 |
| 體積 | 原始 `Program-Arthur.zip` 約 441 MB（2,888 entries，解壓約 671 MB）；目前工作 folder 約 3,054 個檔案、約 1.08 GB（含額外加入的 APK、apktool `out`／`temp` 產物）。包含 JDK 17、platform-tools、apktool、smali／baksmali、d8、patcher、APK、actions、Vosk model |
| 可讀程式碼 | `install.bat`（355 行）、`Recovery.bat`（125 行）、`ForceFirstRun.bat`（53 行）、`wifi_setup.sh`（33 行），合共約 566 行 batch／sh |
| 不可讀程式碼 | `tools/patcher.exe` 是 6.3 MB 閉源 binary |

### 2.2 GitHub 證據

| 項目 | 發現 |
|---|---|
| Package | `com.open.alpha2` |
| 版本 | `beta 8.9`，versionCode 9（最新 release：beta 8.9，2026-12-22；APK 6,283,334 bytes，約 6.0 MiB） |
| SDK | minSdk 19、targetSdk 22、compileSdk 25、armeabi-v7a；NDK `21.4.7075529`、CMake `3.10.2.4988404` |
| 授權 | GPL-3.0-only |
| 歷史 | 264 個 commits；18 個 GitHub releases（beta 1 到 beta 8.9 共 17 個，另加 v352 胸板固件） |
| Repo 大小 | GitHub API 約 61 MiB（62,838 KB）；source archive 349 個檔案 |
| 社群 | 5 stars、2 forks、5 open issues（2026-12-22） |
| Java | 165 個 `.java`，約 74,792 行：app main 97 檔／59,273 行；SDK main 32 檔／7,819 行；SDK test 4 檔／2,393 行；app test 23 檔／4,690 行；e2e 9 檔／617 行 |
| Web assets | 70 個檔案、約 4.5 MB；38 個 JS 檔／31,196 行；2 個 CSS／4,137 行；3 個 HTML／2,191 行 |
| Python | 27 個檔案、約 4,402 行 |
| API spec | `open-alpha2-openapi.yml` 有 **268 條 paths**（256 條 `/api/*`、5 條 `/upload/*`、4 條 `/stream/*`、`/ws`、`/`、`/blockly.html`）、10,922 行 YAML；AsyncAPI 223 行；`api-client.js` 256 個 generated wrappers；`McpToolsGenerated.java` 35 個 MCP tools |
| 測試 | 25 個 Java 測試類（18 app unit、4 SDK、3 e2e）＋9 個 Python／JS 測試腳本；CI 自動跑其中 6 個 Python runner |
| CI | `build-apk.yml`、`check-openapi.yml`、`pages-installer.yml` |
| 安裝工具 | `installer/index.html` = **Open Alpha2 Toolbox**（GitHub Pages `https://arthurson.github.io/ubtech-open-alpha2/`），用 WebUSB ADB 在瀏覽器安裝 App／動作包／TTS／Vosk／policy，另有 WiFi 管理、scrcpy 鏡像、logcat、ADB console |
| 文件 | 英文 README、繁中 README（各 99 行，已精簡）、OpenAPI／AsyncAPI README、`onnx-policy.md`（436 行）、Swagger `/docs`、`llms.txt`、`apis.yml`、比較文件、legacy-beta3 文件 |

---

## 3. 架構

### 3.1 Alpha Deus Revival

```text
┌──────────────────────┐
│ Windows PC           │
│ install.bat          │
│ patcher.exe          │
└──────────┬───────────┘
           │ adb root / remount
           ▼
┌────────────────────────────────────┐
│ /system/framework/services.jar     │
│  + 簽名校驗繞過 patch              │
└──────────┬─────────────────────────┘
           │ 安裝 3 個 APK
           ▼
┌────────────────────────────────────┐
│ com.ubtechinc.alpha2services       │
│ 1.1.7.3                            │
│ system UID / persistent            │
│ + Vosk / OpenCV / 原廠 UBTECH 元件 │
└──────────┬─────────────────────────┘
           │ /dev/ttyS1、/dev/ttyS3
           ▼
      Alpha2 硬件

[Browser :8080] ── HTTP ──> Alpha Deus web console
```

**特點：** 保留原廠 UBTECH stack，patch 它，再在周圍加功能。

### 3.2 Open Alpha2

```text
[Browser :8888] ── HTTP / WebSocket ──> com.open.alpha2
                                           ├─ PanelAuth（預設啟用 token）
                                           ├─ /dev/ttyS1、/dev/ttyS3（Lynx 5-mic；2-mic：ttySAC0／ttySAC1）
                                           ├─ Vosk / TTS / 10 語言意圖
                                           ├─ Xiaozhi / MCP 35 tools
                                           ├─ Blockly / OpenAPI / YouTube Music / ONNX policy
                                           ▼
                                      Alpha2 硬件

[Open Alpha2 Toolbox（WebUSB ADB）] ──> 安裝 APK／資源、scrcpy 鏡像、WiFi、logcat
```

**特點：** 乾淨的替換 App，直接控制硬件，不依賴 UBTECH service；周邊工具（Toolbox）只經普通 ADB 安裝／管理，不需要 root 改 system。

---

## 4. 功能比較

### 4.1 控制介面、API、自動化

| 功能 | Alpha Deus Revival | Open Alpha2 | 備註 |
|---|---|---|---|
| 瀏覽器控制台 | ✅ 8080 | ✅ 8888，10 個分頁 | 兩者都是 browser-based |
| 即時更新 | ❓ 未文件化 | ✅ WebSocket `/ws` | Open 有事件推送 |
| UI 語言 | 英文／西班牙文（PDF） | 英文＋繁中 | Open 文檔雙語 |
| Blockly 視覺編程 | ❌ 未見 | ✅ `/blockly.html`，12 類 toolbox | Open 獨有 |
| Panel token 認證 | ❌ 未見 | ✅ **預設啟用**：首次啟動自動產生 50-bit token（`XXXXX-XXXXX`）並顯示於機身畫面；保護全部 API／upload／stream／ws；改／清 token 要舊值；按 IP 節流；可停用 | |
| HTTP API 文件 | ❌ 未見 | ✅ OpenAPI 268 paths＋AsyncAPI＋Swagger `/docs` | Open 獨有 |
| Typed JS client | ❌ | ✅ 256 個 wrappers | 由 spec 自動生成 |
| MCP 工具 | ❌ | ✅ 35 個 tools | 小智 AI 用；涵蓋 robot／sensors／camera／media |
| 事件 Log | ❓ | ✅ 常駐 Event Log | |
| 下載管理 | ❌ | ✅ `DownloadGate`＋嚴格 TLS＋`SafeUnzip` | Vosk／動作包／TTS APK；TTS APK 另有 pinned SHA-256 |
| OTA／自我更新 | ❌ | ❌ 無 in-app OTA；用手動 APK／GitHub release／CI artifact／Toolbox 安裝 | 兩者都沒有真正 OTA |
| 安裝難度 | 🔴 Windows admin＋ADB root＋改 system | 🟢 一個 APK `adb install`，或 Toolbox（WebUSB ADB） | 最大差異之一 |
| PC 安裝工具 | ✅ `install.bat`（改 system） | ✅ `installer/index.html` **Open Alpha2 Toolbox**（Chromium WebUSB；安裝 App／資源、WiFi、scrcpy 鏡像、logcat、ADB console） | Toolbox 部分 WiFi 管理功能需要 root；裝 App 本身免 root |

### 4.2 動作、舵機、LED

| 功能 | Alpha Deus Revival | Open Alpha2 | 備註 |
|---|---|---|---|
| `.ubx` 動作播放 | ✅ | ✅ | 兩者都用 `/sdcard/actions` |
| 動作分類／清單 | ✅ | ✅ 5 大組 | |
| 播放速度控制 | ❓ | ✅ 0.5–2.0x，舵機＋mp3 同步 | |
| 動作包 | ✅ installer 推約 286 個 `.ubx` | ✅ 約 254 招下載包（`actions.zip`） | 本地有些重複／未索引 |
| IK 動作 | ❌ 未見 | ✅ 蹲、劈腿、踢、側弓步、半蹲、屈臂、前後一字馬 | Open 獨有 |
| Direct transition | ❌ | ✅ 由目前 pose 直接混合 | |
| ONNX policy 播放 | ❌ | 🟡 實驗性：`policy/*`、ONNX MLP runtime、可預載最多 8 個 policy／16 MB；未實機驗證；預設 dry-run，real run 要 sha256 及 selftest | Open 獨有 |
| Gamepad／鍵盤 | ❌ 未見 | ✅ BT HID＋瀏覽器 Gamepad API | |
| 步行前進／後退 | ✅ 語音指令 | ✅ hold-to-walk，速度 1.0–2.0x，1500ms lease，300ms 最小更新間隔；後退行走標示實驗性 | Open 較安全，失去連線會自動收步 |
| 轉向／橫移 | ✅ 語音指令 | 🟡 可用 `.ubx` 轉向動作；walk-follow 會左右轉；冇獨立 strafe API | |
| Emergency stop | ✅ | ✅ | |
| Sleep／Wake | ✅ 原生系統級 | 🟡 只有省電模式（胸板 `0x40[1,1]` 蹲低、關燈、停播放；非 Android 真休眠） | Alpha Deus 仍有優勢 |
| Reboot／關機 | ✅ 有 system UID／REBOOT 權限 | ✅ 已實機驗證：關機用胸板 `0x02[00]`＋頭板 `0x16[00]` 真正斷電；重開機先送頭板 `0x21[00]`，再以 app UID `setprop sys.powerctl reboot` 真正重開 Android | 兩邊都做到；Open 唔需要改 `/system`；重開機時鐘會變返 2002（冇 RTC 電池） |
| 舵機 slider | ✅ | ✅ 22 軸分組 | |
| 角度回讀 | ❓ | ✅ `servo/back-angle-all`、單顆讀取 | |
| Trim／offset 校准 | ❓ | ✅ 備份／還原／factory-style calibration | |
| 舵機 ID 變更 | ❓ | ✅ | |
| 舵機 firmware | ❓ | ✅ 版本查詢＋單顆燒錄（固定 7,168 bytes） | |
| 舵機逐軸開關 | ❓ | ✅ 22 軸 enable mask；預設 1–20 開、21–22 關；關閉即先釋放舵機、不再 TX／RX；設定持久化 | Open 獨有 |
| Eye／LED 控制 | ✅ Eye Color | ✅ 頭／眼／嘴多種效果 | |
| All lights off | ❓ | ✅ | |
| LED 狀態輪詢／靜音鏡像 | ❌ | ✅ 100ms `led/state/get` | |
| 舵機電流回饋 | ❌ | ❌ | 兩者都沒有；Open 有文檔說明 |

### 4.3 相機、語音、音樂

| 功能 | Alpha Deus Revival | Open Alpha2 | 備註 |
|---|---|---|---|
| 即時相機 | 🟡 最新照片（Live Vision） | ✅ MJPEG 串流 | Open 明顯較強 |
| 拍照／儲存 | ✅ | ✅（多檔解像度／畫質） | |
| 錄影 | ❌ | ✅ 640×480 H264 mp4（30fps、2Mbps，可連 mic 收音） | |
| 數碼變焦／雲台 | ❌ | ✅ | |
| 瀏覽器聽機械人 mic | ❌ | ✅ `/stream/mic` | |
| 瀏覽器 mic 對講 | ❌ | 🟡 API 有 `/upload/audio`（PCM 上載），但純 HTTP 下瀏覽器 `getUserMedia` 不可用，README 列為已知限制 | |
| 人臉追蹤 | ✅ OpenCV | ✅ 內建 FaceDetector | |
| 顏色／物件追蹤 | ❌ | ✅ HSV 最大色塊＋任意物件框選模板追蹤（ZSAD），可 walk-follow（頭部 yaw／pitch 跟隨＋可選行路跟） | |
| 相簿 | ❌ | ✅ `/sdcard/DCIM/Alpha2` 清單、影片縮圖、排序／篩選／分組、多選刪除、成批 zip 下載（最多 100 個） | Open 獨有 |
| 遠端 TTS | ✅ 英文／西班牙文 | ✅ engine／lang／voice，可跟 Vosk | |
| 離線 ASR | ✅ Vosk | ✅ Vosk | Open 的 Vosk 需要 API 21+；Android 4.4 2-mic 用不到 |
| Wake word | ✅ 本地 wake word | 🟡 Vosk 自動監聽；未見專用 wake word | |
| 語音意圖 | ✅ PDF 列出 40+ 英語指令 | ✅ 10 語言 × 300 組 intent（86 action＋14 function＋200 chat，共 3,000 組）；包括省電／關機／重開機語音指令 | 14 個 function intent 包括電源控制 |
| Virtual Input | ✅ 注入假語音指令 | ✅ `speech/semantic_simulate` | |
| Memory Manager | ✅ SQL 學習語句／回覆 | ❌ 未見 | Alpha Deus 獨有 |
| 對話 AI | 🟡 原廠／離線 TFLite | ✅ 可選小智 AI＋MCP 35 tools | |
| 音樂／電台 | ✅ Radio | ✅ 本地音樂、YouTube Music（免登入 InnerTube 搜尋／瀏覽／播放／下載）、radio-browser 網絡電台、5-band＋全域 EQ、頻譜、隨機動作、Disco LED | YouTube Music 需要網絡及 TLS |
| 鈴聲 | ❓ | ✅ 系統鈴聲／自訂 | |
| 5-band EQ | ❌ | ✅ 5-band 預設＋全域增益（可調自訂 levels） | |
| Walkie-talkie 音頻上載 | ❌ | 🟡 `/upload/audio` API；瀏覽器對講受純 HTTP 限制 | |

### 4.4 系統、感測、相容性

| 功能 | Alpha Deus Revival | Open Alpha2 | 備註 |
|---|---|---|---|
| Wi-Fi 開關 | ✅ 語音 | ✅ API／語音 | |
| Bluetooth 開關 | ✅ 語音 | ✅ API／gamepad | |
| 電池／裝置資訊 | ❓ | ✅ 胸板 MCU 電量、Wi-Fi、BT、UUID、胸板 firmware、mic／battery version | Android `dumpsys battery` 在 Alpha2 是 placeholder，Open 改讀胸板 0x80 |
| Firmware 資訊 | ❓ | ✅ | |
| Robot ID 變更 | ❓ | ✅ 查詢／QR／EEPROM 寫入 | |
| 聲納 | 🟡 長按開關感測器 | ✅ 即時圖表 | |
| 加速度計 | 🟡 長按開關 | ✅ 即時圖表＋4 方向傾斜 LED | |
| PIR | ❌ | ✅ 警報（紅燈＋鈴聲）；2-mic 機種隱藏 PIR 卡 | |
| Boot voice mode | ❌ | ✅ 關／自動連小智／自動 Vosk | |
| 低電量保護 | ❓ | ✅ ≤10% 自動省電；≤5% 經防抖後自動關機；開始充電自動恢復 | Open 獨有 |
| 跌倒自救 | ❌ | 🟡 實驗性 `fall/*`，預設關閉；用內建 BackStand／FrontStand；加速度計軸映射待實機確認 | 開啟前要吊住或扶住機身 |
| Android 5.1 | ✅ 最佳化 | ✅ `alpha2_10005` Lynx 5-mic（Android 5.1.1） | |
| Android 4.4 | 🟡 PDF 說需手動調整；官網明確寫明 WILL NOT run on Android 4.4 | ✅ `alpha2_10002` 2-mic（Android 4.4.2）；ttySAC0／ttySAC1、2-mic JNI library、隱藏 PIR／胸板升級卡；Vosk 不可用 | 官網同 PDF 有出入；Open 明確支援 4.4 |
| Lynx | ❓ 官網聲稱支援 Lynx（連同 5-mic Alpha 2），但冇技術細節；本地包只附 Lynx `services.jar` 備份，PDF 又警告部分功能可能喺 Lynx 用唔到，AlphaSN 檢查工具亦驗唔到 Lynx——實際支援未證實 | ✅ 完整支援 Lynx 5-mic（`alpha2_10005`，Android 5.1.1）：硬件自動偵測、Lynx LED／頭頂鍵 JNI、序列埠、Lynx 頭頂鍵處理 | Open 明確支援 Lynx；Alpha Deus 只屬未證實嘅官網聲稱 |
| ABI | ✅ armeabi-v7a | ✅ armeabi-v7a | |
| 需要 root／改 system | 🔴 是 | 🟢 否 | 最大安全差異 |
| 可逆性 | 🟡 `Recovery.bat` 可還原，但有 bootloop 風險 | 🟢 直接 uninstall | |

### 4.5 各範疇功能評分

| 範疇 | Alpha Deus Revival | Open Alpha2 |
|---|---:|---:|
| 控制面板／API／自動化 | 4.0 | 10.0 |
| 動作與 motion | 6.0 | 9.5 |
| 舵機與 LED | 5.0 | 9.5 |
| 相機 | 4.0 | 10.0 |
| 語音與 AI | 6.0 | 9.5 |
| 音樂與音頻 | 4.0 | 9.5 |
| 感測器 | 3.0 | 9.0 |
| 硬件相容性 | 6.0 | 9.0 |
| 安全性 | 2.0 | 7.5 |
| 代碼完整度 | 1.0 | 9.5 |

> 以上是主觀評分，根據文件與可發現的功能，不是實驗室 benchmark。

---

## 5. 安全性比較

### 5.1 安全矩陣

| 安全項目 | Alpha Deus Revival | Open Alpha2 | 風險解讀 |
|---|---|---|---|
| 安裝權限 | 🔴 Windows admin＋`adb root`＋`remount` | 🟢 普通 APK 安裝（`adb install` 或 Toolbox WebUSB ADB）；裝 App 本身免 root | 本地安裝本身就有高權限 |
| 改 `/system` | 🔴 改 `services.jar` | 🟢 不改 | 本地可能 bootloop |
| Signature Spoofing | 🔴 installer 自己標明；因為修改版 APK 已重新簽名，否則唔可以取得 UID 1000／`android.uid.system` | 🟢 無 | 為咗令自己改出嚟嘅 repack 裝到，而放寬 Android 簽名校驗 |
| 來源／授權 | 🔴 付費閉源 smali 修改原廠 UBTECH APK；個人自行簽名；未見 UBTECH 授權或認可 | 🟡 獨立社群專案、非 UBTECH 認可，但 GPL-3.0 源碼公開、有 CI、可重現 build | 本地套件冇可信來源 |
| Malware／隱藏行為 | 🔴 無法排除：閉源 APK＋閉源 `patcher.exe`，冇源碼亦冇可重現 build，但以 system UID 運行兼停用簽名校驗 | 🟡 源碼同 CI 可審，減少隱藏行為；但仍有 5 個 prebuilt `.so`、AAR 同第三方 Toolbox 代碼 | 無法審計嘅 system-level 代碼係核心信任問題 |
| App 身分 | 🔴 `android.uid.system`、`persistent=true` | 🟢 普通 UID | 本地 App 等於系統權限 |
| 權限數量 | 🔴 40 個 unique permissions | 🟡 16 個 | 本地包括 REBOOT、INSTALL_PACKAGES、DELETE_PACKAGES、INJECT_EVENTS、READ_CONTACTS、SEND_SMS、CALL_PHONE、MOUNT_UNMOUNT_FILESYSTEMS；Open 的 16 個包括 REBOOT（宣告但 app UID 無權限）、WRITE_SETTINGS、READ_PHONE_STATE 等 |
| Exported 元件 | 🟠 13 個：6 services、4 providers、2 activities、1 receiver | 🟢 1 個 exported receiver（BootReceiver）＋ launcher MainActivity | 本地攻擊面大很多 |
| Web 認證預設 | 🔴 未見 token／登入說明 | 🟢 **預設啟用**：首次啟動自動產生 50-bit token 並顯示在機身畫面；用戶主動清除才停用 | 本地 console 8080 無認證；Open 預設已上鎖 |
| 認證實作 | ❓ 無法確認 | 🟢 constant-time 比對、SecureRandom 50-bit token（`XXXXX-XXXXX`）、格式 8–64、Bearer header 主／`panel_token` query fallback、改／清 token 要舊值、fail-closed、按 IP 節流（10 次免費失敗後 5s 指數鎖至 60s 上限）、log 脫敏 | Open 設計不錯；token 存 SharedPreferences 明文，query fallback 仍可能入 URL |
| Panel TLS | ❓ 未見 | 🔴 純 HTTP，無 TLS | 同網段可 sniff token／畫面 |
| 對外 TLS | ❓ 原廠 libs 不明 | 🟠 小智 OTA／WebSocket 仍用 `XiaozhiTrustAllSsl`（接受任意憑證／hostname）；其他下載（動作包／TTS APK／Vosk）及 YouTube Music／camera vision 已改用 `BundledCaSsl`（系統 CA ∪ 內建 Mozilla CA、嚴格 hostname）＋`SecureDownload`（HTTPS/443、host 白名單、最多 5 次 redirect）；TTS APK 另有 pinned SHA-256 | MITM 風險已收窄至小智路徑；不可信網絡避免小智 |
| 相機／mic 暴露 | 🟠 Live Vision；mic 功能未明 | 🟢／🟡 MJPEG＋mic stream；預設 token 保護 `/stream/*` 同 `/ws`；用戶清除 token 就全開 | 預設安全，但仍只放 trusted LAN |
| Firmware 上載／燒錄 | ❓ 原廠功能未列 | 🟠 chest／servo 上載＋燒錄；token 保護；chest 只收 app-only 小鏡像（1..114,688 bytes、4 的倍數），servo 固定 7,168 bytes；每次燒錄前要重新上載 | token 洩漏或被停用時，LAN 用戶可攻擊 |
| 雲端／隱私 | 🟠 保留 iflytek／Nuance／XMPP 元件；service config 指 127.0.0.1；SQL memory；assets 有 `pkcs8_rsa_private_key.pem` | 🟡 可選小智雲端；Vosk 離線；mic 可串流；YouTube Music／網絡電台／下載會連外 | 本地原廠遺留物較多；Open 用網絡功能時有正常外連 |
| 靜態資料 | 🟠 SQL 學習語句、動作、設定，未見加密 | 🟡 相片／影片／SharedPreferences（含 panel token）／YouTube Music cache，未見 at-rest encryption | 兩者都沒有 at-rest encryption |
| 供應鏈 | 🔴 未授權付費 repack 原廠 APK（改 smali、自行簽名）＋閉源 `patcher.exe`＋prebuilt APK＋原廠 closed libs；無法排除 malware | 🟡 GPL-3.0 源碼公開、有 CI；但仍有 5 個 prebuilt `.so`（head_led／head_key_mgr／serial_port／serial_port_2mic／NativeClassJni）、Vosk／JNA AAR、公開 debug keystore、Toolbox 內嵌第三方 WebUSB ADB／scrcpy server | 本地不可審計；Open 可審但非全源碼 |
| 更新機制 | 🔴 無版本歷史／更新通道 | 🟡 GitHub release（beta 1→beta 8.9 共 18 個）＋CI artifact＋Toolbox 手動安裝；無 in-app OTA | 本地只能重裝 |
| 回復方式 | 🟠 `Recovery.bat`，但可能 bootloop／校準資料風險 | 🟢 uninstall APK | Open 可逆性高 |
| 網絡暴露 | 🟠 Console 8080，預設 LAN 開放 | 🟡 Console 8888 純 HTTP；預設 panel token 保護 API，但靜態頁／spec 公開；API CORS `*` | 兩者都不要 bridge 到互聯網；Open 切勿清除 token |
| 可審計性 | 🔴 只有 binary；付費非官方 repack，唔知改咗啲乜，亦無法驗證安唔安全 | 🟢 GPL-3.0 源碼可審 | 最大代碼安全差異 |

### 5.2 安全風險 Top 5

#### Alpha Deus Revival

1. **未授權付費 repack；無法排除 malware。** 佢係原廠 UBTECH APK 嘅閉源 smali 修改版，重新簽名後喺未獲 UBTECH 授權或認可下散布。冇源碼、冇可重現 build，亦冇方法知道賣家改咗啲乜；無法排除隱藏或惡意行為。
2. **Root＋簽名繞過＋system UID 係為自己製造嘅問題做 workaround。** 重新簽名令佢同原廠簽名唔符，Android 唔會畀 `android.uid.system`（UID 1000）身分，亦唔會接受佢更新官方 App。Installer 唔用正常 App-level 安裝，而係 root 機械人、改 `services.jar` 停用簽名校驗，再推個 APK 做 system App；一旦被利用，影響係整台 Android，唔只係機械人 App。
3. **40 個權限、13 個 exported 元件。** 包括 `INSTALL_PACKAGES`、`DELETE_PACKAGES`、`INJECT_EVENTS`、`READ_CONTACTS`、`SEND_SMS`、`CALL_PHONE`、`MOUNT_UNMOUNT_FILESYSTEMS`，遠超機械人控制所需。
4. **Console 8080 沒有見到認證／TLS 說明。** 同網段任何人都可能直接操作；PDF 也沒有 security model。
5. **APK assets 有原廠 private key 檔。** `pkcs8_rsa_private_key.pem` 不應外流；側載散佈時要當成敏感二進位處理。

#### Open Alpha2

1. **純 HTTP、無 TLS。** 即使 panel token 預設啟用，token 同畫面內容都明文傳送；同網段可 sniff。官方明說只限 trusted LAN，永不 expose 到互聯網。
2. **小智 OTA／WebSocket 仍 trust-all SSL。** `XiaozhiTrustAllSsl` 已不再用於下載器（動作包／APK／Vosk 改用嚴格 TLS），但小智兩條連線仍接受任意憑證／hostname；不可信網絡可被 MITM 偷 token／語音。
3. **Token 管理仍有邊界風險。** Token 存 SharedPreferences 明文；`?panel_token=` query fallback 可能入 URL／browser history；用戶可自行清除 token 變全開；靜態頁與 spec 永遠公開；API 回應 CORS `*`。預設 50-bit token＋按 IP 節流令線上暴力破解不實際，但實體／root 存取可讀 token。
4. **Firmware／servo 燒錄。** 雖然有 token 同大小閘（chest ≤114,688 bytes app-only；servo 7,168 bytes），一旦 token 洩漏或被停用，LAN 用戶可上載／燒錄高風險固件。
5. **實驗性功能物理安全。** ONNX policy real-run（預設 dry-run）、跌倒自救（預設關閉）、後退行走未在實機驗證；錯誤使用可能令機械人失衡／動作異常；要有人監督。
6. **Beta＋單一維護者＋debug keystore＋prebuilt binary。** CI 出的是 debug APK，不是 production release；5 個 prebuilt `.so`、Vosk／JNA AAR、Toolbox 內嵌 scrcpy server；長期安全和供應鏈要自己承擔。

### 5.3 Alpha Deus APK 全部危險一覽

以下逐項列出 APK、installer 同整個發布渠道嘅所有重大風險；大部分針對機械人，Windows installer 嘅風險亦同時針對你部電腦。

**A. 信任、法律同 malware**

- **未授權付費 repack UBTECH APK。** 個 APK 係 UBTECH 專有 `com.ubtechinc.alpha2services` 嘅修改版：直接改 smali，再用個人憑證重新簽名（唔係 UBTECH 簽名），喺未見 UBTECH 授權、認可或再散布許可嘅情況下散布。冇源碼、專案授權、使用條款、隱私政策、退款或安全聯絡人；唯一渠道係個人網站表格，經 formsubmit.co 送去個人 Gmail。唯一附帶授權檔係 Android platform-tools 嘅 Apache-2.0 NOTICE，唔係呢個軟件嘅授權。
- **無法排除 malware 或後門。** `output.apk` 同 6.3 MB `patcher.exe` 都係閉源 binary，亦冇可重現 build。個 App 以 UID 1000（`android.uid.system`）運行，兼且停用簽名校驗，所以佢可以任意讀取／傳送機械人資料、裝拆 App、執行 shell、注入輸入、改系統檔，甚至令機械人變磚——用戶完全無法審計。啟動碼只係核對序號／Android 版本，證明唔到安全。
- **Windows 管理員權限嘅閉源程式。** `install.bat` 要求 Administrator，會喺 PC 執行閉源、行為不明嘅 `patcher.exe`，又會改 Wi-Fi 設定、改寫系統套件、用 PowerShell／adb；如果套件本身有惡意或被篡改，PC 一樣會中招。
- **硬件門檻同啟動碼把關無效。** 官網話只支援 5-mic／Rockchip／Android 5.1 及 Lynx、Android 4.4 唔得，但 `AlphaSN.zip` 入面嘅 `Alphacheck.bat` 只讀 `ro.serialno` 同 `ro.build.version.release`，根本驗唔到 chipset、mic 數量或 Lynx；揀錯型號／固件可以令機械人變磚。序號同 Android 版本會送去賣家嘅 Gmail。
- **冇更新、冇問責。** 賣家、維護者、啟動服務同支援都係 Buenos Aires 一個人；冇公司、保安團隊、SLA 或更新通道。賣家消失，啟動／支援／復原都會消失。Android 5.1.1（同 4.4.2）早已 EOL。

**B. Root、系統改動同 Android 保安失效**

- **Root＋改寫 `/system/framework/services.jar`。** Installer 會 `adb root`、`adb remount`、反編譯正在運行嘅 `services.jar`、行閉源 patcher、重新編譯再覆寫 `/system/framework/services.jar`。中途出錯、斷電、用錯備份都可以令機械人 bootloop 或變磚，亦可能破壞原廠系統更新。
- **全系統簽名校驗繞過。** 重新簽名令 APK 唔可以正常取得 `android.uid.system`（UID 1000）；佢唔係用正常 App 方式，而係改 `services.jar` 全系統停用簽名檢查。呢個做法削弱 Android 對所有 App 嘅信任機制，亦方便其他重新簽名／冒簽嘅系統套件入侵，受影響唔止呢個 App。
- **以 system UID 運行、`persistent=true`。** 個 App 有完整系統權限兼且自動重啟；唔還原系統改動基本上卸載唔到。任何漏洞或惡意碼都會影響成個 Android。
- **40 個權限，包括極高風險權限。** `INSTALL_PACKAGES`、`DELETE_PACKAGES`、`INJECT_EVENTS`、`ACCESS_INPUT_FLINGER`、`INTERACT_ACROSS_USERS_FULL`、`MOUNT_UNMOUNT_FILESYSTEMS`、`DEVICE_POWER`、`REBOOT`、`CALL_PHONE`、`SEND_SMS`、`READ_CONTACTS`、`WRITE_CONTACTS`、`READ_HISTORY_BOOKMARKS`、`ACCESS_FINE_LOCATION`、`RECORD_AUDIO`、`CAMERA`、`WRITE_SETTINGS`、`SET_TIME`、`SET_TIME_ZONE`、`HARDWARE_TEST`，加網絡、儲存、藍牙、Wi-Fi 權限；遠超控制機械人所需。
- **13 個 exported 元件。** 6 個 services、4 個 providers、2 個 activities、1 個 receiver 對外開放；機械人上其他 App 可以 invoke，增加資料洩漏、服務濫用或未經認證控制嘅攻擊面。
- **APK／機內有私鑰同舊資料。** APK assets 直接包住 `pkcs8_rsa_private_key.pem`，拎到個 APK 就拎到條私鑰。SQL memory 嘅學習語句／回覆、動作檔、設定、log 都冇加密；又保留 iFlytek／Nuance／XMPP 舊元件，網絡行為不明。
- **復原機制脆弱。** `Recovery.bat` 靠現有備份（`/system/framework/services.jar.bak`、`saved/services.jar`、`saved/lynx/services.jar`）同可用嘅 ADB／root；備份唔啱、ADB 斷線或已經 bootloop，都可能救唔返。

**C. 網絡、隱私同人身安全**

- **8080 無認證 HTTP console。** 未見登入、token、TLS 或 security model；同網段任何人都可以開 console 控制機械人、睇 Live Vision 畫面、播聲、移動／舵機／踢腿，甚至觸發系統功能。LAN 上傳輸明文。
- **相機、咪高峰同機械人資料外洩。** App 有相機、咪、wake word／離線語音、contacts／SMS／call 權限同網絡存取；加埋 system UID、冇認證、冇審計，LAN 攻擊者或隱藏 code 可以觀察或偷走機械人見到／聽到嘅嘢。亦冇隱私政策。
- **人身安全同財物風險。** App 可以以 system UID 命令行走、22 個舵機、動作同重啟；LAN 上未認證用戶或惡意碼可以令機械人突然移動、跌倒、碰撞、整壞舵機或傷及附近的人。官網對個人化要求都寫明後果自負（bajo tu propia responsabilidad），但對安裝／機械人運動完全冇安全模型或認證。
- **Windows 端憑證處理。** `install.bat` 會將 `/data/misc/wifi/wpa_supplicant.conf`（內含明文 Wi-Fi PSK）拉落 PC，再將 SSID／密碼以明文寫入 `temp_wpa.conf`／`clean_wpa.conf`，然後推返去機械人；temp file 只在正常完成路徑先刪除。中途失敗，Wi-Fi 密碼就會留喺電腦；installer 亦會改寫 Wi-Fi 設定同卸載 UBTECH 套件。
- **額外檔案／來源不清。** 工作 folder 有多個額外 APK（`1.1`、`1.4`）、`alpha2-local.jks`、apktool `out`／`temp` 傾印同閉源 patcher；用戶分唔清邊個係官方、改過定安全，賣家亦只係手動發 activation key，冇簽名 build。

### 5.4 安全強化清單

#### 如果保留 Alpha Deus Revival

- 只放在隔離、可信的 LAN；永遠不要把 8080 expose 到互聯網。
- 保留原始 `services.jar` 備份，並確保 ADB 連線可用。
- 不要安裝不明 APK，也不要跑來源不明的 `patcher.exe`。
- 要假設個 App 可以做任何 system UID process 做到嘅事，包括讀資料、裝 APK、執行隱藏 code；由於 APK 同 patcher 都閉源，無法排除 malware。如果你唔信任賣家，就唔好裝——喺機械人上面冇「安全試用」呢回事。
- 唔好以為畀咗錢或者賣家有信譽就等於安全保證；UBTECH 從未授權或認可呢個 repack。
- 把整個套件視為含敏感 key material；不要隨便轉發。
- 如果 console 可被其他人存取，避免用它來處理私人對話。

#### 如果使用 Open Alpha2

- **保留預設 panel token**：第一次啟動記住機身畫面顯示的 `XXXXX-XXXXX`，可在 Experiment 改成更長（8–64 字元）的自訂 token；不要清除 token。
- 優先使用 `Authorization: Bearer` header；避免把 `?panel_token=` 放在 URL（尤其截圖／分享連結）。
- 永遠不要把 8888 expose 到互聯網；只在可信 LAN 使用。
- 避免在不可信網絡使用小智（OTA／WebSocket trust-all）；下載雖已用嚴格 TLS，仍建議可信網絡。
- 只用官方 GitHub release／CI artifact／官方 Toolbox（GitHub Pages）；安裝前先看 source，有疑慮可自己 build。
- 不需要相機／mic 時避免分享面板，亦不要停用 token。
- 實驗性 ONNX policy／跌倒自救／後退行走：先在吊起或扶住機械人下測試，保持 dry-run／關閉直到確認。
- 燒胸板固件後要真正斷電重開（電源燈藍 → 紅 → 綠）；更新前先備份。
- 不用 ADB 時關閉 USB debugging／撤銷授權；Toolbox 的 WiFi 改設定功能會要求 root。

---

## 6. 代碼完整度與工程品質

### 6.1 量化對照

| 指標 | Alpha Deus Revival | Open Alpha2 |
|---|---|---|
| 可取得 App 源碼 | ❌ 沒有 | ✅ 165 個 Java 檔、約 74,792 行（app main 97／59,273；SDK main 32／7,819；SDK test 4／2,393；app unit 23／4,690；e2e 9／617） |
| Web 前端源碼 | ❌ 只有 prebuilt APK | ✅ 70 個 web assets、約 4.5 MB；38 個 JS 檔／31,196 行 JS；2 個 CSS／4,137 行；3 個 HTML／2,191 行 |
| Build system | ❌ batch＋apktool＋patcher | ✅ Gradle 7.0、AGP 4.2.2、JDK 11、compileSdk 25、pinned NDK `21.4.7075529`／CMake `3.10.2.4988404` |
| 可重建 APK | ❌ 不能從 folder 重建 `output.apk` | ✅ `./gradlew assembleDebug --offline`；CI 也可建（出貨前應 `clean assembleDebug`） |
| API 規格 | ❌ 未見 | ✅ OpenAPI 268 paths、10,922 行 YAML；AsyncAPI 223 行；256 個 generated wrappers；35 個 MCP tools；MCP sync |
| 測試 | ❌ 沒有 | ✅ 25 個 Java 測試類（18 app unit＋4 SDK＋3 e2e）＋9 個 Python／JS 測試腳本；CI 跑 6 個 Python runner |
| CI | ❌ 沒有 | ✅ 3 個 workflow：`build-apk`、`check-openapi`、`pages-installer` |
| 文件 | 🟡 8 頁 PDF 手冊 | ✅ 99 行英文 README＋99 行繁中 README（已精簡）＋OpenAPI／AsyncAPI README＋436 行 `onnx-policy.md`＋OpenAPI＋Swagger＋`llms.txt` |
| 版本控制 | ❌ 無 git／版本歷史 | ✅ GitHub，264 commits，beta1 → beta8.9（17 個 beta release＋v352） |
| 來源／授權 | ❌ 付費閉源 smali 修改原廠 UBTECH APK；自行簽名；未見 UBTECH 授權或認可 | ✅ 獨立開源專案、GPL-3.0；非 UBTECH 認可，但源碼公開、可 build |
| 授權 | ❌ 根目錄 LICENSE 是 Oracle JDK；閉源 APK 係未授權 repack 原廠專有 App，冇專案授權 | ✅ GPL-3.0-only |
| Release artifact | 3 個 APK，合共約 80 MB | 1 個 APK，beta 8.9 約 6.0 MiB（6,283,334 bytes）；GitHub release／CI artifact／Toolbox |
| Binary transparency | 🔴 付費非官方 repack；`patcher.exe`、prebuilt APK、closed libs 都閉源；無法檢查有冇 malware | 🟡 源碼公開，但仍有 5 個 prebuilt `.so`、Vosk／JNA AAR、公開 debug keystore、Toolbox 內嵌 scrcpy server |
| 註解／可讀性 | ❌ 沒有源碼可讀 | ✅ 大量註解；class 分工清楚 |
| 文檔準確度 | 🟡 PDF 為主，無 API 文件 | 🟡 主 README 大致準確；`openapi/README.md` 仍寫 228 wrappers（實際 256），spec 的 `x-generated` 日期停在 2026-11-01（輕微 drift） |
| 測試覆蓋率 | ❌ 無 | 🟡 有 unit／static check／e2e，但未見 coverage 數字；hardware-in-the-loop 仍靠人手 |
| 硬體驗證 | 🟡 PDF 說 5.1 最佳化、4.4 需調整 | 🟡 beta；Lynx 5-mic 為主要測試平台；2-mic 支援、ONNX policy、跌倒自救、後退行走部分未實機確認 |
| 維護者／bus factor | ❌ 不明，無公開 repo | 🟡 單一維護者、社群很小（5 stars、2 forks、5 open issues，2026-12-22） |
| 功能完整度 | 🟡 在其範圍內完整，但功能窄 | ✅ 很廣，但仍 beta，有已知限制 |

### 6.2 代碼完整度評分

| 面向 | Alpha Deus Revival | Open Alpha2 |
|---|---:|---:|
| 源碼可取得 | 0 / 5 | 5 / 5 |
| 可重建／可編譯 | 0 / 5 | 5 / 5 |
| 測試 | 0 / 5 | 4 / 5 |
| 文件 | 2 / 5 | 5 / 5 |
| API／規格 | 0 / 5 | 5 / 5 |
| CI／版本控制 | 0 / 5 | 5 / 5 |
| **總分** | **2 / 30** | **29 / 30** |

> Alpha Deus 的 2 分主要是給「安裝腳本可讀、PDF 有基本操作說明」；App 本身仍是不可重建的 binary。

### 6.3 可重建性細節

#### Alpha Deus Revival

- Folder 內沒有 Java／Kotlin 源碼、沒有 Gradle project、沒有 resources、沒有 APK build script。
- `output.apk` 係原廠 UBTECH `com.ubtechinc.alpha2services` APK 嘅預先編譯、付費、非官方 smali 修改版，並用賣家自己嘅憑證重新簽名；未獲 UBTECH 授權或認可。
- 因為簽名同原廠 UBTECH 唔符，個 APK 唔可以正常用 UID 1000（`android.uid.system`）安裝；installer 改為 root 機械人、改 `services.jar` 繞過簽名校驗。呢個做法係為自己 repack 造成嘅信任問題補鑊，結果係無法審計嘅閉源 code 以 system 權限運行（無法排除 malware）。
- `patcher.exe` 對 `services.jar` 做什麼無法從源碼審查。
- 唯一可重建的是 installer workflow 本身，因為 batch／sh 可讀。

#### Open Alpha2

- 完整 Android project，包含 `app/` 與 `sdk-module/hardware-direct/`。
- 工具鏈固定：Temurin JDK 11、Gradle 7.0、AGP 4.2.2、compileSdk 25、NDK `21.4.7075529`、CMake `3.10.2.4988404`。
- 支援 offline build，因為 Vosk 與 JNA AAR 已 vendored 在 `app/libs`。
- Debug keystore 已 commit，屬於非秘密測試 key，所以產出的 APK 是 debug-signed；增量 build 可能令 APK 變大，出貨前要 `clean assembleDebug`。
- 預編 native libraries：`libhead_led.so`、`libhead_key_mgr.so`、`libserial_port.so`、`libserial_port_2mic.so`、`libNativeClassJni.so` 仍是 binary；`libeasyopus.so` 由 CMake 從 source 編譯（link 一份 prebuilt `libopus.so`）。
- CI 會產出 artifact，但沒有 production signing／provenance pipeline。
- Toolbox（`installer/index.html`）是單一 HTML，內嵌 Tango ADB（WebUSB）、scrcpy-server 3.3.1 binary 與 fflate；由 `pages-installer.yml` 連同 release 檔案、Vosk 模型鏡像到 GitHub Pages。

---

## 7. 各自獨有優勢

### Alpha Deus Revival

- **Memory Manager：** SQL 學習語句／回覆，可從 web console 查看、編輯、刪除。
- **Virtual Input：** 直接注入假語音命令，適合測試／嘈雜環境。
- **Sleep／Wake：** 原生系統級休眠／喚醒（Open Alpha2 只有省電模式，不是真正 Android 休眠）。
- **System UID／persistent：** 完整系統權限（但只係靠對未授權 repack 停用簽名校驗先做到，本身亦係重大安全風險）。
- **原廠 UBTECH 語音與行為：** 保留 iflytek／Nuance／XMPP 元件與原廠動作引擎。
- **安裝包自帶完整離線資源：** Vosk 模型、約 286 個 `.ubx`、Google TTS，一次過裝好。

### Open Alpha2

- **原生 Lynx 5-mic 支援：** 明確偵測 `alpha2_10005`（Lynx，Android 5.1.1），有 Lynx 專用 LED／頭頂鍵 JNI、序列埠與頭頂鍵處理，同時支援 `alpha2_10002` 2-mic（Android 4.4.2）。
- **完整 HTTP／WebSocket API：** 268 paths、Swagger、AsyncAPI、256 個 typed wrappers、35 個 MCP tools。
- **Blockly：** 視覺化編程，12 類 toolbox，英文＋繁中。
- **小智 AI＋MCP 35 tools：** 可接雲端 AI，也可本地 Vosk；tools 涵蓋 robot／sensors／camera／media。
- **Gamepad／鍵盤映射：** BT HID＋瀏覽器 Gamepad API。
- **IK 動作＋Direct transition：** 蹲、劈腿、踢、側弓步、半蹲、屈臂、前後一字馬。
- **Hold-to-walk：** 前／後行、速度 1.0–2.0x、1500ms lease heartbeat、失去連線自動停；後退行走實驗性。
- **追蹤＋Walk-follow：** 人臉、HSV 顏色、任意物件模板追蹤；可選行路跟隨，跌倒時會停步。
- **相機完整：** MJPEG、錄影、變焦、雲台、mic 監聽、face／colour／object tracking、walk-follow；相簿有影片縮圖、排序／篩選／分組、多選刪除、zip 下載。
- **音樂完整：** 本地音樂／YouTube Music／radio-browser 電台／5-band＋全域 EQ／頻譜／隨機動作／Disco LED／鈴聲。
- **Servo 完整：** 22 軸、回讀、trim／offset 備份還原、ID、firmware 版本＋燒錄、calibration、逐軸開關、IK。
- **電源控制：** 省電模式、真正關機、真正重開機、低電量自動保護；面板、API、語音、MCP 都可控制。
- **Panel token 預設啟用：** 首次啟動 token 顯示在機身畫面、constant-time 比對、按 IP 節流、改／清要舊值、log 脫敏。
- **下載安全：** 嚴格 TLS（系統＋Mozilla CA）、host 白名單／redirect 上限、zip-slip／大小限制、TTS APK pinned SHA-256。
- **Open Alpha2 Toolbox：** 瀏覽器 WebUSB ADB 安裝器，可裝 App／資源、WiFi 管理、scrcpy 鏡像、logcat、ADB console。
- **實驗性功能：** ONNX policy 播放（預設 dry-run）、跌倒自救（預設關閉）、後退行走。
- **代碼完整、可 build、可審、有 CI。**

---

## 8. 選擇建議

### 選 Open Alpha2，如果你要

- 安全、可逆、可維護：不想 root、不想改 system。
- 完整 API／Blockly／小智 AI／Gamepad／IK／錄影／YouTube Music／EQ／電源控制。
- Lynx 5-mic（Android 5.1.1）與 2-mic（Android 4.4.2）的明確支援（4.4 注意 Vosk 不可用）。
- 想看源碼、自己 build、自己修。
- 願意保留預設 panel token、只放 trusted LAN。

### 選 Alpha Deus Revival，如果你要

- 保留原廠 UBTECH 的語音／行為／Memory Manager。
- 需要原生 Sleep／Wake、Virtual Input、完整 system UID 權限。
- 你已經有這個安裝包而且接受改機風險。
- 不需要 API／Blockly／gamepad／IK／錄影等新功能。
- 願意承擔 bootloop、system patch、簽名繞過、無源碼，以及以 system UID 運行未授權閉源 repack 帶嚟嘅 malware 風險。

### 重要實操建議

1. **不要兩套同時運行。** 兩者都會直接或間接佔用 `/dev/ttyS1`、`/dev/ttyS3` 等串口，同時跑有指令衝突風險。
2. **轉 Open Alpha2 前：** 備份 `/sdcard/actions`、Vosk 模型；Open Alpha2 可讀 `.ubx`，但 actionInfo／分類未必完全對應。
3. **移除 Alpha Deus 前：** 先確認 `Recovery.bat` 能還原 `services.jar`，並保留 `saved/services.jar`、`saved/lynx/services.jar`。
4. **Open Alpha2 保留 panel token**（預設已啟用）；用 `Authorization: Bearer` header，避免把 `panel_token` 放 URL；不要把 8888 expose 到互聯網；小智功能在不可信網絡要避免使用。
5. **Alpha Deus 只放在完全隔離的 LAN**；它的 console 8080 未見認證／TLS 說明、系統權限太高，而且作為未授權閉源 repack，無法排除隱藏行為（包括 malware）。如果你唔信任賣家，就唔好裝。
6. **Open Alpha2 重開機時鐘會變返 2002**（冇 RTC 電池）；要用小智／TLS 下載前先校正時間。
7. **實驗性功能要有人監督：** ONNX policy real-run、跌倒自救、後退行走先在吊起／扶住機械人下測試，保持 dry-run／關閉直到確認。
8. **胸板固件燒錄後要真正斷電重開**（電源燈藍 → 紅 → 綠，綠燈穩定即完成），只 reboot Android 不會套用。

---

## 9. 最終評分

| 問題 | 答案 |
|---|---|
| 哪個功能多？ | **Open Alpha2** 壓倒性多，尤其 API、Blockly、gamepad、IK、相機、音樂、servo、電源控制。 |
| 哪個較安全？ | **Open Alpha2**，因為不改 system、不 root、權限少、可 uninstall、panel token 預設啟用、下載用嚴格 TLS；但它仍有純 HTTP／小智 trust-all SSL／debug 簽名／prebuilt `.so` 的缺口。 |
| 哪個代碼完整？ | **Open Alpha2**：165 個 Java 檔／74,792 行、268 API paths、25 個 Java 測試類＋9 個測試腳本、3 個 CI workflow、GPL-3.0；Alpha Deus 只有 binary＋566 行安裝腳本。 |
| 哪個更可信？ | **Open Alpha2** — GPL-3.0 源碼公開、有 CI、可重現 build。Alpha Deus Revival 係付費、未授權嘅原廠 APK smali 修改版，重新簽名後靠停用簽名校驗以 system UID 運行；APK 同 patcher 都閉源，無法排除 malware。 |
| 哪個較適合長期使用？ | **Open Alpha2**，前提是保留 panel token、只放 trusted LAN、接受 beta 風險。 |
| 哪個適合保留原廠功能？ | **Alpha Deus Revival**，但要接受改機、system patch、無源碼、較高安全風險。 |
| 哪個適合 Lynx？ | **Open Alpha2** — 完整支援 Lynx 5-mic（`alpha2_10005`，Android 5.1.1），有硬件偵測同 Lynx 專用 LED／頭頂鍵／序列埠處理。Alpha Deus Revival 只附 Lynx `services.jar` 備份，手冊警告部分功能可能在 Lynx 用唔到，實際支援未知。 |

### 加權總分

| 指標 | 權重 | Alpha Deus Revival | Open Alpha2 |
|---|---:|---:|---:|
| 功能廣度 | 30% | 6.0 | 9.5 |
| 安全性 | 25% | 2.0 | 7.5 |
| 代碼完整度 | 20% | 1.0 | 9.5 |
| 安裝簡易度 | 10% | 3.0 | 9.5 |
| 硬件相容性 | 10% | 6.0 | 9.0 |
| 可維護性 | 5% | 1.0 | 9.5 |
| **加權總分** | **100%** | **約 3.5 / 10** | **約 9.0 / 10** |

---

## 10. 總結

**Open Alpha2 整體是較強的專案。** 它是一個真正的 Android 應用，有完整 source tree、268-path 文檔化 API、256 個 typed wrappers、35 個 MCP tools、自動化 build、25 個 Java 測試類＋9 個測試腳本、3 個 CI workflow，以及小得多的系統足跡。beta 8.9 已預設啟用 panel token、下載改用嚴格 TLS、加入電源控制／YouTube Music／物件追蹤／相簿／逐軸舵機開關等功能。它的主要弱點是仍然 beta、只有純 HTTP（token 明文）、小智 OTA／WebSocket 仍用 trust-all SSL、debug-signed APK 與 prebuilt `.so`，部分實驗性功能未實機驗證。

**Alpha Deus Revival 係一個付費、未授權、以 smali 修改原廠 UBTECH APK 再由改機 installer 包裝嘅套件，唔係可維護嘅應用專案。** 它適合保留原廠 UBTECH 行為、Sleep／Wake、Memory Manager 或 Virtual Input，但佢要 root 係源於自己重新簽名：修改後嘅 APK 唔可以再以 UID 1000 身分運行，所以索性停用簽名校驗，而唔係提供正常可安裝嘅 App。佢以 system UID 運行、冇源碼，而 APK 同 patcher 都閉源，無法排除隱藏或惡意行為。應把它視為嚟自不可信供應鏈嘅高風險閉源 binary distribution，而不是可長期建構的平台。

---

### 評分標準

- **功能廣度：** App 公開了多少有文件記載的機械人能力。
- **安全性：** 安裝權限、系統改動、權限範圍、網絡認證、傳輸安全、供應鏈／來源、授權、可審計性（包括 malware 風險）、可逆性。
- **代碼完整度：** 源碼、可重建性、API 規格、測試、CI、文件、版本控制、授權。
- **安裝簡易度：** 安裝步驟數、所需權限、變磚風險。
- **硬件相容性：** 文件記載的 Android 版本、mic 變體、Lynx 支援、ABI 覆蓋。
- **可維護性：** 源碼結構、測試、CI、文件、release cadence、bus factor。

以上評分是比較性、主觀性的，目的是輔助決策，不能取代實機安全審查。
