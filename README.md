# Open Alpha2

> Language: English (this file) | [繁體中文](README_zh-Hant.md)

`com.open.alpha2` (`versionName "beta 9"`, `versionCode 9`) is an Android app for the UBTECH Alpha2 robot. It starts an HTTP + WebSocket server on port `8888`; open `http://<robot-ip>:8888/` for the control panel, `/blockly.html` for Blockly, `/docs` for Swagger UI.

## Features

- **Control panel** — 10 tabs, English / Traditional Chinese, light / dark theme, optional button vibration on phones, live WebSocket updates.
- **Status** — language, volume, power save, reboot/shutdown, device info, sonar, PIR, accelerometer → LED, fall self-recovery. Low-battery shutdown needs several consecutive low readings.
- **Actions** — actions by category, play/stop, speed 0.5–2.0x.
- **Servo** — 22 joints with live drag and angle read-back, ID/firmware tools, IK poses, per-servo on/off.
- **Gamepad** — robot-side Bluetooth pad or browser pad/keyboard, editable mappings (tables are built only while shown, to keep phones responsive), hold-to-walk.
- **Speech** — Vosk offline ASR, Android TTS, local intents in 10 languages, local MNN chat (MNN-LLM CPU inference with models on the sdcard), conversation panel for typed tests; head pads for volume and stop-all.
- **Music** — local upload, YouTube Music, internet radio, 5-band + global EQ, random motion, disco LEDs.
- **LED** — head / eye / mouth presets.
- **Camera** — MJPEG, snapshot/photo/recording, zoom/PTZ joystick, mic listening, face/colour/object tracking (optional walk-follow); album with video thumbnails, filter/sort/group, multi-select delete and zip download.
- **Xiaozhi** — AI voice-chat bridge, OTA/server/TTS config, per-tool MCP switches.
- **Experiment** — panel token, boot voice, group mirroring to other robots on the LAN, servo on/off, 22-axis tuner + offset backup, robot ID, chest firmware, battery firmware, ONNX policy, event log.
- **Blockly** — visual programming over the same API.

Experimental: ONNX policy playback ([docs/onnx-policy.md](docs/onnx-policy.md)), fall self-recovery (needs `BackStand`/`FrontStand`), backward walking.

## Web toolbox (installer)

<https://arthurson.github.io/ubtech-open-alpha2/> (source: `installer/index.html`) talks to the robot from the browser over WebUSB ADB: guided install (official APK removal, Wi-Fi, app, action pack, Google TTS, Vosk model, ONNX policy, MNN LLM model), ADB commands, files, processes, logcat, scrcpy mirroring and a URDF player. Third-party components: [installer/THIRD-PARTY.md](installer/THIRD-PARTY.md).

## Requirements

- `alpha2_10005` 5-mic (Android 5.1.1) or `alpha2_10002` 2-mic (Android 4.4.2); `armeabi-v7a`; `minSdk 19` / `targetSdk 22`; install via `adb`.
- Robot and browser on the same Wi-Fi.
- Chest/head MCU serial at 115200 (`ttyS1`/`ttyS3`; 2-mic: `ttySAC0`/`ttySAC1`); LEDs and head keys via JNI; head +/- on `/dev/input/event0`.

## Build / install

JDK 11, Gradle 7.0 (wrapper), AGP 4.2.2, `compileSdk 25`, NDK `21.4.7075529`, CMake `3.10.2.4988404`. Vosk/JNA AARs and the MNN 3.6.2 source tree are vendored; builds offline.

```bash
./gradlew assembleDebug --offline
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.open.alpha2/.MainActivity
```

Signed with `app/debug.keystore` (password `android`); uninstall first on a signature mismatch. Auto-starts on boot. Run `clean assembleDebug` before shipping. CI uploads `open-alpha2-beta9.apk`.

## Security

- Trusted LAN only — plain HTTP, so the token travels in clear text.
- The robot shows the token on first launch. Every `/api/*`, `/upload/*`, `/stream/*` and `/ws` call needs `Authorization: Bearer <token>` (or `?panel_token=` for images/WebSocket). Change or disable it in Experiment; guessing is throttled per IP; clearing app data rotates it.
- Downloads use strict TLS (system + Mozilla CAs), restricted redirects and zip-slip/size checks.
- Xiaozhi OTA/WebSocket verify certificates and hostnames by default. A custom server with a self-signed certificate can opt out ("Skip TLS certificate check"), which allows interception.

## API

Single source of truth: `openapi/open-alpha2-openapi.yml`. Served on the robot: `/docs`, `/openapi.yml`, `/asyncapi.yml`, `/.well-known/openapi.json`, `/apis.yml`, `/llms.txt`.

`assets/web/api-client.js` (typed wrappers) and `McpToolsGenerated.java` (35 MCP tools) are generated — don't hand-edit:

```bash
python scripts/generate-api-client.py   # add --check for drift
python scripts/generate-mcp-tools.py
python scripts/check-openapi-drift.py
python scripts/check-api-client-routes.py
python scripts/check-spec-copies.py --fix
```

## Voice

Vosk offline recognition (API 21+, models on the sdcard) and Android TTS. Local intents in zh/en/es/fr/ja/de/it/pt/ko/ru: 86 action, 14 function and 200 chat intents per language (including voice commands for power saving, power off and reboot). Unmatched input gets a fallback reply with optional random motion; if a local MNN model (for example `MNN-Pocket-0.3B-MNN` under `/sdcard/MNN/<model>/`, installed via the web toolbox or `scripts/fetch_mnn_models.py`) is loaded, the local MNN-LLM model automatically handles the conversation with streamed replies; the output token limit is adjustable with the slider on the MNN card. See [docs/local-llm.md](docs/local-llm.md). Head pads: +/- volume; both = stop everything. Test without a mic: `speech/semantic_simulate`.

## Xiaozhi + MCP

Connects the robot to a Xiaozhi backend for open-ended voice chat. 35 MCP tools: `self.robot.*` (actions, servos, LEDs, speech, power save/power off/reboot), `self.sensors.*` (PIR/sonar), `self.camera.*` (photo, image Q&A) and `self.media.*` (local music, radio, YouTube Music, lyrics, volume).

## Tests / scripts

`scripts/test-apivalidator.py`, `test-serialcodec.py`, `test-headkeypoller.py`, `test-policy.py`, `test-gaitwalker.py`, `test-youtube-music.py`, `test-youtube-proxy-cache.py`, `test-youtube-ui.js`, `test-youtube-ui-settings.js`. Unit tests live in `app/src/test`, HTTP / panel-auth end-to-end tests in `app/src/e2e`. `policy_tool.py` packs policies; `ubx_*.py` inspect `.ubx` actions; `ubx_to_gait.py` builds gait JSON. CI (`.github/workflows/`) builds the APK with web comments stripped, runs drift, YAML, test and version checks, and publishes the web toolbox.

## On-device data

Actions `/sdcard/actions/`; music `/mnt/internal_sd/music`; photos/videos `/sdcard/DCIM/Alpha2/`; chest firmware `/sdcard/AlphaII_CHEST_kernel.bin` (re-upload before each flash); battery firmware `/sdcard/AlphaII_BATTERY_fw.bin` (re-upload before each flash; must be exactly 45056 bytes / 0xB000, e.g. `battery-V2.3.bin`); Vosk models on the sdcard root; MNN models under `/sdcard/MNN/<model>/` (with `config.json`, `llm.mnn`, `llm.mnn.weight`).

## Layout

```
app/                         UI server, API, centres (com.open.alpha2)
  src/main/assets/web/       control panel, Blockly, api-client.js
  src/main/assets/semantic/  10 intent libraries
  src/main/cpp/              easyopus (Opus JNI) + alpha2mnn (MNN 3.6.2 source, MNN-LLM local LLM)
sdk-module/hardware-direct/  serial, LED/head-key JNI, .ubx player, gait, ONNX
openapi/                     OpenAPI / AsyncAPI / MCP specs
scripts/                     generators, checks, tests, ubx tools
installer/                   WebUSB web toolbox
docs/                        onnx-policy, local-llm, comparisons, legacy-beta3
```

Third-party notices: [THIRD-PARTY.md](THIRD-PARTY.md) (MNN Apache-2.0, runtime-downloaded MNN models).

## Known limitations

- Plain HTTP → browser microphone talk-back unavailable (robot mic listening works).
- Reboot resets the clock to 2002 (no RTC battery); set it for Xiaozhi/TLS.
- No servo current feedback; chest `cmd6` reads briefly relax the servo — use `servo/angle-restore`.
- After a chest firmware flash, power-cycle the robot; LED blue → red → green.
- Battery firmware flashing needs ≥50% battery and no power loss mid-flash; restart the robot if the version does not update afterwards.

License: GPL-3.0-only.
