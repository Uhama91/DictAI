# Plan d'Implémentation — Brique 3 : Fiabilisation Synchronisation Multi-Appareils

**Spec :** `docs/superpowers/specs/2026-12-06-multi-device-sync-reliability-design.md`  
**Worktree :** `.worktrees/brique3-multi-device-sync` (`feat/brique3-multi-device-sync`)

## Global Constraints
- Ne JAMAIS affaiblir les tests de sécurité existants (`PreferenceContractTests`, `PreferenceSyncStoreTest`, `AccountNotesSyncStoreTest`, `AccountSyncActivityTest`).
- La validation sortante (`captureLocal` / `validateContent`) reste 100 % stricte ; la tolérance avant/arrière s'applique uniquement aux préférences distantes non secrètes (`validateIncoming` / `mergeRemote` / `validateIncomingContent`).
- Jamais de secrets, tokens, emails ou texte utilisateur dans les diagnostics d'erreur.
- Garder `MainActivity.kt` strictement sous 1 000 lignes.
- Validation finale obligatoire :
  1. `./gradlew :app:testDebugUnitTest :app:assembleDebug`
  2. `cd desktop/macos && ./scripts/test.sh`
- Ne jamais utiliser `rm` (utiliser `trash`), ne jamais faire `git push`.

## Tâches ordonnées

### Tâche 1 — Tolérance avant/arrière sur Android (`PreferenceSyncStore.kt`)
- Créer un helper pur (ou méthodes dédiées dans `SyncPreferenceContract.kt`) séparant clairement :
  - `isForbiddenSecretKey(name: String): Boolean` (rejette toujours `api_key`, `key`, `token`, `secret`, `password`, `credential`, etc.)
  - `isForwardCompatibleRemotePref(key: String, value: String?): Boolean`
- Mettre à jour `PreferenceSyncStore.kt` :
  - `validateIncoming` / `mergeRemote` / `previewRemote` acceptent `"local"` pour `pref:formatting_engine` ainsi que les futures clés/valeurs `pref:*` non secrètes (en conservant la validation stricte des notes, dossiers, assets, formats, vocabulaire et secrets).
  - `applyDocument` applique uniquement les préférences et valeurs reconnues localement et ignore sans erreur les valeurs futures (sans écraser les réglages locaux ni planter la synchro).
  - Préserver les entrées distantes forward-compatibles lors de la fusion/republication afin qu'une tablette plus ancienne n'efface pas les réglages d'un téléphone plus récent.
- Commit atomique `feat(sync-android): make remote preference validation forward-compatible`.

### Tâche 2 — Synchro directe anti-throttling HyperOS + Diagnostics & Badge Statut (`SyncDiagnostic.kt`, `PreferenceSyncCoordinator.kt`, `AccountSyncActivity.kt`, `MainActivity.kt`)
- Créer `SyncDiagnostic.kt` (`formatError`, `summaryLabel`, sans PII).
- Dans `PreferenceSyncCoordinator.kt` :
  - Ajouter un exécuteur direct coalescé (`syncExecutor`) exécutant `runSync()` immédiatement lors d'un `enqueue()` (tout en gardant `WorkManager` comme filet de secours offline et périodique).
  - Enregistrer `lastErrorDetail()` (sanitisé via `SyncDiagnostic.formatError`) dans `dictai_sync_status` au lieu d'avaler silencieusement les exceptions.
- Mettre à jour `AccountSyncActivity.kt` pour afficher le détail du dernier diagnostic en cas d'erreur + bouton `"Copier le diagnostic"`.
- Mettre à jour `MainActivity.kt` pour afficher `SyncDiagnostic.summaryLabel(...)` sur la ligne `"Compte et synchronisation"` (en restant < 1 000 lignes).
- Commit atomique `feat(sync-android): add direct sync dispatch, sanitized diagnostics and live status badge`.

### Tâche 3 — Tolérance avant/arrière et robustesse sur macOS (`PreferenceContract.swift`, `SyncDocument.swift`, `SupabaseClient.swift`, `SyncCoordinator.swift`)
- Dans `PreferenceContract.swift` et `SyncDocument.swift` :
  - Conserver `validateContent()` strict pour l'export/publication (tous les tests existants de `PreferenceContractTests` restent verts).
  - Ajouter `validateIncomingContent()` tolérant `"local"` sur `formatting_engine` et les futures clés/valeurs `pref:*` non secrètes (tout en rejetant les clés secrètes comme `pref:api_key`, les hashes vocabulaire invalides et les formats hors limites).
- Brancher `validateIncomingContent()` dans `SupabaseClient.replicas(_:)` et `NoteMerge` / `LibraryStore` afin qu'un réplica Android plus récent ne casse jamais la synchro Mac (et que les préférences futures restent préservées dans le CRDT).
- Commit atomique `feat(sync-macos): make remote preference validation forward-compatible with Android`.

### Tâche 4 — Vérification complète (Android + macOS)
- Exécuter `./gradlew :app:testDebugUnitTest :app:assembleDebug` et `cd desktop/macos && ./scripts/test.sh`.

## Review Focus (Thermo-Nuclear Audit)
- Vérifier qu'une clé secrète distante (`pref:api_key`, `pref:openrouter_key`, `pref:access_token`) reste TOUJOURS rejetée même en entrant.
- Vérifier qu'un appareil ancien (ne connaissant pas `formatting_engine="local"` ou `pref:future_flag="true"`) fusionne proprement notes + vocabulaire + dossiers SANS tomber en `data_error` ET SANS effacer la préférence distante lors de la republication.
- Vérifier la sécurité concurrence de `syncExecutor` + `PreferenceSyncWorker` (zéro deadlock sur `networkLock` / `onMain`, pas de double-exécution simultanée).
- Vérifier `MainActivity.kt` < 1 000 lignes.
