# Plan d'implémentation — Fluidité de l'app, ciblage au curseur et scroll fluide dans l'overlay (Android)

**Spec :** `docs/superpowers/specs/2026-12-17-overlay-fluidity-cursor-design.md`
**Worktree :** `.worktrees/overlay-fluidity-cursor` (branche `feat/overlay-fluidity-cursor`)

---

## Global Constraints
- **Ne pas toucher** aux modèles TinyASR, au nombre de threads TinyASR, aux formats LFM3, ni au code macOS.
- **Zéro I/O disque ou calcul lourd sur le thread UI** pendant le streaming live et la navigation pastille.
- **Frontières unidirectionnelles strictes** : les composants UI (`OverlayTranscriptEditor`, `TranscriptTailFollower`, `OverlayService`) ne font jamais de parsing disque direct dans les handlers de clic ou de preview ; ils délèguent aux 5 boîtes dédiées.
- **Rétrocompatibilité** : tous les tests existants doivent rester verts (ou être mis à jour explicitement uniquement là où le contrat 900 ms → 3 000 ms / `editing` bloque le suivi a été changé par décision utilisateur).
- **Build & Tests** : `./gradlew :app:testDebugUnitTest` et `./gradlew :app:assembleDebug` doivent être 100 % verts.

---

## Boîtes & Tâches ordonnées

### Boîte 1 — `EditableTranscript` (Ciblage au curseur)
- **Fichier :** `app/src/main/kotlin/com/kafkasl/phonewhisper/EditableTranscript.kt`
- **Responsabilité unique :** Maintenir le texte affiché et gérer l'insertion de segments de dictée ancrés à un offset curseur arbitraire ou en fin de texte.
- **Contrats :**
  - `data class UpdateResult(val text: String, val caretOffset: Int)`
  - `setInsertionAnchor(rawOffset: Int)` : fige les mots ASR déjà reconnus (`protectedWords = raw.size`), découpe le texte courant en `(anchorBefore, anchorAfter)` à `rawOffset.coerceIn(0, displayed.length)`.
  - `moveAnchorToEnd()` : fige les mots ASR déjà reconnus et remet l'ancre en fin de texte (`anchorBefore = displayed`, `anchorAfter = ""`, `isAnchoredMidText = false`).
  - `isAnchoredMidText(): Boolean` : vrai si `anchorAfter.isNotEmpty()`.
  - `edit(text: String, caretOffset: Int? = null)` : met à jour `displayed` + protection manuelle et, si `caretOffset` est fourni, positionne l'ancre à `caretOffset`.
  - `updateWithCaret(...) : UpdateResult` (et `update(...)` conservé en wrapper rétrocompatible retournant `.text`) : insère la continuation normalisée entre `anchorBefore` et `anchorAfter` avec espacement propre avant/après et capitalisation contextuelle, et renvoie `caretOffset` à la fin du segment inséré.
  - `resolveFinal(...)` : utilise la même logique d'ancrage pour ne jamais perdre l'insertion mid-text à la finalisation.

### Boîte 2 — `LivePreviewPipeline` + Priorité CPU `LiveStreamingTranscriber`
- **Fichiers :**
  - `app/src/main/kotlin/com/kafkasl/phonewhisper/LivePreviewPipeline.kt` (nouveau)
  - `app/src/main/kotlin/com/kafkasl/phonewhisper/LiveStreamingTranscriber.kt` (priorité thread)
- **Responsabilité unique :** Coalescer les snapshots live (~100 ms), exécuter la transformation texte hors thread UI, et livrer le résultat prêt à afficher sur le dispatcher UI.
- **Contrats :**
  - `submit(committed: String, tentative: String)` : stocke le dernier snapshot et planifie un traitement coalescé (`coalesceMs = 100L`).
  - `cancel()` / `close()` : annule les tâches en attente sans livrer de snapshot périmé après annulation.
  - `LiveStreamingTranscriber.Session.runWorker()` : définit `Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)` (encapsulé dans un `runCatching` sûr sur JVM hôte).

### Boîte 3 — `AsyncDraftPersister`
- **Fichier :** `app/src/main/kotlin/com/kafkasl/phonewhisper/AsyncDraftPersister.kt` (nouveau)
- **Responsabilité unique :** Débouncer (`400 ms`) et exécuter la persistance brouillon/note hors du thread UI, avec `flushNow()` synchrone sur événements critiques (pause, arrêt, annulation, capture image, destruction).
- **Contrats :**
  - `schedule(payload: T)` : enregistre la dernière version et planifie l'écriture après `debounceMs = 400L`.
  - `flushNow(payload: T? = null)` : annule le timer et exécute immédiatement l'écriture de la dernière version en attente (ou de `payload` si fourni).
  - `cancelPending()` : annule toute écriture en attente lors d'un `clearOpenDraft()`.

### Boîte 4 — `OverlayNavigationLoader`
- **Fichier :** `app/src/main/kotlin/com/kafkasl/phonewhisper/OverlayNavigationLoader.kt` (nouveau)
- **Responsabilité unique :** Charger de manière asynchrone et annulable (par génération) les snapshots de navigation pastille (liste dossiers + compteurs en une seule passe sans N+1, état modèle LFM + brouillon réunion).
- **Contrats :**
  - `data class NotesMenuSnapshot(val actualView: NotesView, val folders: List<FolderSummary>, val notes: List<TranscriptNote>, val unfiledCount: Int, val hasAnyNotes: Boolean)`
  - `data class QuickFormatSnapshot(val lfmInstalled: Boolean, val recoveredMeeting: MeetingDraft?)`
  - `loadNotes(view, onLoaded)` / `loadQuickFormat(onLoaded)` / `cancel()` : exécution en arrière-plan, callback UI ignoré si une requête plus récente ou un `cancel()` est intervenu.

### Boîte 5 — `OverlayTranscriptEditor` + `TranscriptFollowState` / `TranscriptTailFollower` + Intégration `OverlayService`
- **Fichiers :**
  - `app/src/main/kotlin/com/kafkasl/phonewhisper/OverlayTranscriptEditor.kt`
  - `app/src/main/kotlin/com/kafkasl/phonewhisper/TranscriptFollowState.kt`
  - `app/src/main/kotlin/com/kafkasl/phonewhisper/TranscriptTailFollower.kt`
  - `app/src/main/kotlin/com/kafkasl/phonewhisper/OverlayService.kt`
- **Responsabilité unique :**
  - `OverlayTranscriptEditor` : différer `beginEditing()` / `acquireWindow()` à `ACTION_UP` court (`!moved`) pour permettre au `ScrollView` de scroller librement sans lutte de focus ni ouverture intempestive du clavier ; exposer `var onCaretTargeted: (Int) -> Unit = {}`.
  - `TranscriptFollowState` : `AUTO_RESUME_MS = 3_000L`, `ready()` retourne `false` lorsque `editing == true` (clavier ouvert).
  - `TranscriptTailFollower` : cible le scroll vers la ligne du curseur actif (ou le bas en fin de texte) en douceur (`smoothScrollTo`), et expose `isDetachedFromTarget` / callback de visibilité pour le bouton flottant `↓`.
  - `OverlayService` :
    - Câble `LivePreviewPipeline`, `AsyncDraftPersister` (avec `flushNow()` sur pause/stop/cancel/capture/destroy), `OverlayNavigationLoader`, et le cache vocabulaire.
    - Ajoute le bouton flottant `↓` dans `panelBody` (visible si décalé du suivi ou curseur ancré au milieu) qui appelle `moveAnchorToEnd()`, replace le curseur en fin et scrolle en bas.
    - Applique un feedback tactile léger immédiat au déclenchement d'un raccourci pastille.

---

## Review Focus (Cas critiques à vérifier)
1. **Zéro régression `EditableTranscript`** : tous les tests existants + insertion mid-text avec espacement avant/après, ponctuation fermante, révisions TinyASR, déplacement de curseur en cours de parole, et retour en fin.
2. **Coalescence & annulation `LivePreviewPipeline`** : 10 émissions rapides en 20 ms ne produisent qu'un seul rendu UI avec le dernier texte ; un `cancel()` empêche toute publication tardive.
3. **Intégrité `AsyncDraftPersister`** : un `flushNow()` garantit que le dernier brouillon est écrit avant pause/stop/destroy, et `cancelPending()` empêche une écriture fantôme après `clearOpenDraft()`.
4. **Anti-course `OverlayNavigationLoader`** : deux chargements rapides ne livrent que le plus récent ; zéro lecture N+1 par dossier.
5. **Gesture-first `OverlayTranscriptEditor`** : un glisser vertical (`ACTION_DOWN` → `ACTION_MOVE` > slop → `ACTION_UP`) ne déclenche jamais `acquireWindow()` ni `beginEditing()` ; un tap court place le curseur et appelle `onCaretTargeted`.
6. **Suivi 3 s & garde `editing`** : `TranscriptFollowState.ready()` reste `false` avant `3 000 ms` et tant que `editing == true`, puis repasse `true` à `3 000 ms` quand `editing == false`.
