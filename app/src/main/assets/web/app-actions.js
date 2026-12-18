// Open Alpha2 — client logic (app-actions.js)
// 內容: Alpha2 動作清單/分類/播放, 以及 Advanced tab 的 raw AIDL passthrough (未完全驗證的底層 method)。
// 全部檔案共用 window/global scope (沒有用 ES module), 載入順序由 index.html 的
// <script src="..."> 順序決定 - 詳見 index.html 頭那段 comment。

// ---------------- 動作 ----------------

// type 4＝中文發音瑜伽、type 5＝英語發音瑜伽（動作一樣，配樂／語音唔同），同屬 yoga tab，
// 顯示名加（中）／（英）分辨（見 displayNameOf）；type 6＝Lynx 新增動作，獨立一個 tab。
// 機器人自己的動作清單所回傳的類別（Alpha2RobotApi row[1] = type）。機器
// 人的靜態動作資訊檔使用數字類型（1/2/3/4）；某些執行期建置則改以文字回
// 報相同的類別。無論哪種，basic/dance/story/yoga 各自擁有一個具獨特主題
// 色的子分頁；任何不在此白名單內的項目（不論原始 type 字串實際寫什麼）都
// 退回共用的「others」子分頁——白名單的做法表示不需要在此逐字列出任何未知
// 的類別值。
const ACTION_CATEGORIES = [
  { key: "basic",  label: "基本", labelEn: "Basic", color: "#3b7dff" },
  { key: "dance",  label: "跳舞", labelEn: "Dance", color: "#db2777" },
  { key: "story",  label: "故事", labelEn: "Story", color: "#d97706" },
  { key: "yoga",   label: "瑜伽", labelEn: "Yoga",  color: "#16a34a" },
  { key: "lynx",   label: "Lynx", labelEn: "Lynx", color: "#0ea5e9" },
  { key: "others", label: "其他", labelEn: "Other", color: "#6b7280" },
];
// 白名單: 數字 type (actionInfo.txt 靜態格式) 與文字 type (部分機身 runtime 格式) 都對應埋。
const ACTION_CATEGORY_MAP = {
  "1": "basic", "2": "dance", "3": "story", "4": "yoga", "5": "yoga", "6": "lynx",
  basic: "basic", dance: "dance", story: "story", yoga: "yoga", lynx: "lynx",
};
let allActions = [];
let activeActionCategory = "basic";

// 動作 ID -> {main, sub} 的子分類對照表, 由 action_classification.json 讀入 (見
// action_classified.txt 的整理來源)。這個 mapping 僅在 asset 檔案有出現的動作才會有
// sub 分類 - 沒有出現的動作仍然遵循 categoryOf() 那個大分類, 但在那個大分類裡面沒有
// 子分類 tab 可以選 (就是直接混在主列表, 蓋方向上等於歸入那個大分類的"其他")。
// 這個表故意不在 code 裡寫死: 下次要再分類就僅改/換份 json, 不用動 app-actions.js。
let actionClassification = {}; // id -> {main, sub}
let activeActionSubCategory = null; // null = 顯示那個大分類裡面全部動作 (未選子分類)
// 子分類 -> 色（與子分類 tab 同一個 palette、同一個指派，key 帶大分類，
// 不同大分類撞名不會溝亂）：chip 與 tab 永遠與色。
let actionSubColors = {};

function actionSubColorKey(mainCategory, sub) { return mainCategory + "|" + sub; }

/** 大分類主色（tab 那隻；無子分類對照的 chip 用這隻）。 */
function actionMainColor(main) {
  for (let i = 0; i < ACTION_CATEGORIES.length; i++) {
    if (ACTION_CATEGORIES[i].key === main) return ACTION_CATEGORIES[i].color;
  }
  return "#6b7280";
}

/** 動作 chip 應該什麼色：有子分類跟子分類（與 tab 與色），無就跟大分類。 */
function actionChipColor(a) {
  const main = categoryOf(a.type);
  const sub = subCategoryOf(a);
  if (sub) {
    const c = actionSubColors[actionSubColorKey(main, sub)];
    if (c) return c;
  }
  return actionMainColor(main);
}

function loadActionClassification() {
  return fetch("action_classification.json").then(function (r) {
    if (!r.ok) throw new Error("http " + r.status);
    return r.json();
  }).then(function (json) {
    actionClassification = json || {};
  }).catch(function (e) {
    // 沒有這個檔案或者讀取失敗都不應該累到整個動作 tab 用不到 - 僅沒有子分類 tab,
    // 主分類(基本/跳舞/故事/瑜伽/其他)照舊運作。
    console.warn("action_classification.json 讀取失敗, 子分類 tab 將不會出現:", e);
    actionClassification = {};
  });
}

function categoryOf(rawType) {
  return ACTION_CATEGORY_MAP[rawType] || "others";
}

/** 取回一個動作的子分類名 (例如「移動類」), 沒有對照到就 null。 */
function subCategoryOf(action) {
  const entry = actionClassification[action.id];
  return entry ? entry.sub : null;
}

/** 取回一個動作應該顯示的名: 跟主 UI 語言 (uiLang), 但如果那個語言沒有資料 (例如英文名與
 *  中文名一樣, 或者其中一邊是空), 就 fallback 去另一個, 不會顯示空白 chip。 */
function displayNameOf(action) {
  const n = uiLang === "en" ? (action.nameEn || action.nameCn) : (action.nameCn || action.nameEn);
  // yoga 有兩個版本：type 4（或文字 "yoga"）＝中文發音、type 5＝英語發音，動作一樣，
  // 只係配樂／語音唔同。同屬 yoga tab，顯示名加（中）／（英）先分得清；
  // 名已經帶標記（xiaozhi_actions.json 後備）就唔重複加。
  const ty = String(action.type);
  const tag = ty === "5" ? (uiLang === "en" ? " (EN)" : "（英）")
    : (ty === "4" || ty === "yoga") ? (uiLang === "en" ? " (CN)" : "（中）") : "";
  if (n && tag && n.indexOf(tag) < 0) return n + tag;
  return n;
}

function loadActionList() {
  const listEl = document.getElementById("actionList");
  listEl.textContent = t("loading");
  return Promise.all([Alpha2Api.actionList(), loadActionClassification()]).then(function (results) {
    const data = results[0];
    if (!data.ok) {
      listEl.textContent = t("err_prefix", { msg: data.error || data.code });
      return;
    }
    allActions = data.actions || [];
    buildActionSubTabs();
    renderActionList();
  });
}

/** 建構 6 個類別子分頁（basic/dance/story/yoga/lynx/others），每個透過在按鈕上
 * 以內嵌方式設定的 CSS 自訂屬性套用自己的強調色。 */
function buildActionSubTabs() {
  const bar = document.getElementById("actionSubTabBar");
  bar.innerHTML = "";
  ACTION_CATEGORIES.forEach(function (c) {
    const btn = document.createElement("button");
    btn.type = "button";
    const on = c.key === activeActionCategory;
    btn.className = "segmented-btn" + (on ? " active" : "");
    btn.setAttribute("aria-pressed", on ? "true" : "false");
    btn.style.setProperty("--sub-tab-color", c.color);
    const count = allActions.filter(function (a) { return categoryOf(a.type) === c.key; }).length;
    btn.textContent = (uiLang === "en" ? c.labelEn : c.label) + " (" + count + ")";
    btn.onclick = function () {
      activeActionCategory = c.key;
      activeActionSubCategory = null; // 轉了大分類, 子分類篩選重置為「全部」
      buildActionSubTabs();
      buildActionSubSubTabs();
      renderActionList();
    };
    bar.appendChild(btn);
  });
  buildActionSubSubTabs();
}

// 子分類分頁的固定色盤（移動類／手勢類／...），依索引循環使用，使每個
// 子分類都得到獨特而穩定的顏色，不論它屬於哪個主類別——
// 刻意與 ACTION_CATEGORIES 的顏色採用不同色盤，使兩層
// 分頁在視覺上能彼此區分。
const SUB_CATEGORY_COLORS = [
  "#0891b2", "#ca8a04", "#9333ea", "#059669", "#e11d48",
  "#2563eb", "#c2410c", "#4d7c0f", "#be185d", "#0d9488",
];

// 來自 action_classification.json 的子分類之英文標籤
// （見上方 loadActionClassification()）。中文字串仍是其他各處使用的篩選鍵
// （subCategoryOf()／activeActionSubCategory）——此表
// 純粹用於 uiLang === "en" 時分頁上顯示的內容，因此永遠不需要動到
// action_classification.json 或 action_classified.txt（實際
// 分類的事實來源）。每當該檔案出現新的 sub 值時，就在此新增一筆。
const SUB_CATEGORY_LABELS_EN = {
  "移動類":            "Locomotion",
  "手勢類":            "Gestures",
  "頭部類":            "Head",
  "表情 / 互動類":      "Expression / Interaction",
  "全身 / 其他動作":    "Full Body / Other",
  "伸展式":            "Stretch",
  "站立式 / 平衡式":    "Standing / Balance",
  "騎馬式":            "Horse Stance",
  "踢腿 / 動態式":      "Kick / Dynamic",
  "流行 / 節奏舞蹈":    "Pop / Rhythm Dance",
  "兒童歌曲 / 卡通舞蹈": "Kids Songs / Cartoon Dance",
  "品牌 / 客製舞蹈":    "Brand / Custom Dance",
  "中國寓言":          "Chinese Fables",
  "西方寓言 / 故事":    "Western Fables / Stories",
  "Lynx / 互動類":      "Lynx / Interaction",
  "Lynx / 電影台詞":    "Lynx / Movie Lines",
  "Lynx / 移動類":      "Lynx / Locomotion",
};

/** 取回一個子分類應該顯示的名: 跟主 UI 語言 (uiLang)。內部 filter 仍然用回 `sub`
 *  (中文) 這個 key, 這個 function 僅用在顯示層。沒有對照到就照原文顯示, 不會有
 *  空白 tab。 */
function subCategoryDisplayName(sub) {
  if (uiLang === "en") {
    return SUB_CATEGORY_LABELS_EN[sub] || sub;
  }
  return sub;
}

/** 建立第二層子分類 tab (例如 基本 之下的 移動類/手勢類/頭部類/...) 的邏輯, 抽出來
 *  做獨立 function 方便日後有第二個動作清單要建當時不用複製貼上一份幾乎一樣的
 *  code。僅「哪個 bar element」、「哪個 action 陣列」、「哪個 main category」、
 *  「目前選了哪個子分類 (+如何寫回去)」由 caller 決定。只有
 *  action_classification.json 對這個大分類有出現的子分類才會出 tab - 沒有資料就不
 *  顯示這一層 tab bar, 直接顯示那個大分類裡面整個 flat
 *  清單。An always-present「全部」tab 清空子分類篩選。
 *  @param barElId       子分類 tab bar 容器的 id
 *  @param actions       完整動作陣列 (allActions)
 *  @param mainCategory  目前選了的大分類 key (activeActionCategory)
 *  @param getActiveSub  () => 目前選了的子分類 (null = 全部)
 *  @param setActiveSub  (sub) => void, 寫回去那個 caller 自己的 activeXxxSubCategory 變數
 *  @param onChange      選了新子分類之後要做的東西 (重畫 tab bar + 重畫動作清單)
 */
function buildActionSubSubTabsShared(barElId, actions, mainCategory, getActiveSub, setActiveSub, onChange) {
  const bar = document.getElementById(barElId);
  if (!bar) return;
  bar.innerHTML = "";

  // 子分類標籤，依在分類檔案中首次出現的順序排列，並限制為屬於目前使用中主
  // 類別的動作。
  const subsInOrder = [];
  actions.forEach(function (a) {
    if (categoryOf(a.type) !== mainCategory) return;
    const sub = subCategoryOf(a);
    if (sub && subsInOrder.indexOf(sub) === -1) subsInOrder.push(sub);
  });

  if (subsInOrder.length === 0) {
    setActiveSub(null);
    return; // 這個大分類沒有任何子分類資料 - 不顯示這一層 tab bar
  }

  const allBtn = document.createElement("button");
  allBtn.type = "button";
  const allOn = getActiveSub() === null;
  allBtn.className = "segmented-btn" + (allOn ? " active" : "");
  allBtn.setAttribute("aria-pressed", allOn ? "true" : "false");
  allBtn.textContent = uiLang === "en" ? "All" : "全部";
  allBtn.onclick = function () {
    setActiveSub(null);
    onChange();
  };
  bar.appendChild(allBtn);

  subsInOrder.forEach(function (sub, i) {
    const btn = document.createElement("button");
    btn.type = "button";
    const on = sub === getActiveSub();
    btn.className = "segmented-btn" + (on ? " active" : "");
    btn.setAttribute("aria-pressed", on ? "true" : "false");
    const subColor = SUB_CATEGORY_COLORS[i % SUB_CATEGORY_COLORS.length];
    actionSubColors[actionSubColorKey(mainCategory, sub)] = subColor;
    btn.style.setProperty("--sub-tab-color", subColor);
    const count = actions.filter(function (a) {
      return categoryOf(a.type) === mainCategory && subCategoryOf(a) === sub;
    }).length;
    btn.textContent = subCategoryDisplayName(sub) + " (" + count + ")";
    btn.onclick = function () {
      setActiveSub(sub);
      onChange();
    };
    bar.appendChild(btn);
  });
}

/** 建構第二層子分類分頁（例如 移動類／手勢類／頭部類／... 位於
 *  基本之下），針對目前使用中的任何主類別。只有
 *  實際出現在此主類別的 action_classification.json 中的子分類才會顯示為
 *  分頁——若分類檔案完全沒有涵蓋某主類別（或其動作都沒有比對到），
 *  就不會出現子分頁列，而是顯示扁平的動作清單，
 *  與此功能出現之前相同。永遠存在的「全部」分頁會將
 *  子分類篩選清除，回到顯示主類別中的全部內容。 */
function buildActionSubSubTabs() {
  buildActionSubSubTabsShared(
    "actionSubSubTabBar",
    allActions,
    activeActionCategory,
    function () { return activeActionSubCategory; },
    function (sub) { activeActionSubCategory = sub; },
    function () { buildActionSubSubTabs(); renderActionList(); }
  );
}

/** 建立動作 chip 清單的邏輯, 抽出來做獨立 function 方便日後複用。
 *  @param listElId    action list 容器的 id
 *  @param filtered    已經篩選好的 action 陣列
 *  @param nameFn      (action) => 顯示名
 *  @param onPick      (action) => void, 按個 chip 之後要做的東西 (填 input + 播放)
 *  @param emptyText   沒有動作時顯示的文字
 *  @param colorFn     (action) => 色碼（可空；有即 chip 跟分類轉色，經 --chip-color）
 */
function renderActionChips(listElId, filtered, nameFn, onPick, emptyText, colorFn) {
  const listEl = document.getElementById(listElId);
  if (!listEl) return;
  if (filtered.length === 0) {
    listEl.textContent = emptyText;
    return;
  }
  listEl.innerHTML = "";
  filtered.forEach(function (a) {
    const chip = document.createElement("button");
    chip.type = "button";
    chip.className = "chip";
    chip.textContent = nameFn(a);
    if (typeof colorFn === "function") {
      try {
        chip.style.setProperty("--chip-color", colorFn(a));
      } catch (e) {}
    }
    chip.onclick = function () { onPick(a); };
    listEl.appendChild(chip);
  });
}

function renderActionList() {
  const filtered = allActions.filter(function (a) {
    if (categoryOf(a.type) !== activeActionCategory) return false;
    if (activeActionSubCategory !== null && subCategoryOf(a) !== activeActionSubCategory) return false;
    return true;
  });
  renderActionChips("actionList", filtered, displayNameOf, function (a) {
    document.getElementById("actionName").value = a.nameEn || a.nameCn;
    playAction();
  }, t("actions_empty_hint"), actionChipColor);
}

function playAction() {
  const name = document.getElementById("actionName").value.trim();
  if (!name) { showError(t("action_play_ctx"), t("action_enter_name")); return; }
  return Alpha2Api.actionPlay( { name: name });
}

function stopAction() {
  return Alpha2Api.actionStop();
}

function setActionSpeed() {
  const el = document.getElementById("actionSpeed");
  const v = Math.round(parseFloat(el.value) * 10) / 10;
  const valEl = document.getElementById("actionSpeedVal");
  if (valEl) valEl.textContent = v.toFixed(1) + "x";
  return Alpha2Api.ubxSpeed({ value: v });
}

function resetActionSpeed() {
  const el = document.getElementById("actionSpeed");
  if (!el) return;
  el.value = "1";
  return setActionSpeed();
}


