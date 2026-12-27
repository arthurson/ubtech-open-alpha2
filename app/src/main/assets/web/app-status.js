// Open Alpha2 — client logic (app-status.js)
// 內容: Tab 切換、裝置資訊
// (電量/WiFi/藍牙/UUID直顯/胸板固件)。
// 全部檔案共用 window/global scope (沒有用 ES module), 載入順序由 index.html 的
// <script src="..."> 順序決定 - 詳見 index.html 頭那段 comment。

// ---------------- 分頁 ----------------

function switchTab(tabId) {
  document.querySelectorAll(".tab-page").forEach(function (el) { el.classList.remove("active"); });
  document.querySelectorAll(".tab-btn").forEach(function (el) { el.classList.remove("active"); });
  document.getElementById(tabId).classList.add("active");
  document.querySelector(".tab-btn[data-tab=\"" + tabId + "\"]").classList.add("active");
  if (typeof gamepadSyncMappingDom === "function") gamepadSyncMappingDom();
}

// ---------------- Device info: battery / Bluetooth ----------------
// UUID 見 app-accel.js requestUuid()，胸板固件見下面 refreshChestFw()；三者（連電池固件）由「更新」掣觸發，唔再入頁自動讀。
// （WiFi 顯示已移除；wifi/status API 照在這裡。）

/** 胸板 0x8D 過熱警示：0=正常、>0=過熱、null=未知。 */
function renderOverheat(level) {
  const el = document.getElementById("overheatOut");
  if (!el) return;
  if (level == null) {
    el.textContent = "-";
    el.classList.remove("device-warn");
    el.removeAttribute("title");
    return;
  }
  if (level > 0) {
    el.textContent = "⚠️ " + t("overheat_warning");
    el.classList.add("device-warn");
    el.title = "level " + level;
  } else {
    el.textContent = t("overheat_normal");
    el.classList.remove("device-warn");
    el.removeAttribute("title");
  }
}

function refreshDeviceInfo() {
  return Alpha2Api.batteryStatus().then(function (battery) {
    // 胸板 0x80 未到之前 level=-1（Android BatteryManager 在 Alpha2 是
    // present=false placeholder，見後端 DeviceStatus）——顯示 "—" 不要顯示 -1。
    // 只顯示百分比（9X%）；電量狀態（full/charging/discharging）不顯示。
    const pct = (battery.level != null && battery.level >= 0)
      ? (battery.scale != null && battery.scale > 0 ? Math.round(battery.level * 100 / battery.scale) : battery.level)
      : null;
    document.getElementById("batteryOut").textContent = battery.ok
      ? ((pct != null ? pct + "%" : "—") + (battery.charging ? " " + t("battery_charging") : ""))
      : t("status_read_failed");
    renderOverheat(battery.ok ? (battery.tempBeyond != null ? battery.tempBeyond : 0) : null);

    return Alpha2Api.btStatus();
  }).then(function (bt) {
    document.getElementById("btOut").textContent = bt.ok
      ? (bt.available ? ((bt.name || t("bt_unnamed")) + " — " + (bt.enabled ? t("bt_on") : t("bt_off"))) : t("bt_unsupported"))
      : t("status_read_failed");

    // 只自動讀 MIC 固件（純讀 property，並驅動 2-mic／5-mic UI 切換）；
    // 電池固件／胸板固件／UUID 要按「更新」掣（refreshDeviceExtra）先讀。
    return refreshMicFw();
  });
}

// 裝置資訊「更新」掣：讀 UUID＋胸板固件＋電池固件，再同步胸板時鐘（全部經胸板串口，逐個順序問，
// 唔好同時打；電池固件可能要重試約 5 秒）。每格各自處理錯誤，一格失敗唔影響其他格。
function refreshDeviceExtra() {
  const btn = document.getElementById("deviceUpdateBtn");
  if (btn) btn.disabled = true;
  function done() { if (btn) btn.disabled = false; }
  return Promise.resolve()
    .then(function () { return requestUuid(); })
    .catch(function (err) {
      const el = document.getElementById("uuidOut");
      if (el) el.textContent = t("err_prefix", { msg: err.message });
    })
    .then(function () { return refreshChestFw(); })
    .then(function () { return refreshBatteryFw(); })
    .then(function () { return syncChestRtc(); })
    .then(done, done);
}

// 時鐘警告：機械人冇 RTC 電池，重開後可能返 2002，TLS 憑證驗證會失敗。
// 同瀏覽器時間差超過一日就提示；警告中每分鐘再查，校正後自動收起。
let clockRecheckTimer = null;
function renderClockWarning(robotMs) {
  const el = document.getElementById("clockWarning");
  if (!el || typeof robotMs !== "number") return;
  const wrong = Math.abs(Date.now() - robotMs) > 24 * 60 * 60 * 1000;
  el.hidden = !wrong;
  if (wrong) el.textContent = t("clock_wrong", { robot: new Date(robotMs).toLocaleString() });
  clearTimeout(clockRecheckTimer);
  if (wrong) clockRecheckTimer = setTimeout(refreshAppVersion, 60000);
}

// 胸板 RTC：裝置資訊「更新」時用瀏覽器時間寫入（0x1C），再讀返（0x1D）顯示。
// 只改胸板，唔改 Android 時鐘。
function syncChestRtc() {
  const el = document.getElementById("chestRtcOut");
  const d = new Date();
  return Alpha2Api.chestRtcSet({
    year: d.getFullYear(), month: d.getMonth() + 1, day: d.getDate(), weekday: d.getDay(),
    hour: d.getHours(), minute: d.getMinutes(), second: d.getSeconds()
  }).then(function (r) {
    if (!r || !r.ok) throw new Error((r && r.error) || t("status_read_failed"));
    const p = function (n) { return String(n).padStart(2, "0"); };
    el.textContent = r.year + "-" + p(r.month) + "-" + p(r.day) + " " + p(r.hour) + ":" + p(r.minute) + ":" + p(r.second);
  }).catch(function (err) {
    el.textContent = t("err_prefix", { msg: err.message });
  });
}

// 左上角版本字：讀 /api/status 的 appVersion（後端 PackageManager versionName，
// 即 app/build.gradle 的 versionName），之後改 build.gradle 就自動跟，不必碰 HTML。
// 讀不到（例如直接開 HTML 檔、沒有連機）就維持 "-"，不寫死任何版本。
function refreshAppVersion() {
  const el = document.getElementById("sideBrandVersion");
  if (!el) return Promise.resolve();
  return Alpha2Api.status().then(function (r) {
    if (r && r.ok) renderClockWarning(r.timeMs);
    if (r && r.ok && r.powerSave != null && !powerSaveTouched) powerSaveUi(r.powerSave);
    if (r && r.ok && r.appVersion && r.appVersion !== "?") {
      el.textContent = r.appVersion;
      document.title = "Open Alpha2 " + r.appVersion;
    }
  }).catch(function () {});
}

// ---------------- Hardware variant (alpha2_10005 / alpha2_10002) ----------------
// 10002 = 2-mic（Android 4.4.2）：沒有 PIR、沒有胸板固件升級卡。這個 flag 亦給
// app-servo.js 的 PIR polling 用；未讀到版本前當 5-mic，讀到 10002 先收埋。
window.alpha2Is2Mic = false;

function applyHardwareUi(is2Mic) {
  window.alpha2Is2Mic = !!is2Mic;
  const pir = document.getElementById("pirCard");
  if (pir) pir.style.display = is2Mic ? "none" : "";
  const chest = document.getElementById("chestCard");
  if (chest) chest.style.display = is2Mic ? "none" : "";
  // 電池固件升級同經胸板 MCU（0x45–0x47），舊 2-mic 胸板 firmware 未證實支援，一併收起。
  const battery = document.getElementById("batteryCard");
  if (battery) battery.style.display = is2Mic ? "none" : "";
  if (is2Mic) {
    const body = document.getElementById("chestCardBody");
    if (body) body.hidden = true;
    const batteryBody = document.getElementById("batteryCardBody");
    if (batteryBody) batteryBody.hidden = true;
    // Gamepad mapping 的 sensor 下拉：移除 PIR 選項（可能已經 build 了）。
    if (typeof GAMEPAD_SENSOR_FNS !== "undefined") {
      const pi = GAMEPAD_SENSOR_FNS.indexOf("pir_toggle");
      if (pi >= 0) GAMEPAD_SENSOR_FNS.splice(pi, 1);
    }
    document.querySelectorAll("select[id^='gpSensorSel_']").forEach(function (sel) {
      for (let i = sel.options.length - 1; i >= 0; i--) {
        if (sel.options[i].value === "pir_toggle") sel.remove(i);
      }
    });
  }
}

// ---------------- MIC 固件直顯 ----------------
// 原廠「系統信息」的 MIC固件欄位 = ro.hardware.version（alpha2_10005 = Lynx
// 5mic、alpha2_10002 = 舊款）。純讀 property，即回；寫自己格 (micFwOut)。
function refreshMicFw() {
  const out = document.getElementById("micFwOut");
  if (out) out.textContent = t("uuid_querying_hint");
  return Alpha2Api.micVersion().then(function (json) {
    if (out) out.textContent = (json && json.version) || "not found";
    applyHardwareUi(!!(json && json.is2Mic));
  }).catch(function (err) {
    if (out) out.textContent = t("err_prefix", { msg: err.message });
  });
}

// ---------------- 電池固件直顯 ----------------
// 原廠「系統信息」的電池固件欄位：胸 cmd 57 [3] POWER_INFO（智能電池
// UART 協議，V352 新命令），與官方 VersionCollector 同款問法。
// 智能電池閒置會睡：後端一問內部 poke 重試；前端 ok:false 就隔 2.5s
// 再試，最多補問 2 次（睡醒後多數一問即回）；三次都不得先 not found。
function refreshBatteryFw() {
  const out = document.getElementById("batteryFwOut");
  if (out) out.textContent = t("uuid_querying_hint");
  function attempt(retriesLeft) {
    return Alpha2Api.batteryVersion().then(function (json) {
      if (json && json.ok) {
        if (out) out.textContent = json.version || "not found";
        return;
      }
      if (retriesLeft > 0) {
        return new Promise(function (resolve) { setTimeout(resolve, 2500); }).then(function () {
          return attempt(retriesLeft - 1);
        });
      }
      if (out) out.textContent = "not found";
    });
  }
  return attempt(2).catch(function (err) {
    if (out) out.textContent = t("err_prefix", { msg: err.message });
  });
}

// ---------------- 胸板固件直顯 ----------------
// 與 ADVANCED 卡 chestCheck() 讀同一個 chest/version，這裡寫自己格 (chestFwOut)。
// 由裝置資訊「更新」掣觸發（唔再入頁自動查）；胸 MCU 不覆會顯示 not found（與 ADVANCED 卡一致，不是 bug）。
function refreshChestFw() {
  const out = document.getElementById("chestFwOut");
  if (out) out.textContent = t("uuid_querying_hint");
  return Alpha2Api.chestVersion().then(function (json) {
    if (out) out.textContent = (json && json.version) || "not found";
  }).catch(function (err) {
    if (out) out.textContent = t("err_prefix", { msg: err.message });
  });
}




// ---------------- 電源：省電模式／關機 ----------------
// 關機跟原廠 1.1.7.3 processPowerOff()：胸板 0x02[00]＋頭板 0x16[00]，再嘗試 Android shutdown；
// 省電模式跟原廠 robotTakeARest（胸板 0x40 [1,1]／[0,0]），但面板只有一個鍵：
// 未開時顯示「進入省電」，按一下送 [1,1]；再按顯示「離開省電」，送 [0,0] 後自動企返起身。
// 重開機：先送原廠頭板 0x21[00]（只 reset 頭板 MCU），再叫 Android 用 sys.powerctl=reboot 真正重開。
// 原廠 serial service 對 len=0 的命令會補一個 0x00，所以電源命令全部帶 [00]，唔係空 payload。
// 回應帶實際發出嘅 target／cmd／param，原樣顯示俾使用者對照。
var powerSaveOn = false;
var powerSaveTouched = false;

function powerSetBusy(busy) {
  ["powerSaveBtn", "powerRebootBtn", "powerOffBtn"].forEach(function (id) {
    const el = document.getElementById(id);
    if (el) el.disabled = busy;
  });
}

/** 依後端實際省電狀態更新單一按鍵文字（data-i18n 一齊改，轉語言會跟返）。 */
function powerSaveUi(on) {
  powerSaveOn = !!on;
  const btn = document.getElementById("powerSaveBtn");
  if (!btn) return;
  const key = powerSaveOn ? "power_save_off_btn" : "power_save_on_btn";
  btn.setAttribute("data-i18n", key);
  btn.textContent = t(key);
}

function powerShowResult(json) {
  const hint = document.getElementById("powerStatusHint");
  if (!hint) return;
  if (json && json.ok && json.androidRebootScheduled) {
    setStatusMessage(hint, t("power_reboot_sent"), "ok");
    return;
  }
  const both = !!(json && json.headCmd != null);
  const p = {
    target: json && json.target != null ? json.target : "?",
    cmd: json && json.cmd != null ? Number(json.cmd).toString(16).toUpperCase() : "?",
    param: json && json.param != null ? json.param : "",
    headCmd: both ? Number(json.headCmd).toString(16).toUpperCase() : ""
  };
  setStatusMessage(hint, json && json.ok
    ? t(both ? "power_sent_both" : "power_sent", p)
    : t("power_send_fail", p), json && json.ok ? "ok" : "err");
}

async function powerSend(call) {
  powerSetBusy(true);
  try {
    const res = await call();
    powerShowResult(res);
    return res;
  } catch (e) {
    showError(t("power_ctx"), e);
    const hint = document.getElementById("powerStatusHint");
    setStatusMessage(hint, e.message, "err");
    return null;
  } finally {
    powerSetBusy(false);
  }
}

function powerSaveSet(on) {
  return powerSend(function () { return Alpha2Api.miscPowerSave({ on: !!on }); });
}

/** 同一個按鍵切換：未開→進入，已開→離開。 */
async function powerSaveToggle() {
  const want = !powerSaveOn;
  const res = await powerSaveSet(want);
  if (res && res.ok) {
    powerSaveTouched = true;
    powerSaveUi(res.powerSave != null ? res.powerSave : want);
  }
}

function powerOff() {
  if (!window.confirm(t("power_off_confirm"))) return Promise.resolve(null);
  return powerSend(function () { return Alpha2Api.miscPowerOff({}); });
}

function powerReboot() {
  if (!window.confirm(t("power_reboot_confirm"))) return Promise.resolve(null);
  return powerSend(function () { return Alpha2Api.miscReboot({}); });
}
