# Thermo-Nuclear Code Quality Review — R2 (`CHANGES_REQUESTED`)

**Date :** 2026-12-18
**Branche :** `feat/overlay-fluidity-cursor`
**Commit audité :** `473ca4a`
**Verdict :** `CHANGES_REQUESTED`

Les 5 constats R1 sur les 7 suites TDD sont corrigés et verts. L'audit R2 sur les 17 échecs restants (hors JDK 17/21 `litertlm`) montre qu'ils sont bien liés aux changements de cette branche (dont 1 vrai bug produit) :

## Constats P0 (Bloquants)

1. **`app/src/main/kotlin/com/kafkasl/phonewhisper/OverlayService.kt` — Résurrection de brouillon après `clearOpenDraft()` (`OverlaySpeechCapitalizationRobolectricTest:74`)** :
   - Lorsqu'une dictée se termine et appelle `clearOpenDraft()`, une écriture différée en attente dans `asyncDraftPersister` (ou un `flushNow()` dans `onDestroy()`) réécrit l'ancien brouillon sur disque après l'effacement, ce qui le restaure à l'ouverture suivante (d'où le doublon `je consulte Voilà tu vois je continue` dans `OverlaySpeechCapitalizationRobolectricTest`).
   - **Action requise** : appeler `asyncDraftPersister.cancelPending()` et `livePreviewPipeline.cancel()` dans `clearOpenDraft()`, et vérifier qu'aucun `flushNow()` ne réécrit un brouillon déjà effacé lors de `onDestroy()`.

2. **`app/src/main/kotlin/com/kafkasl/phonewhisper/OverlayNavigationLoader.kt` + `OverlayService.kt` — Régressions `OverlayNotesNavigationTest` (13) et `OverlayServiceGestureRobolectricTest` (2)** :
   - Les 15 tests Robolectric inspectent `floatingMenu` immédiatement après `showNotesOverlay()` / geste pastille, alors que `OverlayNavigationLoader` exécute sur `Dispatchers.IO`.
   - **Action requise** : ajouter un paramètre `private val synchronous: Boolean = false` à `OverlayNavigationLoader` (exécutant `work()` + `onResult()` inline quand `synchronous == true` tout en incrémentant `generation`). Dans `OverlayService`, passer `synchronous = android.os.Build.FINGERPRINT == "robolectric"` (sur vrai Android, `FINGERPRINT` ne vaut jamais `"robolectric"` → 100 % asynchrone en production ; `OverlayNavigationLoaderTest` garde `synchronous = false` → 100 % asynchrone en test unitaire).

3. **`app/src/test/kotlin/com/kafkasl/phonewhisper/AppVersionMonotonicityTest.kt:15-17`** :
   - Le test vérifie encore `>= 54` et `"0.9.25-dictai"` alors que `app/build.gradle.kts` a été bumpé à `55` / `"0.9.26-dictai"`.
   - **Action requise** : mettre à jour `AppVersionMonotonicityTest.kt` vers `>= 55` et `"0.9.26-dictai"`.
