# Plan d'Implémentation — Brique 1 : Écran Vocabulaire Dédié & Pastille Zéro-Gêne

**Spec :** `docs/superpowers/specs/2026-12-06-vocab-and-zero-intrusion-overlay-design.md`  
**Worktree :** `.worktrees/brique1-vocab-overlay` (`feat/brique1-vocab-overlay`)

## Global Constraints
- Respecter strictement la séparation modulaire : ne JAMAIS dépasser 1 000 lignes dans `MainActivity.kt` (supprimer `showVocabularyDialog()`).
- Isoler toute la nouvelle logique overlay dans des classes dédiées (`OverlaySuppressionPolicy.kt`, `OverlaySuppressionPrefs.kt`, `OverlaySuppressionBridge.kt`, `CameraActivityMonitor.kt`, `OverlayQuickTileService.kt`, `OverlayExcludedAppsActivity.kt`) ; n'ajouter que les hooks minimaux dans `OverlayService.kt` et `WhisperAccessibilityService.kt`.
- Les tests unitaires posés par l'orchestrateur forment le contrat TDD : les faire tous passer sans les affaiblir ni les supprimer.
- Validation finale obligatoire avant clôture :
  1. `./gradlew :app:testDebugUnitTest :app:assembleDebug`
  2. `cd desktop/macos && ./scripts/test.sh`
- Ne jamais utiliser `rm` (utiliser `trash`), ne jamais faire `git push`.

## Tâches ordonnées

### Tâche 1 — Modèle pur `VocabularyEntries.kt` + écran `VocabularyActivity.kt`
- Créer `app/src/main/kotlin/com/kafkasl/phonewhisper/VocabularyEntries.kt` conforme à la spec (`VocabularyEntry`, `parse`, `filter`, `addLine`, `updateLine`, `removeLine`).
- Créer `app/src/main/kotlin/com/kafkasl/phonewhisper/VocabularyActivity.kt` :
  - En-tête fixe (`‹ Retour`, bouton `Texte brut`, titre `Mon vocabulaire`, compteur, ajout rapide `Mot ou entendu => voulu` + bouton `Ajouter`, recherche).
  - `RecyclerView` (`layout_weight = 1f`, `clipToPadding = false`, padding bas `dp(88)`) + `ViewCompat.setOnApplyWindowInsetsListener` sur `systemBars() or ime()`.
  - Édition de ligne au clic, suppression avec `contentDescription`, mode `Texte brut` scrollable plein écran.
  - Réconciliation sync via `SyncVocabulary.reconcileEdit` et observation `PreferenceSyncCoordinator.observeData`.
- Déclarer `VocabularyActivity` dans `AndroidManifest.xml` (`exported="false"`, `windowSoftInputMode="adjustResize"`).
- Mettre à jour `MainActivity.kt` pour ouvrir `VocabularyActivity` et supprimer `showVocabularyDialog()`.
- Commit atomique `feat(vocab): replace raw dialog with dedicated scrollable VocabularyActivity`.

### Tâche 2 — Audit et renfort scroll bas macOS (`VocabularyView.swift`)
- Ajouter le padding bas explicite (`.padding(.bottom, 28)`) dans le `LazyVStack` de `desktop/macos/Sources/DictAI/Views/VocabularyView.swift` et vérifier que le filtrage + grande liste (100+ entrées) reste parfaitement accessible.
- Faire passer les tests macOS (`VocabularyViewTests.swift` + suite complète `./scripts/test.sh`).
- Commit atomique `fix(macos-vocab): ensure bottom vocabulary entries remain comfortably scrollable`.

### Tâche 3 — Politique, Préférences, Pont & Capteur Caméra pour la Pastille Zéro-Gêne
- Créer `OverlaySuppressionPolicy.kt`, `OverlaySuppressionPrefs.kt`, `OverlaySuppressionBridge.kt`, `CameraActivityMonitor.kt`.
- Dans `NoteCameraActivity.kt`, maintenir un compteur atomique `isActive` (`onStart`/`onStop` ou `onCreate`/`onDestroy`) pour éviter d'auto-masquer la pastille quand c'est DictAI lui-même qui prend une photo de note.
- Mettre à jour `accessibility_service_config.xml` pour ajouter `typeWindowStateChanged` et transmettre uniquement `event?.packageName?.toString()` dans `WhisperAccessibilityService.onAccessibilityEvent` (aucun contenu d'écran lu ni stocké).
- Commit atomique `feat(overlay): add suppression policy, prefs, foreground bridge and camera monitor`.

### Tâche 4 — Détachement réel `WindowManager`, Notification, Tuile Rapide & Écran Apps Exclues
- Brancher `OverlaySuppressionBridge` et `CameraActivityMonitor` dans `OverlayService.kt` :
  - Détacher réellement la fenêtre pastille (`wm.removeViewImmediate(container)`) lorsque `shouldDetachWindow == true` (et masquer/détacher le panneau live si visible hors édition critique), puis la réattacher (`wm.addView(container, lp)`) au retour.
  - Ajouter l'action `"Masquer la pastille"` / `"Afficher la pastille"` (`ACTION_TOGGLE_MANUAL_HIDE`) dans `buildNotification()` et la traiter dans `onStartCommand()`.
- Créer `OverlayQuickTileService.kt` (`TileService`) et le déclarer dans `AndroidManifest.xml`.
- Créer `OverlayExcludedAppsActivity.kt` (switches auto-caméra, auto-permissions, masquer maintenant + liste recherchable d'apps installées) + `<queries>` `ACTION_MAIN`/`CATEGORY_LAUNCHER` dans `AndroidManifest.xml`, et ajouter l'entrée dans `MainActivity.kt` → Préférences.
- Commit atomique `feat(overlay): detach window on camera/excluded apps and add quick controls`.

### Tâche 5 — Vérification complète (Android + macOS)
- Exécuter `./gradlew :app:testDebugUnitTest :app:assembleDebug` et `cd desktop/macos && ./scripts/test.sh`.
- Vérifier qu'aucun test existant n'a régressé et que `MainActivity.kt` reste sous 1 000 lignes.

## Review Focus (Thermo-Nuclear Audit)
- Vérifier que le détachement overlay utilise bien `removeViewImmediate` (pas juste `View.GONE`), est idempotent (pas de double `addView` / `IllegalArgumentException` sur `removeView`), et ne perd pas un brouillon de dictée.
- Vérifier la gestion `NoteCameraActivity.isActive` (ne pas se bloquer soi-même, et toujours décrémenter dans un bloc sûr).
- Vérifier qu'aucun secret/contenu d'écran n'est lu ni loggé dans `onAccessibilityEvent`.
- Vérifier que la liste de vocabulaire de 100 entrées permet d'accéder et supprimer l'entrée #100 et survit à une réconciliation sync.
- Vérifier la taille de `MainActivity.kt` (< 1 000 lignes) et l'absence de spaghetti dans `OverlayService.kt`.
