// Open Alpha2 — client logic (app-llm.js)
// 本地 LLM（GGUF / llama.cpp，支援 SmolLM2-360M-Instruct-Q4_K_M-GGUF）：
// 語音 tab 的模型卡（掃 sdcard .gguf、載入／卸載、本地 AI 回覆開關、測試生成）
// ＋ 實驗 tab 資源下載卡（固定 HuggingFace URL＋SHA-256，落完自動載入）。
// 後端見 LocalLlmController＋LlmApi；狀態 event：llm_state／llm_download。
// 全部檔案共用 window/global scope（沒有用 ES module），載入順序由 index.html 的
// <script src="..."> 順序決定。

// 下載輪詢句柄。
var llmDlTimer = null;
// 最近一次 llmModels 掃到的模型清單。
var llmCachedModels = [];
// 最近一次 llmCatalog 全表（語言切換重畫不用再問後端）。
var llmCachedCatalog = [];
// 最近一次 status／download（語言切換／狀態重畫用）。
var llmLastStatus = null;
var llmLastDownload = null;
// 一按模型鍵載入中，等 ready（避免重複按）。
var llmPendingModel = null;
// 前端正在等 llm/generate 同步請求（鎖按鈕＋顯示取消）。
var llmGenBusy = false;

function llmModelName(id) {
  if (!id) return "";
  for (let i = 0; i < llmCachedModels.length; i++) {
    if (llmCachedModels[i].id === id) return llmCachedModels[i].id;
  }
  for (let i = 0; i < llmCachedCatalog.length; i++) {
    if (llmCachedCatalog[i].id === id) return llmCachedCatalog[i].name || llmCachedCatalog[i].id;
  }
  return id;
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

// 本地 LLM ready＋開關開？對話介面用來顯示「思考中」提示。
function llmIsReadyForChat() {
  return !!(llmLastStatus && llmLastStatus.state === "ready"
      && llmLastStatus.chatEnabled !== false && !llmLastStatus.generating);
}

// 全局語言切換（setUiLanguage）當時重畫動態字。
function llmApplyUiLanguage() {
  llmRenderModelBtns();
  llmRenderCatalogBtns();
  if (llmLastStatus) llmRenderStatus(llmLastStatus);
  if (llmLastDownload) llmRenderDownload(llmLastDownload);
}

function llmRefreshModels() {
  return Alpha2Api.llmModels().then(function (res) {
    if (!res || !res.ok) return res;
    llmCachedModels = res.models || [];
    if (res.state === "loading" && res.loading) llmPendingModel = res.loading;
    if (res.state !== "loading" && !llmPendingModel) llmPendingModel = null;
    llmRenderModelBtns();
    llmRenderStatus(res);
    if (res.download && res.download.state === "downloading") {
      llmRenderDownload(res.download);
      llmPollDownload();
    }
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

// 模型鍵：有什麼 .gguf 出什麼鍵（檔名做 id），active＝已載入／載入中，其餘灰色；
// 載入／生成中整排鎖住（後端本身都會擋，呢度係 UX）。
function llmRenderModelBtns() {
  const box = document.getElementById("llmModelBtns");
  if (!box) return;
  box.innerHTML = "";
  (llmCachedModels || []).forEach(function (m) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.textContent = "🧠 " + m.id;
    btn.title = m.name + (m.sizeMb ? " (~" + m.sizeMb + "MB)" : "");
    btn.className = "segmented-btn";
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
}

function llmRenderStatus(res) {
  if (!res) return;
  const prev = llmLastStatus;
  if (res.chatEnabled === undefined) {
    res.chatEnabled = (prev && prev.chatEnabled !== undefined) ? prev.chatEnabled : true;
  }
  llmLastStatus = res;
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
  const chatToggle = document.getElementById("llmChatToggle");
  if (chatToggle && res.chatEnabled !== undefined) chatToggle.checked = !!res.chatEnabled;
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
  setStatusMessage(out, t("llm_loading_hint") + " (" + id + ")", "info");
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

function llmSetChatEnabled() {
  const toggle = document.getElementById("llmChatToggle");
  const enabled = !!(toggle && toggle.checked);
  return Alpha2Api.llmChatSet({ enabled: enabled }).then(function (res) {
    if (!res || !res.ok) {
      if (toggle) toggle.checked = !enabled;
      setStatusMessage(document.getElementById("llmStatusOut"),
          t("llm_chat_set_fail_prefix") + (res && res.error ? res.error : "?"), "err");
      return res;
    }
    if (llmLastStatus) llmLastStatus.chatEnabled = enabled;
    return res;
  });
}

// 測試生成（同步 endpoint；後端喺 HTTP worker thread 跑 llama.cpp）。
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
  return Alpha2Api.llmGenerate({ text: text, max_tokens: 64 }).then(function (res) {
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

// -- 實驗 tab 資源下載卡：SmolLM2-360M-Instruct-Q4_K_M-GGUF -----------------

function llmDlActive() {
  const st = llmLastDownload && llmLastDownload.state;
  return st === "downloading";
}

function llmRefreshCatalog() {
  const list = document.getElementById("llmCatalogList");
  if (!list) return Promise.resolve();
  return Alpha2Api.llmCatalog().then(function (res) {
    if (!res || !res.ok) return res;
    llmCachedCatalog = res.catalog || [];
    llmRenderCatalogBtns();
    return Alpha2Api.llmDownloadStatus().then(function (st) {
      if (st && st.ok) llmRenderDownload(st);
      return res;
    });
  });
}

function llmRenderCatalogBtns() {
  const list = document.getElementById("llmCatalogList");
  if (!list) return;
  list.innerHTML = "";
  let shown = 0;
  (llmCachedCatalog || []).forEach(function (c) {
    if (c.downloaded) {
      const chip = document.createElement("span");
      chip.className = "hint";
      chip.textContent = "✓ " + (c.name || c.id) + " (~" + c.sizeMb + "MB)";
      chip.title = c.id + (c.languages ? " · " + c.languages : "") + (c.file ? " · " + c.file : "");
      list.appendChild(chip);
      shown++;
      return;
    }
    const btn = document.createElement("button");
    btn.className = "secondary vosk-dl-btn";
    btn.textContent = "⬇ " + (c.name || c.id) + " (~" + c.sizeMb + "MB)";
    btn.title = c.id + (c.languages ? " · " + c.languages : "") + (c.file ? " · " + c.file : "");
    btn.onclick = (function (id) {
      return function () { llmCatalogDownload(id); };
    })(c.id);
    list.appendChild(btn);
    shown++;
  });
  if (!shown) {
    const hint = document.createElement("span");
    hint.className = "hint";
    hint.textContent = t("llm_dl_none_hint");
    list.appendChild(hint);
  }
  if (typeof syncResourceDownloadButtons === "function") syncResourceDownloadButtons();
}

function llmCatalogDownload(id) {
  const out = document.getElementById("llmCatStatusOut");
  return Alpha2Api.llmDownload({ model: id }).then(function (res) {
    if (!res || !res.ok) {
      setStatusMessage(out, t("llm_download_fail_prefix")
          + (res && (res.message || res.error) ? (res.message || res.error) : "?"), "err");
      return res;
    }
    llmRenderDownload(res);
    if (res.state === "downloading") {
      llmPollDownload();
    } else if (res.state === "done") {
      // 已經有檔（already exists）：refresh 顯示 ✓，唔使 poll。
      return llmRefreshCatalog().then(function () { return llmRefreshModels(); });
    }
    return res;
  });
}

function llmCancelDownload() {
  return Alpha2Api.llmDownloadCancel().then(function (res) {
    return llmPollDownloadOnce();
  });
}

function llmPollDownload() {
  if (llmDlTimer) return;
  llmDlTimer = setInterval(llmPollDownloadOnce, 1000);
}

function llmPollDownloadOnce() {
  return Alpha2Api.llmDownloadStatus().then(function (res) {
    if (!res || !res.ok) return res;
    llmRenderDownload(res);
    if (res.state === "done") {
      if (llmDlTimer) { clearInterval(llmDlTimer); llmDlTimer = null; }
      // 後端落完自動 load：refresh catalog（剔走已下載鍵）＋models／status（見模型鍵 ready）。
      return llmRefreshCatalog().then(function () {
        return llmRefreshModels();
      });
    }
    if (res.state === "error" || res.state === "cancelled" || res.state === "idle") {
      if (llmDlTimer) { clearInterval(llmDlTimer); llmDlTimer = null; }
    }
    return res;
  });
}

function llmRenderDownload(res) {
  if (!res) return;
  llmLastDownload = res;
  const out = document.getElementById("llmCatStatusOut");
  const active = res.state === "downloading";
  if (out) {
    if (res.state === "downloading") {
      const pct = (res.progress !== undefined && res.progress >= 0) ? " " + res.progress + "%" : "";
      setStatusMessage(out, t("llm_downloading_prefix") + pct
          + (res.model ? " (" + llmModelName(res.model) + ")" : ""), "info");
    } else if (res.state === "done") {
      setStatusMessage(out, t("llm_download_done"), "ok");
    } else if (res.state === "error") {
      setStatusMessage(out, t("llm_download_fail_prefix") + (res.message || "?"), "err");
    } else if (res.state === "cancelled") {
      setStatusMessage(out, t("llm_download_cancelled"), "warn");
    } else {
      setStatusMessage(out, "—", "");
    }
  }
  const cancelBtn = document.getElementById("llmCatCancelBtn");
  if (cancelBtn) cancelBtn.hidden = !active;
  if (typeof syncResourceDownloadButtons === "function") syncResourceDownloadButtons();
}
