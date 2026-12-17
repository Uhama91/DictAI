# Spec — Fluidité de l'app, ciblage au curseur et scroll fluide dans l'overlay (Android)

**Date :** 2026-12-17
**Branche de base :** `feat/local-only-tinyasr-lfm3` (`48ed447`, v0.9.25)
**Branche de travail :** `feat/overlay-fluidity-cursor`
**Périmètre :** Android uniquement

---

## 1. Contexte & Problèmes constatés

1. **Ralentissement pendant la transcription TinyASR** :
   - `OverlayService.updateLivePreview()` poste chaque émission partielle sur le thread principal (`main.post`) sans coalescence.
   - `renderLivePreview()` exécute sur le thread principal : lecture `Vocabulary.corrections()`, alignement DP `EditableTranscript.update()`, capitalisation, formatage nombres, projection images, `persistDraft()` synchrone sur disque/SharedPreferences, `updateViewLayout()` et `scroll.invalidate()`.
   - Le worker `dictai-live-asr` tourne à priorité par défaut et concurrence le thread UI / RenderThread.
2. **Décalage lors de la navigation via la pastille** :
   - `showNotesOverlay()` effectue des lectures disque/SharedPreferences synchrones en N+1 (un `notes.all(folder.id)` par dossier) sur le thread principal.
   - `showQuickFormatMenu()` vérifie l'installation du modèle LFM et lit le brouillon de réunion sur le thread principal.
   - Aucun retour visuel/tactile immédiat au déclenchement d'une action de navigation avant la construction du menu.
3. **Ciblage du texte & logique du curseur en dictée** :
   - `EditableTranscript` ajoute toujours les nouveaux mots à la fin du texte (`prefix + continuation`), même lorsque l'utilisateur a déplacé son curseur ou modifié un passage ailleurs dans l'overlay.
4. **Scroll difficile & sauts de viewport dans l'overlay** :
   - `OverlayTranscriptEditor.onTouchEvent()` appelle `beginEditing()` dès `ACTION_DOWN`, ce qui modifie `FLAG_NOT_FOCUSABLE` via `wm.updateViewLayout()` et capte le focus avant même de savoir si l'utilisateur veut scroller ou taper.
   - `TranscriptFollowState` ignore le paramètre `editing` (`@Suppress("UNUSED_PARAMETER")`) et force le retour en bas après seulement `900 ms`.

---

## 2. Décisions verrouillées (Shared Understanding)

### 2.1 Pipeline temps réel & performance TinyASR
- **Coalescence UI (`LivePreviewPipeline`)** : regrouper les émissions live sur un worker d'arrière-plan (`~100 ms`, dernier snapshot gagnant) ; exécuter les calculs texte/vocabulaire/normalisation hors thread UI ; ne poster sur `main` que le texte prêt à afficher.
- **Cache vocabulaire léger** : éviter de relire/parser SharedPreferences à chaque chunk partiel pendant une dictée.
- **Priorité CPU ASR** : appliquer `Process.THREAD_PRIORITY_BACKGROUND` dans `LiveStreamingTranscriber.Session.runWorker()` sans réduire le nombre de threads de TinyASR.
- **Persistance asynchrone du brouillon (`AsyncDraftPersister`)** : sortir `persistDraft()` du thread UI avec un debounce de `400 ms` sur un thread d'I/O dédié, et un `flushNow()` garanti à la pause, à l'arrêt, à l'annulation, avant capture d'image et à la destruction du service.

### 2.2 Navigation fluide via la pastille
- Conserver **tous** les gestes existants de la pastille (y compris `DOUBLE_TAP_MS = 280L`).
- Déplacer le chargement des données de `showNotesOverlay()` (dossiers + compteurs en une seule passe, sans N+1) et `showQuickFormatMenu()` (statut LFM + brouillon réunion) hors du thread UI via `OverlayNavigationLoader`, avec protection contre les résultats obsolètes (numéro de génération).
- Fournir un feedback tactile/visuel immédiat dès l'action utilisateur.

### 2.3 Ciblage au curseur (`EditableTranscript`)
- **Le curseur est l'unique vérité** :
  - Par défaut (ou après retour en fin), la dictée s'ajoute à la fin du texte (comportement rétrocompatible).
  - Dès que l'utilisateur place le curseur ou modifie le texte à un `offset` donné, le segment dicté jusque-là est figé (`protectedWords = raw.size`), et le point d'ancrage est fixé à cet `offset` (`before = text[0..offset)`, `after = text[offset..length)`).
  - Les nouveaux mots dictés (y compris les révisions live de TinyASR) s'insèrent proprement entre `before` et `after` :
    - espace avant si `before` est non vide et ne finit pas par un espace/retour ligne ;
    - espace après si `after` est non vide et ne commence pas par un espace/retour ligne/ponctuation fermante (`. , ; : ! ? ) ] » …`) ;
    - majuscule initiale uniquement si `before` est vide ou termine une phrase (`. ! ? … \n`).
  - L'opération retourne le texte complet **et** l'offset de curseur cible (`caretOffset` = fin du segment inséré) afin que le curseur avance au fil de la parole sans écraser `after`.
  - Tout nouveau déplacement de curseur ou modification clavier fige le segment en cours et ouvre un nouvel ancrage à la nouvelle position.
  - `moveAnchorToEnd()` fige le segment en cours et replace la cible en fin de texte.

### 2.4 Scroll fluide & retour sur la transcription
- **Gesture-first (`OverlayTranscriptEditor`)** :
  - `ACTION_DOWN` : enregistre la position et `initialOffset` sans appeler `beginEditing()` ni `acquireWindow()`.
  - `ACTION_MOVE` (> `touchSlop`) : le geste est reconnu comme scroll/drag ; le clavier ne s'ouvre pas, le focus n'est pas volé, le curseur ne bouge pas.
  - `ACTION_UP` court (`!moved`) : appelle `beginEditing()`, place le curseur à `initialOffset`, et notifie `onCaretTargeted(offset)`.
- **Suivi automatique du viewport (`TranscriptFollowState` + `TranscriptTailFollower`)** :
  - Délai de retour automatique : **`3 000 ms`** (`AUTO_RESUME_MS = 3_000L`) sans interaction tactile/scroll.
  - Suspendu tant que `editing == true` (clavier ouvert), `touching == true` ou `selected == true`.
  - Une fois prêt (clavier fermé, 3 s écoulées), fait défiler en douceur (`smoothScrollTo`) vers la **zone active de dictée** (ligne du curseur ancré ou bas du texte).
- **Bouton flottant `↓` dans l'overlay** :
  - Visible dès que la vue est décalée de la zone active ou que le curseur est ancré au milieu du texte.
  - Au clic : appelle `moveAnchorToEnd()`, replace le curseur en fin de texte, relâche l'édition si besoin et scrolle immédiatement en bas pour raccrocher le suivi live.

---

## 3. Hors-périmètre explicite (*Non-Goals*)
- Aucune modification du modèle STT TinyASR, de ses poids ou du nombre de threads natifs.
- Aucune modification des formats LFM3 en phase de test ni de leurs prompts.
- Aucun portage macOS dans cette itération.
- Aucun changement des gestes existants de la pastille (`DOUBLE_TAP_MS = 280L` conservé).

---

## 4. Modes d'échec & Résilience
- **Pause / arrêt / crash / destruction pendant un debounce brouillon** : `AsyncDraftPersister.flushNow()` vide immédiatement la dernière version en mémoire sur disque.
- **Clics rapides enchaînés dans les menus pastille** : `OverlayNavigationLoader` incrémente un compteur de génération et ignore tout résultat asynchrone périmé.
- **Déplacement du curseur en plein milieu d'une révision TinyASR** : le texte déjà affiché reste figé ; aucune duplication ni suppression du texte existant autour du curseur.
- **Blocs d'images (`OBJECT_REPLACEMENT`)** : l'ancre d'insertion opère en coordonnées `rawOffset` (via `TranscriptImageProjection`) afin de ne jamais couper ni écraser un marqueur d'image.
