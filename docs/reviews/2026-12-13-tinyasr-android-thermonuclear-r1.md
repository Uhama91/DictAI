# Thermo-Nuclear Code Quality Review — Pass R1 (`tinyasr-android`)

- **Date**: 2026-12-13
- **Base commit**: `7c1e3aa`
- **Reviewed HEAD**: `32287e5`
- **Verdict**: `CHANGES_REQUESTED`

## Boundary & Contract Check
- Gate 1 IR (`docs/architecture/tinyasr-android-plan.json`): **PASS** — unidirectional boundaries respected (`ModelStorage`/`ModelDownloader` have zero JNI imports; `TinyAsrEventReducer` has zero Android/`org.json` imports; `MainActivity`/`OverlayService` stay decoupled).
- Test integrity (`git diff 7c1e3aa..HEAD -- app/src/test/`): **EMPTY / INTACT**.
- File sizes: all modified/created files stay well under 1,000 lines (`LiveStreamingTranscriber.kt` 621, `tinyasr_jni.cpp` 537, `ModelDownloader.kt` 500, `TinyAsrEventReducer.kt` 313, `ModelStorage.kt` 306, `TinyAsrNative.kt` 102).

## Findings

### P1-1 — Transparent OkHttp gzip & unbounded stream risk in bundle download
- **Location**: `app/src/main/kotlin/com/kafkasl/phonewhisper/ModelDownloader.kt:384-411`
- **Issue**: `downloadBundlePart` does not send `Accept-Encoding: identity` and does not cap bytes read mid-stream. If a proxy/CDN responds with `Content-Encoding: gzip`, OkHttp transparently decompresses the `.gz` payload and strips `Content-Length`, breaking the exact compressed size/SHA-256 verification. Additionally, a misbehaving server sending more than `compressedSizeBytes` is not aborted until EOF.
- **Required fix**: Add `.header("Accept-Encoding", "identity")` to the OkHttp `Request.Builder()` in `downloadBundlePart`, and abort immediately inside the read loop if `downloaded > artifact.compressedSizeBytes`.

### P1-2 — Native model re-opened after `TinyAsrStreamingRecognizer.close()`
- **Location**: `app/src/main/kotlin/com/kafkasl/phonewhisper/LiveStreamingTranscriber.kt:531-583`
- **Issue**: `TinyAsrStreamingRecognizer.close()` closes `loadedNative` and clears `loadedLang`, but sets no `closed` guard. A late `createStream()` call after `close()` would lazily allocate a new native `TinyAsrNative` (~46 MB) that will never be closed.
- **Required fix**: Track `private var closed = false` under `synchronized(lock)`, set `closed = true` in `close()`, and check `check(!closed) { "TinyAsrStreamingRecognizer is closed" }` in `loadedNativeFor()`.

### P1-3 — JNI local-ref hygiene & pending exception check in `tinyasr_jni.cpp`
- **Location**: `app/src/main/cpp/tinyasr/tinyasr_jni.cpp:262-265`, `352`, `509-513`
- **Issue**:
  1. Line 509 passes `env->FindClass("java/lang/String")` directly to `env->NewGlobalRef(...)` without checking for `nullptr` or releasing the local reference.
  2. Lines 262-264 and 352 do not check `if (env->ExceptionCheck()) return 0;` after `to_std_string()` before invoking native C functions.
- **Required fix**: Store the `FindClass` result in a local `jclass`, check `nullptr`, create the global ref, and `DeleteLocalRef` it; check `env->ExceptionCheck()` after `to_std_string()` in `native_open` and `native_begin_session`. Rebuild `app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so` via `scripts/build_tinyasr_android.sh` and re-verify `scripts/test_tinyasr_bundle.sh`.

### P2-1 — Code-Judo deduplication of atomic marker writing in `ModelStorage.kt`
- **Location**: `app/src/main/kotlin/com/kafkasl/phonewhisper/ModelStorage.kt:77-179`
- **Issue**: `writeDirectIntegrityMarker` and `writeBundleIntegrityMarker` duplicate identical atomic `.part` + `fd.sync()` + `renameTo` + rollback I/O boilerplate, and `.tinyasr-integrity` omits an explicit entry count header.
- **Required fix**: Extract one canonical `private fun writeAtomicMarker(staging: File, markerName: String, writePayload: (DataOutputStream) -> Unit): Boolean` shared by both methods, and frame `.tinyasr-integrity` with `output.writeInt(files.size)` / `input.readInt() == files.size`.

### P2-2 — Avoid redundant snapshot rebuild in `TinyAsrEventReducer.snapshot()`
- **Location**: `app/src/main/kotlin/com/kafkasl/phonewhisper/TinyAsrEventReducer.kt:23-25`
- **Issue**: `snapshot()` recomputes `buildSnapshot()` despite `lastSnapshot` already being updated on every mutation under `synchronized(this)`.
- **Required fix**: Return `lastSnapshot` directly from `snapshot()`.
