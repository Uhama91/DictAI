# Spec — Brique 3 : Fiabilisation Synchronisation Multi-Appareils (Poco F7 ↔ Pad 7 ↔ MacBook)

**Date :** 2026-12-06  
**Branche :** `feat/brique3-multi-device-sync` (depuis `origin/main` `3ebb11d`)  
**Plateformes :** Android (Poco F7 & Pad 7) + macOS (MacBook)

---

## 1. Problèmes à résoudre

1. **Rejet bloquant inter-versions (`data_error` silencieux)** :
   - Sur Android (`PreferenceSyncStore.validateDocument`) comme sur macOS (`PreferenceContract.validate`), une seule clé ou valeur de préférence inconnue ou plus récente dans un réplica distant (ex. `pref:formatting_engine = "local"`, un nouveau slug `pref:cloud_cleanup_model`, ou une future préférence `pref:*`) fait échouer la validation et **interrompt 100 % de la synchronisation** (notes, dossiers, images et vocabulaire inclus).
2. **Throttling HyperOS sur `WorkManager`** :
   - Sur Android, `PreferenceSyncCoordinator.enqueue()` ne fait que planifier un `OneTimeWorkRequest`. Lorsque les modifications viennent de la pastille (`OverlayService` : nouvelle note, mot mémorisé), HyperOS retarde ou tue `WorkManager` en arrière-plan → le smartphone et la tablette restent désynchronisés.
3. **Opacité des erreurs et statut invisible** :
   - `PreferenceSyncCoordinator.runSync()` avale l'exception (`catch (_: Exception)`) sans rien enregistrer ni exposer de diagnostic.
   - Sur `MainActivity`, la ligne « Compte et synchronisation » affiche toujours un sous-titre statique : l'utilisateur ne voit pas si la synchro est à jour, en attente, en erreur ou nécessite une reconnexion.

---

## 2. Conception — Tolérance Avant/Arrière sans Affaiblir la Sécurité

### 2.1 Séparation stricte Sortant vs Entrant (Android & macOS)
- **Sortant (publication locale `captureLocal` / `validateForPublication` / `validateContent()`)** :
  - **Reste 100 % strict** : allowlist fermée, jamais de secret exporté (`pref:api_key`, etc.), jamais de valeur locale invalide, tous les tests de sécurité existants (`PreferenceContractTests`, `PreferenceSyncStoreTest`) restent strictement verts !
- **Entrant (réception des réplicas distants `validateIncoming` / `mergeRemote` / `SupabaseClient.replicas`)** :
  - Conserve tous les contrôles structurels et de sécurité (enveloppe JSON bornée, horloges valides, hashes de vocabulaire cohérents, formats valides, clés secrètes interdites par filtre `isForbiddenSecretPreferenceKey(name)` couvrant `key`, `token`, `secret`, `password`, `credential`).
  - **Tolérance avant/arrière sur `pref:*`** :
    - `pref:formatting_engine` accepte `"local"` en plus de `"cloud"` et `"off"` (prépare Brique 4 et débloque les appareils ayant encore/déjà `"local"`).
    - Une valeur d'énumération plus récente sur une préférence connue (ex. nouveau slug `pref:cloud_cleanup_model`) ou une future clé `pref:*` non secrète (format `[a-z0-9_]{1,64}`) est **acceptée en réception et préservée intacte dans le document CRDT**, mais **ignorée proprement lors de `applyDocument()`** afin de ne pas corrompre le réglage local tout en laissant notes, dossiers, images, vocabulaire et autres préférences se synchroniser normalement !
    - Lors de la republication du document fusionné (`writeReplica`), les entrées distantes forward-compatibles préservées dans le CRDT sont autorisées à être republiées sans être détruites (uniquement les entrées déjà présentes en tant que réplica distant, jamais inventées localement).

### 2.2 Synchro directe immédiate + fallback `WorkManager` (Android)
- Dans `PreferenceSyncCoordinator.kt` :
  - Ajouter un exécuteur dédié `syncExecutor` (single-thread daemon) + drapeau `AtomicBoolean` de coalescence (`immediatePending`) :
    - Lorsque `enqueue()` est appelé (après debounce 1,5 s sur modif ou `requestSync()` explicite), déclencher immédiatement `runSync()` en arrière-plan sur `syncExecutor` (qui partage `networkLock` avec `PreferenceSyncWorker`, donc zéro course critique) **ET** garder `WorkManager` uniquement si l'échange immédiat échoue pour cause réseau/offline (ou pour la cadence périodique 15 min).
    - Résultat : une note dictée ou un mot ajouté depuis `OverlayService` sur le Poco F7 arrive sur Supabase (et donc sur la Pad 7 et le MacBook) en ~2 secondes sans dépendre du bon vouloir de WorkManager sous HyperOS !

### 2.3 Diagnostics explicites & Visibilité du statut (Android + macOS)
- **Android (`SyncDiagnostic.kt`)** :
  - `SyncDiagnostic.formatError(error: Throwable): String` : produit un diagnostic structurel court **sans aucune donnée personnelle** (jamais de token, email, contenu de note ou vocabulaire) : catégorie (`HTTP 401`, `Réseau indisponible`, `Préférence incompatible : ...`, etc.), horodatage et code.
  - `SyncDiagnostic.summaryLabel(connected: Boolean, status: String, deviceCount: Int, lastSyncedAt: Long): String` : libellé concis pour la ligne « Compte et synchronisation » de `MainActivity` (ex. `"Synchronisé · 3 appareils"`, `"En attente de connexion"`, `"Reconnexion requise"`, `"Erreur de synchro — toucher pour voir"`, `"Mode local · appuyer pour connecter"`).
  - Stocker `last_error_detail` (sanitisé) dans `dictai_sync_status` et l'afficher dans `AccountSyncActivity` avec un bouton `"Copier le diagnostic"` en cas d'erreur (`data_error`, `network_error`, `reconnect`, `login_error`).
  - Afficher le statut en direct dans `MainActivity` (via `PreferenceSyncCoordinator.observe(...)`) sans dépasser 1 000 lignes dans `MainActivity.kt`.
- **macOS (`PreferenceContract.swift` + `SyncDocument.swift` + `SupabaseClient.swift` + `SyncCoordinator.swift`)** :
  - Introduire `SyncDocument.validateIncomingContent()` distinct de `validateContent()` (sortant strict) :
    - `validateContent()` (sortant) reste strict (tous les tests existants de `PreferenceContractTests` passent intact !).
    - `validateIncomingContent()` applique la même tolérance avant/arrière sur `pref:*` non secrètes et `formatting_engine = "local"`, utilisée par `SupabaseClient.replicas(_:)` et `NoteMerge`.
  - Dans `SyncCoordinator.swift` : conserver un résumé d'erreur clair dans `status` et ignorer proprement les valeurs `pref:*` futures non reconnues au lieu de bloquer les notes/vocabulaire.

---

## 3. Contraintes de qualité

- **Zéro régression** sur tous les tests de synchro existants (`PreferenceSyncStoreTest`, `AccountNotesSyncStoreTest`, `AccountSyncActivityTest`, `PreferenceSyncDocumentTest`, `PreferenceSyncEngineTest`, `PreferenceContractTests`, `SyncDocumentTests`, `NoteSyncTests`).
- **Clés API et secrets strictement locaux** : jamais exportés ni acceptés dans le contrat de synchro.
- `MainActivity.kt` reste strictement sous 1 000 lignes.
