# Third-party notices

Components bundled in the Open Alpha2 app (see also `installer/THIRD-PARTY.md` for the WebUSB toolbox):

| Component | Version | License | Source |
|---|---|---|---|
| MNN / MNN-LLM (source under `app/src/main/cpp/mnn/`) | 3.6.2 | Apache-2.0 (full text in `app/src/main/cpp/mnn/LICENSE`) | https://github.com/alibaba/MNN/tree/3.6.2 |
| Vosk Android (`app/libs/vosk-android-*.aar`) | 0.3.75 | Apache-2.0 | https://github.com/alphacep/vosk-api |
| JNA (`app/libs/jna-*.aar`) | 5.13.0 | Apache-2.0 or LGPL-2.1-or-later | https://github.com/java-native-access/jna |
| libopus (prebuilt `libopus.so` and headers) | 1.6.1 | BSD-3-Clause | https://opus-codec.org/ |
| android-opus-codec JNI bridge (`easyopus.cpp`, `codec/`, `utils/`, `com/theeasiestway/opus/`) | not recorded | see upstream | https://github.com/theeasiestway/android-opus-codec |
| Blockly (`assets/web/blockly*_compressed.js`, `blockly_msg_*.js`, `media/`) | 13.2.0 | Apache-2.0 | https://github.com/google/blockly |
| Mozilla CA bundle (`resources/com/open/alpha2/cacert.pem`) | see file header | MPL-2.0 | https://curl.se/docs/caextract.html |

## Runtime-downloaded models (not bundled in the APK)

MNN models (for example `MNN-Pocket-0.3B-MNN` and `Qwen2.5-0.5B-Instruct-MNN` from `taobao-mnn` on Hugging Face) are downloaded on demand by the user and are not distributed with this repository or APK.

The MNN tree also vendors FlatBuffers, RapidJSON and `half`; license notes are in their headers and in `app/src/main/cpp/mnn/3rd_party/lic/`.

## Prebuilt native libraries without recorded provenance

The following files in `sdk-module/hardware-direct/src/main/jniLibs/armeabi-v7a/` are binary only. Their origin and license are not yet recorded in this repository, and the GPL-3.0 license of this project should not be assumed to cover them.

- `libserial_port.so`
- `libserial_port_2mic.so`
- `libhead_led.so`
- `libhead_key_mgr.so`
- `libNativeClassJni.so`
