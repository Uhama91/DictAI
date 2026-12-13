# ADR-0001: Isolate TinyASR (GPL-3.0-or-later) on a Test Branch with Prebuilt `arm64-v8a` JNI

- **Date**: 2026-12-13
- **Status**: Accepted (test branch `feat/tinyasr-android` only)

## Context
DictAI is distributed under the Apache-2.0 license (`LICENSE`), while `dkaraush/tinyasr` and its pretrained model weights (`fr-de.tzf`, `en-es-it-pt.tzf`, `tinypar.tpar`) are licensed under **GPL-3.0-or-later**. In addition, DictAI's Android CI (`.github/workflows/build.yml`) builds APKs using JDK 21 + Android SDK/NDK r28b without a Rust/Cargo toolchain, shipping prebuilt 16 KB-aligned `arm64-v8a` native libraries under `app/src/main/jniLibs/arm64-v8a/` (`libtranscribe*.so`, `libsherpa-onnx-*.so`).

## Decision
1. **Branch isolation for licensing**: Integrate `tinyasr` strictly on the dedicated test branch `feat/tinyasr-android` (branched from `origin/main`) for private device benchmarking against Nemotron ASR. Do **not** merge into public `main` or publish a release APK without explicitly resolving GPL-3.0-or-later compliance for the combined work.
2. **Prebuilt `libtinyasr_jni.so` + reproducible script**: Compile `libtinyasr.a` (`--features c-api`, pinned commit `70ba462fabf7683f1da0252f8223a94396aca4f6`, Rust `aarch64-linux-android`) and link `libtinyasr_jni.so` (16 KB ELF page alignment, stripped) via `scripts/build_tinyasr_android.sh`, commit the resulting `app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so`, and enforce its ELF/symbol contract in CI via `scripts/test_tinyasr_bundle.sh`.

## Consequences
- **Positive**: GitHub Actions produces a downloadable test APK quickly without installing Rust/Cargo; local `./gradlew :app:assembleDebug` stays self-contained; rollback is trivial (abandon branch).
- **Trade-off**: Updating `tinyasr` requires rerunning `scripts/build_tinyasr_android.sh` locally; the `.so` binary lives in git history on this test branch; public redistribution requires explicit licensing resolution.
