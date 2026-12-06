# Spec — Brique 2 : Insertion Fiabilisée & Persistance Accessibilité (Android HyperOS + macOS)

**Date :** 2026-12-06  
**Branche :** `feat/brique2-insertion-a11y` (depuis `origin/main` `3ebb11d`)  
**Plateformes :** Android (Poco F7 & Pad 7, HyperOS Android 16) + macOS (MacBook)

---

## 1. Problèmes à résoudre

1. **Bugs d'insertion dans les champs de texte (Android & macOS)** :
   - Sur Android, `WhisperAccessibilityService.onAccessibilityEvent` est actuellement vide : le service ne mémorise pas le dernier champ éditable focalisé avant que l'utilisateur touche la pastille. Dans les apps WebView, ChatGPT, WhatsApp, Compose ou Flutter, le focus disparaît ou devient inaccessible le temps du tap → échec d'insertion et repli forcé vers le presse-papiers.
   - Si un nœud cible renvoie `isFocused == false` ou échoue à `ACTION_SET_TEXT`, le service n'essaie pas de re-focaliser un nœud mémorisé rafraîchi.
   - Sur macOS, certains éditeurs (Electron, navigateurs, terminaux) remplacent leur élément AX pendant la dictée ; si l'élément capturé au début devient invalide (`stale`), l'insertion échoue au lieu de re-sonder le champ focalisé courant de l'application cible.
2. **Perte / décrochage de l'autorisation d'Accessibilité** :
   - **macOS** : `desktop/macos/scripts/build-app.sh` signe en ad-hoc (`-`) par défaut → à chaque build, le CDHash change et macOS révoque immédiatement l'autorisation Accessibilité TCC.
   - **Android HyperOS** : Android interdit à une app non-système de s'auto-activer en Accessibilité, mais HyperOS provoque des décrochages fréquents (`ENABLED_NOT_CONNECTED`) suite à un crash non capturé du service, aux économies d'énergie MIUI ou à « Interrompre l'activité si inutilisée », sans alerte proactive ni raccourci 1-tap.

---

## 2. Conception — Partie A : Android (Insertion & Stabilité HyperOS)

### 2.1 Mémorisation sûre du dernier champ focalisé (`LastFocusedTargetTracker.kt`)
- Classe pure et testable (`internal class LastFocusedTargetTracker<T>(...)`) :
  - Mémorise le dernier candidat externe (non-DictAI, non-sensible/non-mot de passe) reçu lors de `TYPE_VIEW_FOCUSED` ou `TYPE_VIEW_TEXT_SELECTION_CHANGED` avec son `packageName` et son `timestampMs`.
  - **TTL borné** (par défaut `30_000 ms`) : au-delà, le candidat expiré est ignoré (évite d'injecter dans un ancien champ obsolète).
  - **Invalidation par changement d'app** : si l'utilisateur change d'application externe (autre `packageName` non-DictAI et non-clavier IME), l'ancien nœud d'une autre app est immédiatement purgé (et recyclé côté service Android).
  - **Zéro contenu sensible** : rejette tout nœud sensible (`SensitiveInputPolicy.isSensitive(...) == true`) ou appartenant à DictAI.
- Intégration dans `WhisperAccessibilityService.kt` + `accessibility_service_config.xml` :
  - Ajouter `typeViewTextSelectionChanged` et `typeWindowStateChanged` à `accessibilityEventTypes` dans `accessibility_service_config.xml`.
  - Protéger **intégralement** `onAccessibilityEvent`, `onServiceConnected`, `inject`, `isActiveTargetSensitive` par `runCatching` / `try-catch(Throwable)` afin qu'aucune exception OEM (`IllegalStateException`, `DeadObjectException`, `SecurityException`) ne fasse tuer le service par Android !
  - Lors de `inject(text)`, combiner les candidats vivants de la fenêtre active + le dernier nœud mémorisé (uniquement si `node.refresh()` réussit et que son `packageName` correspond à la fenêtre externe active ou qu'aucune cible vivante focalisée n'existe) via une fonction pure `selectBestInsertionCandidate` dans `InjectionController.kt` (sans casser aucun test existant de `InjectionControllerTest.kt`).
  - Recycle systématiquement tout `AccessibilityNodeInfo` cloné/remplacé/expiré (zéro fuite mémoire sur longues sessions).

### 2.2 Santé & Persistance Accessibilité HyperOS (`AccessibilityHealthPolicy.kt` + `OnboardingActivity.kt`)
- Modèle pur `AccessibilityHealthPolicy.kt` :
  - `enum class AccessibilityHealthAlert { NONE, RECONNECT_REQUIRED, REVOKED_AFTER_USE }`
  - `fun evaluate(status: AccessibilityServiceStatus, wasEverConnected: Boolean): AccessibilityHealthAlert` :
    - `CONNECTED` → `NONE`
    - `ENABLED_NOT_CONNECTED` → `RECONNECT_REQUIRED` (le switch Android est ON mais HyperOS a décroché le binder !)
    - `DISABLED` et `wasEverConnected == true` → `REVOKED_AFTER_USE`
    - `DISABLED` et `wasEverConnected == false` → `NONE` (l'utilisateur n'a pas encore activé l'insertion auto)
- `AccessibilityHealthStore.kt` : persiste localement (`dictai_a11y_health`) `wasEverConnected: Boolean`, `lastConnectedAtMs: Long`, `disconnectCount: Int`. Marqué connecté dès `WhisperAccessibilityService.onServiceConnected()`.
- **Alerte proactive 1-tap** :
  - Dans `OverlayService.buildNotification()`, lorsque `AccessibilityHealthPolicy.evaluate(...) != NONE`, afficher un texte explicite (ex. *"Insertion déconnectée par Android — touchez pour rétablir"*) avec un `ContentIntent` ouvrant directement l'écran d'aide / réglages d'accessibilité.
  - Dans `OnboardingActivity.kt` : encoder clairement les **4 étapes HyperOS réelles** validées sur Poco F7 & Pad 7 (`Autoriser les paramètres restreints` en bas de fiche app, désactiver `Interrompre l'activité si inutilisée`, `Batterie sans restriction`, `Démarrage automatique / Verrouiller dans les récents`), masquées hors appareils Xiaomi/Redmi/Poco.

---

## 3. Conception — Partie B : macOS (Signature Stable + Insertion Durcie)

### 3.1 Résolution automatique d'identité de signature stable (`desktop/macos/scripts/`)
- Créer `desktop/macos/scripts/resolve-signing-identity.sh` (testable isolément) :
  - Ordre de priorité déterministe :
    1. Variable d'environnement `DICTAI_SIGNING_IDENTITY` si non vide.
    2. Identité `Developer ID Application:` présente dans le Trousseau (`security find-identity -v -p codesigning`).
    3. Identité locale stable `DictAI Local Signing` présente dans le Trousseau.
    4. Repli `-` (ad-hoc, ex. CI GitHub sans certificat).
- Créer `desktop/macos/scripts/setup-local-signing.sh` : script idempotent qui crée (une seule fois) un certificat auto-signé Code Signing `"DictAI Local Signing"` dans le Trousseau login de l'utilisateur afin que les builds locaux conservent **à vie** le même Designated Requirement TCC (zéro perte d'Accessibilité après mise à jour).
- Mettre à jour `desktop/macos/scripts/build-app.sh` pour utiliser `resolve-signing-identity.sh` au lieu de `-` en dur, et afficher clairement l'identité retenue (avec rappel si repli ad-hoc).

### 3.2 Durcissement de l'insertion macOS (`InsertionTargetPolicy.swift` & `TextInsertion.swift`)
- Ajouter une fonction pure `InsertionTargetRecovery.shouldRetryStaleCapture(hasTarget: Bool, focusedMatchesTarget: Bool, hasExternalApp: Bool): Bool` dans `DictAICore` / `DictAI` et câbler une **seconde capture de secours** dans `TextInsertion.insert(_:)` : si le `AXUIElement` capturé avant la dictée est devenu obsolète (cas fréquent sur Electron / Antigravity / navigateurs après retouche), réactiver l'app cible puis re-sonder `captureField()` une fois avant d'échouer !

---

## 4. Contraintes de qualité

- **Zéro régression** sur tous les tests existants (`InjectionControllerTest.kt`, `AccessibilityConnectionTest.kt`, `AccessibilitySetupTest.kt`, `TextInsertionTests.swift`, etc.).
- Garder `WhisperAccessibilityService.kt` et `OverlayService.kt` propres et modulaires (extraire `LastFocusedTargetTracker.kt` et `AccessibilityHealthPolicy.kt`).
- Zéro stockage de texte dicté ou de contenu de champ dans les diagnostics/prefs de santé.
