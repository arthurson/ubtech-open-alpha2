// Open Alpha2 — client logic (app-speech.js)
// 內容: TTS/ASR/自我打斷/service_config preset/語音三路輸入測試。
// 全部檔案共用 window/global scope (沒有用 ES module), 載入順序由 index.html 的
// <script src="..."> 順序決定 - 詳見 index.html 頭那段 comment。

// ---------------- Speech / TTS (Android 內置 only) ----------------
//
// 語音 tab 只剩下 Android 系統 TTS。currentTtsEngine 恆等於 "android", setTtsEngine()
// 只做 Android 引擎/語言列載入 (開啟頁面初始化用, 保留個名不改, 免得 app-log.js
// 個 init call 要一起改名)。
let currentTtsEngine = "android";

// ---------------- Speech / 對話界面 (全抄小智 tab 做法) ----------------
//
// 對照 app-xiaozhi.js 的 xiaozhiAppendChatLine()/xiaozhiSendText() —
// 這裡僅「顯示層」, 將現有的 asr_result (辨識結果) 與 speakTts() (TTS 講的東西) 兩條
// 資料流分別渲染做 user/assistant 對話氣泡, 不改任何底層 API。CSS class 直接沿用
// style.css 已有的 xiaozhi-msg / xiaozhi-msg-user / xiaozhi-msg-assistant /
// xiaozhi-msg-system (見 xiaozhiAppendChatLine 個 comment), 兩個 tab 樣式完全一致。
//
// appendSpeechChatLine() 與 xiaozhiAppendChatLine() 幾乎一模一樣 (時間戳、
// MAX_LOG_LINES 上限、scrollTop 自動捲到底), 沒有抽做共用 function 的原因: 兩個
// tab 各自獨立操作自己那個 chat log DOM 元素 (speechChatLog vs xiaozhiChatLog),
// 抽出來反而要多傳一個 elementId 參數, 增加的間接層對可讀性沒有什麼好處。
function appendSpeechChatLine(roleClass, text) {
  const log = document.getElementById("speechChatLog");
  if (!log) return;
  const line = document.createElement("div");
  line.className = "log-line xiaozhi-msg " + roleClass;
  const bodyHtml = escapeHtml(text);
  const metaHtml = (roleClass === "xiaozhi-msg-assistant" || roleClass === "xiaozhi-msg-user")
      ? "<div class=\"xiaozhi-msg-meta\">" + nowTimeStr() + "</div>"
      : "";
  line.innerHTML = roleClass === "xiaozhi-msg-system"
      ? "<span class=\"log-time\">[" + nowTimeStr() + "]</span> " + bodyHtml
      : bodyHtml + metaHtml;
  log.appendChild(line);
  while (log.childElementCount > MAX_LOG_LINES) {
    log.removeChild(log.firstChild);
  }
  log.scrollTop = log.scrollHeight;
  return line;
}

// 本地 LLM 回覆可能要幾秒（CPU 推理）：如果模型 ready＋開關開，對話流加一行
// 「思考中」，response 返嚟即拿走再出 assistant 氣泡。
function speechThinkingStart() {
  try {
    if (typeof llmIsReadyForChat !== "function" || !llmIsReadyForChat()) return null;
    return appendSpeechChatLine("xiaozhi-msg-system", t("speech_chat_thinking")) || null;
  } catch (e) {
    return null;
  }
}

function speechThinkingDone(line) {
  if (line && line.parentNode) line.parentNode.removeChild(line);
}

function clearSpeechChatLog() {
  const log = document.getElementById("speechChatLog");
  if (log) log.innerHTML = "";
}

/** 文字輸入框「送出」— 打字入的文字當做已經辨識完的結果, 直接送去問法配對引擎
 *  (中英文各 1000 條, SemanticMatcherZh/SemanticMatcherEn, 按輸入有沒有漢字自動
 *  判斷用哪份), 命中就即時做 TTS + (可能有的) 動作 - 不用真正動把口, 都可以測到
 *  「聽到 -> 說話/做動作」整個 pipeline。
 *
 *  這條路徑不經任何機身 AIDL 辨識, 純粹本地文字配對,
 *  所以不會觸發 asr_result WebSocket event - user 氣泡要在這裡發送那刻自己樂觀
 *  顯示 (與 speakTts() 顯示 assistant 氣泡那種做法一致, 不算「送出即顯示 + server
 *  echo 又顯示多一次」, 因為這條路徑根本沒有 server echo 會回來)。assistant 氣泡
 *  (配對到的回覆句) 就用 response 的 answer 顯示, 配埋 type/operation 一起, 等你
 *  看到配對了哪條問法、有沒有觸發動作。找不到就顯示一句 system 提示, 不扮有回應。 */
function sendSpeechChatText() {
  const input = document.getElementById("speechChatTextInput");
  const text = input ? (input.value || "").trim() : "";
  if (!text) return;
  const btn = document.getElementById("speechChatSendBtn");
  if (btn) btn.disabled = true;
  appendSpeechChatLine("xiaozhi-msg-user", text);
  const thinking = speechThinkingStart();
  return Alpha2Api.speechSemanticSimulate( { text: text }).then(function (res) {
    speechThinkingDone(thinking);
    if (input) input.value = "";
    if (!res || !res.ok) {
      appendSpeechChatLine("xiaozhi-msg-system",
          t("speech_chat_simulate_error_prefix") + (res && res.error ? res.error : t("asr_reset_failed_unknown")));
      return;
    }
    if (res.streaming) return; // LLM：內容經 llm_reply event 到
    if (res.busy) {
      appendSpeechChatLine("xiaozhi-msg-system", t("speech_chat_llm_busy"));
      return;
    }
    if (!res.matched) {
      appendSpeechChatLine("xiaozhi-msg-system", t("speech_chat_simulate_no_match"));
      return;
    }
    if (res.answer) {
      appendSpeechChatLine("xiaozhi-msg-assistant", res.answer);
    }
    const statsText = (res.llmStats && typeof llmStatsText === "function")
        ? llmStatsText(res.llmStats, true) : "";
    const detail = "[" + res.type + (res.operation ? " " + res.operation : "")
        + (res.llm ? " LLM" : "") + "]"
        + (res.actionId ? " " + t("speech_chat_simulate_action_prefix") + res.actionId : "")
        + (statsText ? " · " + statsText : "");
    appendSpeechChatLine("xiaozhi-msg-system", detail);
  }).catch(function (e) {
    speechThinkingDone(thinking);
    appendSpeechChatLine("xiaozhi-msg-system",
        t("speech_chat_simulate_error_prefix") + (e && e.message ? e.message : t("asr_reset_failed_unknown")));
  }).finally(function () {
    if (btn) btn.disabled = false;
  });
}

function setTtsEngine(engine) {
  // 恆行 Android：參數照收，傳其他值都當 android；直接載入引擎/語言清單。
  currentTtsEngine = "android";
  loadAndroidTtsEngines();
  loadAndroidTtsLanguages();
  loadTtsFollowVosk();
  loadTtsProsody();
  loadSpeechRandomMove();
}

/** 選 Android TTS 引擎 (speech/tts engine=android 分支實際說話用那個系統
 *  TTS) - 由 speech/set_tts_engine 切換, 這個 switch
 *  本身是 async (後端拆舊起新一個 TextToSpeech instance), 所以完成之後短暫
 *  delay 先重新讀回 speech/cur_tts_engine 確認, 對照後端 MainActivity 個
 *  initAndroidTts() javadoc 講的「不立即 ready」。切換了引擎, 舊引擎個語言
 *  清單已經不合用, 要重新載入。 */
function setAndroidTtsEngine() {
  const select = document.getElementById("ttsAndroidEngineSelect");
  const enginePkg = select ? select.value : "";
  if (!enginePkg) return;
  // 轉引擎：舊語言未必適用，前後端一起重置 (後端 pref 都清)。聲綁死引擎＋語言，一起清＋收起聲行。
  currentAndroidTtsLang = "";
  currentAndroidTtsVoice = "";
  hideAndroidTtsVoiceRow();
  Alpha2Api.speechSetTtsLang( { lang: "" });
  Alpha2Api.speechSetTtsEngine( { engine: enginePkg }).then(function () {
    setTimeout(function () {
      loadCurAndroidTtsEngine();
      loadAndroidTtsLanguages();
      loadTtsFollowVosk();
    }, 800);
  });
}

/** 載入機身裝了的全部 Android TTS 引擎, 填入 <select>, 再讀回現在實際正在選
 *  哪個, 選回它做已選項。 */
function loadAndroidTtsEngines() {
  Alpha2Api.speechTtsEngines().then(function (res) {
    const select = document.getElementById("ttsAndroidEngineSelect");
    if (!select || !res || !res.ok || !res.engines) return;
    select.innerHTML = "";
    res.engines.forEach(function (pkg) {
      const opt = document.createElement("option");
      opt.value = pkg;
      opt.textContent = pkg;
      select.appendChild(opt);
    });
    loadCurAndroidTtsEngine();
  });
}

function loadCurAndroidTtsEngine() {
  Alpha2Api.speechCurTtsEngine().then(function (res) {
    const select = document.getElementById("ttsAndroidEngineSelect");
    if (!select || !res || !res.ok || !res.engine) return;
    select.value = res.engine;
  });
}

// 現在正在選的 Android TTS 語言 BCP-47 tag - 空字串代表沿用 engine 現在已經
// 生效那個語言, 不強行切換 (見後端 speech/tts 個 android 分支 comment)。
// speakTts() 會附帶這個值；對話管線 (後端 speakAndroidTts) 讀同一個後端 pref，
// 所以這裡一選，對話 TTS 即時跟 (見 setAndroidTtsLang)。
let currentAndroidTtsLang = "";
// 現在正在選的具體聲音 (Voice.getName()，空=該語言預設聲)。綁死引擎＋語言，
// 轉引擎／轉語言當時一起清（後端 pref 亦清，見 setAndroidTtsEngine／
// setAndroidTtsLang）。speakTts() 會附帶；對話管線自動跟後端 pref。
let currentAndroidTtsVoice = "";

/** 載入現在正在選那個 Android TTS 引擎識的全部語言 (server 端經
 *  TextToSpeech.getVoices() 拿, 見 MainActivity#listAndroidTtsLanguages()
 *  javadoc), displayName 已經是 server 選好 ui_lang 那種語言的顯示名, 前端
 *  不用自己維護 tag->name 對照表。 */
function loadAndroidTtsLanguages() {
  Alpha2Api.speechTtsLanguages( { ui_lang: uiLang }).then(function (res) {
    const select = document.getElementById("ttsAndroidLangSelect");
    if (!select || !res || !res.ok || !res.languages) return;
    select.innerHTML = "";
    // 「沿用引擎目前語言」這個選項排第一, value 留空 - 對應後端 lang 參數
    // 留空/null 那個分支 (不強行 setLanguage())。
    const keepOpt = document.createElement("option");
    keepOpt.value = "";
    keepOpt.textContent = t("tts_android_lang_keep_option");
    select.appendChild(keepOpt);
    res.languages.forEach(function (lang) {
      const opt = document.createElement("option");
      opt.value = lang.tag;
      opt.textContent = lang.name;
      select.appendChild(opt);
    });
    select.value = currentAndroidTtsLang;
    // 後端 pref 可能有上次記下的選擇 (重啟後前端 var 會丟失)，同步。
    Alpha2Api.speechCurTtsLang().then(function (cur) {
      if (cur && cur.ok && cur.lang !== undefined && cur.lang !== currentAndroidTtsLang) {
        currentAndroidTtsLang = cur.lang || "";
        select.value = currentAndroidTtsLang;
      }
      // 語言 sync 完才載入聲音（聲單掛在具體語言下面）。
      loadAndroidTtsVoices();
    });
  });
}

function setAndroidTtsLang() {
  const select = document.getElementById("ttsAndroidLangSelect");
  currentAndroidTtsLang = select ? select.value : "";
  // 轉語言＝舊聲作廢（不同語言不同聲），前後端一起清，聲行重載。
  currentAndroidTtsVoice = "";
  // 同步寫回後端 pref —— 對話管線 TTS 即時跟這個選擇 (見 MainActivity.speakAndroidTts)。
  Alpha2Api.speechSetTtsLang( { lang: currentAndroidTtsLang }).then(function () {
    loadAndroidTtsVoices();
  });
}

/** 聲行收起＋清空（未選具體語言／轉引擎當時用）。 */
function hideAndroidTtsVoiceRow() {
  const row = document.getElementById("ttsAndroidVoiceRow");
  if (row) row.hidden = true;
  const select = document.getElementById("ttsAndroidVoiceSelect");
  if (select) select.innerHTML = "";
}

/** 載入正在選那隻語言的全部聲音，填入下拉。未選具體語言（沿用引擎目前語言）
 *  就整行收起——不知什麼語言就不知有什麼聲好選。名跟 uiLang 加本地／網絡後綴。 */
function loadAndroidTtsVoices() {
  const row = document.getElementById("ttsAndroidVoiceRow");
  const select = document.getElementById("ttsAndroidVoiceSelect");
  if (!row || !select) return;
  // 自動跟隨開：聲音行收起，不載入（免與 ttsFollowSyncRows 鬥顯示）。
  if (currentTtsFollowVosk) {
    row.hidden = true;
    return;
  }
  if (!currentAndroidTtsLang) {
    hideAndroidTtsVoiceRow();
    return;
  }
  row.hidden = false;
  select.innerHTML = "";
  const loading = document.createElement("option");
  loading.value = "";
  loading.textContent = t("tts_android_voice_loading");
  select.appendChild(loading);
  Alpha2Api.speechTtsVoices( { lang: currentAndroidTtsLang }).then(function (res) {
    // 舊 WebView 無 Node.isConnected，re-get 確認個 select 還在這裡先填
    //（轉頁／重建當時回來太遲就不要動）。
    const live = document.getElementById("ttsAndroidVoiceSelect");
    if (!live || live !== select) return;
    select.innerHTML = "";
    const keepOpt = document.createElement("option");
    keepOpt.value = "";
    keepOpt.textContent = t("tts_android_voice_keep_option");
    select.appendChild(keepOpt);
    if (res && res.ok && res.voices) {
      // 與 Google TTS 系統設定一樣：「語音 I、II、III…」順序編號，只列同一個
      // locale 的機內聲（網絡聲要上網，Google 那版都不列；尾綴 "-language"
      // 那顆是偽預設聲，Google 那版都無，不計）。不夠料先跌回與 language。
      const list = googleStyleVoices(res.voices, currentAndroidTtsLang);
      list.forEach(function (v, idx) {
        const opt = document.createElement("option");
        opt.value = v.name;
        opt.textContent = t("tts_android_voice_name") + " " + toRoman(idx + 1);
        opt.title = v.name;
        select.appendChild(opt);
      });
    }
    select.value = currentAndroidTtsVoice;
    // 後端 pref 可能有上次記下的選擇 (轉語言會清，同步先準)。
    Alpha2Api.speechCurTtsVoice().then(function (cur) {
      const live = document.getElementById("ttsAndroidVoiceSelect");
      if (!live || live !== select) return;
      if (cur && cur.ok && cur.voice !== undefined && cur.voice !== currentAndroidTtsVoice) {
        currentAndroidTtsVoice = cur.voice || "";
        select.value = currentAndroidTtsVoice;
      }
    });
  });
}

/** Google TTS 系統設定同款過濾＋排序：與 locale 的機內聲（network＝false），
 *  剔除尾綴 "-language" 偽預設聲，照後端給的名順序出（ jar→yuc→…，與 Google
 *  那版 I、II、III… 對得上）。與 locale 一個都無，先跌回與 language 的機內聲。 */
function googleStyleVoices(voices, langTag) {
  const norm = function (x) { return String(x || "").toLowerCase(); };
  const isRealLocal = function (v) {
    return v && !v.network && !/-language$/i.test(v.name || "");
  };
  const sameLocale = function (v) { return norm(v.locale) === norm(langTag); };
  const sameLang = function (v) {
    return norm(v.locale).split("-")[0] === norm(langTag).split("-")[0];
  };
  const exact = (voices || []).filter(function (v) { return isRealLocal(v) && sameLocale(v); });
  if (exact.length) return exact;
  return (voices || []).filter(function (v) { return isRealLocal(v) && sameLang(v); });
}

/** 1→I，2→II，3→III…（Google 那版用羅馬數字編聲音）。 */
function toRoman(n) {
  n = parseInt(n, 10);
  if (!(n > 0)) return String(n);
  const table = [[10, "X"], [9, "IX"], [5, "V"], [4, "IV"], [1, "I"]];
  let out = "";
  // Google 那版一隻語言不會超過十把聲，X 夠用；超了就 X-translate 這麼疊上去。
  while (n > 0) {
    for (let i = 0; i < table.length; i++) {
      while (n >= table[i][0]) {
        out += table[i][1];
        n -= table[i][0];
      }
    }
  }
  return out;
}

function setAndroidTtsVoice() {
  const select = document.getElementById("ttsAndroidVoiceSelect");
  currentAndroidTtsVoice = select ? select.value : "";
  // 同步寫回後端 pref —— 對話管線 TTS 即時跟這把聲 (見 TtsCenter.speakAndroidTts)。
  Alpha2Api.speechSetTtsVoice( { voice: currentAndroidTtsVoice });
}

// ---------------- TTS 手動按鈕（手動／自動選擇） ----------------
//
// 按鈕在引擎／語言／聲音三行上面：開＝手動選擇（三行出現，現況不變，預設）；
// 關＝自動跟當前 Vosk 模型走（後端在引擎現有聲裡面選最對那個，
// 見 TtsCenter.resolveFollowLocale；三行直情收起）。
// 後端 pref 存的是 enabled（自動跟隨；持久化，預設 false 即按鈕開＝手動），
// 前端按鈕是反相：checked＝手動。
let currentTtsFollowVosk = false;
// 上次見到的 vosk model（ttsFollowVoskOnModelChange 比對用，變先問後端，不洗版）。
let ttsFollowLastVoskModel = null;
// 最近一次跟隨現狀（語言切換當時重畫狀態行用，不必再問後端）。
let ttsFollowLastStatus = null;

/** 離線對話隨機動作開關 (speech/semantic_random_move/get|set)，預設開。 */
function loadSpeechRandomMove() {
  return Alpha2Api.speechSemanticRandomMoveGet().then(function (res) {
    const box = document.getElementById("speechRandomMoveToggle");
    if (box && res && res.ok) box.checked = !!res.enabled;
  });
}

function setSpeechRandomMove(enabled) {
  return Alpha2Api.speechSemanticRandomMoveSet({ enabled: enabled ? "true" : "false" }).then(function (res) {
    const box = document.getElementById("speechRandomMoveToggle");
    // 失敗就讀回後端真實狀態，不要令個按鈕與後端不一致。
    if (box && res && res.ok) box.checked = !!res.enabled;
    else loadSpeechRandomMove();
  });
}

function loadTtsFollowVosk() {
  ttsFollowVoskSyncVisibility();
  return Alpha2Api.speechCurTtsFollowVosk().then(function (res) {
    if (!res || !res.ok) return res;
    currentTtsFollowVosk = !!res.enabled;
    // 按鈕反相：checked＝手動（enabled＝自動跟隨）。
    const toggle = document.getElementById("ttsFollowVoskToggle");
    if (toggle) toggle.checked = !currentTtsFollowVosk;
    ttsFollowRenderStatus(res);
    return res;
  });
}

function setTtsFollowVosk() {
  const toggle = document.getElementById("ttsFollowVoskToggle");
  // 按鈕反相：checked＝手動，後端 enabled＝自動跟隨。
  const manual = !!(toggle && toggle.checked);
  return Alpha2Api.speechSetTtsFollowVosk({ enabled: !manual }).then(function (res) {
    return loadTtsFollowVosk();
  });
}

function ttsFollowRenderStatus(res) {
  if (!res) return;
  ttsFollowLastStatus = res;
  const on = !!res.enabled;
  // 自動跟隨開：引擎／語言／聲音三行直情收起（不是只鎖住）；轉回手動先出現。
  ttsFollowSyncRows(on);
  const out = document.getElementById("ttsFollowVoskStatus");
  if (out) {
    if (on && res.effectiveLang) {
      setStatusMessage(out, t("tts_follow_vosk_following") + res.effectiveLang, "ok");
    } else if (on) {
      setStatusMessage(out, t("tts_follow_vosk_no_match"), "warn");
    } else {
      setStatusMessage(out, "", "");
    }
  }
}

// 全局語言切換（setUiLanguage）當時重畫跟隨狀態行，不必再問後端。
function ttsFollowApplyUiLanguage() {
  if (ttsFollowLastStatus) ttsFollowRenderStatus(ttsFollowLastStatus);
}

// Vosk 模型轉了才 refresh（app-vosk.js voskRenderStatus 經這裡入；
// 未開跟隨就只是記下，不問後端）。開機自動載入／下載自動載入一樣經
// vosk_state event 入來，不會漏。
function ttsFollowVoskOnModelChange(model) {
  const m = model || null;
  if (m === ttsFollowLastVoskModel) return;
  ttsFollowLastVoskModel = m;
  if (!currentTtsFollowVosk) return;
  loadTtsFollowVosk();
}

// 舊機（API 19，無 Vosk）跟隨無意義，成行收起。voskCard 隱藏即代表無 Vosk。
function ttsFollowVoskSyncVisibility() {
  const card = document.getElementById("voskCard");
  const row = document.getElementById("ttsFollowVoskRow");
  if (!row) return;
  row.style.display = (card && card.style.display === "none") ? "none" : "";
}

// 自動／手動切換三行顯示：自動就引擎／語言／聲音整行收起；手動就引擎＋語言
// 出現，聲音行跟回本來邏輯（有具體語言先顯示，見 loadAndroidTtsVoices）。
function ttsFollowSyncRows(on) {
  const engineRow = document.getElementById("ttsAndroidEngineRow");
  const langRow = document.getElementById("ttsAndroidLangRow");
  const voiceRow = document.getElementById("ttsAndroidVoiceRow");
  if (on) {
    if (engineRow) engineRow.style.display = "none";
    if (langRow) langRow.style.display = "none";
    if (voiceRow) voiceRow.hidden = true;
  } else {
    if (engineRow) engineRow.style.display = "";
    if (langRow) langRow.style.display = "";
    if (voiceRow) voiceRow.hidden = !currentAndroidTtsLang;
  }
}

function speakTts() {
  const text = document.getElementById("ttsText").value.trim();
  if (!text) { showError(t("speech_ctx"), t("speech_test_enter_text_alert")); return; }
  // 恆行 Android TTS。手動先帶 lang/voice；自動跟隨開就不帶（後端跟當前 Vosk 解）。
  const params = { text: text, engine: "android" };
  if (!currentTtsFollowVosk) {
    // 空字串=沿用引擎目前語言 (見後端 speech/tts 個 android 分支 comment)。
    if (currentAndroidTtsLang) {
      params.lang = currentAndroidTtsLang;
    }
    // 有選具體聲先帶 (空=該語言預設聲；後端找不到會跌回 lang 路)。
    if (currentAndroidTtsVoice) {
      params.voice = currentAndroidTtsVoice;
    }
  }
  // 對話界面: 機械人「說話」立即顯示做 assistant 氣泡 — 這裡與小智不同的是
  // TTS request 本身沒有對應的非同步 event 會將講了的文字送回來 (不似 asr_result
  // 那樣), 所以直接在這裡用發送那刻的文字 append, 不用等 server 回應。
  appendSpeechChatLine("xiaozhi-msg-assistant", text);
  // 播新東西之前先停下舊那句, 不是就兩句 TTS 可能撞在一起播 (講到一半那句還未
  // 完, 個新 request 已經開始講, 聽起來會疊聲/含糊)。stopTts() 失敗都照樣繼續
  // 播放新的 (例如號碼一次沒有東西正正在播, stop 本身可能會 error/no-op, 不應該
  // 因為這樣就不給使用者繼續說話)。
  return stopTts().catch(function () {}).then(function () {
    return Alpha2Api.speechTts( params);
  });
}

function stopTts() {
  return Alpha2Api.speechStop();
}

// ---------------- TTS 音高／語速預設值（speech/tts_prosody/get|set）----------------
// 1.0＝正常，範圍 0.5–2.0。拖動只更新讀數，放手（change）先寫入後端；
// 後端存 SharedPreferences，speech/tts 與對話 TTS 無帶值時都用這個預設。

function ttsProsodyFmt(v) {
  const n = Number(v);
  return isFinite(n) ? n.toFixed(2) : "-";
}

function ttsProsodyRender(res) {
  const pitch = document.getElementById("ttsPitchSlider");
  const rate = document.getElementById("ttsRateSlider");
  if (!pitch || !rate || !res) return;
  if (res.pitch != null) pitch.value = String(res.pitch);
  if (res.rate != null) rate.value = String(res.rate);
  onTtsProsodyInput();
}

function onTtsProsodyInput() {
  const pitch = document.getElementById("ttsPitchSlider");
  const rate = document.getElementById("ttsRateSlider");
  const pv = document.getElementById("ttsPitchVal");
  const rv = document.getElementById("ttsRateVal");
  if (pitch && pv) pv.textContent = ttsProsodyFmt(pitch.value);
  if (rate && rv) rv.textContent = ttsProsodyFmt(rate.value);
}

function loadTtsProsody() {
  return Alpha2Api.speechTtsProsodyGet().then(function (res) {
    if (res && res.ok) ttsProsodyRender(res);
    return res;
  }).catch(function () {});
}

function setTtsProsody() {
  const pitch = document.getElementById("ttsPitchSlider");
  const rate = document.getElementById("ttsRateSlider");
  if (!pitch || !rate) return Promise.resolve();
  return Alpha2Api.speechTtsProsodySet({ pitch: pitch.value, rate: rate.value }).then(function (res) {
    // 以後端回傳為準（會夾回有效範圍），失敗就讀回舊值還原。
    if (res && res.ok) ttsProsodyRender(res); else loadTtsProsody();
    return res;
  }).catch(function (e) {
    loadTtsProsody();
    showError(t("speech_error_label"), String(e && e.message || e));
  });
}

function resetTtsProsody() {
  const pitch = document.getElementById("ttsPitchSlider");
  const rate = document.getElementById("ttsRateSlider");
  if (pitch) pitch.value = "1";
  if (rate) rate.value = "1";
  onTtsProsodyInput();
  return setTtsProsody();
}

