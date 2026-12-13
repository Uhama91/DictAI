# Plan d'Implémentation — Brique 2 : Insertion Fiabilisée & Persistance Accessibilité

**Spec :** `docs/superpowers/specs/2026-12-06-insertion-and-a11y-persistence-design.md`  
**Worktree :** `.worktrees/brique2-insertion-a11y` (`feat/brique2-insertion-a11y`)

## Global Constraints
- Ne JAMAIS affaiblir ni casser les tests existants (`InjectionControllerTest`, `AccessibilityConnectionTest`, `AccessibilitySetupTest`, `TextInsertionTests`).
- Isoler toute logique pure dans des modules dédiés (`LastFocusedTargetTracker.kt`, `AccessibilityHealthPolicy.kt`, `AccessibilityHealthStore.kt`, `InsertionTargetRecovery.swift`).
- Ne jamais stocker ni logger de texte utilisateur, de contenu de champ ou de mot de passe.
- Validation finale obligatoire avant clôture :
  1. `./gradlew :app:testDebugUnitTest :app:assembleDebug`
  2. `cd desktop/macos && ./scripts/test.sh`
  3. Test unitaire du script shell `resolve-signing-identity.sh` (test de priorité déterministe).
- Ne jamais utiliser `rm` (utiliser `trash`), ne jamais faire `git push`.

## Tâches ordonnées

### Tâche 1 — `LastFocusedTargetTracker.kt` & durcissement `WhisperAccessibilityService.kt`
- Créer `app/src/main/kotlin/com/kafkasl/phonewhisper/LastFocusedTargetTracker.kt` :
  - Mémorisation bornée par TTL (`30_000 ms` par défaut), rejet des nœuds DictAI et sensibles, purge automatique lors d'un changement d'application externe (callback `onEvict` pour recycler proprement les `AccessibilityNodeInfo`).
- Ajouter `selectBestInsertionCandidate` dans `InjectionController.kt` (ou helper dédié) combinant candidats vivants + dernier nœud mémorisé sans modifier le contrat des fonctions existantes.
- Mettre à jour `app/src/main/res/xml/accessibility_service_config.xml` (`typeViewFocused|typeViewTextSelectionChanged|typeWindowStateChanged`) et `WhisperAccessibilityService.kt` :
  - Enregistrer le dernier nœud éditable externe dans `onAccessibilityEvent` (en ignorant DictAI, IME, et champs sensibles).
  - Envelopper `onAccessibilityEvent`, `inject`, `isActiveTargetSensitive`, `onServiceConnected` dans une protection anti-crash `Throwable` pour empêcher Android/HyperOS de désactiver le service sur erreur OEM.
  - Utiliser le nœud mémorisé rafraîchi en secours lors de `inject(text)` et recycler systématiquement les `AccessibilityNodeInfo`.
- Commit atomique `feat(a11y): track last focused external target and harden WhisperAccessibilityService`.

### Tâche 2 — Santé Accessibilité HyperOS (`AccessibilityHealthPolicy.kt`, `AccessibilityHealthStore.kt`, Notification & `OnboardingActivity.kt`)
- Créer `AccessibilityHealthPolicy.kt` et `AccessibilityHealthStore.kt`.
- Marquer `AccessibilityHealthStore.markConnected(this)` dans `WhisperAccessibilityService.onServiceConnected()`.
- Mettre à jour `OverlayService.buildNotification()` pour afficher une alerte proactive 1-tap lorsqu'HyperOS décroche le service (`RECONNECT_REQUIRED` ou `REVOKED_AFTER_USE`).
- Enrichir les étapes Xiaomi/HyperOS de `OnboardingActivity.kt` avec les 4 réglages réels Poco F7 / Pad 7 (paramètres restreints en bas de fiche app, désactiver l'interruption d'activité si inutilisée, batterie sans restriction, démarrage automatique / verrouillage récents).
- Commit atomique `feat(a11y): add proactive HyperOS health alerts and complete MIUI checklist`.

### Tâche 3 — macOS : Signature locale stable (`resolve-signing-identity.sh`, `setup-local-signing.sh`, `build-app.sh`)
- Créer `desktop/macos/scripts/resolve-signing-identity.sh` avec fonction/mode testable acceptant une liste d'identités sur stdin ou via `DICTAI_AVAILABLE_IDENTITIES` pour les tests sans dépendre du Trousseau CI.
- Créer `desktop/macos/scripts/setup-local-signing.sh` (création idempotente d'un certificat local Code Signing `"DictAI Local Signing"`).
- Brancher `resolve-signing-identity.sh` dans `desktop/macos/scripts/build-app.sh`.
- Commit atomique `fix(macos-signing): auto-resolve stable local signing identity to preserve TCC accessibility`.

### Tâche 4 — macOS : Re-capture de secours sur cible AX obsolète (`TextInsertion.swift`)
- Ajouter la politique pure `InsertionTargetRecovery` dans `desktop/macos/Sources/DictAICore/` (ou `Services/InsertionTargetPolicy.swift`) et l'intégrer dans `TextInsertion.swift` : si l'élément AX capturé avant la dictée est devenu stale (ne répond plus ou a perdu le focus alors que l'app cible est bien revenue au premier plan), tenter une re-capture unique `captureField()` sur l'application réactivée avant de renoncer.
- Commit atomique `fix(macos-insertion): re-probe focused AX target when captured element becomes stale`.

### Tâche 5 — Vérification complète (Android + macOS + Script signing)
- Exécuter `./gradlew :app:testDebugUnitTest :app:assembleDebug`, `cd desktop/macos && ./scripts/test.sh` et vérifier le script `resolve-signing-identity.sh`.

## Review Focus (Thermo-Nuclear Audit)
- Vérifier zéro fuite de `AccessibilityNodeInfo` (chaque `obtain()` a un `recycle()` garanti sur éviction, remplacement, `onDestroy`/`onUnbind`).
- Vérifier que le tracker ne mémorise JAMAIS un champ mot de passe / sensible ni une vue appartenant à DictAI ou au clavier IME (`inputmethod`).
- Vérifier que `build-app.sh` reste 100 % compatible CI (repli `-` si aucun certificat présent, aucune interaction bloquante).
- Vérifier la propreté des frontières : aucune condition ad-hoc dispersée dans `OverlayService.kt` ou `TextInsertion.swift`.
