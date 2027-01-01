// Open Alpha2 — client logic (app-llm.js)
// 本地 LLM（MNN-LLM，支援 MNN-Pocket-0.3B-MNN、Qwen2.5-0.5B-Instruct-MNN）：
// 語音 tab 的模型卡（掃 sdcard MNN 模型目錄、載入／卸載、Thinking mode、輸出 token 上限、
// 測試生成）。模型 ready 就自動接管對話，唔使再開「本地 AI 對話」開關。
// 後端見 LocalLlmController＋LlmApi；狀態 event：llm_state／llm_reply。
// 全部檔案共用 window/global scope（沒有用 ES module），載入順序由 index.html 的
// <script src="..."> 順序決定。

// 最近一次 llmModels 掃到的模型清單。
var llmCachedModels = [];
// 最近一次 status（語言切換／狀態重畫用）。
var llmLastStatus = null;
// 一按模型鍵載入中，等 ready（避免重複按）。
var llmPendingModel = null;
// 前端正在等 llm/generate 同步請求（鎖按鈕＋顯示取消）。
var llmGenBusy = false;
// Thinking mode 設定請求進行中（避免連按）。
var llmThinkingBusy = false;
// 輸出 token 上限設定請求序號（只套用最後一次）。
var llmMaxTokensSeq = 0;

// 介面顯示名：只去掉尾綴 -MNN（例 MNN-Pocket-0.3B-MNN → MNN-Pocket-0.3B）。
function llmCleanModelName(id) {
  if (!id) return "";
  var s = String(id).trim();
  var stripped = s.replace(/-mnn$/i, "").trim();
  return stripped || s;
}

function llmModelDisplayName(m) {
  if (!m) return "";
  return m.displayName || llmCleanModelName(m.id || m.name || "");
}

function llmModelName(id) {
  if (!id) return "";
  for (let i = 0; i < llmCachedModels.length; i++) {
    if (llmCachedModels[i].id === id) return llmModelDisplayName(llmCachedModels[i]);
  }
  return llmCleanModelName(id);
}

function llmCompareModels(a, b) {
  var an = llmModelDisplayName(a).toLowerCase();
  var bn = llmModelDisplayName(b).toLowerCase();
  if (an < bn) return -1;
  if (an > bn) return 1;
  var ai = String(a && a.id || "").toLowerCase();
  var bi = String(b && b.id || "").toLowerCase();
  if (ai < bi) return -1;
  if (ai > bi) return 1;
  return 0;
}

// token／速度顯示（llm/generate 同 semantic fallback 回傳嘅 stats）。
// compact=true 用在對話流一行摘要；false 加埋生成時間／prompt tokens。
function llmStatsText(stats, compact) {
  if (!stats) return "";
  const tokens = Number(stats.tokens || 0);
  const tps = Number(stats.tokensPerSec || 0);
  if (tokens <= 0 && !(Number(stats.elapsedMs || 0) > 0)) return "";
  let s = "⚡ " + tokens + " tokens";
  if (tps > 0) s += " · " + tps.toFixed(1) + " tok/s";
  if (!compact) {
    if (Number(stats.generateMs || 0) > 0) {
      s += " (" + (stats.generateMs / 1000).toFixed(1) + "s)";
    }
    if (Number(stats.promptTokens || 0) > 0) {
      s += " · prompt " + stats.promptTokens + " tokens";
    }
  }
  return s;
}

// 本地 LLM ready？對話介面用來顯示「思考中」提示（模型 ready 就自動接管）。
function llmIsReadyForChat() {
  return !!(llmLastStatus && llmLastStatus.state === "ready"
      && !llmLastStatus.generating);
}

// 輸出 token slider 讀數即時更新（拖動時）；實際寫入後端喺 onchange。
function llmMaxTokensInput(value) {
  const val = document.getElementById("llmMaxTokensVal");
  if (val) val.textContent = String(value);
}

function llmSyncMaxTokensUi(value) {
  const slider = document.getElementById("llmMaxTokensSlider");
  if (!slider) return;
  const min = Number(slider.min) || 16;
  const max = Number(slider.max) || 256;
  const step = Number(slider.step) || 1;
  let n = Number(value);
  if (!isFinite(n)) n = Number(slider.value);
  n = Math.max(min, Math.min(max, Math.round(n / step) * step));
  slider.value = String(n);
  const val = document.getElementById("llmMaxTokensVal");
  if (val) val.textContent = String(n);
}

// 輸出 token 上限：語音對話同測試生成共用，記 SharedPreferences。
function llmSetMaxTokens(value) {
  const n = Number(value);
  if (!isFinite(n)) return Promise.resolve();
  const seq = ++llmMaxTokensSeq;
  return Alpha2Api.llmMaxTokensSet({ max_tokens: n }).then(function (res) {
    if (seq !== llmMaxTokensSeq) return res;
    if (!res || !res.ok) {
      setStatusMessage(document.getElementById("llmStatusOut"),
          t("llm_max_tokens_set_fail_prefix")
          + (res && (res.message || res.error) ? (res.message || res.error) : "?"), "err");
      return llmStatus();
    }
    const saved = Number(res.maxTokens);
    if (isFinite(saved)) {
      if (llmLastStatus) llmLastStatus.maxTokens = saved;
      llmSyncMaxTokensUi(saved);
    }
    return res;
  }).catch(function (e) {
    if (seq !== llmMaxTokensSeq) return;
    setStatusMessage(document.getElementById("llmStatusOut"),
        t("llm_max_tokens_set_fail_prefix") + (e && e.message ? e.message : "?"), "err");
    llmStatus();
  });
}

// 全局語言切換（setUiLanguage）當時重畫動態字。
function llmApplyUiLanguage() {
  llmRenderModelBtns();
  if (llmLastStatus) llmRenderStatus(llmLastStatus);
  llmRoundsInput(document.getElementById("llmRoundsSlider").value);
  llmThreadsInput(document.getElementById("llmThreadsSlider").value);
}

function llmSettingsError(msg) {
  setStatusMessage(document.getElementById("llmStatusOut"),
      t("llm_settings_fail_prefix") + (msg || "?"), "err");
}

function llmRenderSettings(res) {
  document.getElementById("llmCommandToggle").checked = !!res.commandDirect;
  document.getElementById("llmGestureToggle").checked = !!res.talkGesture;
  document.getElementById("llmAutoLoadToggle").checked = !!res.autoLoad;
  document.getElementById("llmRoundsSlider").value = res.historyRounds;
  llmRoundsInput(res.historyRounds);
  llmRenderSampling("llmTempSlider", "llmTempVal", res.temperature, res.model);
  llmRenderSampling("llmTopPSlider", "llmTopPVal", res.topP, res.model);
  llmRenderSampling("llmTopKSlider", "llmTopKVal", res.topK, res.model);
  llmRenderSampling("llmMinPSlider", "llmMinPVal", res.minP, res.model);
  llmRenderSampling("llmRepSlider", "llmRepVal", res.repetitionPenalty, res.model);
  document.getElementById("llmSamplingResetBtn").disabled = !res.model;
  document.querySelectorAll(".llm-style").forEach(function (b) { b.disabled = !res.model; });
  document.getElementById("llmThreadsSlider").max = res.maxThreads;
  document.getElementById("llmThreadsSlider").value = res.threads;
  llmThreadsInput(res.threads);
  document.getElementById("llmMmapToggle").checked = !!res.useMmap;
}

function llmRoundsInput(value) {
  document.getElementById("llmRoundsVal").textContent = Number(value) === 0 ? t("llm_unlimited") : value;
}

function llmThreadsInput(value) {
  document.getElementById("llmThreadsVal").textContent = Number(value) === 0 ? t("llm_auto") : value;
}

function llmToggleSection(btn) {
  const body = document.getElementById(btn.getAttribute("aria-controls"));
  body.hidden = !body.hidden;
  btn.setAttribute("aria-expanded", String(!body.hidden));
}

function llmRenderSampling(sliderId, valueId, value, model) {
  const slider = document.getElementById(sliderId);
  slider.disabled = !model;
  if (value != null) slider.value = value;
  document.getElementById(valueId).textContent =
      value == null ? "—" : String(Math.round(value * 100) / 100);
}

// loadPrompt：只喺開卡／儲存角色後覆寫輸入框，切開關唔好冚走打緊嘅字。
function llmApplySettings(res, loadPrompt) {
  llmRenderSettings(res);
  if (loadPrompt) document.getElementById("llmPromptInput").value = res.systemPrompt || "";
}

function llmLoadSettings() {
  return Alpha2Api.llmSettingsGet().then(function (res) {
    if (res && res.ok) llmApplySettings(res, true);
  }).catch(function (e) { llmSettingsError(e && e.message); });
}

function llmSaveSettings(params) {
  const promptChanged = "system_prompt" in params || "reset_prompt" in params;
  return Alpha2Api.llmSettingsSet(params).then(function (res) {
    if (!res || !res.ok) {
      llmSettingsError(res && (res.message || res.error));
      return llmLoadSettings();
    }
    llmApplySettings(res, promptChanged);
    setStatusMessage(document.getElementById("llmStatusOut"), t("llm_settings_saved"), "ok");
  }).catch(function (e) { llmSettingsError(e && e.message); });
}

function llmSavePrompt() {
  const text = document.getElementById("llmPromptInput").value.trim();
  return llmSaveSettings(text ? { system_prompt: text } : { reset_prompt: true });
}

function llmClearHistory() {
  return Alpha2Api.llmHistoryClear().then(function (res) {
    if (!res || !res.ok) return llmSettingsError(res && (res.message || res.error));
    setStatusMessage(document.getElementById("llmStatusOut"), t("llm_history_cleared"), "ok");
  }).catch(function (e) { llmSettingsError(e && e.message); });
}

function llmRefreshModels() {
  return Alpha2Api.llmModels().then(function (res) {
    if (!res || !res.ok) return res;
    llmCachedModels = (res.models || []).slice().sort(llmCompareModels);
    if (res.state === "loading" && res.loading) llmPendingModel = res.loading;
    if (res.state !== "loading" && !llmPendingModel) llmPendingModel = null;
    llmRenderModelBtns();
    llmRenderStatus(res);
    return res;
  });
}

function llmStatus() {
  return Alpha2Api.llmStatus().then(function (res) {
    if (!res || !res.ok) return res;
    llmRenderStatus(res);
    return res;
  });
}

// 模型鍵：有什麼 MNN 模型目錄出什麼鍵（顯示名去 -MNN 尾綴、按名字排序），
// active＝已載入／載入中，其餘灰色；用同 Vosk 一樣嘅 segmented 樣式。
// 載入／生成中整排鎖住（後端本身都會擋，呢度係 UX）。
function llmRenderModelBtns() {
  const box = document.getElementById("llmModelBtns");
  if (!box) return;
  box.innerHTML = "";
  (llmCachedModels || []).forEach(function (m) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "segmented-btn";
    btn.textContent = llmModelDisplayName(m);
    btn.title = m.id + (m.sizeMb ? " · " + m.sizeMb + " MB" : "")
        + (m.thinkingSupported ? " · thinking" : "");
    btn.onclick = (function (id) {
      return function () { llmUseModel(id); };
    })(m.id);
    box.appendChild(btn);
  });
  if (!llmCachedModels || !llmCachedModels.length) {
    const hint = document.createElement("span");
    hint.className = "hint";
    hint.textContent = t("llm_no_model_hint");
    box.appendChild(hint);
  }
  llmSyncModelBtns();
}

function llmSyncModelBtns() {
  const box = document.getElementById("llmModelBtns");
  if (box) {
    const btns = box.querySelectorAll("button");
    const st = llmLastStatus;
    const activeId = llmPendingModel
      || (st && (st.state === "ready" || st.state === "loading") ? (st.state === "loading" ? st.loading : st.model) : null);
    const locked = !!llmPendingModel || !!(st && (st.state === "loading" || st.generating || llmGenBusy));
    for (let i = 0; i < btns.length && i < llmCachedModels.length; i++) {
      const id = llmCachedModels[i].id;
      btns[i].disabled = locked;
      const on = id === activeId;
      btns[i].classList.toggle("active", on);
      btns[i].setAttribute("aria-pressed", on ? "true" : "false");
      btns[i].classList.toggle("switching", id === llmPendingModel);
    }
  }
  const unloadBtn = document.getElementById("llmUnloadBtn");
  if (unloadBtn) {
    const st = llmLastStatus;
    unloadBtn.disabled = !st || st.state === "idle" || st.state === "loading"
      || st.generating || llmGenBusy;
  }
  const genBtn = document.getElementById("llmGenBtn");
  if (genBtn) {
    const st = llmLastStatus;
    genBtn.disabled = llmGenBusy || !st || st.state !== "ready" || !!st.generating;
  }
  const cancelGenBtn = document.getElementById("llmGenCancelBtn");
  if (cancelGenBtn) {
    cancelGenBtn.hidden = !(llmGenBusy || (llmLastStatus && llmLastStatus.generating));
  }
  // Thinking mode：只有目前 ready 模型嘅 chat template 支援 enable_thinking 先可用。
  const thinkingToggle = document.getElementById("llmThinkingToggle");
  if (thinkingToggle) {
    const st = llmLastStatus;
    const supported = !!(st && st.state === "ready" && st.thinkingSupported);
    const busy = !!(st && (st.generating || st.state === "loading"))
      || llmGenBusy || llmThinkingBusy;
    thinkingToggle.disabled = !supported || busy;
    thinkingToggle.checked = supported && !!(st && st.thinkingEnabled);
  }
}

let llmSettingsModel = null;
function llmSyncModelSettings(res) {
  const model = res.state === "ready" ? res.model : null;
  if (model === llmSettingsModel) return;
  llmSettingsModel = model;
  Alpha2Api.llmSettingsGet().then(function (r) {
    if (r && r.ok) llmRenderSettings(r);
  }).catch(function (e) { llmSettingsError(e && e.message); });
}

function llmRenderStatus(res) {
  if (!res) return;
  llmSyncModelSettings(res);
  const prev = llmLastStatus;
  if (res.thinkingSupported === undefined) {
    res.thinkingSupported = prev ? !!prev.thinkingSupported : false;
  }
  if (res.thinkingEnabled === undefined) {
    res.thinkingEnabled = prev ? !!prev.thinkingEnabled : false;
  }
  if (res.maxTokens === undefined) {
    res.maxTokens = prev && prev.maxTokens !== undefined ? prev.maxTokens : 128;
  }
  llmLastStatus = res;
  llmSyncMaxTokensUi(res.maxTokens);
  const out = document.getElementById("llmStatusOut");
  if (out) {
    const st = (res.state || "idle").toLowerCase();
    const key = "llm_state_" + st;
    let stateName = t(key);
    if (stateName === key) stateName = res.state || "-";
    const mid = res.model || (st === "loading" ? res.loading : null);
    const modelName = mid ? llmModelName(mid) : "";
    const kind = st === "error" ? "err" : (st === "ready" ? "ok" : "info");
    setStatusMessage(out, stateName + (modelName ? " (" + modelName + ")" : "")
        + (res.message ? " — " + res.message : ""), kind);
  }
  if (res.state === "loading") {
    if (!llmPendingModel && res.loading) llmPendingModel = res.loading;
  } else if (res.state === "ready" || res.state === "error" || res.state === "idle") {
    llmPendingModel = null;
  }
  llmSyncModelBtns();
}

// 一按即載入（背景；ready 由 llm_state event／poll 更新）。同一顆已 ready 就只是 refresh。
function llmUseModel(id) {
  if (!id || llmPendingModel === id) return Promise.resolve();
  const st = llmLastStatus;
  if (st && st.state === "ready" && st.model === id) return llmStatus();
  llmPendingModel = id;
  llmSyncModelBtns();
  const out = document.getElementById("llmStatusOut");
  setStatusMessage(out, t("llm_loading_hint") + " (" + llmModelName(id) + ")", "info");
  return Alpha2Api.llmLoad({ model: id }).then(function (res) {
    if (!res || !res.ok) {
      llmPendingModel = null;
      setStatusMessage(out, t("llm_load_fail_prefix") + (res && (res.message || res.error) ? (res.message || res.error) : "?"), "err");
      llmSyncModelBtns();
      return llmStatus();
    }
    return llmWaitReady(id, 0);
  });
}

function llmWaitReady(id, tries) {
  if (llmPendingModel !== id) return Promise.resolve();
  if (tries > 240) {
    llmPendingModel = null;
    llmSyncModelBtns();
    return llmStatus();
  }
  return Alpha2Api.llmStatus().then(function (res) {
    if (llmPendingModel !== id) return res;
    if (!res || !res.ok) {
      return new Promise(function (resolve) {
        setTimeout(function () { resolve(llmWaitReady(id, tries + 1)); }, 500);
      });
    }
    llmRenderStatus(res);
    if (res.state === "ready") {
      llmPendingModel = null;
      llmSyncModelBtns();
      return res;
    }
    if (res.state === "error" || res.state === "idle") {
      llmPendingModel = null;
      llmSyncModelBtns();
      return res;
    }
    return new Promise(function (resolve) {
      setTimeout(function () { resolve(llmWaitReady(id, tries + 1)); }, 500);
    });
  });
}

function llmUnload() {
  llmPendingModel = null;
  return Alpha2Api.llmUnload().then(function (res) {
    if (!res || !res.ok) {
      setStatusMessage(document.getElementById("llmStatusOut"),
          t("llm_unload_fail_prefix") + (res && res.error ? res.error : "?"), "err");
    }
    return llmStatus();
  }).then(function (res) {
    if (res && res.ok && res.state === "idle") {
      setStatusMessage(document.getElementById("llmStatusOut"), t("llm_unloaded_hint"), "info");
    }
    return res;
  });
}

// Thinking mode 開關：只有目前模型支援 enable_thinking 先可以切換。
function llmSetThinkingEnabled() {
  const toggle = document.getElementById("llmThinkingToggle");
  if (!toggle || llmThinkingBusy) return Promise.resolve();
  const st = llmLastStatus;
  if (!st || st.state !== "ready" || !st.thinkingSupported) {
    toggle.checked = false;
    llmSyncModelBtns();
    return Promise.resolve();
  }
  const enabled = !!toggle.checked;
  llmThinkingBusy = true;
  toggle.disabled = true;
  return Alpha2Api.llmThinkingSet({ enabled: enabled }).then(function (res) {
    if (!res || !res.ok) {
      setStatusMessage(document.getElementById("llmStatusOut"),
          t("llm_thinking_set_fail_prefix")
          + (res && (res.message || res.error) ? (res.message || res.error) : "?"), "err");
      return res;
    }
    if (llmLastStatus) {
      llmLastStatus.thinkingSupported = !!res.supported;
      llmLastStatus.thinkingEnabled = !!res.enabled;
    }
    return res;
  }).catch(function (e) {
    setStatusMessage(document.getElementById("llmStatusOut"),
        t("llm_thinking_set_fail_prefix") + (e && e.message ? e.message : "?"), "err");
  }).finally(function () {
    llmThinkingBusy = false;
    llmSyncModelBtns();
  });
}

// 測試生成（同步 endpoint；後端喺 HTTP worker thread 跑 MNN-LLM）。
function llmGenerate() {
  if (llmGenBusy) return Promise.resolve();
  const input = document.getElementById("llmGenInput");
  const text = input ? (input.value || "").trim() : "";
  const out = document.getElementById("llmGenOut");
  if (!text) {
    setStatusMessage(out, t("llm_err_empty"), "warn");
    return Promise.resolve();
  }
  const st = llmLastStatus;
  if (!st || st.state !== "ready") {
    setStatusMessage(out, t("llm_err_not_ready"), "warn");
    return Promise.resolve();
  }
  llmGenBusy = true;
  llmSyncModelBtns();
  setStatusMessage(out, t("llm_generating_hint"), "info");
  llmGenStreamId = "g" + Date.now();
  llmGenStreamText = "";
  const slider = document.getElementById("llmMaxTokensSlider");
  const maxTokens = Number(slider ? slider.value : (st.maxTokens || 128)) || 128;
  return Alpha2Api.llmGenerate({ text: text, max_tokens: maxTokens, stream_id: llmGenStreamId }).then(function (res) {
    llmGenStreamId = null; // 完整回覆到咗，遲到嘅 delta 唔理
    if (!res || !res.ok) {
      setStatusMessage(out, t("llm_generate_fail_prefix")
          + (res && (res.message || res.error) ? (res.message || res.error) : "?"), "err");
      return res;
    }
    const reply = res.reply || t("llm_empty_reply");
    const statsLine = llmStatsText(res, false);
    setStatusMessage(out, reply + (statsLine ? "\n" + statsLine : ""), "ok");
    return res;
  }).catch(function (e) {
    setStatusMessage(out, t("llm_generate_fail_prefix") + (e && e.message ? e.message : "?"), "err");
  }).finally(function () {
    llmGenStreamId = null;
    llmGenBusy = false;
    llmSyncModelBtns();
    llmStatus();
  });
}

function llmCancelGenerate() {
  return Alpha2Api.llmCancel().then(function () {
    setStatusMessage(document.getElementById("llmGenOut"), t("llm_cancelling_hint"), "warn");
  });
}

// -- 串流回覆（llm_reply event）-------------------------------------------

var llmGenStreamId = null;
var llmGenStreamText = "";
var llmChatBubbles = {}; // id -> { line, text }

function llmChatBubble(id) {
  let b = llmChatBubbles[id];
  if (!b) {
    const line = appendSpeechChatLine("xiaozhi-msg-assistant", t("speech_chat_thinking"));
    if (!line) return null;
    b = llmChatBubbles[id] = { line: line, text: "" };
  }
  return b;
}

// 只改第一個 text node，保留氣泡嘅時間行。
function llmSetBubbleText(b, text) {
  if (b.line.firstChild) b.line.firstChild.textContent = text;
  const log = document.getElementById("speechChatLog");
  if (log) log.scrollTop = log.scrollHeight;
}

function llmOnReplyEvent(d) {
  if (!d || !d.id) return;
  if (d.id.charAt(0) === "g") { // 測試生成框
    if (d.id !== llmGenStreamId || d.phase !== "delta") return;
    llmGenStreamText += d.delta || "";
    setStatusMessage(document.getElementById("llmGenOut"), llmGenStreamText, "info");
    return;
  }
  const b = llmChatBubble(d.id);
  if (!b) return;
  if (d.phase === "delta") {
    b.text += d.delta || "";
    llmSetBubbleText(b, b.text);
    return;
  }
  if (d.phase === "done") {
    llmSetBubbleText(b, d.reply || t("llm_empty_reply"));
    const stats = d.stats ? llmStatsText(d.stats, true) : "";
    if (stats) appendSpeechChatLine("xiaozhi-msg-system", stats);
    delete llmChatBubbles[d.id];
  } else if (d.phase === "error") {
    llmSetBubbleText(b, b.text || t("llm_generate_fail_prefix") + (d.error || "?"));
    delete llmChatBubbles[d.id];
  }
}
