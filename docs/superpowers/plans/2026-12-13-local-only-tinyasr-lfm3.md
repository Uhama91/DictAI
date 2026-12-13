# Plan d'Implémentation — DictAI 100 % Local (TinyASR + LFM3 1.7B)

**Spec :** `docs/superpowers/specs/2026-12-13-local-only-tinyasr-lfm3-design.md`  
**Worktree :** `.worktrees/local-only-tinyasr-lfm3` · **Branche :** `feat/local-only-tinyasr-lfm3`

## Architecture en Boîtes (Responsabilité Unique)

1. **Box 1 — Contrat de Modes 100 % Local & JSON Strict (Android + macOS)**
   - **Android** :
     - Extraire `StrictJson.kt` hors de `CloudCleanup.kt`.
     - Simplifier `PostProcessingFormats.kt` : 3 modes fixes `normal` (`Normal`), `list` (`Liste à puces`), `email` (`Mail`) ; toute valeur inconnue/héritée (`cleanup`, `corrected`, UUID) résout vers `normal`.
     - Affûter `LfmFormattingPrompt.kt` spécifiquement sur `list` et `email` (règles françaises nettes, 1-shot clair, anti-injection strict).
   - **macOS** :
     - Simplifier `desktop/macos/Sources/DictAICore/LocalFormattingContract.swift` : `LocalFormattingMode` limité à `.normal`, `.list`, `.email` ; `resolve(id:)` retombe sur `.normal` ; prompts affûtés sur `.list` et `.email`.

2. **Box 2 — Contrôleur de Session One-Shot (Android)**
   - Créer `app/src/main/kotlin/com/kafkasl/phonewhisper/DictationFormatSessionController.kt` :
     - État du mode actif (défaut `normal`).
     - `select(mode, isLfmInstalled)` : retourne `Applied(mode)` ou `RequiresModelDownload` (en laissant le mode sur `normal`).
     - `takeModeForDictation()` / `resetAfterDictation()` : garantit le retour automatique à `normal` après toute dictée `list` ou `email`.

3. **Box 3 — Purge Complète des Providers IA Cloud (Android + macOS)**
   - **Android** :
     - Supprimer `CloudCleanup.kt` et `PostProcessingFormatsActivity.kt` (et retirer son entrée dans `AndroidManifest.xml`).
     - Nettoyer `MainActivity.kt` (écran **Mise en forme locale** sans OpenRouter, sans modèle cloud, sans clé API, sans sélecteur Cloud ; `< 950` lignes).
     - Nettoyer `PersistencePrefs.kt`, `PostprocessingDiagnostic.kt`, `SyncPreferenceContract.kt` (aucun routage cloud actif, rétrocompatibilité synchro conservée).
   - **macOS** :
     - Supprimer `desktop/macos/Sources/DictAI/Services/CloudCleanup.swift`.
     - Nettoyer `DictationServices.swift` (supprimer OpenRouter + Keychain `openrouter-key`), `SettingsView.swift` (section **Mise en forme locale (LFM3 1.7B)** uniquement), `PreferenceContract.swift`.

4. **Box 4 — Geste Pastille Glisser vers le Haut & Pipeline One-Shot (Android + macOS)**
   - **Android (`OverlayService.kt`)** :
     - `notesGesture` (glisser vers le haut) ouvre `showQuickFormatMenu()` : 3 modes (`Normal`, `Liste à puces`, `Mail`) en tête + `Mes notes & historique` juste dessous.
     - Sélectionner `Liste à puces` ou `Mail` sans LFM3 installé ouvre `LocalLlmSettingsActivity` ; avec LFM3 installé, préchauffe `LfmFormatEngine.warm(this)` immédiatement.
     - Pipeline post-ASR : si `normal` → zéro appel LLM (TinyASR + vocabulaire direct) ; si `list`/`email` → `LfmFormatEngine.format(...)` avec repli sûr vers texte brut + toast discret ; retour systématique en `normal` en fin de dictée.
   - **macOS (`AppModel.swift`, `DictationFormatMenu.swift`, `OverlayView.swift`)** :
     - Menu rapide `Normal / Liste à puces / Mail` dans l'overlay (si LFM3 absent sur `Liste`/`Mail`, message guidé + reste en `Normal`).
     - En `Normal`, zéro appel LLM ; en `Liste`/`Mail`, préchauffage `LocalLlmService.shared.warm` pendant la parole, formatage LFM3, puis retour automatique en `Normal` après la dictée.

5. **Box 5 — Versions, Tests & Contrôle Natif CI**
   - Android `versionCode = 51` / `0.9.22-dictai`, macOS `0.4.16` / build `26`.
   - Mettre à jour les tests unitaires Android & macOS (retirer les tests OpenRouter obsolètes, ajouter les tests one-shot / 3 modes / zéro cloud / geste glisser vers le haut / `versionCode >= 51`).

## Global Constraints & Review Focus
- Aucun appel réseau vers `openrouter.ai` ou tout autre provider LLM dans `app/src/main/` et `desktop/macos/Sources/`.
- `MainActivity.kt` `< 1 000` lignes.
- Toutes les bibliothèques natives (TinyASR + transcribe.cpp + LFM3 KleidiAI+i8mm) validées 16 Ko.
- Smoke-test réel sur `LFM3-1.7B-QAD-Q4_0.gguf` pour `Liste à puces`, `Mail` et injection de prompt.
