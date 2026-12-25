# 本地 LLM（GGUF / llama.cpp）

Open Alpha2 內置 CPU 版 [llama.cpp](https://github.com/ggml-org/llama.cpp)（b4667，MIT，源碼 vendor 在 `app/src/main/cpp/llama/`，JNI 橋接在 `app/src/main/cpp/alpha2llama.cpp`，CMake target `alpha2llama` → `libalpha2llama.so`），可以喺機械人本機離線跑 GGUF 對話模型，唔使網絡。

## 預設模型：SmolLM2-360M-Instruct-Q4_K_M-GGUF

| 項目 | 值 |
|---|---|
| 模型 | `SmolLM2-360M-Instruct-Q4_K_M`（檔名 `SmolLM2-360M-Instruct-Q4_K_M.gguf`） |
| 來源 | `bartowski/SmolLM2-360M-Instruct-GGUF`（commit `7be6f65f1db715fe5dc5a4634c0d459b4eed42ec`） |
| 下載 URL | `https://huggingface.co/bartowski/SmolLM2-360M-Instruct-GGUF/resolve/7be6f65f1db715fe5dc5a4634c0d459b4eed42ec/SmolLM2-360M-Instruct-Q4_K_M.gguf` |
| 大小 | `270590880` bytes（約 258 MiB） |
| SHA-256 | `2fa3f013dcdd7b99f9b237717fa0b12d75bbb89984cc1274be1471a465bac9c2` |
| 模型授權 | SmolLM2-360M-Instruct（Apache-2.0）嘅 Q4_K_M 量化版；唔跟 App，使用時才下載 |

> 模型本身係英文為主（HuggingFace metadata `language: [en]`）。中文輸入時模型會盡量跟 system prompt 用同一語言回覆，但英文效果最好。官方 `HuggingFaceTB/SmolLM2-360M-Instruct-GGUF` 只有 Q8_0，所以 Q4_K_M 用 bartowski 嘅 pinned revision。

## 使用

1. 語音 tab「🧠 本地 AI 對話 (GGUF)」卡：頁面自動掃 sdcard 上任何 `*.gguf`（頂層檔案／目錄最多兩層，避開 `Android`、媒體目錄等）。按模型鍵即背景載入（`n_ctx=2048`，一次一個模型）。
2. 或者實驗 tab「📦 資源下載」→「🧠 本地 LLM 模型下載」：一按落去 `/sdcard/SmolLM2-360M-Instruct-GGUF/SmolLM2-360M-Instruct-Q4_K_M.gguf`，走嚴格 TLS＋固定 host allowlist（`huggingface.co`／`*.hf.co`）＋SHA-256 驗證，完成自動載入。同 Vosk／動作包／Google TTS 共用 `DownloadGate` 單通道，一次只落一樣。
3. 「🤖 語意唔中時用本地 AI 回覆」開關（預設開，記 `llm_chat_enabled` SharedPreferences）：本地語意庫唔中（fallback）而且模型 ready 時，`SemanticCenter.handleSemanticMatch()` 會用本地模型生成回覆代替罐頭 fallback 句，照經原有 TTS＋（可選）隨機動作流程。未載入模型／生成失敗就照舊跌落罐頭 fallback，唔影響原本行為。
4. 卡入面亦有測試輸入框（「生成」／「停止」），可以直接試模型輸出。

## API

全部 `/api/llm/*`（OpenAPI 唯一來源：`openapi/open-alpha2-openapi.yml`）：

- `llm/models` — 掃描到嘅模型清單＋狀態＋下載狀態
- `llm/load?model=...` — 背景載入（`llm_state` event／`llm/status` 查進度）
- `llm/status` — state／model／loading／generating／chatEnabled／message
- `llm/unload` — 卸載釋放記憶體
- `llm/cancel` — 取消進行中嘅生成
- `llm/generate?text=...` — 同步生成（可選 `system`、`max_tokens` 1–256、`temperature` 0–2、`top_p` 0.05–1、`top_k` 1–100、`repeat_penalty` 1–2）
- `llm/chat/get`、`llm/chat/set?enabled=...` — 本地 AI 回覆開關
- `llm/catalog`、`llm/download?model=...`、`llm/download_status`、`llm/download_cancel` — 模型下載

WebSocket event：`llm_state`、`llm_download`。

## 編譯備註

- `armeabi-v7a`、CPU only（`GGML_USE_CPU`，無 GPU／OpenCL），`n_gpu_layers=0`，`use_mmap=true`。
- 編譯用 `-O3 -mfpu=neon-vfpv4`（Alpha2 嘅 RK3288 Cortex-A17 支援 NEON／VFPv4）。NDK 對 armeabi-v7a 預設冇開 NEON，ggml-cpu 會跌落純純量；開咗 NEON 之後實機短句生成約快 3 倍（8–12 秒 vs 30+ 秒）。
- NDK 21（r21b）冇 `std::filesystem` 同部分新 bionic API，vendored llama.cpp 做咗兩個最小 ifdef：
  - `llama/src/llama-mmap.cpp`：`posix_fadvise` 只喺 `__linux__ && !__ANDROID__`；`posix_madvise`／NUMA hints 包 `#if !defined(__ANDROID__)`。
  - `llama/ggml/src/ggml-backend-reg.cpp`：Android 跳過 `<filesystem>` 同 dynamic backend 掃描（只行靜態 CPU backend）。
- JNI 介面：`LocalLlmController`（`loadModel`／`generate`／`quickChatReply`／下載狀態機）→ `LlmApi` → `ApiDispatcher` case `llm/*`。
- 生成係同步呼叫，但只會喺 HTTP worker thread／背景 thread 行，唔會阻塞主線程；UI 喺等回覆時顯示「本地 AI 思考中…」。

## 限制

- 360M Q4_K_M 喺 RK3288 CPU 上生成 48–64 tokens 可能需幾秒至十幾秒，視輸入長度同溫度設定。
- 一次只可以載入一個模型、同時只可以有一個生成請求；生成中載入／卸載會被擋或先取消。
- 冇 streaming（一次過回完整回覆）；`n_ctx` 固定 2048，prompt 太長會回 `prompt too long for context`。
- 下載需要網絡；模型唔會打包入 APK。
