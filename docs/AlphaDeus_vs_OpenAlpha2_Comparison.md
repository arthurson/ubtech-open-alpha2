# Alpha Deus Revival vs Open Alpha2

## Feature, Security, and Code-Completeness Comparison

**Prepared:** 2026-12-22  
**Local package:** `C:\Users\user\Desktop\alpha2\Program-Arthur\Program`  
**GitHub project:** `https://github.com/arthurson/ubtech-open-alpha2`  
**Analyzed revision:** `main` at commit `250a349`, beta 8.9, 2026-12-22 (released 2026-12-22)

> This is a static analysis based on the local installer, APK manifest, PDF manual, and the public GitHub source (`main` `250a349`), README, OpenAPI spec, CI workflows, and release metadata. No hardware-in-the-loop testing was performed for this comparison.  
> Legend: ✅ present/native · 🟡 partial/unverified · ❌ not found/not present · ❓ not documented/unclear

---

## 1. Executive Summary

These are **not two versions of the same project**. They solve the same problem in completely different ways.

| | Alpha Deus Revival | Open Alpha2 |
|---|---|---|
| What it is | A paid, closed-source Windows installer that roots the robot and installs a self-signed, smali-modified copy of UBTECH's official `com.ubtechinc.alpha2services` APK; not authorized or endorsed by UBTECH | An independent, open-source Android app (`com.open.alpha2`) that talks directly to the robot hardware |
| Installation | Windows admin + ADB root + `/system` remount + `services.jar` patch — required because the re-signed APK can no longer run as UID 1000 / `android.uid.system` | Single APK, ordinary `adb install`; or the browser-based **Open Alpha2 Toolbox** (WebUSB ADB, no root needed to install the app) |
| System changes | Yes: disables signature verification, system UID, persistent system app | No: normal sideloaded app, no root, no system partition changes |
| Control panel | Browser console on port 8080 (per installer) | Browser console on port 8888, 10 tabs plus Blockly and Swagger |
| Source code | Not included; paid closed binary APK (unofficial smali modification) + opaque `patcher.exe`; hidden or malicious behavior cannot be ruled out | Full Gradle project, GPL-3.0, 3 CI workflows, 25 Java test classes, OpenAPI 268 paths |
| Best for | Keeping the original UBTECH voice/behavior stack, Sleep/Wake, Virtual Input, simple local revival | Safe long-term use, API automation, Blockly, Xiaozhi AI, Lynx 5-mic and 2-mic/4.4 support, complete camera/music/power control |

**Bottom line:** Open Alpha2 is substantially more complete, more maintainable, and safer to install. Alpha Deus Revival remains useful only when you specifically need the original UBTECH service stack or a solution that actually rewrites `/system`, and you accept the risks of rooting, patching the system, and trusting an unauthorized closed binary whose hidden behavior cannot be verified. Its need to root the robot is a workaround for a problem of its own making: once the official APK is modified and re-signed, it can no longer run as UID 1000, so the installer disables signature verification instead of shipping a normal installable app. Because the APK and `patcher.exe` are opaque, malware cannot be ruled out. Open Alpha2 beta 8.9 ships with a **panel token enabled by default**, strict TLS for downloads, YouTube Music, object tracking, an album browser, per-servo enable/disable, ONNX policy playback (experimental), fall self-recovery (experimental), low-battery protection, and real shutdown/reboot (chest `0x02[00]`, `setprop sys.powerctl reboot`, which the author reports as hardware-verified). These features substantially narrow Alpha Deus's remaining advantages.

---

## 2. Scope and Evidence

### 2.1 Local package evidence

| Item | Finding |
|---|---|
| Installer | `install.bat`, titled **ALPHA DEUS REVIVAL - SYSTEM INSTALLER** |
| Install steps | `adb root`, `adb remount`, backup `/system/framework/services.jar`, apktool decompile, `patcher.exe`, rebuild, push patched JAR, uninstall UBTECH bloatware, push actions/Vosk, install three APKs, rewrite Wi-Fi config, reboot |
| Main APK | `APKs/output.apk` = `com.ubtechinc.alpha2services`, versionName `1.1.7.3`, versionCode `20`, `sharedUserId="android.uid.system"`, `persistent="true"`; self-signed with an individual certificate (not UBTECH's) — an unofficial smali-modified copy of UBTECH's official APK (the working folder also has extra `1.1`/`1.4` APKs and `alpha2-local.jks`) |
| Origin / authorization | Paid, third-party smali modification of UBTECH's official APK; re-signed by an individual; no evidence of UBTECH authorization or endorsement |
| Why root is needed | The re-signed APK cannot match UBTECH's signature, so Android will not grant it `android.uid.system` (UID 1000) or accept it as an update to the official app; the installer roots the robot, patches `services.jar` to disable signature checks, and pushes the APK as a system app |
| Malware risk | Closed APK and closed `patcher.exe` from an unauthorized third party; no source or reproducible build; malicious or undisclosed behavior cannot be ruled out |
| Other APKs | `alp.apk` = `com.ubtechinc.alphaenglishchat` 1.0.3; `googletts.apk` |
| Console | `install.bat` tells the user to open `http://<robot-ip>:8080` |
| Recovery | `Recovery.bat` restores `services.jar` from `/system/framework/services.jar.bak`, `saved/services.jar`, or `saved/lynx/services.jar` |
| Documentation | 8-page `Alpha Deus Manual and Release Notes.pdf` |
| Vendor website | `https://nexarobot.com.ar/` (Spanish) and `/indexen` (English): a personal "Nexa Robot" site by Sebastián Lozano; only the English page has a "Revive Your Own Robot / Request NEXA Software" section (Alpha 2 5-mic/Rockchip/Android 5.1 and Lynx; Android 4.4 explicitly unsupported); no software price, license, terms, privacy policy, refund, or UBTECH authorization/endorsement is shown |
| Request / activation | Request form posts to formsubmit.co → `krausernexa@gmail.com` and asks for name, email, robot model, serial number, Android version, and notes; `AlphaSN.zip` (3.98 MB) ships adb/fastboot and `Alphacheck.bat`, which only reads `ro.serialno` and `ro.build.version.release`, writes `AlphaDeus_Identity.txt`, and asks the user to send it to Sebastian for an "Alpha Deus Activation Key"; it does not verify chipset, mic count, or Lynx. The only bundled license file is Android platform-tools' Apache-2.0 NOTICE |
| Source code | None. Only batch/sh installer scripts and prebuilt binaries |
| License | The root `LICENSE` is the Oracle JDK 17 license, not a project license; the APK itself is a closed, paid modification of UBTECH's proprietary app with no visible redistribution authorization |
| Footprint | Original `Program-Arthur.zip` is about 441 MB (2,888 entries, about 671 MB uncompressed); the current working folder is about 3,054 files / 1.08 GB (including extra APKs and apktool `out`/`temp` artifacts). Includes JDK 17, platform-tools, apktool, smali/baksmali, d8, patcher, APKs, actions, Vosk model |
| Readable code | `install.bat` (355 lines), `Recovery.bat` (125 lines), `ForceFirstRun.bat` (53 lines), and `wifi_setup.sh` (33 lines): about 566 lines of batch/sh in total |
| Opaque code | `tools/patcher.exe` is a 6.3 MB closed binary |

### 2.2 GitHub evidence

| Item | Finding |
|---|---|
| Package | `com.open.alpha2` |
| Version | `beta 8.9`, versionCode 9 (latest release: beta 8.9, 2026-12-22; APK 6,283,334 bytes, about 6.0 MiB) |
| SDK | minSdk 19, targetSdk 22, compileSdk 25, armeabi-v7a; NDK `21.4.7075529`, CMake `3.10.2.4988404` |
| License | GPL-3.0-only |
| History | 264 commits; 18 GitHub releases (17 betas from beta 1 to beta 8.9, plus v352 chest firmware) |
| Repository size | About 61 MiB on GitHub API (62,838 KB); 349 files in the source archive |
| Community | 5 stars, 2 forks, 5 open issues (2026-12-22) |
| Java | 165 `.java` files, about 74,792 lines: app main 97 files / 59,273 lines; SDK main 32 / 7,819; SDK test 4 / 2,393; app test 23 / 4,690; e2e 9 / 617 |
| Web assets | 70 files, about 4.5 MB; 38 JS files / 31,196 lines; 2 CSS files / 4,137 lines; 3 HTML files / 2,191 lines |
| Python | 27 files, about 4,402 lines |
| API spec | `open-alpha2-openapi.yml` has **268 paths** (256 under `/api/*`, 5 under `/upload/*`, 4 under `/stream/*`, plus `/ws`, `/`, and `/blockly.html`) and 10,922 lines of YAML; AsyncAPI is 223 lines; `api-client.js` has 256 generated wrappers; `McpToolsGenerated.java` defines 35 MCP tools |
| Tests | 25 Java test classes (18 app unit, 4 SDK, 3 e2e) + 9 Python/JS test scripts; CI runs 6 of the Python runners |
| CI | `build-apk.yml`, `check-openapi.yml`, `pages-installer.yml` |
| Install tooling | `installer/index.html` = **Open Alpha2 Toolbox** (GitHub Pages `https://arthurson.github.io/ubtech-open-alpha2/`): installs the app, action pack, TTS, Vosk models, and policies over WebUSB ADB from a browser; also provides Wi-Fi management, scrcpy mirroring, logcat, and an ADB console |
| Documentation | English README and Traditional Chinese README (99 lines each, condensed), OpenAPI/AsyncAPI READMEs, `onnx-policy.md` (436 lines), Swagger `/docs`, `llms.txt`, `apis.yml`, comparison documents, legacy-beta3 documents |

---

## 3. Architecture

### 3.1 Alpha Deus Revival

```text
┌──────────────────────┐
│ Windows PC           │
│ install.bat          │
│ patcher.exe          │
└──────────┬───────────┘
           │ adb root / remount
           ▼
┌────────────────────────────────────┐
│ /system/framework/services.jar     │
│  + signature-verification patch    │
└──────────┬─────────────────────────┘
           │ install 3 APKs
           ▼
┌────────────────────────────────────┐
│ com.ubtechinc.alpha2services       │
│ 1.1.7.3                            │
│ system UID / persistent            │
│ + Vosk / OpenCV / original UBTECH  │
└──────────┬─────────────────────────┘
           │ /dev/ttyS1, /dev/ttyS3
           ▼
      Alpha2 hardware

[Browser :8080] ── HTTP ──> Alpha Deus web console
```

**Character:** keep the original UBTECH stack, patch it, and add features around it.

### 3.2 Open Alpha2

```text
[Browser :8888] ── HTTP / WebSocket ──> com.open.alpha2
                                           ├─ PanelAuth (token enabled by default)
                                           ├─ /dev/ttyS1, /dev/ttyS3 (Lynx 5-mic; 2-mic: ttySAC0/ttySAC1)
                                           ├─ Vosk / TTS / 10-language intents
                                           ├─ Xiaozhi / MCP 35 tools
                                           ├─ Blockly / OpenAPI / YouTube Music / ONNX policy
                                           ▼
                                      Alpha2 hardware

[Open Alpha2 Toolbox (WebUSB ADB)] ──> install APK/resources, scrcpy mirror, Wi-Fi, logcat
```

**Character:** a clean replacement app that directly controls the hardware and does not depend on UBTECH services; the companion Toolbox only uses ordinary ADB for installation and management and never patches `/system` or requires root.

---

## 4. Feature Comparison

### 4.1 Control panel, API, automation

| Feature | Alpha Deus Revival | Open Alpha2 | Notes |
|---|---|---|---|
| Browser control panel | ✅ 8080 | ✅ 8888, 10 tabs | Both are browser-based |
| Live updates | ❓ not documented | ✅ WebSocket `/ws` | Open has event push |
| UI languages | English / Spanish (PDF) | English + Traditional Chinese | Open documentation is bilingual |
| Blockly visual programming | ❌ not found | ✅ `/blockly.html`, 12 toolbox categories | Open only |
| Panel token authentication | ❌ not found | ✅ **enabled by default**: first launch auto-generates a 50-bit token (`XXXXX-XXXXX`) shown on the robot screen; protects all API/upload/stream/ws routes; changing/clearing requires the old token; per-IP throttling; can be disabled | |
| HTTP API documentation | ❌ not found | ✅ OpenAPI 268 paths + AsyncAPI + Swagger `/docs` | Open only |
| Typed JS client | ❌ | ✅ 256 wrappers | Generated from the spec |
| MCP tools | ❌ | ✅ 35 tools | For Xiaozhi AI; covers robot/sensors/camera/media |
| Event log | ❓ | ✅ permanent Event Log card | |
| Download manager | ❌ | ✅ `DownloadGate` + strict TLS + `SafeUnzip` | Vosk, action pack, TTS APK; TTS APK also has a pinned SHA-256 |
| OTA / self-update | ❌ | ❌ no in-app OTA; manual APK / GitHub release / CI artifact / Toolbox | Neither has real OTA |
| Installation difficulty | 🔴 Windows admin + ADB root + system patch | 🟢 single APK `adb install`, or Toolbox (WebUSB ADB) | Major difference |
| PC install tool | ✅ `install.bat` (modifies system) | ✅ `installer/index.html` **Open Alpha2 Toolbox** (Chromium WebUSB; installs app/resources, Wi-Fi, scrcpy mirror, logcat, ADB console) | Some Toolbox Wi-Fi management features need root; installing the app itself does not |

### 4.2 Motion, servos, LEDs

| Feature | Alpha Deus Revival | Open Alpha2 | Notes |
|---|---|---|---|
| `.ubx` action playback | ✅ | ✅ | Both use `/sdcard/actions` |
| Action categories / list | ✅ | ✅ five groups | |
| Playback speed | ❓ | ✅ 0.5–2.0x, servos and mp3 follow | |
| Action pack | ✅ installer pushes about 286 `.ubx` | ✅ about 254-action download pack (`actions.zip`) | Local set includes duplicates/unindexed files |
| IK actions | ❌ not found | ✅ squat, split, kick, side lunge, half squat, bent-arm reach, front/back split | Open only |
| Direct transition | ❌ | ✅ blend directly from the current pose | |
| ONNX policy playback | ❌ | 🟡 experimental: `policy/*`, ONNX MLP runtime, up to 8 policies / 16 MB preloaded; not verified on hardware; dry-run by default, real runs require sha256 and selftest | Open only |
| Gamepad / keyboard | ❌ not found | ✅ BT HID + browser Gamepad API | |
| Walk forward/backward | ✅ voice commands | ✅ hold-to-walk, 1.0–2.0x, 1500 ms lease, 300 ms minimum update interval; backward walking marked experimental | Safer on Open; stops automatically if the connection is lost |
| Turn / strafe | ✅ voice commands | 🟡 `.ubx` turn actions available; walk-follow turns left/right; no dedicated strafe API | |
| Emergency stop | ✅ | ✅ | |
| Sleep / wake | ✅ native system-level | 🟡 power-save mode only (chest `0x40[1,1]` crouches, lights off, playback stopped; not true Android sleep) | Alpha Deus still has an advantage |
| Reboot / shutdown | ✅ system UID and REBOOT permission | ✅ hardware-verified per author: shutdown sends chest `0x02[00]` + head `0x16[00]` and truly cuts power; reboot sends head `0x21[00]`, then app UID runs `setprop sys.powerctl reboot` to truly restart Android | Both can do it; Open needs no `/system` modification; reboot resets the clock to 2002 (no RTC battery) |
| Servo sliders | ✅ | ✅ 22 axes grouped | |
| Live angle read-back | ❓ | ✅ `servo/back-angle-all`, single-servo reads | |
| Trim / offset calibration | ❓ | ✅ backup/restore and factory-style calibration | |
| Servo ID change | ❓ | ✅ | |
| Servo firmware | ❓ | ✅ version query + single-servo flash (fixed 7,168 bytes) | |
| Per-servo enable/disable | ❓ | ✅ 22-axis enable mask; defaults 1–20 on, 21–22 off; disabling releases the servo first, then skips all TX/RX; persisted | Open only |
| Eye / LED control | ✅ Eye Color | ✅ head/eye/mouth presets and effects | |
| All lights off | ❓ | ✅ | |
| LED state polling / mute mirror | ❌ | ✅ 100 ms `led/state/get` | |
| Servo current feedback | ❌ | ❌ | Neither; Open documents the limitation |

### 4.3 Camera, speech, music

| Feature | Alpha Deus Revival | Open Alpha2 | Notes |
|---|---|---|---|
| Live camera | 🟡 latest photo only (Live Vision) | ✅ MJPEG stream | Open is much stronger |
| Photo capture / save | ✅ | ✅ (multiple resolutions/quality levels) | |
| Video recording | ❌ | ✅ 640×480 H.264 mp4 (30 fps, 2 Mbps, optional mic audio) | |
| Digital zoom / pan-tilt | ❌ | ✅ | |
| Browser mic listening | ❌ | ✅ `/stream/mic` | |
| Browser mic talk-back | ❌ | 🟡 API has `/upload/audio` (PCM upload), but `getUserMedia` is unavailable in browsers over plain HTTP; README lists this as a known limitation | |
| Face tracking | ✅ OpenCV | ✅ built-in FaceDetector | |
| Color / object tracking | ❌ | ✅ HSV largest blob + arbitrary object box-selection template tracking (ZSAD), optional walk-follow (head yaw/pitch + optional walking) | |
| Album | ❌ | ✅ `/sdcard/DCIM/Alpha2` listing, video thumbnails, sort/filter/group, multi-select delete, batch zip download (up to 100 files) | Open only |
| Remote TTS | ✅ English / Spanish | ✅ engine/language/voice, optional Vosk follow | |
| Offline ASR | ✅ Vosk | ✅ Vosk | Open's Vosk requires API 21+; unavailable on Android 4.4 2-mic |
| Wake word | ✅ local wake word | 🟡 Vosk auto-listen; no dedicated wake word documented | |
| Voice intents | ✅ 40+ English commands in PDF | ✅ 10 languages × 300 intent groups (86 action + 14 function + 200 chat = 3,000); includes voice commands for power save/shutdown/reboot | The 14 function intents include power control |
| Virtual input | ✅ inject fake voice commands | ✅ `speech/semantic_simulate` | |
| Memory Manager | ✅ SQL learned phrases/responses | ❌ not found | Alpha Deus only |
| Conversational AI | 🟡 original/offline TFLite | ✅ optional Xiaozhi AI + 35 MCP tools | |
| Music / radio | ✅ Radio | ✅ local music, YouTube Music (login-free InnerTube search/browse/play/download), radio-browser internet radio, 5-band + global EQ, spectrum, random motion, disco LED | YouTube Music needs network and TLS |
| Ringtones | ❓ | ✅ system/custom ringtones | |
| 5-band EQ | ❌ | ✅ 5-band presets + global gain (custom levels supported) | |
| Walkie-talkie audio upload | ❌ | 🟡 `/upload/audio` API; browser talk-back limited by plain HTTP | |

### 4.4 System, sensors, compatibility

| Feature | Alpha Deus Revival | Open Alpha2 | Notes |
|---|---|---|---|
| Wi-Fi toggle | ✅ voice | ✅ API / voice | |
| Bluetooth toggle | ✅ voice | ✅ API / gamepad | |
| Battery / device info | ❓ | ✅ chest MCU battery, Wi-Fi, BT, UUID, chest firmware, mic/battery version | Android `dumpsys battery` is a placeholder on Alpha2; Open reads chest 0x80 instead |
| Firmware information | ❓ | ✅ | |
| Robot ID change | ❓ | ✅ query / QR / EEPROM write | |
| Sonar | 🟡 long-press sensor toggle | ✅ live chart | |
| Accelerometer | 🟡 long-press sensor toggle | ✅ live chart + 4-direction tilt LED | |
| PIR | ❌ | ✅ alert with red LED and ringtone; PIR card hidden on 2-mic models | |
| Boot voice mode | ❌ | ✅ off / auto Xiaozhi / auto Vosk | |
| Low-battery protection | ❓ | ✅ ≤10% auto power save; ≤5% auto shutdown after debounce; restores on charge | Open only |
| Fall self-recovery | ❌ | 🟡 experimental `fall/*`, off by default; uses built-in BackStand/FrontStand; accelerometer axis mapping awaits hardware confirmation | Hang or support the robot before enabling |
| Android 5.1 | ✅ optimized | ✅ `alpha2_10005` Lynx 5-mic (Android 5.1.1) | |
| Android 4.4 | 🟡 PDF says manual adjustments may be needed; the vendor website explicitly says it WILL NOT run on Android 4.4 | ✅ `alpha2_10002` 2-mic (Android 4.4.2); ttySAC0/ttySAC1, 2-mic JNI library, hides PIR/chest-upgrade cards; Vosk unavailable | Website contradicts PDF; Open explicitly supports 4.4 |
| Lynx | ❓ Website claims support for Lynx alongside 5-mic Alpha 2, but gives no technical detail; the local package only bundles a Lynx `services.jar` recovery dump, the PDF warns some features may not work on Lynx, and the AlphaSN check tool does not detect Lynx — actual support unverified | ✅ full support for Lynx 5-mic (`alpha2_10005`, Android 5.1.1): automatic hardware detection, Lynx LED/head-key JNI, serial ports, and Lynx head-key handling | Open supports Lynx explicitly; Alpha Deus only makes an unverified website claim |
| ABI | ✅ armeabi-v7a | ✅ armeabi-v7a | |
| Root / system patch required | 🔴 yes | 🟢 no | Biggest safety difference |
| Reversibility | 🟡 `Recovery.bat`, but bootloop risk | 🟢 uninstall APK | |

### 4.5 Feature score by area

| Area | Alpha Deus Revival | Open Alpha2 |
|---|---:|---:|
| Control panel / API / automation | 4.0 | 10.0 |
| Motion and actions | 6.0 | 9.5 |
| Servo and LED | 5.0 | 9.5 |
| Camera | 4.0 | 10.0 |
| Speech and AI | 6.0 | 9.5 |
| Music and audio | 4.0 | 9.5 |
| Sensors | 3.0 | 9.0 |
| Hardware compatibility | 6.0 | 9.0 |
| Security | 2.0 | 7.5 |
| Code completeness | 1.0 | 9.5 |

> These scores are subjective, based on documented and discoverable features, not laboratory measurements.

---

## 5. Security Comparison

### 5.1 Security matrix

| Security item | Alpha Deus Revival | Open Alpha2 | Risk interpretation |
|---|---|---|---|
| Installation privilege | 🔴 Windows admin + `adb root` + `remount` | 🟢 ordinary APK install (`adb install` or Toolbox WebUSB ADB); installing the app itself needs no root | The local installer itself runs with high privilege |
| `/system` modification | 🔴 modifies `services.jar` | 🟢 none | Local can bootloop the robot |
| Signature spoofing | 🔴 installer explicitly labels it; needed because the modified APK is re-signed and otherwise cannot get UID 1000 / `android.uid.system` | 🟢 none | Android signature enforcement is weakened to make a self-created repack installable |
| Origin / authorization | 🔴 paid, closed-source smali modification of UBTECH's official APK; self-signed; no evidence of UBTECH authorization or endorsement | 🟡 independent community project, not UBTECH-endorsed, but public GPL-3.0 source, CI, and reproducible build | The local package has no trusted provenance |
| Malware / hidden behavior | 🔴 cannot be ruled out: closed APK + opaque `patcher.exe`, no source or reproducible build, yet runs as system UID with signature checks disabled | 🟡 auditable source and CI reduce hidden behavior, but 5 prebuilt `.so` files, AARs, and third-party Toolbox code remain | Unverifiable system-level code is the core trust problem |
| App identity | 🔴 `android.uid.system`, `persistent=true` | 🟢 ordinary UID | Local app effectively has system authority |
| Permission count | 🔴 40 unique permissions | 🟡 16 unique permissions | Local includes REBOOT, INSTALL_PACKAGES, DELETE_PACKAGES, INJECT_EVENTS, READ_CONTACTS, SEND_SMS, CALL_PHONE, MOUNT_UNMOUNT_FILESYSTEMS; Open's 16 include REBOOT (declared but not granted to an app UID), WRITE_SETTINGS, READ_PHONE_STATE, etc. |
| Exported components | 🟠 13: 6 services, 4 providers, 2 activities, 1 receiver | 🟢 1 exported receiver (`BootReceiver`) + launcher `MainActivity` | Local attack surface is much larger |
| Web authentication default | 🔴 no token/login documented | 🟢 **enabled by default**: first launch auto-generates a 50-bit token and shows it on the robot screen; only user-initiated clearing disables it | Local console on 8080 has no authentication; Open is locked by default |
| Authentication implementation | ❓ cannot inspect | 🟢 constant-time compare, SecureRandom 50-bit token (`XXXXX-XXXXX`), 8–64 character format, `Authorization: Bearer` primary / `panel_token` query fallback, old token required to change/clear, fail-closed, per-IP throttling (10 free failures, then 5 s exponential lock up to 60 s), log redaction | Open is well designed; token is stored in plaintext SharedPreferences, and query fallback can still leak in URLs |
| Panel TLS | ❓ not documented | 🔴 plain HTTP, no TLS | Token and screen contents can be sniffed on the LAN |
| Outbound TLS | ❓ original libraries unknown | 🟠 Xiaozhi OTA/WebSocket still use `XiaozhiTrustAllSsl` (accepts any certificate/hostname); other downloads (action pack, TTS APK, Vosk), YouTube Music, and camera vision upload now use `BundledCaSsl` (system CAs ∪ bundled Mozilla CAs, strict hostname verification) + `SecureDownload` (HTTPS/443, host allowlist, max 5 redirects); TTS APK also has a pinned SHA-256 | MITM risk is now narrowed to Xiaozhi paths; avoid Xiaozhi on untrusted networks |
| Camera/mic exposure | 🟠 Live Vision; mic behavior unclear | 🟢/🟡 MJPEG + mic stream; default token protects `/stream/*` and `/ws`; clearing the token opens them | Safer by default, but still trusted-LAN only |
| Firmware upload/flash | ❓ original feature not listed | 🟠 chest/servo upload and flash; token-gated; chest accepts only a small app-only image (1..114,688 bytes, multiple of 4), servo is fixed at 7,168 bytes; a fresh upload is required before each flash | If the token leaks or is disabled, LAN users can attack |
| Cloud/privacy | 🟠 original iflytek/Nuance/XMPP components remain; service config points to 127.0.0.1; SQL memory; `pkcs8_rsa_private_key.pem` in assets | 🟡 optional Xiaozhi cloud; Vosk offline; mic streaming; YouTube Music/internet radio/downloads connect outbound | Local carries more legacy material; Open makes normal outbound connections when network features are used |
| Data at rest | 🟠 SQL learned phrases, actions, settings; no encryption found | 🟡 photos/videos/SharedPreferences (including panel token)/YouTube Music cache; no at-rest encryption found | Neither provides at-rest encryption |
| Supply chain | 🔴 paid unauthorized repack of UBTECH's official APK (smali edited, self-signed) + closed `patcher.exe` + prebuilt APK + closed original libraries; malware cannot be excluded | 🟡 public GPL-3.0 source with CI, but 5 prebuilt `.so` files remain (head_led, head_key_mgr, serial_port, serial_port_2mic, NativeClassJni), plus Vosk/JNA AARs, a public debug keystore, and third-party WebUSB ADB/scrcpy server embedded in Toolbox | Local is not auditable; Open is mostly auditable but not fully source-built |
| Update mechanism | 🔴 no version history or update channel | 🟡 GitHub releases (18 total, beta 1 to beta 8.9) + CI artifact + manual Toolbox install; no in-app OTA | Local requires reinstall |
| Recovery | 🟠 `Recovery.bat`, but bootloop/calibration risk | 🟢 uninstall APK | Open is more reversible |
| Network exposure | 🟠 console on 8080, LAN-wide by default | 🟡 console on 8888 over plain HTTP; panel token protects APIs by default, but static pages/specs are public; API sends CORS `*` | Never expose either to the internet; never clear Open's token |
| Auditability | 🔴 binary only; paid unofficial repack with unknown extra changes; you cannot verify whether it is safe | 🟢 GPL-3.0 source | Largest code-security difference |

### 5.2 Top security risks

#### Alpha Deus Revival

1. **Unauthorized paid repack; malware cannot be ruled out.** It is a closed, smali-modified copy of UBTECH's official APK, re-signed and distributed without UBTECH's authorization or endorsement. There is no source, no reproducible build, and no way to know everything the seller changed; hidden or malicious behavior cannot be excluded.
2. **Root + signature spoofing + system UID is a workaround for a self-created problem.** Re-signing breaks UBTECH's signature, so Android will not grant `android.uid.system` (UID 1000) or accept the APK as an update to the official app. Instead of using a normal app-level install, the installer roots the robot, patches `services.jar` to disable signature verification, and pushes the APK as a system app. A compromise affects the whole Android system, not just the robot app.
3. **40 permissions and 13 exported components.** The app requests far more than robot control needs, including package installation, event injection, contacts, SMS, phone calls, and filesystem mounting.
4. **Console on 8080 with no documented authentication or TLS.** Anyone on the same LAN may be able to control the robot; the PDF has no security model.
5. **Private-key material in APK assets.** `pkcs8_rsa_private_key.pem` is present in the APK. Treat the whole package as sensitive binary material.

#### Open Alpha2

1. **Plain HTTP, no TLS.** Even with the panel token enabled by default, the token and screen contents travel in clear text and can be sniffed on the LAN. The official documentation says trusted LAN only; never expose port 8888 to the internet.
2. **Xiaozhi OTA/WebSocket still trust all SSL.** `XiaozhiTrustAllSsl` is no longer used by the downloaders (action pack/APK/Vosk now use strict TLS), but the two Xiaozhi connections still accept any certificate/hostname. On untrusted networks they can be MITM'd for tokens/voice.
3. **Token management still has edge cases.** The token is stored in plaintext SharedPreferences; the `?panel_token=` query fallback can appear in URLs/browser history; the user can clear the token and disable authentication; static pages and specs are always public; API responses send CORS `*`. The default 50-bit token plus per-IP throttling makes online brute force impractical, but physical/root access can read the token.
4. **Firmware/servo flashing.** There is a token and size gate (chest ≤114,688 bytes app-only; servo 7,168 bytes), but if the token leaks or is disabled, LAN users can upload and flash high-risk firmware.
5. **Experimental features carry physical-safety risk.** ONNX policy real runs (dry-run by default), fall self-recovery (off by default), and backward walking are not verified on hardware; misuse can make the robot lose balance or move unexpectedly. Keep someone supervising.
6. **Beta + single maintainer + debug keystore + prebuilt binaries.** CI publishes a debug APK, not a production release. Five prebuilt `.so` files, Vosk/JNA AARs, and the scrcpy server embedded in Toolbox remain; long-term security and supply-chain support are on you.

### 5.3 Complete list of dangers in the Alpha Deus APK

This list covers every material risk found in the APK, installer, and distribution channel; most apply to the robot, and the Windows installer risks also apply to your PC.

**A. Trust, legality, and malware**

- **Unauthorized paid repack of UBTECH's APK.** It is a modified copy of UBTECH's proprietary `com.ubtechinc.alpha2services`, edited at the smali level and re-signed with an individual certificate (not UBTECH's), distributed without evidence of UBTECH authorization, endorsement, or redistribution license. There is no source code, project license, terms of service, privacy policy, refund, or security contact; the only channel is a personal website form that posts to a personal Gmail address. The only bundled license file is Android platform-tools' Apache-2.0 NOTICE, not a license for this software.
- **Malware or backdoors cannot be ruled out.** `output.apk` and the 6.3 MB `patcher.exe` are closed binaries with no reproducible build. The app runs as UID 1000 (`android.uid.system`) with signature verification disabled, so it could read or transmit any robot data, install or remove apps, run shell commands, inject input, modify system files, or brick the robot — and no user can audit it. An activation key checks only serial/Android version and proves nothing about safety.
- **Opaque Windows Administrator executable.** `install.bat` requires Windows Administrator and runs `patcher.exe` (closed, unknown behavior) on the PC, modifies Wi-Fi settings, rewrites system packages, and uses PowerShell/adb. A malicious or tampered package could steal data or install malware on the PC too.
- **Hardware gating and activation are ineffective.** The website says the software is only for 5-mic/Rockchip/Android 5.1 and Lynx and not Android 4.4, but `AlphaSN.zip` (`Alphacheck.bat`) only reads `ro.serialno` and `ro.build.version.release`; it cannot detect chipset, mic count, or Lynx. A wrong model or firmware image can be requested and installed, which may brick the robot. The serial number and Android version are sent to the seller's Gmail.
- **No updates, no accountability.** One individual in Buenos Aires is the seller, maintainer, activation service, and support; there is no company, security team, SLA, or update channel. If the seller disappears, activation, support, and recovery disappear too. Android 5.1.1 (and 4.4.2) are long past end-of-life.

**B. Root, system modification, and loss of Android security**

- **Root + `/system/framework/services.jar` replacement.** The installer performs `adb root`, `adb remount`, decompiles the live `services.jar`, runs the opaque patcher, rebuilds, and overwrites `/system/framework/services.jar`. An error, interrupted transfer, wrong dump, or power loss can bootloop or brick the robot; official OTA/system updates can be broken.
- **System-wide signature-verification bypass.** Re-signing broke UBTECH's signature, so the APK cannot obtain `android.uid.system` (UID 1000) normally. Instead of shipping a normal app, the patched `services.jar` disables signature checks globally. This weakens Android's trust model for every app and opens the door to other re-signed/spoofed system packages, not just this APK.
- **System UID and `persistent=true`.** The app has full system authority and restarts automatically; normal uninstall is not possible without undoing the system modification. Any bug or malicious code has whole-system reach.
- **40 permissions, including highly dangerous ones.** `INSTALL_PACKAGES`, `DELETE_PACKAGES`, `INJECT_EVENTS`, `ACCESS_INPUT_FLINGER`, `INTERACT_ACROSS_USERS_FULL`, `MOUNT_UNMOUNT_FILESYSTEMS`, `DEVICE_POWER`, `REBOOT`, `CALL_PHONE`, `SEND_SMS`, `READ_CONTACTS`, `WRITE_CONTACTS`, `READ_HISTORY_BOOKMARKS`, `ACCESS_FINE_LOCATION`, `RECORD_AUDIO`, `CAMERA`, `WRITE_SETTINGS`, `SET_TIME`, `SET_TIME_ZONE`, `HARDWARE_TEST`, plus network, storage, Bluetooth, and Wi-Fi permissions. This goes far beyond controlling a robot.
- **13 exported components.** 6 services, 4 providers, 2 activities, and 1 receiver are exported; other apps on the robot can invoke them, widening the attack surface for data leaks, service abuse, or unauthenticated control.
- **Private key and legacy data on the device.** `pkcs8_rsa_private_key.pem` is shipped in the APK assets; anyone with the APK has it. Learned phrases/responses (SQL memory), action files, settings, and logs are not encrypted; legacy iFlytek/Nuance/XMPP components remain with unclear network behavior.
- **Fragile recovery.** `Recovery.bat` depends on an existing backup (`/system/framework/services.jar.bak`, `saved/services.jar`, or `saved/lynx/services.jar`) and working ADB/root; a wrong or mismatched dump, failed ADB, or existing bootloop can leave the robot unrecoverable.

**C. Network, privacy, and physical safety**

- **Unauthenticated HTTP console on port 8080.** No login, token, TLS, or security model is documented; anyone on the same LAN can open the console and control the robot, view Live Vision images, play audio, move/servo/kick, or trigger system functions. Credentials and screen data travel in clear text on the LAN.
- **Camera, microphone, and robot data exposure.** The app has camera, microphone, wake-word/offline speech, contacts/SMS/call permissions, and network access; with system UID and no authentication or audit trail, a LAN attacker or hidden code could observe or exfiltrate what the robot sees and hears. No privacy policy exists.
- **Physical safety and property risk.** The app can command walking, 22 servos, actions, and reboots as system UID; an unauthenticated LAN user or malicious code can make the robot move suddenly, fall, collide, damage servos, or hurt someone nearby. The website itself puts personalized requests "under your own responsibility" and has no safety model or authentication.
- **Credential handling on the Windows PC.** `install.bat` pulls `/data/misc/wifi/wpa_supplicant.conf` (plaintext Wi-Fi PSK) to the PC, writes `temp_wpa.conf`/`clean_wpa.conf` with the SSID and password in plaintext, and pushes the rewritten config back; temp files are deleted only on the normal completion path. A crash leaves Wi-Fi credentials on disk; the installer also rewrites Wi-Fi settings and uninstalls UBTECH packages.
- **Extra artifacts and unclear build provenance.** The working folder contains multiple extra APKs (`1.1`, `1.4`), `alpha2-local.jks`, apktool `out`/`temp` dumps, and the opaque patcher; users cannot tell which build is official, modified, or safe, and the seller provides only a manually issued activation key, not a signed build.

### 5.4 Hardening checklist

#### If you keep Alpha Deus Revival

- Keep the robot on an isolated, trusted LAN. Never expose port 8080 to the internet.
- Keep the original `services.jar` backup and a working ADB connection before changing anything.
- Do not install untrusted APKs or run `patcher.exe` from an unknown source.
- Assume the app can do anything a system-UID process can do, including reading data, installing APKs, and running hidden code; because the APK and patcher are closed, malware cannot be ruled out. If you do not trust the seller, do not install it — there is no sandboxed way to "try" it on the robot.
- Do not treat paying for the package or the seller's reputation as a security guarantee; UBTECH has not authorized or endorsed this repack.
- Treat the package as containing sensitive key material; do not redistribute it casually.
- Avoid using the robot for private conversations if the microphone/camera console is reachable by others.

#### If you use Open Alpha2

- **Keep the default panel token.** On first launch, note the `XXXXX-XXXXX` shown on the robot screen; you can replace it in the Experiment tab with a longer custom token (8–64 characters). Do not clear it.
- Prefer the `Authorization: Bearer` header; avoid putting `?panel_token=` in URLs (especially screenshots or shared links).
- Never expose port 8888 to the internet; use it only on a trusted LAN.
- Avoid Xiaozhi on untrusted networks (OTA/WebSocket trust-all). Downloads now use strict TLS, but a trusted network is still recommended.
- Use only official GitHub releases/CI artifacts/the official Toolbox (GitHub Pages); read the source before installing, or build it yourself if in doubt.
- Avoid sharing the panel when camera/mic are not needed, and do not disable the token.
- Experimental ONNX policy/fall self-recovery/backward walking: hang or support the robot during testing, and keep dry-run/off until verified.
- After flashing chest firmware, fully power-cycle the robot (power LED blue → red → green); back up before updating.
- Disable USB debugging/revoke ADB authorizations when not using ADB; Toolbox Wi-Fi configuration features request root.

---

## 6. Code Completeness and Engineering Quality

### 6.1 Quantitative comparison

| Metric | Alpha Deus Revival | Open Alpha2 |
|---|---|---|
| App source code available | ❌ none | ✅ 165 Java files, about 74,792 lines (app main 97 / 59,273; SDK main 32 / 7,819; SDK test 4 / 2,393; app unit 23 / 4,690; e2e 9 / 617) |
| Web frontend source | ❌ prebuilt APK only | ✅ 70 web assets, about 4.5 MB; 38 JS files / 31,196 lines JS; 2 CSS / 4,137 lines; 3 HTML / 2,191 lines |
| Build system | ❌ batch + apktool + patcher | ✅ Gradle 7.0, AGP 4.2.2, JDK 11, compileSdk 25, pinned NDK `21.4.7075529` / CMake `3.10.2.4988404` |
| Reproducible APK build | ❌ cannot rebuild `output.apk` from the folder | ✅ `./gradlew assembleDebug --offline`; CI also builds (run `clean assembleDebug` before shipping) |
| API specification | ❌ none | ✅ OpenAPI 268 paths, 10,922-line YAML; AsyncAPI 223 lines; 256 generated wrappers; 35 MCP tools; MCP sync |
| Tests | ❌ none | ✅ 25 Java test classes (18 app unit + 4 SDK + 3 e2e) + 9 Python/JS test scripts; CI runs 6 Python runners |
| CI | ❌ none | ✅ 3 workflows: `build-apk`, `check-openapi`, `pages-installer` |
| Documentation | 🟡 8-page PDF manual | ✅ 99-line English README + 99-line Traditional Chinese README (condensed) + OpenAPI/AsyncAPI READMEs + 436-line `onnx-policy.md` + OpenAPI + Swagger + `llms.txt` |
| Version control | ❌ no git/version history | ✅ GitHub, 264 commits, beta 1 to beta 8.9 (17 beta releases + v352) |
| Origin / authorization | ❌ paid, closed-source smali modification of UBTECH's official APK; self-signed; no evidence of UBTECH authorization or endorsement | ✅ independent open-source project under GPL-3.0; not UBTECH-endorsed, but source is public and buildable |
| License | ❌ root `LICENSE` is the Oracle JDK license; the closed APK is an unauthorized repack of UBTECH's proprietary app with no project license | ✅ GPL-3.0-only |
| Release artifact | Three APKs, about 80 MB total | One APK, beta 8.9 about 6.0 MiB (6,283,334 bytes); GitHub release/CI artifact/Toolbox |
| Binary transparency | 🔴 paid unofficial repack; opaque `patcher.exe`, prebuilt APK, closed libs; possible malware cannot be checked | 🟡 source public, but 5 prebuilt `.so` files, Vosk/JNA AARs, public debug keystore, and scrcpy server embedded in Toolbox remain |
| Comments/readability | ❌ no source to read | ✅ heavily commented, clear class responsibilities |
| Documentation accuracy | 🟡 PDF only, no API docs | 🟡 main README is mostly accurate; `openapi/README.md` still says 228 wrappers (actual 256); spec's `x-generated` date is still 2026-11-01 (minor drift) |
| Test coverage | ❌ none | 🟡 unit/static checks/e2e exist; no coverage number; hardware-in-the-loop is manual |
| Hardware validation | 🟡 PDF says 5.1 optimized; 4.4 may need manual work | 🟡 beta; Lynx 5-mic is the primary target; 2-mic support, ONNX policy, fall recovery, and backward walking are partly unverified on hardware |
| Maintainer / bus factor | ❌ unknown, no public repo | 🟡 one maintainer, small community (5 stars, 2 forks, 5 open issues, 2026-12-22) |
| Feature completeness | 🟡 complete within its narrow scope | ✅ broad, but still beta with known limitations |

### 6.2 Code-completeness scorecard

| Dimension | Alpha Deus Revival | Open Alpha2 |
|---|---:|---:|
| Source available | 0 / 5 | 5 / 5 |
| Reproducible build | 0 / 5 | 5 / 5 |
| Tests | 0 / 5 | 4 / 5 |
| Documentation | 2 / 5 | 5 / 5 |
| API/specification | 0 / 5 | 5 / 5 |
| CI/version control | 0 / 5 | 5 / 5 |
| **Total** | **2 / 30** | **29 / 30** |

> Alpha Deus earns its two points for readable installer scripts and a basic PDF manual. The app itself remains an unreproducible binary.

### 6.3 Reproducibility details

**Alpha Deus Revival**

- The folder contains no Java/Kotlin source, no Gradle project, no resources, and no build scripts for the APK.
- `output.apk` is a prebuilt, paid, unofficially modified build of UBTECH's official `com.ubtechinc.alpha2services` APK (smali edited) and is re-signed with the seller's own certificate; it is not authorized or endorsed by UBTECH.
- Because the signature no longer matches UBTECH's, the APK cannot be installed normally as UID 1000 (`android.uid.system`); the installer instead roots the robot and patches `services.jar` to bypass signature verification. This works around a trust problem created by repackaging the vendor APK, and it leaves unauditable closed code running with system authority (malware cannot be ruled out).
- `patcher.exe` performs an unknown transformation on `services.jar`; its behavior cannot be reviewed from source.
- The only reproducible part is the installer workflow itself, which is readable batch/sh.

**Open Alpha2**

- Full Android project with `app/` and `sdk-module/hardware-direct/`.
- Pinned toolchain: Temurin JDK 11, Gradle 7.0, AGP 4.2.2, compileSdk 25, NDK `21.4.7075529`, CMake `3.10.2.4988404`.
- Offline build is supported because Vosk and JNA AARs are vendored under `app/libs`.
- The debug keystore is committed and non-secret, so the produced APK is debug-signed; incremental builds can bloat the APK, so run `clean assembleDebug` before shipping.
- Prebuilt native libraries: `libhead_led.so`, `libhead_key_mgr.so`, `libserial_port.so`, `libserial_port_2mic.so`, and `libNativeClassJni.so` remain binary; `libeasyopus.so` is built from source via CMake (linking a prebuilt `libopus.so`).
- CI produces an artifact, but there is no production signing/provenance pipeline.
- Toolbox (`installer/index.html`) is a single HTML file embedding Tango ADB (WebUSB), the scrcpy-server 3.3.1 binary, and fflate; `pages-installer.yml` mirrors it, along with release files and Vosk models, to GitHub Pages.

---

## 7. Unique Strengths

### Alpha Deus Revival

- **Memory Manager**: SQL database of learned phrases and responses, editable from the web console.
- **Virtual Input**: inject fake voice commands for testing or noisy environments.
- **Sleep/wake**: native system-level sleep and wake (Open Alpha2 only has a power-save mode, not true Android sleep).
- **System UID/persistent identity**: full system-level authority (only achievable here by disabling signature verification for an unauthorized repack, which is also a major security risk).
- **Original UBTECH voice/behavior stack**: iflytek/Nuance/XMPP components and the original action engine remain present.
- **Bundled offline resources**: Vosk model, about 286 `.ubx` files, and Google TTS installed in one pass.

### Open Alpha2

- **Native Lynx 5-mic support**: explicit `alpha2_10005` (Lynx, Android 5.1.1) hardware detection with Lynx-specific LED/head-key JNI, serial ports, and head-key handling, alongside `alpha2_10002` 2-mic (Android 4.4.2).
- **Complete HTTP/WebSocket API**: 268 paths, Swagger, AsyncAPI, 256 typed wrappers, 35 MCP tools.
- **Blockly**: visual programming with 12 toolbox categories, English and Traditional Chinese.
- **Xiaozhi AI + 35 MCP tools**: optional cloud AI plus local Vosk; tools cover robot/sensors/camera/media.
- **Gamepad/keyboard mapping**: BT HID and browser Gamepad API.
- **IK actions + direct transition**: squat, split, kick, side lunge, half squat, bent-arm reach, front/back split.
- **Hold-to-walk**: forward/backward, 1.0–2.0x speed, 1500 ms lease heartbeat, automatic stop on lost connection; backward walking is experimental.
- **Tracking + walk-follow**: face, HSV color, and arbitrary-object template tracking; optional walking follow that stops on a fall.
- **Complete camera pipeline**: MJPEG, recording, zoom, pan-tilt, mic listening, face/colour/object tracking, walk-follow; album with video thumbnails, sort/filter/group, multi-select delete, and zip download.
- **Complete music pipeline**: local music, YouTube Music, radio-browser radio, 5-band + global EQ, spectrum, random motion, disco LED, and ringtones.
- **Complete servo pipeline**: 22 axes, read-back, trim/offset backup and restore, ID change, firmware version + flash, calibration, per-axis enable/disable, and IK.
- **Power control**: power-save mode, real shutdown, real reboot, low-battery protection; controllable from the panel, API, voice, and MCP.
- **Panel token enabled by default**: first-launch token shown on the robot screen, constant-time comparison, per-IP throttling, old token required to change/clear, log redaction.
- **Download security**: strict TLS (system + Mozilla CAs), host allowlist/redirect limit, zip-slip/size limits, pinned SHA-256 for the TTS APK.
- **Open Alpha2 Toolbox**: browser WebUSB ADB installer for app/resources, Wi-Fi management, scrcpy mirroring, logcat, and ADB console.
- **Experimental features**: ONNX policy playback (dry-run by default), fall self-recovery (off by default), backward walking.
- **Auditable, buildable, testable source.**

---

## 8. Decision Guide

### Choose Open Alpha2 if you want

- Safety and reversibility: no root, no system patch, uninstallable.
- A complete API, Blockly, Xiaozhi AI, gamepad, IK, video recording, YouTube Music, EQ, and power control.
- Explicit support for Lynx 5-mic (Android 5.1.1) and 2-mic (Android 4.4.2), noting Vosk is unavailable on 4.4.
- Source code you can audit, build, and modify.
- Keep the default panel token and stay on a trusted LAN.

### Choose Alpha Deus Revival if you want

- The original UBTECH voice/behavior stack and Memory Manager.
- Native Sleep/Wake, Virtual Input, and full system UID privileges.
- You already have the installer and accept the modification risk.
- You do not need newer capabilities such as API, Blockly, gamepad, IK, or recording.
- You are willing to accept bootloop, system-patch, signature-bypass, no-source, and malware risks from running an unauthorized closed repack as system UID.

### Operational notes

1. **Do not run both at the same time.** Both directly or indirectly use the same serial ports (`/dev/ttyS1`, `/dev/ttyS3`) and can conflict.
2. **Before moving to Open Alpha2**, back up `/sdcard/actions` and the Vosk model. Open Alpha2 can read `.ubx` files, but action metadata and category mapping may not match.
3. **Before removing Alpha Deus**, verify that `Recovery.bat` can restore `services.jar`, and keep `saved/services.jar` and `saved/lynx/services.jar`.
4. **Keep Open Alpha2's panel token** (enabled by default); use the `Authorization: Bearer` header and avoid putting `panel_token` in URLs; never expose port 8888 to the internet; avoid Xiaozhi features on untrusted networks.
5. **Keep Alpha Deus on an isolated LAN**; its 8080 console has no documented authentication or TLS, its system privileges are very broad, and as an unauthorized closed repack its hidden behavior (including malware) cannot be ruled out. If you do not trust the seller, do not install it.
6. **Open Alpha2 reboot resets the clock to 2002** (no RTC battery); set the clock before using Xiaozhi/TLS downloads.
7. **Supervise experimental features:** test ONNX policy real runs, fall self-recovery, and backward walking with the robot suspended or supported; keep dry-run/off until verified.
8. **After flashing chest firmware, fully power-cycle the robot** (power LED blue → red → green; steady green means done). Rebooting Android alone does not apply it.

---

## 9. Final Scorecard

| Question | Answer |
|---|---|
| Which has more features? | **Open Alpha2** by a wide margin, especially API, Blockly, gamepad, IK, camera, music, servo, and power control. |
| Which is safer? | **Open Alpha2**, because it does not modify the system, does not require root, has fewer permissions, is uninstallable, enables the panel token by default, and uses strict TLS for downloads. It still has plain HTTP, Xiaozhi trust-all SSL, debug signing, and prebuilt `.so` caveats. |
| Which has more complete code? | **Open Alpha2**: 165 Java files / 74,792 lines, 268 API paths, 25 Java test classes + 9 test scripts, 3 CI workflows, GPL-3.0. Alpha Deus has only binaries plus about 566 lines of installer scripts. |
| Which is more trustworthy? | **Open Alpha2** — public GPL-3.0 source, CI, and a reproducible build. Alpha Deus Revival is a paid, unauthorized smali-modified copy of UBTECH's official APK, re-signed and run as system UID by disabling signature verification; with closed binaries and patcher, malware cannot be ruled out. |
| Which is better for long-term use? | **Open Alpha2**, provided you keep the panel token, stay on a trusted LAN, and accept beta risk. |
| Which preserves the original robot behavior? | **Alpha Deus Revival**, but with system-patch, security, and no-source risks. |
| Which is better for Lynx? | **Open Alpha2** — it fully supports Lynx 5-mic (`alpha2_10005`, Android 5.1.1) with hardware detection and Lynx-specific LED/head-key/serial handling. Alpha Deus Revival only bundles a Lynx `services.jar` dump and its manual warns some features may not work on Lynx; actual support is unknown. |

### Weighted summary

| Metric | Weight | Alpha Deus Revival | Open Alpha2 |
|---|---:|---:|---:|
| Feature breadth | 30% | 6.0 | 9.5 |
| Security | 25% | 2.0 | 7.5 |
| Code completeness | 20% | 1.0 | 9.5 |
| Installation ease | 10% | 3.0 | 9.5 |
| Hardware compatibility | 10% | 6.0 | 9.0 |
| Maintainability | 5% | 1.0 | 9.5 |
| **Weighted total** | **100%** | **~3.5 / 10** | **~9.0 / 10** |

---

## 10. Bottom Line

**Open Alpha2 is the stronger project overall.** It is a real Android application with a full source tree, a 268-path documented API, 256 typed wrappers, 35 MCP tools, automated builds, 25 Java test classes + 9 test scripts, 3 CI workflows, and a much smaller system footprint. Beta 8.9 enables the panel token by default, uses strict TLS for downloads, and adds power control, YouTube Music, object tracking, an album browser, and per-servo enable/disable. Its main weaknesses are that it is still beta, uses plain HTTP only (token in clear text), still uses trust-all SSL for Xiaozhi OTA/WebSocket, ships a debug-signed APK with prebuilt `.so` files, and has some experimental features not yet verified on hardware.

**Alpha Deus Revival is a paid, unauthorized smali-modified repack of UBTECH's official APK wrapped in a system-modification installer, not a maintainable application project.** It can be useful for preserving original UBTECH behavior, Sleep/Wake, Memory Manager, or Virtual Input, but its need to root the robot comes from its own re-signing: the modified APK can no longer run as UID 1000, so it disables signature verification instead of shipping a normal installable app. It runs with system UID, ships without source code, and its closed APK and patcher mean hidden or malicious behavior cannot be ruled out. Treat it as a high-risk, closed binary distribution from an untrusted supply chain rather than a platform to build on.

---

### Scoring rationale

- **Feature breadth** measures how many documented robot capabilities are exposed through the app.
- **Security** considers installation privilege, system modification, permission scope, network authentication, transport security, supply chain/provenance, authorization, auditability (including malware risk), and reversibility.
- **Code completeness** considers source availability, build reproducibility, API specification, tests, CI, documentation, version control, and licensing.
- **Installation ease** measures the number of steps, required privileges, and risk of bricking.
- **Hardware compatibility** considers documented Android versions, microphone variants, Lynx support, and ABI coverage.
- **Maintainability** considers source structure, tests, CI, documentation, release cadence, and bus factor.

These scores are comparative and subjective. They are intended to support a decision, not to replace a hardware security review.
