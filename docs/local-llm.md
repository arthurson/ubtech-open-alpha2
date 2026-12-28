# 本地 LLM（MNN-LLM）

Open Alpha2 內置 [MNN](https://github.com/alibaba/MNN) 3.6.2（Apache-2.0）嘅 source code（`app/src/main/cpp/mnn/`，armeabi-v7a，CPU only），由 CMake 直接編譯成 `libMNN.so`／`libMNN_Express.so`／`libllm.so`。JNI 橋接喺 `app/src/main/cpp/alpha2mnn.cpp`，CMake target `alpha2mnn` → `libalpha2mnn.so`，可以喺機械人本機用 CPU 離線跑 MNN 對話模型，唔使網絡。Java 側封裝係 `MnnLlmNative`，狀態機喺 `LocalLlmController`。

## 模型

MNN 模型係一個目錄，要齊 `config.json`、`llm.mnn`、`llm.mnn.weight`（另加 tokenizer／embeddings 等檔）。模型唔跟 App，使用時才下載或放入 sdcard：

| 模型 | 來源 | 位置 |
|---|---|---|
| `MNN-Pocket-0.3B-MNN` | `taobao-mnn/MNN-Pocket-0.3B-MNN`（Hugging Face，pinned revision） | `/sdcard/MNN/MNN-Pocket-0.3B-MNN/` |
| `Qwen2.5-0.5B-Instruct-MNN` | `taobao-mnn/Qwen2.5-0.5B-Instruct-MNN`（Hugging Face，pinned revision） | `/sdcard/MNN/Qwen2.5-0.5B-Instruct-MNN/` |

`installer/index.html` 嘅「⑦ 安裝 MNN LLM 模型」會由 Hugging Face 讀 `taobao-mnn` 嘅 1B 或以下文字模型名單，經 ADB 直接寫入 `/sdcard/MNN/<模型名>/`（大檔核對 SHA-256）。亦可手動執行：

```bash
python3 scripts/fetch_mnn_models.py [--push]
```

`--push` 會經 `adb push` 將兩個 pinned revision 模型推去 `/sdcard/MNN/`。

## 使用

1. 語音 tab「🧠 本地 AI 對話 (MNN)」卡：頁面自動掃 sdcard（頂層同下一層目錄，避開 `Android`、媒體目錄等）搵齊 `config.json`／`llm.mnn`／`llm.mnn.weight` 嘅模型目錄。模型鍵統一用 segmented 樣式，顯示名只去掉尾綴 `-MNN`（例：`MNN-Pocket-0.3B-MNN` → `MNN-Pocket-0.3B`、`Qwen2.5-0.5B-Instruct-MNN` → `Qwen2.5-0.5B-Instruct`）並按名排序；按模型鍵即背景載入（一次一個模型），載入需幾秒。
2. 模型 ready 後自動接管對話：`SemanticCenter.semanticSimulateResponse()` 會將文字交俾本地 MNN 模型生成回覆，以 `llm_reply` event 串流送出，TTS 逐句讀，唔行離線語意庫。未載入模型／生成失敗就照舊行離線語意庫。語音對話（`LocalLlmController.chat` → `keepHistory=true`）上下文上限 512 tokens（超過只留最近一輪），輪數預設不限，並啟用 MNN `prompt_cache`：第一輪 full prefill，之後只 prefill 新增 user suffix；換模型、取消、改 system prompt／thinking mode 或超過 4 輪會 reset 清空。HTTP `/api/llm/generate` 維持無狀態，每次 reset（會順帶清走語音 history／KV cache）。
3. 「💭 Thinking mode」開關（記 `llm_thinking_enabled` SharedPreferences，預設關）：只會對 chat template 支援 `enable_thinking` 嘅模型啟用；其他模型會停用。開啟後會經 MNN `set_config` 將 `jinja.context.enable_thinking` 設為 `true`，`LocalLlmController` 會用 `ThinkingTextFilter` 略過推理內容，氣泡／TTS 只收最終答案；Thinking mode 需要較多 token，可將輸出上限調高。模型唔支援時開關無效。
4. 「輸出 token 上限」slider（16–256，step 16，預設 64，記 `llm_max_tokens` SharedPreferences）：對所有模型都有效，語音對話同測試生成共用同一個上限。
5. 卡入面亦有測試輸入框（「生成」／「停止」），可以直接試模型輸出同睇 token 數／tok/s。

取樣參數（temperature／top_p／top_k／repeat_penalty 等）跟模型目錄嘅 `config.json`；API 嘅對應 query 參數只為相容而保留，MNN 路徑唔會覆寫模型設定。

## API

全部 `/api/llm/*`（OpenAPI 唯一來源：`openapi/open-alpha2-openapi.yml`）：

- `llm/models` — 掃描到嘅 MNN 模型清單（id/name/displayName/sizeMb/sizeBytes/backend/thinkingSupported，按 displayName 排序）＋狀態
- `llm/load?model=...` — 背景載入（`llm_state` event／`llm/status` 查進度）
- `llm/status` — state／model／loading／generating／maxTokens／thinkingSupported／thinkingEnabled／message
- `llm/unload` — 卸載釋放記憶體
- `llm/cancel` — 取消進行中嘅生成
- `llm/generate?text=...` — 同步生成（可選 `system`、`max_tokens` 1–256，唔帶就跟 `llm/max_tokens`；`stream_id` 會經 `llm_reply` event 送 delta）
- `llm/settings/get`、`llm/settings/set`（`command_direct`、`talk_gesture`、`system_prompt` 最多 300 字、`reset_prompt`、`auto_load`、`history_rounds` 0–8（0＝不限）；每個模型嘅 `temperature`、`repetition_penalty`、`reset_sampling`、`threads`（0＝自動）、`use_mmap`（預設開）、`clear_mmap`）— 動作開關、角色、取樣
- `llm/history/clear` — 清除語音對話記憶
- `llm/max_tokens/get`、`llm/max_tokens/set?max_tokens=...`（16–256）— 輸出 token 上限
- `llm/thinking/get`、`llm/thinking/set?enabled=...` — Thinking mode 開關（只對支援 `enable_thinking` 嘅已載入模型有效）

WebSocket event：`llm_state`、`llm_reply`。

## 編譯備註

- `armeabi-v7a`、CPU only：MNN 以 `backend_type=cpu`、`precision=low`、`memory=low`、`prompt_cache=true`、`thread_num=1..4` 載入（4 核機用 4 threads；預設 system prompt 刻意寫短，因為 prefill 係第一句延遲主要成本：實測 MNN-Pocket-0.3B 每 prompt token 約 60ms，舊長 prompt 63 tokens ≈ 3.9s，短 prompt 37 tokens ≈ 2.3s）。
- MNN 3.6.2 source（`app/src/main/cpp/mnn/`，保留 CPU backend、`express`、LLM engine 同必要 third_party）由 `app/src/main/cpp/CMakeLists.txt` 以 `add_subdirectory(mnn)` 編譯；`MNN`、`MNN_Express`、`llm`、`alpha2mnn` 全部用 `c++_shared`（`app/build.gradle` 設 `-DANDROID_STL=c++_shared`）。build 關咗 OpenCL／Vulkan／OpenCV／Audio／demo／tool／test／converter／LLM HTTP resource download。
- 因為 `MNN_BUILD_OPENCV=OFF`（冇 `LLM_SUPPORT_VISION`），`Omni::initProcessorRuntime()` 會跳過 visual encoder／`VisionProcessor` 初始化；VLM 格式 checkpoint（例如 `MiniCPM-V-4.7-1B-MNN`）照可以被 `Llm`／`Omni` 以純文字模式載入同生成，只係冇圖片／影片／音訊輸入能力。CPU backend 探測 cpufreq sysfs 時，唔存在嘅 optional 屬性（例如 `affected_cpus`）會先檢查可讀性，唔會再當 `MNN_ERROR` 打 log。
- `MnnLlmNative` 會先檢查 `Build.VERSION.SDK_INT >= 21`，再按次序 `System.loadLibrary`（`c++_shared`、`MNN`、`MNN_Express`、`llm`、`alpha2mnn`；Android 6 之前 linker 需要逐個載）。
- 每次生成 `alpha2mnn.cpp` 將新增 UTF-8 完整片段經 `TokenSink` 回呼 Java。HTTP 生成前 `reset()` 清空狀態；語音 chat 保留最近 4 輪 messages 並在 decode 完後 `syncPromptCache()`（external `generate(1)` 唔會自動 sync），等下次 prefill 只計新增 suffix；取消／錯誤／清空 history 時 reset。MNN prompt cache 統計嘅 `promptTokens` 係今次實際 prefill 嘅 token 數（cache hit 時只計 delta）。
- 生成係同步呼叫，但只會喺 HTTP worker thread／背景 thread 行，唔會阻塞主線程。

## 限制

- MNN-LLM 要 Android 5.0 / API 21 或以上（`MnnLlmNative` runtime 檢查）；舊機（API 19／Android 4.4）會顯示 native library 不可用。
- 生成速度視模型大細同 CPU 而定；`max_tokens` 上限 256（MNN 卡 slider 範圍 16–256）。
- 一次只可以載入一個模型、同時只可以有一個生成請求；生成中載入／卸載會被擋或先取消。
- 目前 build 冇 vision／audio runtime，本地 LLM 只支援文字輸入／輸出（VLM 模型亦只行文字模式）。
- 模型唔會打包入 APK；要用家自行下載或放入 sdcard。
