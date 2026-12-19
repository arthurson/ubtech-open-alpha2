# Open Alpha2 Web UI Guideline

適用於 `app/src/main/assets/web/` 的控制面板（`index.html`）同 Blockly 頁（`blockly.html`）。
兩個頁共用 `style.css`；`blockly.css` 只保留 Blockly 專屬版面同工具列密度。

## 1. Design tokens（`style.css` `:root`）

- 品牌／語意色：`--accent`、`--accent-hover`、`--accent-soft`、`--ok`、`--warning`、`--warning-fill`、`--err`、`--err-soft`。
- 表面：`--bg`、`--card-bg`、`--surface-2`、`--surface-3`、`--surface-hover`、`--border`、`--border-strong`。
- 尺寸：`--radius-sm` (6px)、`--radius-md` (8px)、`--radius-lg` (12px)、`--radius-pill` (999px)。
- 字體：`--font-sans` 全站單一雙語字體 stack（`"Noto Sans TC", "Noto Sans CJK TC", "Microsoft JhengHei", "PingFang TC", …`）；每個候選字體本身都同時有繁體中文同拉丁字形，唔好先列 Segoe UI／Roboto 等純拉丁字體，確保中文同英文用同一款字。`button`／`input`／`select`／`textarea`／`option` 強制 `font-family: inherit`，`pre`／`code`／`kbd`／`samp`／`.run-log` 亦跟 `--font-sans`；Canvas 2D 文字用 `app-core.js` 的 `uiFontFamily()`（`ctx.font` 唔支援 CSS var），Blockly 區塊文字由 theme `fontStyle.family` 讀 body 同一個 stack，Blockly tooltip／選單／工具分類亦要 override 做 `var(--font-sans)`。
- 間距：`--space-1` 4px、`--space-2` 8px、`--space-3` 12px、`--space-4` 16px、`--space-5` 20px、`--space-6` 24px。
- 字級：`--fs-xs` 11px、`--fs-sm` 12px、`--fs-md` 13px、`--fs-base` 14px、`--fs-lg` 15px。

新 CSS 優先使用 token，唔好再引入新硬編碼色（分類色／LED 色盤等資料驅動顏色除外）。

## 2. 按鍵階級

全站 `<button>` 預設係 **Primary**（藍色實心，每區只放一個主要動作）。

| 用途 | Class | 說明 |
|---|---|---|
| 主要動作 | （無 class） | 藍色實心 |
| 次要／取消／返回／重設 | `.secondary` | 白底描邊 |
| 不可逆破壞：刪除、寫 EEPROM、燒錄、關機、校準 | `.danger-btn` | 紅色實心 |
| 可逆停止／清空／停用認證 | `.danger-outline-btn` | 紅框白底 |
| 重開機 | `.reboot-btn` | 琥珀底＋深色字（白字對比不足） |
| 工具列檢視／顯示切換（button） | `.toggle-btn` + `aria-pressed` | 開＝`accent-soft` 淡底＋主題字；持續二元狀態用 `.switch-label` + `.toggle-switch` |
| 多選篩選 | `.chip` + `aria-pressed` | 圓角 pill |

- 狀態（hover／active／focus-visible／disabled）全部由共用 `button` 規則提供；Blockly `.bk-btn` 只改 padding／nowrap，外觀沿用同一套 class。
- 圖示掣一定要有 `aria-label`／`title`；純文字「停止」用 `⏹`，唔用 `■`。
- Disabled 用 `button:disabled`（opacity 0.55）；唔好另寫一套灰底。

## 3. 控制項選擇

| 情境 | 用 | 唔用 |
|---|---|---|
| 撳一下即時執行 | Button | Toggle |
| 持續二元狀態、即時生效 | `.switch-label` + `.toggle-switch`（文字左、開關右、整行可撳） | 展開卡 toggle、原生 checkbox |
| 展開／收起詳情或高危設定 | Disclosure：`button.card-collapse-btn[aria-expanded]` + 箭嘴 + body `hidden`（或 `<details>`） | Switch |
| 2–5 個互斥選項 | `.segmented` + `.segmented-btn`（`aria-pressed="true"` 表選中；`aria-checked` 亦可） | 一堆 button 用 `.active` |
| 多選篩選／標籤 | `.chip` + `aria-pressed` | Switch 排成一行 |
| 單選長文字選項 | `.radio-card` + `<input type="radio">` | 原生 radio 排位 |
| 按住先持續（dead-man） | `.walk-btn`／hold button，按下有 active 樣式、放開即停 | Toggle |

- 展開卡預設用 `hidden` attribute；`[hidden] { display: none !important; }` 已全域定義。
- 高危卡（寫 EEPROM、燒錄、改 ID、校準、ONNX）要有 `.card-badge-high`「高危」badge 同 warning／danger callout。
- 唔好喺 HTML 寫 inline `style="display:none"`；用 `hidden` attribute，JS 用 `el.hidden = true/false` 切換。

## 4. 狀態訊息

- 靜態說明用 `.hint`（唔會轉色）。
- 動態狀態一律 `class="status"`，由 `setStatusMessage(el, text, kind)` 寫入：
  - `kind`：`"info"`、`"ok"`、`"warn"`、`"err"`，或空字串（中性）。
  - 空字串時 `.status:empty` 自動隱藏；唔使另加 `display:none`。
- 切換語言重畫時，要保留原本 kind（參考 `radioStatusKind`、`radioSetStatus`）。

## 5. Callout、進度條、Badge

- 靜態警示：`.callout.callout-info`／`.callout-warning`／`.callout-danger`。
- 進度：`.progress-track` + `.progress-bar`（`.progress-bar-success`／`.progress-bar-danger`）。
- 高危標記：`.card-badge.card-badge-high`。

## 6. 版面與 utility

- 卡標題用 `h2`；卡內分段用 `.card h4`（已有統一 margin／字級）；`.adv-group-title` 做實驗 tab 大分組。
- 常用 layout utility（定義在 `style.css` 檔尾）：`.grow`、`.grow-2`、`.grow-min120`、`.field-label`、`.w-*`、`.mt-*`、`.mb-*`、`.ms-*`、`.gap-*`、`.items-center`、`.justify-between`、`.text-center`、`.bold`、`.no-select`。
- 新元件盡量用語意 class（例如 `.walk-btn`、`.activation-code`、`.servo-tuner-*`），唔好加 inline style。
- 桌面（>=900px）內容區用盡右側空間（不設最大寬度）；sidebar 固定 220px。
- 手機 touch target 至少 44px 高（toggle、switch-label、radio-card、walk-btn）。

## 7. 顏色與對比

- 白字配 `--accent` (`#2563eb`) 約 5.2:1、`--ok` (`#15803d`) 約 5.1:1，符合 AA。
- Amber 按鈕用深色字（`.reboot-btn` color `#1c1917`），唔用白字。
- 紅＝危險／錯誤／停止；綠＝成功／正常；藍＝主要動作／選中／連結。唔好擴散語意。

## 8. I18n 與用字

- 所有可見文字／`aria-label`／`title`／`placeholder` 要入 `I18N`（中英齊全），HTML 用 `data-i18n`、`data-i18n-attr`、`data-i18n-title`。
- 介面語言（`#langBtn`）、光暗主題（`#themeBtn`）、全螢幕（`#pageFsBtn`／`#blocklyFsBtn`）用單鍵切換掣：index.html 放 `.tab-bar` 的 `.tab-actions`，blockly.html 放 header `.bk-icon-btn`（跟 ubx-player 做法）。
- 主題只有光／暗（預設光，存 `ui_theme`），唔要自動模式；`#langBtn` 顯示下一個目標語言（中文模式→`EN`、英文模式→`中`），`#themeBtn` 光色顯示 `🌙`、暗色顯示 `☀️`。
- 有子元素（例如 icon `<span>`）嘅元素，`data-i18n` 放喺文字 `<span>` 度，唔好放喺外層（`applyUiLanguage` 會覆寫 `textContent`）。
- 用字：`校準`（非「校准」）、`⏹ 停止`、`🔄 重新整理`、`↩ 重設／復位`；粵語口語保留喺 hint／錯誤訊息，按鈕用簡短書面語。
- 新 I18N key 唔可以同現有 key 重複；改完用 `audit-i18n` 核對。

## 9. Icon 與避免死碼

- 共用操作符號：`▶` 播放／開始、`⏸` 暫停、`⏹` 停止、`🔄` 重新整理、`💾` 儲存、`🗑` 刪除、`⬇` 匯入／下載、`⬆` 匯出／上傳、`✕` 關閉、`↩` 重設、`‹ ›` 上一張／下一張。
- 結構性圖示（關機、側欄箭嘴）用 inline SVG `.btn-icon`，因為舊 Android WebView 可能冇對應 emoji／符號字形。
- 唔用嘅 CSS／HTML 即刪；`log-type-*` 同 Blockly 注入嘅 `blockly*` class 係動態／第三方產生，唔算死碼。
- 改完 CSS／JS／HTML 記得 bump 對應 `?v=YYYYMMDD[a-z]` query string。
