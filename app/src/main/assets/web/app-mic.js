// Open Alpha2 — client logic (app-mic.js)
// 內容: 聽機械人麥克風 (WAV chunk 串流播放)、相機全螢幕。
// 全部檔案共用 window/global scope (沒有用 ES module), 載入順序由 index.html 的
// <script src="..."> 順序決定 - 詳見 index.html 頭那段 comment。

// ---------------- 麥克風：聆聽機器人的麥克風 ----------------
//
// 不同於相機的 <img src="/stream/camera">（瀏覽器可原生處理
// multipart/x-mixed-replace），音訊沒有對應的內建標籤／MIME
// 處理——因此這裡以 fetch()＋
// ReadableStream 手動讀取 /stream/mic 回應，自行依「--boundary」標記切分以取回每個
// 獨立的 WAV 區塊，剝除每個區塊的 44 位元組 WAV 標頭（見
// 下方 WAV_HEADER_BYTES），將原始 16kHz PCM 取樣重新取樣為此 AudioContext
// 實際運行的取樣率（見下方 MIC_SOURCE_SAMPLE_RATE），並
// 餵入 ScriptProcessorNode 的環形緩衝區以連續播放。
//
// 目標 WebView (RK3288/Android 5.1, Chromium 39) 無 AudioWorklet (Chrome 66 先有)，
// AudioContext {sampleRate} option 亦無效 (Chromium 39 無視，用 native rate)，故 runtime 讀
// ctx.sampleRate，將 16kHz 來源 PCM resample 做那個 rate 先入 buffer。
//
// 最終方案: ScriptProcessorNode。雖然官方已經 deprecate (建議用
// AudioWorklet), 但這個 API 在 Web Audio API 推出初期 (2011年) 已經存在,
// Chromium 39 這類老舊 WebView 廣泛支援 - 這個project 的目標裝置是 Android 5.1
// 固定了的老 WebView, 沒有得指望日後升級, 這裡的 "deprecated" 對這部機來講不
// 適用。ScriptProcessorNode 行在主 thread (沒有 AudioWorklet 那種獨立 audio
// thread 的實時保證), 但完全沒有 decodeAudioData() 那種 async decode 步驟。

let micListening = false;
let micAbortController = null;
let micAudioContext = null;
let micScriptNode = null;
// micMuted 恆 false（mic-listen 永遠不 mute）。
let micMuted = false;

// Ring buffer 本身 (Float32, 已經 resample 做 AudioContext 實際 sample rate),
// 由 feedPcmToBuffer() 寫入、micAudioProcessCallback() 讀出。
let micRingBuffer = null;
let micRingCapacity = 0;
let micRingWriteIdx = 0;
let micRingReadIdx = 0;
let micRingAvailable = 0; // 多少個未播放的 sample 在 buffer 裡
// Resample 用的 fractional position - 由於來源 rate (16kHz) 與目標 rate (native,
// 例如 44100) 通常不是整數倍數, 用一個跨越多次 feedPcmToBuffer() call 都會保留
// 下來的 fractional position, 令連續幾個 chunk 之間的 resample 不會因為除不盡而
// 產生 累積誤差/接口爆音。
let micResampleFracPos = 0;

// WAV header 固定 44 bytes (PCM, mono, 16-bit - 與 AudioController.java 送出來的
// 格式一致), 用來由每個 chunk 裡分開 header 與真正的 PCM data。
const WAV_HEADER_BYTES = 44;

// Server 端 (AudioController.java) 送出來的 PCM 的實際 sample rate - 這個是
// "來源" rate, 不是 AudioContext 實際運作的 rate (見上面整段 comment解釋為什麼
// 兩者可能不一樣)。要與 AudioController.SAMPLE_RATE_HZ 一致。
const MIC_SOURCE_SAMPLE_RATE = 16000;

// Ring buffer 容量上限 (samples, 以 AudioContext 實際 sample rate 計) - 這個是
// buffer array 本身的 array size (絕對不可以給 write 溢出), 用 2 秒這麼大隻是為了
// 應付突發的 network burst, 不代表想給實際聽到的 delay 去到這麼久 - 見
// MIC_MAX_LATENCY_SEC 才是「想聽到多久延遲」的目標。
const MIC_RING_BUFFER_SEC = 2;

// 想聽到的最大延遲 - 每次寫入新 chunk 之後, 主動將 buffer 水位削下來這個
// 目標之下 (dropping 最舊的 sample), 令實際聽到的 delay 長期都站在這個水平,
// 不會等到 MIC_RING_BUFFER_SEC (array size 上限) 先被動地頂住。
//
// 這個數值一定要大過單個 server chunk 的時長 (CHUNK_MS=500ms, 見
// AudioController.java) - 否則一個 chunk 正常這樣一次性湧入 buffer 就已經令
// 水位衝過閾值, 逢 chunk 到達都會誤觸發削減, 表現為斷斷續續 (實測驗證過:
// 0.3 秒會逢 chunk 必削、每秒斷幾次)。用 1.2 秒 (CHUNK_MS 的 2.4 倍), 保留夠
// 緩衝給正常的 chunk-to-chunk 到達節奏波動, 代價是聽到的 delay 都跟著有
// 1.2 秒左右 (加上起始 mic 初始化那 ~0.7 秒一次性 delay, 總延遲大約 1.8-2.2
// 秒) - 這個是在「不斷」與「delay 短」之間的取捨, 實測證實過細的閾值會斷,
// 如果想再減 delay, 需要想過另一套機制 (例如在消耗端而不是寫入端 check 水位),
// 不應該僅再細調這個數值。
const MIC_MAX_LATENCY_SEC = 1.2;

function micElements() {
  return {
    btn: document.getElementById("micListenFab"),
  };
}

function toggleMicListen() {
  if (micListening) {
    stopMicListen();
  } else {
    startMicListen();
  }
}

function startMicListen() {
  micListening = true;
  const btn = micElements().btn;
  if (btn) btn.classList.add("listening");
  // 不傳 {sampleRate: ...} option - 這個 option 在目標 WebView (Chromium 39)
  // 完全沒有效, 傳了都只是徒添一個誤導人的假象。用回瀏覽器/裝置的 native sample
  // rate, 下面 feedPcmToBuffer() 會自己 resample 遷就它。
  const ctx = new (window.AudioContext || window.webkitAudioContext)();
  micAudioContext = ctx;

  const ringCapacity = Math.ceil(ctx.sampleRate * MIC_RING_BUFFER_SEC);
  micRingBuffer = new Float32Array(ringCapacity);
  micRingCapacity = ringCapacity;
  micRingWriteIdx = 0;
  micRingReadIdx = 0;
  micRingAvailable = 0;
  micResampleFracPos = 0;

  // bufferSize 4096: 大到不會令主 thread 太頻密這麼被 onaudioprocess 中斷, 細到
  // 不會令延遲太明顯。0 個 input channel (純播放, 不錄音), 1 個 output
  // channel (mono, 與 AudioController.java 送出來的格式一致)。
  micScriptNode = ctx.createScriptProcessor(4096, 0, 1);
  micScriptNode.onaudioprocess = micAudioProcessCallback;
  micScriptNode.connect(ctx.destination);

  micAbortController = new AbortController();
  runMicStreamLoop(micAbortController.signal);
  // 頭/眼 LED 綠燈長開改了在 server 端做 (見 MainActivity#handleMicStream/
  // releaseMicForAudioIo 的 javadoc) - 一定要等機身自己 speech_SetMIC(true) 的
  // 300ms release 流程完了先送 LED 命令, 否則會與機身自己的 setWakeState 副作用
  // (自動關耳朵 LED 的 LED_ACTION 廣播) 有 race, 導致「有時著,有時不著」。
  // 如果在這裡(前端)一開始就送, 個時序就與機身那個廣播回頭爭, 重現個問題。
}

function stopMicListen() {
  micListening = false;
  const btn = micElements().btn;
  if (btn) btn.classList.remove("listening");
  if (micAbortController) {
    micAbortController.abort();
    micAbortController = null;
  }
  if (micScriptNode) {
    micScriptNode.disconnect();
    micScriptNode.onaudioprocess = null;
    micScriptNode = null;
  }
  if (micAudioContext) {
    micAudioContext.close();
    micAudioContext = null;
  }
  micRingBuffer = null;
  // 這裡沒有 race 問題 (沒有再觸發 setWakeState), 照舊由前端主動關燈 - server 端
  // handleMicStream() 的 finally 區塊都有一個保底 stop (應付連線中斷沒有經這個按鈕的情況)。
  setListenLed(false);
}

/** 聽機械人(🎧)完結時頭/眼 LED 關回 - alpha2-only, 與 setRecordingLed()/tilt LED/
 *  flashCaptureLed() 一致的做法。開燈在 server 端做 (見上面 comment)。 */
function setListenLed(on) {
  if (currentBackend !== "alpha2") return;
  if (on) {
    const headBrightness = document.getElementById("headBrightness").value;
    const eyeBrightness = document.getElementById("eyeBrightness").value;
    Alpha2Api.ledHeadSet( { preset: "long", color: 2, brightness: headBrightness });
    Alpha2Api.ledEyeSet( { preset: "long", color: 2, brightness: eyeBrightness });
  } else {
    Alpha2Api.ledHeadSet( { preset: "stop" });
    Alpha2Api.ledEyeSet( { preset: "stop" });
  }
}

/** 讀取 /stream/mic，並在每個 WAV 區塊到達時播放；除非使用者已停止聆聽，
 * 否則自動重新連線（與相機串流自己的出錯重連行為一致）。 */
/** 讀取 /stream/mic，並將每個區塊的原始 PCM 取樣餵入環形緩衝區以供播放；
 * 除非使用者已停止聆聽，否則自動重新連線（與相機串流自己的出錯重連行為一
 * 致）。 */
async function runMicStreamLoop(signal) {
  const boundaryMarker = "--opensdktestpanelaudio";
  try {
    // 面板 token 鎖機時要驗（Bearer header；見 PanelAuth。fetch 設到 header，
    // 不必用 query，不入 URL／log）。
    const micHdrs = (typeof panelAuthHeaders === "function") ? panelAuthHeaders() : {};
    const resp = await fetch("/stream/mic?t=" + Date.now(), { signal: signal, headers: micHdrs });
    if (!resp.ok || !resp.body) {
      throw new Error("stream request failed: " + resp.status);
    }
    const reader = resp.body.getReader();
    let buffer = new Uint8Array(0);

    while (micListening) {
      const { value, done } = await reader.read();
      if (done) break;

      const combined = new Uint8Array(buffer.length + value.length);
      combined.set(buffer, 0);
      combined.set(value, buffer.length);
      buffer = combined;

      // 取出緩衝區中目前所有完整的部分；一個部分是
      // 「--boundary\r\nheaders\r\n\r\n<wav bytes>\r\n」——以空行標記找出每個標
      // 頭／本體的分界，並以下一個邊界標記找出每個部分的結尾。
      while (true) {
        const text = bytesToLatin1String(buffer);
        const boundaryIdx = text.indexOf(boundaryMarker);
        if (boundaryIdx < 0) break;
        const headerEnd = text.indexOf("\r\n\r\n", boundaryIdx);
        if (headerEnd < 0) break; // 標頭尚未完全到達
        const bodyStart = headerEnd + 4;
        const nextBoundaryIdx = text.indexOf(boundaryMarker, bodyStart);
        if (nextBoundaryIdx < 0) break; // 本體尚未完全到達

        // 本體在下一個邊界標記前 2 位元組結束（尾端的「\r\n」）。
        const bodyEnd = nextBoundaryIdx - 2;
        const wavBytes = buffer.slice(bodyStart, Math.max(bodyStart, bodyEnd));
        buffer = buffer.slice(nextBoundaryIdx);

        if (wavBytes.length > WAV_HEADER_BYTES) {
          feedPcmToBuffer(wavBytes);
        }
      }
    }
  } catch (e) {
    if (signal.aborted) return; // 使用者已停止聆聽——不是錯誤
    console.warn("Mic stream ended: " + e.message);
  }
  if (micListening) {
    // 使用者仍想聆聽時發生非預期斷線——重新連線。
    setTimeout(function () {
      if (micListening) runMicStreamLoop(signal);
    }, 1000);
  }
}

function bytesToLatin1String(bytes) {
  // 使用 Latin-1（而非 UTF-8）解碼：這只用來依位元組偏移「定位」ASCII 邊界
  // 標記與標頭文字，而不是把二進位 WAV payload 當作文字來解讀——UTF-8 解碼
  // 可能合併／拆開多位元組序列，打亂用來切割原始緩衝區的位元組偏移。
  let s = "";
  for (let i = 0; i < bytes.length; i++) {
    s += String.fromCharCode(bytes[i]);
  }
  return s;
}

/** 剝除區塊的 44 位元組 WAV 標頭，將其 16 位元有號 PCM 取樣轉為 Float32
 * （Web Audio 的原生取樣格式，範圍 -1..1），從 MIC_SOURCE_SAMPLE_RATE 重
 * 新取樣為 AudioContext 實際的 sampleRate（為何必須重新取樣，見本節頂端
 * 的大段註解），並將結果寫入環形緩衝區，供 micAudioProcessCallback() 播
 * 放出去。同步且低成本地執行（不需解碼，只是線性掃描）——不同於
 * decodeAudioData()，這裡沒有非同步步驟讓時序漂移。 */
function feedPcmToBuffer(wavBytes) {
  if (!micRingBuffer || micMuted) return;
  const pcmBytes = wavBytes.subarray(WAV_HEADER_BYTES);
  // pcmBytes.byteOffset 是相對於底層 ArrayBuffer 的，經過上方
  // .slice()/.subarray() 呼叫後，它可能不是 2 位元組對齊——DataView（不同於
  // Int16Array 建構子）可在任何位元組偏移運作，因此這裡改用它，而不冒在某
  // 些瀏覽器上出現 RangeError／未對齊讀取的風險。
  const view = new DataView(pcmBytes.buffer, pcmBytes.byteOffset, pcmBytes.byteLength);
  const sampleCount = Math.floor(pcmBytes.byteLength / 2);
  if (sampleCount === 0) return;

  const ctx = micAudioContext;
  if (!ctx) return;
  const ratio = MIC_SOURCE_SAMPLE_RATE / ctx.sampleRate; // 多少個來源 sample 相當於 1 個輸出 sample
  // 用回上次跨 chunk 保留下來的 fractional position (見 micResampleFracPos 宣告
  // 那段 comment), 由 -ratio 裡開始, 保證第一個輸出 sample 都經過同一套邏輯計算,
  // 不用獨立寫一次「第一個 sample 如何計算」的特殊case。
  let srcPos = micResampleFracPos;
  const outSamples = [];
  while (srcPos < sampleCount) {
    const idx = Math.floor(srcPos);
    // Nearest-neighbor (取整數位置那個 sample, 不做 linear interpolation) -
    // 對語音來講已經夠用, 遠比 windowed-sinc resampler 少 code、少運算。
    const clampedIdx = Math.min(idx, sampleCount - 1);
    const int16 = view.getInt16(clampedIdx * 2, true); // true = 小端序
    outSamples.push(int16 / 32768);
    srcPos += ratio;
  }
  micResampleFracPos = srcPos - sampleCount; // 帶去下一個 chunk 用

  for (let i = 0; i < outSamples.length; i++) {
    if (micRingAvailable >= micRingCapacity) {
      // Ring buffer array 本身爆完 (絕對不應該發生 - 下面主動削減邏輯應該老早
      // 已經頂住個水位, 這裡純粹是最後一道防線) - 犧牲最舊那個 sample, 保持
      // array 不會 index 溢出。
      micRingReadIdx = (micRingReadIdx + 1) % micRingCapacity;
      micRingAvailable--;
    }
    micRingBuffer[micRingWriteIdx] = outSamples[i];
    micRingWriteIdx = (micRingWriteIdx + 1) % micRingCapacity;
    micRingAvailable++;
  }

  // 主動削減 backlog: 如果水位已經超過 MIC_MAX_LATENCY_SEC 想要的目標, 立即
  // drop 最舊那批 sample 回到目標水位, 而不是等它慢慢爬到 MIC_RING_BUFFER_SEC
  // (array size 上限) 先被動地頂住。這裡才是真正決定使用者實際聽到多久延遲的
  // 機制 - 見 MIC_MAX_LATENCY_SEC 宣告那段解釋 (包括為什麼閾值一定要大過
  // CHUNK_MS, 與這個取捨的實測依據)。
  const maxLatencySamples = Math.floor(ctx.sampleRate * MIC_MAX_LATENCY_SEC);
  if (micRingAvailable > maxLatencySamples) {
    const toDrop = micRingAvailable - maxLatencySamples;
    micRingReadIdx = (micRingReadIdx + toDrop) % micRingCapacity;
    micRingAvailable -= toDrop;
  }
}

/** ScriptProcessorNode 的 onaudioprocess callback - 由瀏覽器 audio graph 定時
 *  觸發 (由 bufferSize 決定觸發頻率, 大約每 bufferSize/sampleRate 秒一次,
 *  例如 4096/44100 ≈ 93ms), 在主 thread 執行。由 ring buffer 裡拿夠數的
 *  sample 出來填 output, buffer 不夠就輸出靜音 (underrun), 不會好像
 *  decodeAudioData() 那套做法那樣「跳前一截」。*/
function micAudioProcessCallback(event) {
  const output = event.outputBuffer.getChannelData(0); // 單聲道，單一通道
  for (let i = 0; i < output.length; i++) {
    if (micRingAvailable > 0) {
      output[i] = micRingBuffer[micRingReadIdx];
      micRingReadIdx = (micRingReadIdx + 1) % micRingCapacity;
      micRingAvailable--;
    } else {
      output[i] = 0; // underrun: 播靜音, 好過這樣播回舊/垃圾 data
    }
  }
}

/** 在視口上雙擊／雙點觸控會對該元素切換原生全螢幕，使影片填滿整個畫面。 */
function toggleCameraFullscreen() {
  const viewport = cameraElements().viewport;
  const fsElement = document.fullscreenElement || document.webkitFullscreenElement;
  if (fsElement) {
    (document.exitFullscreen || document.webkitExitFullscreen).call(document);
  } else {
    const request = viewport.requestFullscreen || viewport.webkitRequestFullscreen;
    if (request) {
      request.call(viewport);
    } else {
      showError(t("fullscreen_ctx"), new Error(t("fullscreen_unsupported")));
    }
  }
}


