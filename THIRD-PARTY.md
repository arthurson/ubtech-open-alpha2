# Third-party notices

Components bundled in the Open Alpha2 app (see also `installer/THIRD-PARTY.md` for the WebUSB toolbox):

| Component | Version | License | Source |
|---|---|---|---|
| llama.cpp (ggml + llama sources vendored under `app/src/main/cpp/llama/`) | b4667 | MIT (full text in `app/src/main/cpp/llama/LICENSE`) | https://github.com/ggml-org/llama.cpp/tree/b4667 |

Local modifications to the vendored llama.cpp sources for Android / NDK 21 compatibility:

- `src/llama-mmap.cpp`: `posix_fadvise` only on non-Android Linux; `posix_madvise` / NUMA hints disabled on Android.
- `ggml/src/ggml-backend-reg.cpp`: skip `<filesystem>` and dynamic backend scanning on Android (static CPU backend only).

## Runtime-downloaded model (not bundled in the APK)

- **SmolLM2-360M-Instruct-Q4_K_M-GGUF** — `SmolLM2-360M-Instruct-Q4_K_M.gguf` from `bartowski/SmolLM2-360M-Instruct-GGUF` at commit `7be6f65f1db715fe5dc5a4634c0d459b4eed42ec`.
  Base model: SmolLM2-360M-Instruct (Apache-2.0). The model file is downloaded on demand by the user and is not distributed with this repository or APK.
  Pinned SHA-256: `2fa3f013dcdd7b99f9b237717fa0b12d75bbb89984cc1274be1471a465bac9c2` (270590880 bytes).
