// Build 前置步驟：清走 assets/web 裡面 JS/HTML/CSS 的 comment，
// 只是在 CI build output 度生效，不會改到 repo 裡面的原始碼。
// 用 terser 處理 .js (compress/mangle 全關，只是去 comment) ，
// HTML/CSS 用簡單 regex 去 <!-- --> 與 /* */。
// 刻意跳過 .json (JSON 沒有 comment 語法，不可以亂這樣刪 // 或 /* */，
// 不小心會累到合法字串內容)，以及第三方壓縮庫 (blockly_compressed.js
// 等 *_compressed.js / blockly.css) 因為已經沒有什麼 comment 可去，跳過省回
// build time。
//
// 2026-09-09 防呆：這個 script 是就地改 source（不是寫去 build output）。
// 無 --ci 就直接 no-op，免得本地誤跑一次污染整個 working tree。
// CI 調用：node scripts/strip-web-comments.js --ci
"use strict";

if (!process.argv.includes("--ci")) {
  console.log("strip-web-comments: 本地模式拒絕執行（就地改 source）。CI 先加 --ci。");
  process.exit(0);
}

const fs = require("fs");
const path = require("path");
const { minify } = require("terser");

const WEB_DIR = path.join(__dirname, "..", "app", "src", "main", "assets", "web");
const SKIP_FILES = new Set([
  "blockly_compressed.js",
  "blocks_compressed.js",
  // 2026-09-09 加：vendor i18n（terser beautify 大改行號，影響 logcat 行號對照）
  "blockly_msg_en.js",
  "blockly_msg_zh-hant.js",
]);

async function stripJs(filePath) {
  const src = fs.readFileSync(filePath, "utf8");
  const result = await minify(src, {
    compress: false,
    mangle: false,
    format: { comments: false, beautify: true, indent_level: 2 },
  });
  if (result.error) {
    throw result.error;
  }
  fs.writeFileSync(filePath, result.code, "utf8");
}

function stripHtml(filePath) {
  const src = fs.readFileSync(filePath, "utf8");
  const out = src.replace(/<!--[\s\S]*?-->/g, "");
  fs.writeFileSync(filePath, out, "utf8");
}

function stripCss(filePath) {
  const src = fs.readFileSync(filePath, "utf8");
  const out = src.replace(/\/\*[\s\S]*?\*\//g, "");
  fs.writeFileSync(filePath, out, "utf8");
}

async function walk(dir) {
  const entries = fs.readdirSync(dir, { withFileTypes: true });
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      await walk(full);
      continue;
    }
    if (SKIP_FILES.has(entry.name)) {
      console.log("skip:", full);
      continue;
    }
    if (entry.name.endsWith(".js")) {
      console.log("strip js:", full);
      await stripJs(full);
    } else if (entry.name.endsWith(".html")) {
      console.log("strip html:", full);
      stripHtml(full);
    } else if (entry.name.endsWith(".css")) {
      console.log("strip css:", full);
      stripCss(full);
    }
  }
}

walk(WEB_DIR).then(() => {
  console.log("done");
}).catch((err) => {
  console.error("strip-web-comments failed:", err);
  process.exit(1);
});
