# Open Alpha2

> 語言：[English](README.md) | 繁體中文（本檔）

`com.open.alpha2`（`versionName "beta 9"`、`versionCode 9`）係 UBTECH Alpha2 機械人嘅 Android App。開機自動啟動 HTTP＋WebSocket 伺服器（port `8888`）；同一 Wi-Fi 用瀏覽器開 `http://<機械人IP>:8888/` 就係控制面板，`/blockly.html` 係積木編程，`/docs` 係 Swagger UI。

## 功能

- **控制面板** — 10 個 tab，中／英雙語，光／暗主題，手機按鍵震動（可選），WebSocket 即時更新。
- **狀態** — 語言、音量、省電、重開機／關機、裝置資訊、聲納、PIR、加速度計→LED、跌倒自救。低電關機要連續幾次低讀數先觸發。
- **動作** — 按類別、播放／停止、速度 0.5–2.0x。
- **舵機** — 22 軸即時拖動＋角度讀回、改 ID／固件、IK 姿勢、逐軸開關。
- **手柄** — 機械人藍牙手柄或瀏覽器手柄／鍵盤、可編輯映射（映射表只喺顯示時生成，手機先唔會卡）、按住前行／後退。
- **語音** — Vosk 離線識別、Android TTS、10 種語言本地意圖、本地 MNN 對話（MNN-LLM CPU 推理，模型放 sdcard）、打字測試用對話界面；頭頂鍵調音量／全部停止。
- **音樂** — 本地上傳、YouTube Music、網絡電台、5 段＋全局 EQ、隨機動作、Disco LED。
- **LED** — 頭／眼／嘴預設。
- **相機** — MJPEG、截圖／拍照／錄影、縮放／雲台、收聽咪高峰、人臉／顏色／物件追蹤（可選行走跟隨）；相簿有影片縮圖、篩選／排序／日期分組、多選刪除同 zip 下載。
- **小智** — AI 語音對話橋接、OTA／伺服器／TTS 設定、逐個 MCP 工具開關。
- **實驗** — 面板口令、開機語音、群控鏡像同一內網嘅其他機械人、舵機開關、22 軸微調＋offset 備份、機械人 ID、胸板固件、電池固件、ONNX policy、事件日誌。
- **Blockly** — 用同一套 API 積木編程。

實驗性：ONNX policy 播放（[docs/onnx-policy.md](docs/onnx-policy.md)）、跌倒自救（需要 `BackStand`／`FrontStand`）、後退行走。

## 網頁工具箱（安裝器）

<https://arthurson.github.io/ubtech-open-alpha2/>（原始碼：`installer/index.html`）用瀏覽器經 WebUSB ADB 直接操作機械人：引導安裝（刪官方 APK、WiFi、主程式、動作包、Google TTS、Vosk 模型、ONNX policy、MNN LLM 模型）、ADB 指令、檔案、進程、logcat、scrcpy 鏡像同 URDF 播放器。第三方元件見 [installer/THIRD-PARTY.md](installer/THIRD-PARTY.md)。

## 前提

- `alpha2_10005` 5-mic（Android 5.1.1）或 `alpha2_10002` 2-mic（Android 4.4.2）；`armeabi-v7a`；`minSdk 19`／`targetSdk 22`；用 `adb` 安裝。
- 機械人同瀏覽器同一 Wi-Fi。
- 胸板／頭板 MCU 串口 115200（`ttyS1`／`ttyS3`；2-mic：`ttySAC0`／`ttySAC1`）；LED／頭頂鍵經 JNI；頭頂 +/- 喺 `/dev/input/event0`。

## 編譯／安裝

JDK 11、Gradle 7.0（wrapper）、AGP 4.2.2、`compileSdk 25`、NDK `21.4.7075529`、CMake `3.10.2.4988404`。Vosk／JNA AAR 同 MNN 3.6.2 source code 已內置，可以離線編譯。

```bash
./gradlew assembleDebug --offline
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.open.alpha2/.MainActivity
```

用 `app/debug.keystore`（密碼 `android`）簽名；簽名衝突先 uninstall。開機自動啟動。出貨前 `clean assembleDebug`。CI 上傳 `open-alpha2-beta9.apk`。

## 安全

- 只限可信內網——純 HTTP，口令明文傳送。
- 首次啟動機械人螢幕會顯示口令。所有 `/api/*`、`/upload/*`、`/stream/*`、`/ws` 都要 `Authorization: Bearer <token>`（圖片／WebSocket 用 `?panel_token=`）。可喺「實驗」更改／停用；亂猜按 IP 節流；清除 App 資料會換新口令。
- 下載用嚴格 TLS（系統＋Mozilla CA）、限制重定向、zip-slip／大小檢查。
- 小智 OTA／WebSocket 預設驗證證書同 hostname。自架 server 用自簽證書可開「不驗證 TLS 憑證」，但會有被竊聽風險。

## API

唯一來源：`openapi/open-alpha2-openapi.yml`。機械人提供 `/docs`、`/openapi.yml`、`/asyncapi.yml`、`/.well-known/openapi.json`、`/apis.yml`、`/llms.txt`。

`assets/web/api-client.js`（typed wrapper）同 `McpToolsGenerated.java`（35 個 MCP 工具）係生成檔，唔好手改：

```bash
python scripts/generate-api-client.py   # 加 --check 驗漂移
python scripts/generate-mcp-tools.py
python scripts/check-openapi-drift.py
python scripts/check-api-client-routes.py
python scripts/check-spec-copies.py --fix
```

## 語音

Vosk 離線識別（API 21+，模型放 sdcard）＋ Android TTS。10 種語言本地意圖（zh/en/es/fr/ja/de/it/pt/ko/ru）：每種 86 個動作、14 個功能、200 個閒聊意圖（包括省電模式、關機、重開機語音指令）。冇匹配就用備用句，可選隨機動作；如果本地 MNN 模型（例如 `MNN-Pocket-0.3B-MNN`，放 `/sdcard/MNN/<模型名>/`，經網頁工具箱安裝或 `scripts/fetch_mnn_models.py`）已載入，會由本地 MNN-LLM 模型自動接管對話（串流回覆）；輸出 token 上限可喺 MNN 卡 slider 調校。詳見 [docs/local-llm.md](docs/local-llm.md)。頭頂鍵：＋/－音量；兩粒一齊＝全部停止。冇咪都可測：`speech/semantic_simulate`。

## 小智＋MCP

接駁小智後端做開放式語音對話。35 個 MCP 工具：`self.robot.*`（動作、舵機、LED、說話、省電／關機／重開機）、`self.sensors.*`（PIR／聲納）、`self.camera.*`（拍照、看圖問答）、`self.media.*`（本地音樂、電台、YouTube Music、歌詞、音量）。

## 測試／腳本

`scripts/test-apivalidator.py`、`test-serialcodec.py`、`test-headkeypoller.py`、`test-policy.py`、`test-gaitwalker.py`、`test-youtube-music.py`、`test-youtube-proxy-cache.py`、`test-youtube-ui.js`、`test-youtube-ui-settings.js`。單元測試喺 `app/src/test`，HTTP／面板認證端到端測試喺 `app/src/e2e`。`policy_tool.py` 打包 policy；`ubx_*.py` 分析 `.ubx` 動作；`ubx_to_gait.py` 生成步態 JSON。CI（`.github/workflows/`）build 去咗網頁註解嘅 APK、跑漂移、YAML、測試同版本檢查，並發佈網頁工具箱。

## 機身資料

動作 `/sdcard/actions/`；音樂 `/mnt/internal_sd/music`；相片／影片 `/sdcard/DCIM/Alpha2/`；胸板固件 `/sdcard/AlphaII_CHEST_kernel.bin`（每次燒錄前重新上傳）；電池固件 `/sdcard/AlphaII_BATTERY_fw.bin`（每次燒錄前重新上傳，必須恰好 45056 bytes／0xB000，例如 `battery-V2.3.bin`）；Vosk 模型喺 sdcard 頂層；MNN 模型放 `/sdcard/MNN/<模型名>/`（要有 `config.json`、`llm.mnn`、`llm.mnn.weight`）。

## 專案結構

```
app/                         UI 伺服器、API、各 center（com.open.alpha2）
  src/main/assets/web/       控制面板、Blockly、api-client.js
  src/main/assets/semantic/  10 個意圖庫
  src/main/cpp/              easyopus（Opus JNI）＋ alpha2mnn（MNN 3.6.2 source，MNN-LLM 本地 LLM）
sdk-module/hardware-direct/  串口、LED／頭頂鍵 JNI、.ubx 播放、步態、ONNX
openapi/                     OpenAPI／AsyncAPI／MCP spec
scripts/                     生成器、檢查、測試、ubx 工具
installer/                   WebUSB 網頁工具箱
docs/                        onnx-policy、local-llm、比較、legacy-beta3
```

第三方元件聲明：[THIRD-PARTY.md](THIRD-PARTY.md)（MNN Apache-2.0、使用時才下載嘅 MNN 模型）。

## 已知限制

- 純 HTTP → 瀏覽器咪高峰對講用唔到（收聽機械人咪高峰就得）。
- 重開機時鐘變返 2002（冇 RTC 電池）；要校正先用到小智／TLS。
- 冇舵機電流回饋；胸板 `cmd6` 讀取會短暫放鬆舵機——用 `servo/angle-restore`。
- 燒胸板固件後要重新開關機；電源燈 藍 → 紅 → 綠。
- 燒電池固件前電量需 ≥50%，燒錄中請勿斷電；完成後如版本未更新，請重新啟動機械人。

License: GPL-3.0-only.
