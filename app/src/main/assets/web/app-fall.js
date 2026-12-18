// Open Alpha2 — client logic (app-fall.js)
// 跌倒後自動起身：加速度計卡片內的單一開關（fall/set?on=）。看門狗在機械人端獨立運行（FallRecoveryCenter），
// 開關狀態保存於機身 SharedPreferences；此處僅負責同步開關狀態，並在開啟失敗時顯示原因。
// 其餘參數（dwell_ms／max_attempts／axes）以及 fall/recover、fall/reset、fall/status 仍以 API 提供。

function fallEl(id) { return document.getElementById(id); }

let fallAxesPrev = "-y+x+z"; // 上一次後端確認的 axes；fall/set 失敗時用來還原下拉

// 進入頁面時同步：讀取機身實際的開關狀態。
function fallInit() {
  if (!fallEl("fallEnabled")) return Promise.resolve(null);
  return Alpha2Api.fallStatus().then(function (res) {
    fallApplyStatus(res);
    return res;
  }).catch(function () { return null; });
}

// 依據 API 回應或 WebSocket fall_recovery 事件同步開關（以後端實際狀態為準）。
function fallApplyStatus(res) {
  if (!res || !res.ok) return;
  const el = fallEl("fallEnabled");
  if (el && !!el.checked !== !!res.enabled) el.checked = !!res.enabled;
  const hint = fallEl("fallHint");
  if (hint && res.relaxed) {
    setStatusMessage(hint, "🪫 " + (res.relaxedServos || 0) + " 顆舵機（頭／雙手）已發出放鬆" + (res.relaxFailed ? "（失敗 id：" + res.relaxFailed + "）" : ""), "warn");
  } else if (hint && hint.textContent.indexOf("🪫") === 0) {
    setStatusMessage(hint, "", "");
  }
  fallApplyAxes(res.axes);
  if (res.axes) fallAxesPrev = res.axes;
}

// 同步軸映射下拉（以後端實際生效的 axes 為準）。如果是經 API 設了不在選項內的自訂值，
// 就臨時加一個 option，免得下拉顯示錯值。
function fallApplyAxes(axes) {
  const sel = fallEl("fallAxes");
  if (!sel || !axes) return;
  let found = false;
  for (let i = 0; i < sel.options.length; i++) {
    if (sel.options[i].value === axes) { found = true; break; }
  }
  if (!found) sel.add(new Option(axes, axes));
  if (sel.value !== axes) sel.value = axes;
}

// 切換軸映射：fall/set?axes=…，成功後 fall/reset（要再見到站直 2 秒先重新武裝，
// 避免軸改了之後正在站都被誤判為跌倒而立即動）。
function fallAxesChange() {
  const sel = fallEl("fallAxes");
  const hint = fallEl("fallHint");
  if (!sel) return Promise.resolve(null);
  const prev = fallAxesPrev;
  setStatusMessage(hint, "", "");
  return Alpha2Api.fallSet({ axes: sel.value }).then(function (res) {
    if (!res || !res.ok) {
      sel.value = prev;
      setStatusMessage(hint, "❌ " + ((res && (res.error || res.message)) || "?"), "err");
      return res;
    }
    fallAxesPrev = sel.value;
    fallApplyStatus(res);
    return Alpha2Api.fallReset();
  }).catch(function (e) {
    sel.value = prev;
    setStatusMessage(hint, "❌ " + (e && e.message ? e.message : e), "err");
    return null;
  });
}

function fallToggle() {
  const el = fallEl("fallEnabled");
  const hint = fallEl("fallHint");
  const on = !!el.checked;
  setStatusMessage(hint, "", "");
  return Alpha2Api.fallSet({ on: String(on) }).then(function (res) {
    if (!res || !res.ok) {
      // 開啟失敗（例如設備沒有加速度計）：開關還原，並顯示原因。
      el.checked = !on;
      setStatusMessage(hint, "❌ " + ((res && (res.error || res.message)) || "?"), "err");
      return res;
    }
    fallApplyStatus(res);
    // 開啟後會自動開啟加速度計：同步加速度計的開關狀態。
    if (typeof syncAccelToggle === "function") syncAccelToggle();
    return res;
  });
}
