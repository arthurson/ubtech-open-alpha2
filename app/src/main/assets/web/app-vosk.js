// Open Alpha2 — client logic (app-vosk.js)
// Vosk 離線 ASR (語音 tab)。
// Model 放 sdcard (VoskController.scanModels 自動偵測)，一次一個；成句結果沿用
// asr_result event（見 app-log.js —— user 氣泡＋語意配對＋TTS 全自動），這裡僅
// 處理 model 按鍵 (一按即載入＋自動開聽)＋開始停止 + partial 即時顯示。
// 全部檔案共用 window/global scope (沒有用 ES module)，載入順序由 index.html 的
// <script src="..."> 順序決定。

// 上次掃到的 models（voskStatus 拿不到列表，highlight 正在用那顆靠這個）。
var voskCachedModels = [];
// 最近一次 status（語言切換當時重畫狀態行用，不用再問後端）。
var voskLastStatus = null;
// 一按即用那顆正在等 ready（load 要幾秒，ready 即自動開聽）。
var voskPendingModel = null;

// 後端同時給中文名 (lang)＋英文名 (langEn)，跟面板語言選顯示哪個；舊版沒有 langEn 就跌回 lang。
function voskLangName(m) {
  if (!m) return "";
  if (typeof uiLang !== "undefined" && uiLang === "en") {
    return m.langEn || m.lang || m.id || "";
  }
  return m.lang || m.langEn || m.id || "";
}

// 全局語言切換（setUiLanguage）當時重畫：模型鍵＋狀態行，不用再問後端。
function voskApplyUiLanguage() {
  voskRenderModelBtns(voskCachedModels, voskLastStatus && voskLastStatus.model);
  if (voskLastStatus) voskRenderStatus(voskLastStatus);
}

function voskRefreshModels() {
  // API 19 熔斷：部機太舊就成張卡收起（後端 voskOrError 會擋，但不要完位）。
  return Alpha2Api.status().then(function (st) {
    if (st && st.ok && st.apiLevel && st.apiLevel < 21) {
      const card = document.getElementById("voskCard");
      if (card) card.style.display = "none";
      // 無 Vosk 就無跟隨對象，TTS 卡個跟隨行一起收起。
      try {
        if (typeof ttsFollowVoskSyncVisibility === "function") ttsFollowVoskSyncVisibility();
      } catch (e) {}
      return st;
    }
    return Alpha2Api.voskModels();
  }).then(function (res) {
    const card = document.getElementById("voskCard");
    if (card && card.style.display === "none") return res; // API<21 已收起，不要再打擾
    if (!res || !res.ok) return res;
    voskCachedModels = res.models || [];
    voskRenderModelBtns(voskCachedModels, null);
    return voskStatus();
  });
}

// 有什麼 model 出什麼鍵：名跟面板語言（中文／English），一次僅一個有效——
// 有效那顆藍色 (active)，其餘灰色；切正在換那顆閃爍＋成排鎖住防連按。
// 按即 voskUseModel：一按即載入＋ready 即自動開聽。
function voskRenderModelBtns(models, activeId) {
  const box = document.getElementById("voskModelBtns");
  if (!box) return;
  box.innerHTML = "";
  (models || []).forEach(function (m) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.textContent = "🎙️ " + voskLangName(m);
    btn.title = m.id;
    btn.className = "segmented-btn" + (m.id === activeId ? " active" : "")
        + (m.id === voskPendingModel ? " switching" : "");
    btn.onclick = (function (id) {
      return function () { voskUseModel(id); };
    })(m.id);
    box.appendChild(btn);
  });
  if (!models || !models.length) {
    const hint = document.createElement("span");
    hint.className = "hint";
    hint.textContent = t("vosk_no_model_hint");
    box.appendChild(hint);
  }
  voskSyncModelBtns();
}

// 成排模型鍵 enable／active／switching 一次性同步：切正在換先鎖完
//（inline onclick 不擋，disabled 才真正按不到）。
// active（藍）僅正在聽那顆——
// 與狀態燈（voskStateDot）一致：stop 之後就緒都是灰，不是藍。
function voskSyncModelBtns() {
  const box = document.getElementById("voskModelBtns");
  if (!box || !voskCachedModels.length) return;
  const locked = !!voskPendingModel;
  const listening = !!(voskLastStatus && (voskLastStatus.state === "listening"
      || !!voskLastStatus.listening));
  // 開咪中（AudioRecord construction 未返）都當 active：再按即取消，唔好等幾十秒。
  const starting = !!(voskLastStatus && voskLastStatus.starting
      && voskLastStatus.state === "ready");
  const activeId = voskPendingModel
      || (listening || starting ? voskLastStatus.model : null);
  const btns = box.querySelectorAll("button");
  for (let i = 0; i < btns.length && i < voskCachedModels.length; i++) {
    btns[i].disabled = locked;
    const on = voskCachedModels[i].id === activeId && !voskPendingModel;
    btns[i].classList.toggle("active", on);
    btns[i].setAttribute("aria-pressed", on ? "true" : "false");
    btns[i].classList.toggle("switching", voskCachedModels[i].id === voskPendingModel);
  }
}

// 一按即用：正在聽那顆再按即停（變灰）；不同粒就先停舊再載入＋ready 自動開聽。
// 就緒（停了）那顆再按就直接開聽不重載。
function voskUseModel(id) {
  if (!id || voskPendingModel === id) return Promise.resolve();
  const st = voskLastStatus;
  const sameModel = !!(st && st.model === id);
  const starting = !!(st && st.starting && st.state === "ready");
  const active = !!(st && (st.state === "listening" || !!st.listening || starting));
  if (sameModel && active) return voskStop(); // 藍色那顆再按＝停（開咪中都係取消），變回灰
  if (sameModel && st.state === "ready") return voskStart(); // 就緒，直接開聽不重載
  if (sameModel && st.state === "loading") {
    // 後端正在載入這個（例如轉頁 reload 撞正）：跟進，ready 即開聽。
    voskPendingModel = id;
    voskSyncModelBtns();
    return voskWaitReady(id, 0);
  }
  voskPendingModel = id;
  voskSyncModelBtns(); // 立即灰完＋切正在換那顆閃，不用用戶估
  const out = document.getElementById("voskStatusOut");
  const switching = !!(voskLastStatus && voskLastStatus.model && voskLastStatus.model !== id
      && (voskLastStatus.state === "listening" || voskLastStatus.state === "ready"
        || !!voskLastStatus.listening));
  setStatusMessage(out, t(switching ? "vosk_switching_hint" : "vosk_loading_hint"), "info");
  // 先停舊（閒置當時 stop 是無害 no-op），停完才 load，保證同一時間僅一個有效。
  return Alpha2Api.voskStop().then(function () {
    if (voskPendingModel !== id) return null; // 停當時用戶按了停止按鈕，收手
    const partial = document.getElementById("voskPartialOut");
    if (partial) partial.textContent = "";
    return Alpha2Api.voskLoad({ model: id });
  }).then(function (res) {
    if (!res) return voskStatus(); // 上面已收手
    if (!res.ok) {
      voskPendingModel = null;
      setStatusMessage(out, t("vosk_load_fail_prefix") + (res.error ? res.error : "?"), "err");
      voskSyncModelBtns();
      return voskStatus();
    }
    return voskWaitReady(id, 0);
  });
}

// load 要幾秒：半秒 poll 一次 status，ready 即自動開聽；30 秒都不 ready 就收手。
function voskWaitReady(id, tries) {
  if (voskPendingModel !== id) return Promise.resolve();
  if (tries > 60) {
    voskPendingModel = null;
    return voskStatus();
  }
  return Alpha2Api.voskStatus().then(function (res) {
    if (voskPendingModel !== id) return res;
    if (!res || !res.ok) {
      return new Promise(function (resolve) {
        setTimeout(function () { resolve(voskWaitReady(id, tries + 1)); }, 500);
      });
    }
    voskRenderStatus(res);
    if (res.state === "ready") {
      voskPendingModel = null;
      voskSyncModelBtns();
      return voskStart(); // ready 即開聽，一按即用得
    }
    if (res.state === "listening" || res.state === "error") {
      voskPendingModel = null;
      voskSyncModelBtns();
      return res;
    }
    return new Promise(function (resolve) {
      setTimeout(function () { resolve(voskWaitReady(id, tries + 1)); }, 500);
    });
  });
}

function voskStart() {
  const out = document.getElementById("voskStatusOut");
  return Alpha2Api.voskStart().then(function (res) {
    if (!res || !res.ok) {
      setStatusMessage(out, t("vosk_start_fail_prefix") + (res && res.error ? res.error : "?"), "err");
    }
    return voskStatus();
  });
}

function voskStop() {
  // 手動按停＝不要自動開聽，取消一按即用的等待。
  voskPendingModel = null;
  return Alpha2Api.voskStop().then(function () {
    const partial = document.getElementById("voskPartialOut");
    if (partial) partial.textContent = "";
    return voskStatus();
  });
}

function voskStatus() {
  return Alpha2Api.voskStatus().then(function (res) {
    if (!res || !res.ok) return res;
    voskRenderStatus(res);
    return res;
  });
}

// vosk_state event (後端 VoskController 主動推) 同上面 voskStatus() HTTP 輪詢
// 共用這個渲染：狀態行（跟面板語言）＋停止按鈕 enable/disable＋模型鍵單活高亮。
function voskRenderStatus(res) {
  if (!res) return;
  voskLastStatus = res;
  const out = document.getElementById("voskStatusOut");
  if (out) {
    const st = (res.state || "idle").toLowerCase();
    // mic 開緊（state 仍然 ready）顯示「啟動中」，好過扮就緒但撳極都未著。
    const showStarting = !!res.starting && st === "ready";
    const key = "vosk_state_" + (showStarting ? "starting" : st);
    // t() 不懂的 key 會回 raw key：未知 state 照出原文，不洗版。
    let stateName = t(key);
    if (stateName === key) stateName = showStarting ? "starting" : (res.state || "-");
    let modelName = "";
    if (res.model) {
      let found = null;
      for (let i = 0; i < voskCachedModels.length; i++) {
        if (voskCachedModels[i].id === res.model) { found = voskCachedModels[i]; break; }
      }
      modelName = found ? voskLangName(found) : res.model;
    }
    const eff = showStarting ? "starting" : st;
    const kind = eff === "error" ? "err"
      : (eff === "listening" || eff === "ready") ? "ok"
      : "info";
    setStatusMessage(out, stateName
        + (modelName ? " (" + modelName + ")" : "")
        + (res.message ? " — " + res.message : ""), kind);
  }
  const listening = res.state === "listening" || !!res.listening;
  const dot = document.getElementById("voskStateDot");
  if (dot) {
    dot.classList.toggle("vosk-state-dot-on", listening);
    dot.classList.toggle("vosk-state-dot-off", !listening);
  }
  // 模型鍵高亮經 voskSyncModelBtns 統一：僅正在聽那顆藍（再按即停），其餘灰。
  voskSyncModelBtns();
  // TTS 跟隨 Vosk 開的時候，模型轉了要 refresh 跟隨顯示（未開就只是記下不問後端）。
  try {
    if (typeof ttsFollowVoskOnModelChange === "function") ttsFollowVoskOnModelChange(res.model || null);
  } catch (e) {}
}



