# Plan — Brique 4 : Post-traitement Local LLM (`LFM3-1.7B-QAD-Q4_0`) + Modes (Android & macOS)

**Spec :** `docs/superpowers/specs/2026-12-07-local-llm-lfm3-formatting-design.md`  
**Worktree :** `/Users/ulliemaillot/dev_project/dictai/.worktrees/release-wave-lfm3` (`feat/dictai-wave-lfm3`)

---

## Global Constraints
- `MainActivity.kt` MUST stay strictly `< 1000` lines (use dedicated activities `LocalLlmSettingsActivity` and `PostProcessingFormatsActivity`).
- Never bundle `.gguf` weights inside APK or macOS installer; always download on demand with pinned SHA-256 verification.
- Keep `libdictai_llm.so` + `libdictai_llm_arm82.so` 16 KB ELF aligned, ZIP_STORED, static GGML, exporting ONLY `JNI_OnLoad`. Keep `liblitertlm_jni.so` and raw `libllama.so` strictly rejected.
- Never use `rm` (use `trash`). Never weaken existing security tests (secret keys, API key leakage, prompt-injection protection).

---

## Task 1 — Native CI Contract + Android Core (`LocalFormatNative`, `LfmModelStore`, `LfmFormattingPrompt`, `LfmFormatEngine`)
1. Update `scripts/build_local_format_android.sh` and `scripts/test_local_format_bundle.sh` to pin `llama.cpp v1.1.1` (`1579b02545274244eb159d204218d8dfab37baf0`) and auto-detect NDK host prebuilt (`darwin-x86_64` / `linux-x86_64`).
2. Update `scripts/check_apk_native_alignment.py`, `scripts/test_check_apk_native_alignment.py`, `scripts/prepare_ci_apk.py`, `.github/workflows/build.yml`, and `app/src/main/assets/THIRD_PARTY_NOTICES.txt` to allow and enforce the isolated `libdictai_llm.so` + `libdictai_llm_arm82.so` bundle (and `assets/licenses/llama-cpp-LICENSE.txt`) while rejecting `liblitertlm_jni.so`, raw `libllama.so`, extra `libggml*`, and any `.gguf`/`.litertlm` files.
3. Promote `LocalFormatNative.kt` from `app/src/test/.../retired/` into `app/src/main/kotlin/com/kafkasl/phonewhisper/LocalFormatNative.kt` (remove duplicate retired copy so there are zero class collisions).
4. Create `LfmModelStore.kt` (resumable HTTP Range+ETag download, SHA-256 verification, atomic staging/publish, `deleteInstalled()`), `LfmFormattingPrompt.kt` (no-think `<think></think>`, 1-shot per mode, `JSON_TEXT_GBNF`, strict `{"text": string}` extraction via `StrictJson`, protected vocabulary & image-marker guard), and `LfmFormatEngine.kt` (process-wide resident JNI singleton, `warm()`, idle auto-unload after 5 min, 15s deadline, instant cancel).
5. Verify `python3 -m unittest scripts/test_check_apk_native_alignment.py -v`, `ANDROID_NDK_HOME="$HOME/Library/Android/sdk/ndk/28.2.13676358" bash scripts/test_local_format_bundle.sh`, and Android unit tests (`LfmLocalFormattingTest`).

## Task 2 — Android Modes, `Off / Local / Cloud`, Overlay Wiring & Dedicated UI Activities
1. Update `PersistencePrefs.kt`: allow `formattingEngine` in `listOf("off", "local", "cloud")` without auto-migrating `"local"` away.
2. Update `PostProcessingFormats.kt`: restore active `selected()` reading `prefs.getString("selected", "cleanup")` and label `cleanup` as `"Mise en forme rapide"`.
3. Update `PreferenceSyncStore.kt`: allow `"local"` in `SUPPORTED_FORMATTING_ENGINES` (both outbound & inbound!).
4. Update `CloudCleanup.kt`: add optional `format: PostProcessingFormat = PostProcessingFormats.builtins.first()` to `CloudCleanupPrompt.system(...)` and `CloudCleanup.clean(...)` while keeping all existing signatures/anti-injection guarantees intact.
5. Update `OverlayService.kt`:
   - Route `formattingEngine == "local"` → `LfmFormatEngine` (allowed even on sensitive fields since 100% offline!) and `"cloud"` → `CloudCleanup` with `PostProcessingFormats(this).selected()`.
   - Warm `LfmFormatEngine` on recording start when `formattingEngine == "local"`.
   - Expose active format selector inside the overlay floating menu (and pill format gesture) so the user can switch modes (`Mise en forme rapide`, `Texte corrigé`, `Liste à puces`, `Mail`, custom) in 1 tap.
   - Preserve exact fallback to `localText` if model missing / timeout / error, with clear French feedback toast/stage.
6. Create `LocalLlmSettingsActivity.kt` (theme-aware model status, download/progress/pause/delete for `LFM3 1.7B`) and `PostProcessingFormatsActivity.kt` (theme-aware format selector + custom format CRUD), register both in `AndroidManifest.xml`, and wire `MainActivity.kt` (`buildFormattingPage()`, `showEngineDialog()`, `engineLabel()`) while keeping `MainActivity.kt` strictly `< 1000` lines!
7. Update retired-engine tests (`CloudCorrectionMigrationTest.kt`, `PreferenceSyncStoreTest.kt`, `MultiDeviceSyncReliabilityTest.kt`) to verify the new Brique 4 `"local"` + modes contract, and add Robolectric tests for `LocalLlmSettingsActivity` and `PostProcessingFormatsActivity`.

## Task 3 — macOS Core (`LocalFormattingContract`, `PreferenceContract`, `LibraryStore`) + `LocalModelStore` + `LocalLlmService` + UI
1. Create `desktop/macos/Sources/DictAICore/LocalFormattingContract.swift`: pinned LFM3-1.7B metadata, 4 built-in modes + custom format resolution, anti-injection + 1-shot prompts, `jsonTextGrammar`, strict JSON `{"text": string}` extraction, protected vocabulary validation.
2. Update `desktop/macos/Sources/DictAICore/PreferenceContract.swift` (`formatting_engine` allows `["off", "local", "cloud"]` outbound & inbound) and `desktop/macos/Sources/DictAI/LibraryStore.swift` (`selected_format` actually respected!).
3. Create `desktop/macos/Sources/DictAI/Services/LocalModelStore.swift` (download with progress/cancel/SHA-256 verify/delete in Application Support) and `desktop/macos/Sources/DictAI/Services/LocalLlmService.swift` (persistent loopback `llama-server` on ephemeral port with Metal `-ngl 99 --reasoning-budget 0 --no-webui` + GBNF grammar + idle shutdown + clean termination on app quit).
4. Update `CloudCleanup.swift`, `DictationServices.swift`, and `AppModel.swift` to route `"local"` → `LocalLlmService` and `"cloud"` → `CloudCleanup` with the active format instructions, triggering automatic post-processing for BOTH `"local"` and `"cloud"`.
5. Restore `desktop/macos/Sources/DictAI/Views/DictationFormatMenu.swift`, wire it in `OverlayView.swift` (active whenever `formatting_engine != "off"`), and update `SettingsView.swift` with `Désactivé / Local (LFM3 1.7B) / Cloud (OpenRouter)` picker + Local LFM3 model download/status/delete card.
6. Update macOS tests (`LibraryStoreTests.swift`, `CloudCleanupTests.swift`, `PreferenceContractTests.swift`, `MultiDeviceSyncForwardCompatibilityTests.swift`, `LocalLlmFormattingTests.swift`) and verify `./scripts/test.sh` + `./scripts/build-installer.sh`.

## Task 4 — Full Cross-Platform Local Verification + CI Contract Check
1. Run FULL Android CI parity check locally:
   - `python3 -m unittest scripts/test_check_apk_native_alignment.py -v`
   - `ANDROID_NDK_HOME="$HOME/Library/Android/sdk/ndk/28.2.13676358" bash scripts/test_transcribe_cpp_bundle.sh`
   - `ANDROID_NDK_HOME="$HOME/Library/Android/sdk/ndk/28.2.13676358" bash scripts/test_local_format_bundle.sh`
   - `JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest`
   - `python3 scripts/check_apk_native_alignment.py app/build/outputs/apk/debug/app-debug.apk`
   - `"$HOME/Library/Android/sdk/build-tools/36.0.0/zipalign" -c -P 16 4 app/build/outputs/apk/debug/app-debug.apk`
   - `"$HOME/Library/Android/sdk/build-tools/36.0.0/apksigner" verify app/build/outputs/apk/debug/app-debug.apk`
   - `python3 scripts/prepare_ci_apk.py` (then `trash dist` before commit!)
2. Run FULL macOS CI parity check locally:
   - `cd desktop/macos && ./scripts/test.sh`
   - `cd desktop/macos && ./scripts/build-installer.sh` (verify universal `arm64 + x86_64`, then `trash desktop/macos/dist` before commit!)
3. Final Whole-Branch Review (`flash` / `pro` if available) on Brique 4 before pushing `feat/dictai-wave-lfm3` to GitHub Actions!
