# MNN 3.6.2 (vendored source, armeabi-v7a CPU-only)

- Source: https://github.com/alibaba/MNN tag `3.6.2`
  (commit `498882a2781b4a0385e3dcd0042c751cf8708143`), Apache-2.0 (see `LICENSE`)
- Built from source by `app/src/main/cpp/CMakeLists.txt` (`add_subdirectory(mnn)`)
  for `armeabi-v7a`, CPU only, API 19+ toolchain (loaded at runtime on API 21+).
- Kept from the upstream tree:
  - `include/`, `cmake/`, `schema/` (`current/` generated headers + `default/` `.fbs`),
    `express/`, `source/{core,geometry,shape,math,cv,utils}`,
    `source/backend/cpu/` (only arm32/NEON + generic CPU ops; no arm64/ARM82/BF16),
  - `transformers/llm/engine/{CMakeLists.txt,include,src}` (the `llm` target),
  - `tools/cpp/ExprDebug.hpp` (included by `llm.cpp`),
  - `3rd_party/{half,rapidjson,lic}` and `3rd_party/flatbuffers/include/` + `LICENSE.txt`.
- Removed from the upstream tree: apps, tests, benchmarks, LLM demos, converter/protobuf,
  diffusion, audio/OpenCV helpers, flatbuffers src/tests/samples/docs/grpc, `imageHelper`
  (stb, unused without OpenCV), `httplib.h` (LLM HTTP download off), unused generated
  `TrainInfo_generated.h`, and GPU/NPU backends (CUDA, OpenCL, Vulkan, Metal, CoreML, ...).
- MNN build options (CPU only, LLM on, demos/tests/tools/GPU off, no HTTP resource
  download) are set in `app/src/main/cpp/CMakeLists.txt`.
- Local CMake edits (all just trim unused build paths for this app):
  - `CMakeLists.txt`: `MNN_ANDROID_COPY_HEADERS` option (default OFF) skips the
    POST_BUILD header-copy chain, which exceeds cmd.exe's 8191-char limit on Windows;
    `tools/audio` / `tools/converter` subdirectories are only added when their
    features are enabled.
  - `transformers/llm/engine/CMakeLists.txt`: removed the unconditional
    `apply_template` demo executable target.
