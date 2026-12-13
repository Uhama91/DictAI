# Design Spec: TinyASR Local Streaming Engine for Android (`feat/tinyasr-android`)

- **Date**: 2026-12-13
- **Base branch**: `origin/main` (`3ebb11d`, DictAI Android v0.9.18)
- **Target platform**: Android `arm64-v8a` (API 30+, 16 KB ELF page alignment)
- **Upstream pinned revision**: `dkaraush/tinyasr` @ `70ba462fabf7683f1da0252f8223a94396aca4f6` (`include/tinyasr.h` API v8)
- **Related ADR**: `docs/adr/0001-tinyasr-gpl-test-branch-and-prebuilt-jni.md`

## 1. Goal & Locked Decisions
Enable side-by-side testing of **`tinyasr`** against **Nemotron ASR** on Android with full functional parity:
- **Catalog & UI selector**: Add a dedicated **`TinyASR (FR/EN)`** entry (~64 Mo) to `MODEL_CATALOG` so `MainActivity` ("Langue et modèle") automatically renders its download card, progress bar, and 1-tap radio selector alongside Nemotron and Parakeet without breaking existing models. Keep `Nemotron 3.5 Handy (FR/EN)` as `recommended = true`.
- **Bilingual FR/EN single-RAM-model bundle**: Download 4 pinned `.gz` artifacts from `dkaraush/tinyasr` (`70ba462fabf7683f1da0252f8223a94396aca4f6`):
  1. `fr-de.tzf.gz` (`32,274,593` B, sha256 `bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226`) → `fr-de.tzf` (`37,013,290` B, sha256 `18d414e8063fc51930fde88790432d1072043f8a23962c494371471d3cdbb4dc`)
  2. `en-es-it-pt.tzf.gz` (`32,201,841` B, sha256 `7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20`) → `en-es-it-pt.tzf` (`36,923,569` B, sha256 `93d31b5893148bc52012611ad0075fd84d1b51eee5b32bac8fca39fa1c8afdf3`)
  3. `silero_vad.onnx.gz` (`1,936,861` B, sha256 `4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13`) → `silero_vad.onnx` (`2,204,103` B, sha256 `f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31`)
  4. `tinypar.tpar.gz` (`714,848` B, sha256 `e8b35212b43fd673de7fd86ced813fe44a2b126132a52b1c394d227e04917f4c`) → `tinypar.tpar` (`809,036` B, sha256 `0a1d94dd4580a67ba3a38946ff66681e2640bf02e411604410a12b6103896ac9`)
- **Automatic FR ↔ EN switching**: Follow DictAI's global `DictationLanguage` (`fr` → `fr-de.tzf` with `langs="fr"`, `en` → `en-es-it-pt.tzf` with `langs="en"`). Keep at most **one** `.tzf` model resident in native RAM at a time (~46 MB) by lazily loading the requested language and closing the previous native handle before opening the new one.
- **Telegram-quality decoding profile**: `beam = 4`, `low_cpu = false` (live open-sentence re-decoding enabled), `tinypar` enabled (`tinyasr_set_para`), big-core CPU thread pinning (`tinyasr_set_threads`).
- **Prebuilt native library + CI**: `scripts/build_tinyasr_android.sh` builds `libtinyasr.a` + `libtinyasr_jni.so` (16 KB aligned, stripped), commits `app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so`, and verifies it in CI via `scripts/test_tinyasr_bundle.sh` and `scripts/prepare_ci_apk.py`.

## 2. Architecture & Strict Layer Boundaries
Unidirectional dependency flow (no UI-to-native or storage-to-native shortcuts):
1. **UI / Service Layer** (`MainActivity`, `OverlayService`, `DictationAsrEngine`): unchanged callers; interact only with `MODEL_CATALOG`, `ModelDownloader`, `TranscriptionEngine`, and `LiveStreamingTranscriber`.
2. **Model Catalog & Storage Layer** (`ModelDownloader`, `ModelStorage`): owns `RuntimeModelType.TINYASR`, `BundleFileArtifact`, multi-file `.gz` download, SHA-256 verification (compressed + decompressed), atomic staging/publish, and `.tinyasr-integrity` marker validation. Never calls JNI.
3. **Streaming Integration Layer** (`LiveStreamingTranscriber`, `TinyAsrStreamingRecognizer`, `TinyAsrStreamingStream`, `LocalTranscriber`): routes `RuntimeModelType.TINYASR` to the streaming worker (`LocalTranscriber` returns `null`), manages bilingual lazy-loading of one `TinyAsrNative` instance at a time, and maps native JSON events through `TinyAsrEventReducer` into `LiveStreamingTranscriber.TextSnapshot(full, committed, tentative)`.
4. **Event Reduction & JNI Facade Layer** (`TinyAsrEventReducer`, `TinyAsrNative`):
   - `TinyAsrEventReducer`: pure Kotlin stateful reducer parsing `commit`, `replace`, `partial` (`open` + `tail`), `language`, and `eou` events into joined text (honoring `"join": true` and preserving `\n` / `\n\n` paragraphs without spurious spaces).
   - `TinyAsrNative`: synchronized Kotlin facade wrapping `TinyAsrNative.Bindings` (`JniBindings` loads `libtinyasr_jni.so`, injectable fake in JVM unit tests).
5. **Native C++/Rust Layer** (`app/src/main/cpp/tinyasr/tinyasr_jni.cpp` + `libtinyasr.a`): thread-safe handle registry (`std::shared_ptr<NativeModels>` held by `NativeSession` to prevent use-after-free), file reading into memory buffers for `tinyasr_load` / `tinyasr_set_para`, monotonic clock callback, big-core affinity + `tinyasr_set_threads`, and UTF-8 JNI string conversion.

## 3. Edge Cases & Resilience
- **Partial or corrupted download**: Every `.gz` file is downloaded to `.part` inside `filesDir/model-downloads/<archive>/`, verified against compressed size + SHA-256, gunzipped to staging, verified against uncompressed size + SHA-256, and sealed with `.tinyasr-integrity`. Any error deletes staging/workspace and removes invalid final dirs; a partial install is never reported as installed.
- **`tinypar.tpar` load failure**: Fail-open — `tinyasr_jni.cpp` logs a warning via Android logcat and continues without paragraph formatting rather than aborting model load.
- **Native errors / `UnsatisfiedLinkError` / OOM**: Caught via `catch(Throwable)` in `LiveStreamingTranscriber` / `TranscriptionEngine`; surfaces standard `"Transcription locale indisponible."` without crashing `OverlayService`.
- **Trailing `"..."` on cut-off utterance**: Preserved faithfully as emitted by `tinyasr` for exact Telegram comparison.
- **Language switch FR ↔ EN**: `TinyAsrStreamingRecognizer` checks active stream guard, closes previous `TinyAsrNative` before opening the new language's `.tzf`, ensuring zero native memory leak and single-model RAM footprint.
- **Session/model lifecycle**: Releasing a stream frees only the `tinyasr_session` (keeping `tinyasr_models` warm for instant next dictation); closing the recognizer frees `tinyasr_models`.

## 4. Non-Goals (Explicitly Excluded)
- macOS companion (`desktop/macos/`) and `codex/cloud-meeting-mode` features.
- Voice-instructed document formats (Mail / Liste) inside `tinyasr`.
- Floating pill behavior during Android camera permission dialogs (tracked for a separate fast-track branch).
- Public GPL-3.0-or-later / Apache-2.0 redistribution compliance.
