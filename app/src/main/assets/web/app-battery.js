// Open Alpha2 — client logic (app-battery.js)
// 這個檔案負責電池固件升級 (胸板 0x45/0x46/0x47 協議，官方 BatteryModuleUpgradeTaskTask 同款)
// 的前端邏輯，對應 index.html 裡面的「電池固件」card。
// 全部檔案共用 window/global scope (沒有使用 ES module)，載入順序由 index.html 的 <script src> 順序決定。

var BATTERY_FW_SIZE = 45056;

function batteryToggle(btn) {
  const on = toggleDisclosure(btn, "batteryCardBody", "batteryCardDisabledHint");
  // 開啟卡片即顯示版本與設備固件文件狀態，一眼即可確認是否可以升級。
  if (on) { batteryCheck(); batteryFileInfo(); }
}

// 今次頁面 session 上載過的固件（{name, size}；Reload 即清零）。
// 「開始升級」閘：無這個即使使用者按升級都不給過——機上舊檔不會自動沿用。
var batteryFreshUpload = null;
// 最近一次 batteryUpgradeStatus 回包（batteryFileInfo 存低，升級前對 size 用）。
var batteryLastStatus = null;

function batteryUpload() {
  const input = document.getElementById("batteryBinFile");
  const status = document.getElementById("batteryUploadStatus");
  // 選了新檔即舊憑證作廢，等這次上載成功先再簽發。
  batteryFreshUpload = null;
  if (!input || !input.files || input.files.length === 0) {
    setStatusMessage(status, t("battery_pick_bin"), "err");
    return;
  }
  const file = input.files[0];
  // 上傳前先檢查：電池固件必須恰好 45056 bytes（與 BatteryUpgrade.FIRMWARE_SIZE 一致）。
  if (!batterySizeOk(file.size, null)) {
    setStatusMessage(status, t("battery_upload_bad_size", { n: file.size }), "err");
    return;
  }
  setStatusMessage(status, t("battery_uploading", { name: file.name, size: file.size }), "info");
  const reader = new FileReader();
  reader.onload = function(e) {
    const bytes = e.target.result;
    // 實驗 tab 面板 token：啟用中 /upload/battery 要驗（Bearer header 主，見 PanelAuth），
    // 與 api() 系列一樣由 localStorage 拿，不用經 Alpha2Api（upload 行 raw fetch）。
    let url = "/upload/battery?name=" + encodeURIComponent(file.name);
    let upHeaders = {};
    try {
      if (typeof panelAuthHeaders === "function") upHeaders = panelAuthHeaders();
    } catch (ign) {}
    fetch(url, {
      method: "POST",
      body: bytes,
      headers: Object.assign({ "Content-Type": "application/octet-stream" }, upHeaders)
    }).then(function(res) { return res.json(); }).then(function(json) {
      if (json.ok) {
        // 上載成功先簽發今次 session 憑證，再檢查設備上的文件。
        batteryFreshUpload = { name: file.name, size: file.size };
        batteryFileInfo();
      } else {
        setStatusMessage(status, t("battery_upload_fail", { msg: json.error || JSON.stringify(json) }), "err");
      }
    }).catch(function(err) {
      setStatusMessage(status, t("battery_upload_err", { msg: err.message }), "err");
    });
  };
  reader.onerror = function() { setStatusMessage(status, t("battery_read_file_fail"), "err"); };
  reader.readAsArrayBuffer(file);
}

function batteryCheck() {
  const ver = document.getElementById("batteryVersionText");
  if (ver) ver.textContent = t("battery_querying");
  Alpha2Api.batteryVersion().then(function(json) {
    if (ver) ver.textContent = json.version || (json.ok ? "" : "not found");
  }).catch(function(err) {
    if (ver) ver.textContent = t("err_prefix", { msg: err.message });
  });
}

function batteryDiag() {
  const out = document.getElementById("batteryDiagText");
  if (!out) return;
  out.textContent = t("battery_querying");
  const cmds = { 1: "0x30", 2: "0x31", 3: "0x32", 4: "0x33", 5: "0x74", 6: "0x61" };
  Alpha2Api.batteryDiag().then(function(json) {
    if (!json.ok || !json.items) { out.textContent = json.error || "not found"; return; }
    out.textContent = json.items.map(function(it) {
      const label = (it.sel === 3 ? t("battery_diag_version") : t("battery_diag_item")) + " " + cmds[it.sel];
      if (it.hex === null) return label + ": " + t("battery_diag_noreply");
      const text = it.hex.trim().split(/\s+/).map(function(h) {
        const c = parseInt(h, 16);
        return c >= 32 && c < 127 ? String.fromCharCode(c) : ".";
      }).join("");
      return label + ": " + (it.hex.trim() ? it.hex + "  |" + text + "|" : t("battery_diag_empty"));
    }).join("\n");
  }).catch(function(err) {
    out.textContent = t("err_prefix", { msg: err.message });
  });
}

// 固件大小閘（與 BatteryUpgrade.isAcceptedFirmwareSize 一致）：只收恰好 45056 bytes。
function batterySizeOk(n, s) {
  const want = (s && Number(s.wantSizeBytes)) || BATTERY_FW_SIZE;
  return Number(n) === want;
}

// 查詢設備上的固件文件（是否存在＋大小是否合法），結果寫入狀態行；返回 true 表示可以升級。
// 機上檔就算合法，無今次 session 上載憑證都當舊檔處理（顯示 stale 不給過）。
function batteryFileInfo() {
  const status = document.getElementById("batteryUploadStatus");
  return Alpha2Api.batteryUpgradeStatus().then(function(s) {
    batteryLastStatus = s;
    if (!s || s.ok === false) return false;
    const want = Number(s.wantSizeBytes) || BATTERY_FW_SIZE;
    if (!s.fileExists) {
      setStatusMessage(status, t("battery_file_missing"), "warn");
      return false;
    }
    if (!batterySizeOk(Number(s.fileSizeBytes), s)) {
      setStatusMessage(status, t("battery_file_bad", { n: s.fileSizeBytes, w: want }), "err");
      return false;
    }
    if (!batteryFreshUpload) {
      setStatusMessage(status, t("battery_file_stale", { n: s.fileSizeBytes, p: s.filePages }), "warn");
      return false;
    }
    setStatusMessage(status, t("battery_file_ok", { n: s.fileSizeBytes, p: s.filePages }), "ok");
    return true;
  }).catch(function() { return false; });
}

function batteryUpgrade() {
  const status = document.getElementById("batteryUploadStatus");
  const wrap = document.getElementById("batteryProgressWrap");
  const bar = document.getElementById("batteryProgressBar");
  const txt = document.getElementById("batteryProgressText");
  // 第一閘：今次 session 未上載過即停（不會自動沿用機上舊檔）。
  if (!batteryFreshUpload) {
    setStatusMessage(status, t("battery_need_fresh_upload"), "err");
    return;
  }
  // 第二閘：檢查設備上的文件，不符合要求則停止；另對 size（另一 tab 覆蓋過機上檔即對不上）；
  // 通過後再二次確認（變磚警告）才開始燒錄。
  batteryFileInfo().then(function(ok) {
    if (!ok) return;
    if (batteryLastStatus && Number(batteryLastStatus.fileSizeBytes) !== Number(batteryFreshUpload.size)) {
      setStatusMessage(status, t("battery_file_mismatch", { n: batteryLastStatus.fileSizeBytes, m: batteryFreshUpload.size }), "err");
      return;
    }
    if (!confirm(t("battery_upgrade_confirm"))) return;
    setStatusMessage(status, t("battery_upgrade_starting"), "info");
    if (wrap) wrap.hidden = false;
    if (bar) bar.style.width = "0%";
    if (txt) txt.textContent = "0%";
    startBatteryUpgradePoll();
  });
}

function startBatteryUpgradePoll() {
  const status = document.getElementById("batteryUploadStatus");
  const bar = document.getElementById("batteryProgressBar");
  const txt = document.getElementById("batteryProgressText");
  Alpha2Api.batteryUpgrade().then(function(json) {
    if (!json.ok) { setStatusMessage(status, "❌ " + (json.error || t("battery_start_fail")), "err"); return; }
    setStatusMessage(status, t("battery_upgrading"), "info");
    const timer = setInterval(function() {
      Alpha2Api.batteryUpgradeStatus().then(function(s) {
        const p = s.progress || 0;
        if (bar) bar.style.width = p + "%";
        if (txt) txt.textContent = p + "% (" + (s.currentPage||0) + "/" + (s.totalPages||0) + ") " + (s.status||"");
        if (!s.inProgress) {
          clearInterval(timer);
          if (s.status && s.status.indexOf("success") !== -1) {
            setStatusMessage(status, t("battery_upgrade_done_ok"), "ok");
            batteryCheck();
          } else if (p === 100) {
            setStatusMessage(status, t("battery_done"), "ok");
            batteryCheck();
          } else {
            setStatusMessage(status, "❌ " + (s.status || t("battery_failed")), "err");
          }
        }
      }).catch(function(){});
    }, 500);
  }).catch(function(err){ setStatusMessage(status, "❌ " + err.message, "err"); });
}
