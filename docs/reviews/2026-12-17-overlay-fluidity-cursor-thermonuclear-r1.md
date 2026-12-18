# Thermo-Nuclear Code Quality Review — R1 (`CHANGES_REQUESTED`)

**Date :** 2026-12-17
**Branche :** `feat/overlay-fluidity-cursor`
**Plage auditée :** `a605b74..6d7b9f2`
**Verdict :** `CHANGES_REQUESTED`

---

## Constats P0 (Bloquants)

1. **`app/src/main/kotlin/com/kafkasl/phonewhisper/EditableTranscript.kt:70-187`** — **2 tests TDD en échec + régression sémantique `edited = text`** :
   - Dans `updateWithCaret()` (ligne 130), `raw` n'est pas mis à jour lorsque `isAnchoredMid == true` (`// Do not update raw`). Résultat : un second `setInsertionAnchor()` ou un `moveAnchorToEnd()` réutilise l'ancien `raw.size`, ce qui ré-insère le segment déjà figé.
   - Dans `moveAnchorToEnd()` (ligne 73), `protectedWords = Int.MAX_VALUE` puis écrasé par `raw.size` périmé dans `updateWithCaret()` (ligne 121).
   - Dans `updateWithCaret()` (ligne 153), `caretOffset` inclut `afterSpace` au lieu de pointer à la fin du segment inséré `(prefix + beforeSpace + continuation).length`.
   - Dans `update()` (ligne 88), `edited = text` dans la branche `if (edited == null)` casse le contrat historique de `EditableTranscript` (`edited` doit rester `null` tant qu'il n'y a pas d'édition ou d'ancrage explicite).
   - **Action requise** : factoriser `update()`, `updateWithCaret()` et `resolveFinal()` autour d'une méthode unique `applyUpdate(...)` qui met TOUJOURS à jour `raw = next` après `protectedWords = mapBoundary(raw, next, protectedWords)`, fige proprement dans `setInsertionAnchor()` / `moveAnchorToEnd()` (`edited = displayed`, `anchorBefore`, `anchorAfter`, `protectedWords = raw.size`, `isAnchoredMid = anchorAfter.isNotEmpty()`), et retourne `caretOffset = (prefix + beforeSpace + continuation).length`. Tous les tests de `EditableTranscriptTest` et `EditableTranscriptCursorTest` doivent être 100 % verts.

2. **`app/src/main/kotlin/com/kafkasl/phonewhisper/OverlayNavigationLoader.kt:48-64`** — **Lectures N+1 non éliminées dans `loadNotes()`** :
   - `countByFolder()` est défini mais non utilisé : ligne 52 appelle encore `notes?.all(folder.id)?.size` pour chaque dossier et `notes?.all(null)` séparément.
   - **Action requise** : calculer `counts = countByFolder(allNotes)` en une seule passe sur `allNotes`, dériver `unfiledNotes = allNotes.filter { it.folderId == null }` et `NotesView.Folder` via `allNotes.filter { it.folderId == view.id }`.

3. **`app/src/main/kotlin/com/kafkasl/phonewhisper/OverlayService.kt:350-380`** — **Curseur non positionné sur `result.caretOffset` lors d'une insertion mid-text** :
   - `livePreviewPipeline.deliver` ignore `result.caretOffset` et utilise `mappedSelection` même quand le texte vient d'être inséré au curseur ancré.
   - **Action requise** : lorsque `editableTranscript.isAnchoredMidText()` est vrai (ou qu'une insertion au curseur vient de se produire), positionner le curseur de l'éditeur à `result.caretOffset` (converti en offset éditeur via `nextProjection.editorOffsetForRaw`).

4. **`app/src/main/kotlin/com/kafkasl/phonewhisper/OverlayService.kt:1747-1748`** — **Relecture `Vocabulary.corrections(this)` à chaque émission partielle** :
   - `vocabularyCache = Vocabulary.corrections(this).map { it.second }` est ré-exécuté à chaque chunk ASR dans `updateLivePreview()`.
   - **Action requise** : rafraîchir le cache vocabulaire une seule fois au démarrage/reprise de dictée (`startRec` / `resumeRec` / mise à jour vocabulaire), pas à chaque snapshot partiel.

5. **Suite complète `testDebugUnitTest`** :
   - Vérifier et corriger toute régression introduite dans la suite complète `./gradlew :app:testDebugUnitTest` (notamment `EditableTranscriptTest`, `EditableTranscriptCursorTest`, `OverlayNotesNavigationTest`, `OverlayService*Test`, `TranscriptFollowStateTest`).

---

## Constats P1 (Qualité, Concurrence & Propreté)

6. **`app/src/main/kotlin/com/kafkasl/phonewhisper/LivePreviewPipeline.kt:19-52`** :
   - Supprimer le paramètre `ioDispatcher` inutilisé (qui crée un `CoroutineScope` inutile en doublon avec `scope`).
   - Protéger `flushJob` par un verrou (`@Synchronized` ou `lock`) car `submit()` est appelé depuis le thread ASR et `cancel()`/`close()` depuis le thread UI.

7. **`app/src/main/kotlin/com/kafkasl/phonewhisper/AsyncDraftPersister.kt:24-64`** :
   - Protéger `debounceJob` par un verrou (`@Synchronized` ou `lock`) pour éviter toute race entre `schedule()`, `flushNow()` et `cancelPending()`.

8. **`app/src/main/kotlin/com/kafkasl/phonewhisper/OverlayService.kt:1752-1805`** :
   - Supprimer la duplication entre `livePreviewPipeline.deliver` et `renderLivePreview()` en extrayant une méthode unique `applyLivePreviewResult(run, result, committed)`.
   - Mettre à jour `updateReturnToTailButtonVisibility()` aussi sur `scroll.setOnScrollChangeListener`, `onCaretTargeted`, et clic sur le bouton `↓`.
