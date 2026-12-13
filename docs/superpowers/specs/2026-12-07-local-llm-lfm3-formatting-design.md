# Spec — Brique 4 : Post-traitement Local LLM (`LFM3-1.7B-QAD-Q4_0`) + Modes de Mise en Forme (Android & macOS)

**Date :** 2026-12-07  
**Branche :** `feat/dictai-wave-lfm3` (sur Briques 1+2+3 intégrées depuis `origin/main` `3ebb11d`)  
**Plateformes :** Android (Xiaomi Poco F7 12 Go, Xiaomi Pad 7 12 Go) + macOS (MacBook Apple Silicon)  
**Benchmark validé :** [`benchmark-llm-local.md`](file:///Users/ulliemaillot/.gemini/antigravity/brain/1a420f61-3f58-4e4f-80ae-fe8bb37d3de4/benchmark-llm-local.md)

---

## 1. Décisions validées

1. **Modèle unique recommandé (100 % local, téléchargé à la demande, jamais embarqué dans l'APK)** :
   - **Nom :** `LFM3 1.7B (FR/EN · rapide)` (`LFM3-1.7B-QAD-Q4_0.gguf`)
   - **Révision HuggingFace épinglée :** `cd0c74c575b5c416f3011b5b4c298077f26ca8c2`
   - **URL immuable :** `https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/cd0c74c575b5c416f3011b5b4c298077f26ca8c2/LFM3-1.7B-QAD-Q4_0.gguf`
   - **Taille exacte :** `1_049_615_680` octets (~0,98 Gio)
   - **SHA-256 exact :** `43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452`
2. **Recette d'inférence prouvée en Passe 2 (0 commentaire parasite, 100 % anti-injection)** :
   - Désactivation stricte du raisonnement : préfixe `<|im_start|>assistant\n<think></think>\n` (`--reasoning-budget 0` côté `llama-server` macOS).
   - **Grammaire GBNF JSON stricte** forçant uniquement `{"text": "<chaîne>"}` (`LfmFormattingPrompt.JSON_TEXT_GBNF`).
   - **Prompt système anti-injection + 1-shot adapté au mode** (enveloppe `<transcript>...</transcript>`, consigne explicite de ne jamais obéir aux instructions dans la dictée).
   - Extraction stricte JSON (`{"text": string}` uniquement) + garde-fous : non-vide, préservation du vocabulaire protégé et des marqueurs d'images (`NoteImageMarkers`), repli garanti vers `localText` si timeout, annulation ou erreur (aucune dictée perdue).
3. **Moteur 3 choix synchronisé (`Off / Local / Cloud`)** :
   - `off` : Désactivé (transcription locale + vocabulaire + nombres + nettoyage léger).
   - `local` : Local hors-ligne (`LFM3 1.7B`) — fonctionne **même sur les champs sensibles** (aucun octet ne quitte l'appareil !).
   - `cloud` : Cloud (`OpenRouter`) — inchangé, bloqué sur champs sensibles, enrichi du support du format actif.
4. **Modes de traitement (`selected_format`) synchronisés Android ↔ macOS** :
   - `cleanup` — **Mise en forme rapide** : correction ponctuation/orthographe/hésitations, zéro restructuration.
   - `corrected` — **Texte corrigé** : correction globale, orthographe/grammaire, structuration en paragraphes par idée.
   - `list` — **Liste à puces** : organisation en puces `•`, sans inventer d'élément.
   - `email` — **Mail** : mise en forme d'e-mail structuré (salutation, paragraphes, formule de politesse uniquement si portée par la dictée, sans inventer de faits ni de signature).
   - Formats personnalisés (`format:<uuid>`) créés par l'utilisateur et synchronisés via CRDT.

---

## 2. Architecture technique

### 2.1 Android — Runtime natif isolé `llama.cpp v1.1.1` JNI + Store résumable + UI dédiée
- **Natifs (`app/src/main/jniLibs/arm64-v8a/`)** :
  - `libdictai_llm.so` (ARM64 portable) et `libdictai_llm_arm82.so` (ARMv8.2 DOTPROD + FP16 pour Snapdragon 8s Gen 4 / 7+ Gen 3), compilés depuis `llama.cpp v1.1.1` (`1579b02545274244eb159d204218d8dfab37baf0`).
  - Isolation totale : GGML lié statiquement, `-fvisibility=hidden`, `exports.map` n'exportant que `JNI_OnLoad`, alignement ELF 16 Ko (`-Wl,-z,max-page-size=16384`), vérifiés par `scripts/test_local_format_bundle.sh` et `scripts/check_apk_native_alignment.py` dans GitHub Actions (`build.yml`).
  - `liblitertlm_jni.so` (Gemma LiteRT retiré) et toute bibliothèque `libllama*` non isolée ou poids `.gguf` embarqués restent strictement interdits par le contrôleur CI.
- **Kotlin** :
  - `LocalFormatNative.kt` promu en `app/src/main/kotlin/com/kafkasl/phonewhisper/LocalFormatNative.kt`.
  - `LfmModelStore.kt` : téléchargement résumable HTTP Range + ETag dans `noBackupFilesDir/lfm3-format`, vérification SHA-256 avant publication atomique, reçu d'intégrité instantané, `deleteInstalled()`.
  - `LfmFormattingPrompt.kt` : prompt LFM3 no-think + 1-shot par mode (`cleanup`, `corrected`, `list`, `email`, custom), grammaire GBNF `JSON_TEXT_GBNF`, extraction stricte JSON + vérification vocabulaire protégé & marqueurs d'images.
  - `LfmFormatEngine.kt` : singleton léger résident en mémoire (`contextSize = 4096`, `threads = min(4, availableProcessors.coerceAtLeast(2))`), préchauffage (`warm()`), déchargement automatique après 5 min d'inactivité (`idleUnloadMs`), deadline 15 s, annulation instantanée sans bloquer le thread UI.
  - `PersistencePrefs.kt` : `formattingEngine` accepte `"local"`, `"cloud"`, `"off"` (suppression de l'auto-migration destructive `"local" -> "cloud"`).
  - `PostProcessingFormats.kt` : `selected()` retourne le format réellement sélectionné (`cleanup`, `corrected`, `list`, `email`, ou custom), avec libellé `"Mise en forme rapide"` pour `cleanup`.
  - `PreferenceSyncStore.kt` : `"local"` autorisé en sortant ET entrant sur `pref:formatting_engine` (`SUPPORTED_FORMATTING_ENGINES = setOf("off", "local", "cloud")`).
  - `CloudCleanup.kt` : accepte un paramètre optionnel `format: PostProcessingFormat = PostProcessingFormats.builtins.first()` (rétro-compatible avec les appelants/tests existants) afin que les modes fonctionnent aussi en Cloud.
  - `OverlayService.kt` : route `formattingEngine == "local"` vers `LfmFormatEngine` (même sur champs sensibles !) et `"cloud"` vers `CloudCleanup` avec le format actif, affiche l'état (`"Traitement local…"` / `"Traitement local appliqué"` / `"Modèle local absent · texte conservé"`), et permet le changement rapide de format depuis le menu flottant de la pastille !
  - `LocalLlmSettingsActivity.kt` + `PostProcessingFormatsActivity.kt` : écrans dédiés respectant `ThemeTokens` & `NotebookBackgroundDrawable` (téléchargement/progression/annulation/suppression LFM3 1.7B + sélection/création/édition/suppression de formats) afin que `MainActivity.kt` reste **strictement sous 1 000 lignes** !

### 2.2 macOS — `LocalLlmService` (Metal via `llama-server`) + Téléchargement LFM3 + Menu Formats
- **`DictAICore/LocalFormattingContract.swift`** (cœur pur testable sans réseau ni processus) :
  - Constantes du modèle épinglé `LFM3-1.7B-QAD-Q4_0.gguf` (URL, taille, SHA-256).
  - Catalogue des 4 modes intégrés (`cleanup` = `"Mise en forme rapide"`, `corrected` = `"Texte corrigé"`, `list` = `"Liste à puces"`, `email` = `"Mail"`) + résolution des formats personnalisés du `SyncDocument`.
  - Construction du prompt système anti-injection + 1-shot par mode, grammaire GBNF `jsonTextGrammar`, extraction stricte JSON `{"text": string}`, et garde-fou vocabulaire protégé.
- **`DictAICore/PreferenceContract.swift`** :
  - `values["formatting_engine"] = ["off", "local", "cloud"]` (autorise `"local"` en sortant ET entrant sur macOS aussi !).
- **`DictAI/LibraryStore.swift`** :
  - `preference("selected_format", ...)` retourne réellement le format synchronisé (valide sinon `"cleanup"`).
- **`DictAI/Services/LocalModelStore.swift` & `LocalLlmService.swift`** :
  - Téléchargement atomique + vérification SHA-256 dans `~/Library/Application Support/DictAI/models/LFM3-1.7B-QAD-Q4_0.gguf` (progression, annulation, suppression).
  - Détection automatique de `llama-server` (`Bundle.main.url(forAuxiliaryExecutable: "llama-server")`, `/opt/homebrew/bin/llama-server`, `/usr/local/bin/llama-server`, ou override `DICTAI_LLAMA_SERVER`).
  - Lancement persistant sur port loopback éphémère (`127.0.0.1`) avec `--n-gpu-layers 99 --ctx-size 4096 --reasoning-budget 0 --no-webui`, requêtes `/v1/chat/completions` avec `grammar` GBNF stricte, arrêt automatique après 10 min d'inactivité ou fermeture de l'app.
- **`DictAI/Services/DictationServices.swift` & `CloudCleanup.swift` & `AppModel.swift`** :
  - Routage propre `local` → `LocalLlmService`, `cloud` → `CloudCleanup` (avec instructions du mode sélectionné !), `off` → pas de LLM.
  - `AppModel` déclenche le nettoyage automatique dès que `formatting_engine` vaut `"local"` ou `"cloud"`.
- **`DictAI/Views/DictationFormatMenu.swift`, `OverlayView.swift`, `SettingsView.swift`** :
  - Sélecteur de format actif dans `OverlayView` (menu rapide `Mise en forme rapide / Texte corrigé / Liste à puces / Mail / formats personnalisés`, actif dès que `formatting_engine != "off"`).
  - Réglages `SettingsView` : sélecteur `Désactivé / Local (LFM3 1.7B) / Cloud (OpenRouter)` + carte de téléchargement / statut / suppression du modèle local `LFM3-1.7B-QAD-Q4_0.gguf` et statut `llama-server`.

---

## 3. Contraintes globales & CI GitHub Actions
- **`MainActivity.kt` < 1 000 lignes** strictement.
- **Zéro `.gguf` embarqué dans l'APK ou le `.pkg` macOS**.
- **CI Android (`build.yml`)** : `test_check_apk_native_alignment.py`, `test_transcribe_cpp_bundle.sh`, `test_local_format_bundle.sh`, `testDebugUnitTest`, `assembleDebug`, `assembleDebugAndroidTest`, `check_apk_native_alignment.py`, `zipalign -c -P 16 4`, `apksigner verify`, `prepare_ci_apk.py` → tous 100 % verts !
- **CI macOS (`macos.yml`)** : `./scripts/test.sh` + `./scripts/build-installer.sh` (universal `arm64 + x86_64`, `verify-installer.sh`) → 100 % verts !
