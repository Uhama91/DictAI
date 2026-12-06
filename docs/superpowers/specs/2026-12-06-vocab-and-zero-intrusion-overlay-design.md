# Spec — Brique 1 : Écran Vocabulaire Dédié & Pastille Zéro-Gêne

**Date :** 2026-12-06  
**Branche :** `feat/brique1-vocab-overlay` (depuis `origin/main` `3ebb11d`)  
**Plateformes :** Android (Poco F7 & Pad 7, HyperOS Android 16, API 30–34) + audit macOS (`VocabularyView.swift`)

---

## 1. Problèmes à résoudre

1. **Liste de vocabulaire inaccessible en bas (Android)** :
   - Dans `MainActivity.showVocabularyDialog()`, le vocabulaire est édité dans un `EditText` multiligne brut placé directement dans un `AlertDialog` sans hauteur bornée ni gestion des insets clavier/navigation. Dès ~50–70 entrées, l'utilisateur ne peut plus descendre ni éditer le bas de la liste.
2. **Pastille flottante qui bloque les autres apps (caméra, diffusion vidéo, dialogues de permissions)** :
   - `OverlayService` maintient en permanence sa fenêtre `TYPE_APPLICATION_OVERLAY` attachée au `WindowManager`. Sur Android 12–16 / HyperOS, la présence d'une fenêtre overlay (même `View.GONE` si la fenêtre reste attachée) déclenche `FLAG_WINDOW_IS_OBSCURED` / la protection anti-tapjacking : les apps de diffusion vidéo/caméra ne peuvent pas démarrer la caméra et les boîtes de dialogue de permissions système refusent les clics.
   - Il n'existe aujourd'hui aucun moyen de masquer la pastille (ni automatiquement, ni manuellement depuis la notification ou les Paramètres Rapides).

---

## 2. Conception — Partie A : Écran Vocabulaire Dédié

### 2.1 Modèle pur (`VocabularyEntries.kt`)
- `data class VocabularyEntry(val lineIndex: Int, val rawLine: String, val source: String, val target: String?)`
  - Une ligne contenant `=>` est découpée en `source` (avant `=>`, trim) et `target` (après `=>`, trim, `null` si vide).
  - Une ligne sans `=>` est conservée comme terme simple (`source = line.trim()`, `target = null`).
- Fonctions pures dans `object VocabularyEntries` :
  - `parse(raw: String): List<VocabularyEntry>` : ignore les lignes blanches, conserve l'ordre d'origine et le `lineIndex` exact dans `raw.lines()`.
  - `filter(entries: List<VocabularyEntry>, query: String): List<VocabularyEntry>` : filtrage insensible à la casse sur `rawLine`, `source`, `target`. Si `query.isBlank()`, renvoie toutes les entrées.
  - `addLine(raw: String, line: String): String` : nettoie (`trim`), rejette les lignes vides ou contenant `\n`/`\r`, évite les doublons exacts (insensible à la casse sur la ligne normalisée), ajoute en fin de chaîne proprement sans ligne vide parasite.
  - `updateLine(raw: String, lineIndex: Int, newLine: String): String` : remplace la ligne à `lineIndex` (ou la supprime si `newLine.isBlank()`). Ignore silencieusement un index hors bornes.
  - `removeLine(raw: String, lineIndex: Int): String` : supprime la ligne à `lineIndex` en préservant toutes les autres lignes dans leur ordre exact.

### 2.2 Écran Android (`VocabularyActivity.kt`)
- Enregistré dans `AndroidManifest.xml` avec `android:exported="false"` et `android:windowSoftInputMode="adjustResize"`.
- Esthétique carnet DictAI (`ThemeTokens`, `NotebookBackgroundDrawable`, `R.font.caveat`), cohérent avec `DictationHistoryActivity`.
- Architecture garantissant l'accès intégral jusqu'à la dernière entrée (même avec 100+ lignes et clavier ouvert) :
  - Conteneur racine `LinearLayout` vertical `MATCH_PARENT × MATCH_PARENT` qui applique `ViewCompat.setOnApplyWindowInsetsListener` sur `WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()` pour ajuster le padding bas dynamiquement.
  - En-tête fixe : bouton `‹ Retour`, action `Texte brut` (ouvre un mode/dialogue plein écran scrollable pour copier/coller en masse), titre `Mon vocabulaire`, compteur (`N entrées`), champ d'ajout rapide (`Mot ou entendu => voulu` + bouton `Ajouter`), champ de recherche (`Rechercher…`).
  - Liste principale : `RecyclerView` (`layout_weight = 1f`, `height = 0`, `clipToPadding = false`, padding bas généreux `dp(88)`), `LinearLayoutManager`. Chaque ligne affiche `source → target` (ou `source` seul), tap pour éditer la ligne, bouton supprimer dédié (`contentDescription = "Supprimer ..."`).
  - Toute écriture passe par `SyncVocabulary.reconcileEdit(beforeRaw, afterRaw, Vocabulary.getRaw(this))` puis `Vocabulary.setRaw(...)` pour ne jamais écraser une entrée synchronisée en arrière-plan.
  - Observe `PreferenceSyncCoordinator.observeData` pour rafraîchir la liste en direct.
- `MainActivity.kt` : remplace l'appel à `showVocabularyDialog()` par `startActivity(Intent(this, VocabularyActivity::class.java))` et **supprime** `showVocabularyDialog()` (réduit la taille de `MainActivity.kt`).

### 2.3 Audit & Renfort macOS (`VocabularyView.swift`)
- Ajouter un padding bas explicite dans `LazyVStack` de `VocabularyView.swift` (`padding(.bottom, 28)`) et couvrir la liste de 100 entrées + filtrage dans un test Swift dédié (`VocabularyViewTests.swift`).

---

## 3. Conception — Partie B : Pastille Zéro-Gêne

### 3.1 Politique pure (`OverlaySuppressionPolicy.kt`)
- `enum class SuppressionReason { MANUAL_HIDDEN, SYSTEM_PERMISSION_DIALOG, CAMERA_IN_USE, EXCLUDED_APP }`
- `data class OverlaySuppressionState(...)` :
  - `manualHidden: Boolean = false`
  - `autoHideOnPermissionDialogs: Boolean = true`
  - `autoHideOnCamera: Boolean = true`
  - `activeForegroundPackage: String? = null`
  - `ownPackageName: String = "com.uhama.whisperpin"`
  - `cameraInUseByOtherApp: Boolean = false`
  - `ownCameraActive: Boolean = false`
  - `excludedPackages: Set<String> = emptySet()`
- `data class SuppressionDecision(val shouldDetachWindow: Boolean, val reasons: Set<SuppressionReason>)`
- Règles déterministes dans `OverlaySuppressionPolicy.evaluate(state)` :
  1. `MANUAL_HIDDEN` si `manualHidden == true`.
  2. `SYSTEM_PERMISSION_DIALOG` si `autoHideOnPermissionDialogs && activeForegroundPackage in SYSTEM_PERMISSION_PACKAGES` (`com.google.android.permissioncontroller`, `com.android.permissioncontroller`, `com.lbe.security.miui`, `com.android.packageinstaller`, `com.google.android.packageinstaller`, `com.miui.packageinstaller`).
  3. `CAMERA_IN_USE` si `autoHideOnCamera && cameraInUseByOtherApp && !ownCameraActive`.
  4. `EXCLUDED_APP` si `activeForegroundPackage != null && activeForegroundPackage != ownPackageName && activeForegroundPackage in excludedPackages`.
  5. `shouldDetachWindow = reasons.isNotEmpty()`.
- `DEFAULT_EXCLUDED_PACKAGES` : liste pré-remplie d'apps caméra/streaming/visio (Appareil photo MIUI/Android/Google, Twitch, TikTok, Streamlabs, PRISM Live, Zoom, Meet, Discord, Instagram, Snapchat, YouTube Studio).

### 3.2 Préférences locales (`OverlaySuppressionPrefs.kt`)
- Stockées dans `dictai_overlay_suppression` (strictement locales à l'appareil, jamais synchronisées).
- Initialisation unique des `DEFAULT_EXCLUDED_PACKAGES` au premier accès (`initialized = true`) afin que la suppression d'une app par défaut par l'utilisateur persiste définitivement.
- Expose `manualHidden`, `autoHideOnCamera`, `autoHideOnPermissionDialogs`, `excludedPackages`, `setExcluded(pkg, excluded)`.

### 3.3 Détachement réel `WindowManager` & Capteurs
- **Détachement réel obligatoire** : lorsque `shouldDetachWindow` passe à `true`, `OverlayService` (via un contrôleur dédié `OverlaySuppressionController.kt`) détache **réellement** la fenêtre pastille (`wm.removeViewImmediate(container)`) ainsi que le panneau live s'il est affiché (sans perdre le brouillon ni arrêter le service). Dès que `shouldDetachWindow` repasse à `false`, la pastille est réattachée au même emplacement (`wm.addView(container, lp)`).
- **`CameraActivityMonitor.kt`** : utilise `CameraManager.AvailabilityCallback` (`onCameraUnavailable` / `onCameraAvailable`, zéro permission requise) pour suivre l'ensemble des caméras occupées par une autre app. Ignore l'occupation quand `NoteCameraActivity` de DictAI est ouverte (`NoteCameraActivity.isActive`).
- **Détection d'app au premier plan (`OverlaySuppressionBridge.kt` + `WhisperAccessibilityService.kt`)** :
  - Ajouter `typeWindowStateChanged` dans `app/src/main/res/xml/accessibility_service_config.xml`.
  - Dans `WhisperAccessibilityService.onAccessibilityEvent`, transmettre **uniquement** `event.packageName?.toString()` (aucun texte ni contenu d'écran) sur `TYPE_WINDOW_STATE_CHANGED` vers `OverlaySuppressionBridge.onForegroundPackage(pkg)`.
- **Contrôles manuels 1-tap** :
  - Action directe dans la notification persistante de `OverlayService` : `"Masquer la pastille"` ↔ `"Afficher la pastille"` (`ACTION_TOGGLE_MANUAL_HIDE`).
  - Tuile Paramètres Rapides Android : `OverlayQuickTileService` (`TileService`, `android.permission.BIND_QUICK_SETTINGS_TILE`), état `STATE_ACTIVE` (pastille active) / `STATE_INACTIVE` (pastille masquée), synchronisée avec `OverlaySuppressionPrefs` et `OverlayService`.
- **Écran de réglages `OverlayExcludedAppsActivity.kt`** :
  - Accessible depuis `MainActivity` → Préférences → `"Masquage automatique & apps exclues"`.
  - Switches : Masquage auto caméra, Masquage auto dialogues d'autorisation, Masquer la pastille maintenant.
  - Liste recherchable et scrollable des apps installées (`<queries>` `ACTION_MAIN` / `CATEGORY_LAUNCHER` dans `AndroidManifest.xml`) avec interrupteur par app pour l'ajouter/retirer des apps exclues.

---

## 4. Contraintes de qualité & limites

- **Ne PAS dépasser 1 000 lignes** sur `MainActivity.kt` (elle doit diminuer avec la suppression de `showVocabularyDialog()`).
- **Ne PAS gonfler `OverlayService.kt`** : toute la logique de politique, prefs, caméra, pont et tuile vit dans des fichiers dédiés ; `OverlayService.kt` ne contient que le branchement minimal (détacher/réattacher la vue + action notification).
- Aucune régression sur les tests existants Android (`./gradlew :app:testDebugUnitTest`) ni macOS (`cd desktop/macos && ./scripts/test.sh`).
