# Spécification de Conception — Mode Réunion Pseudo-Live Cloud (DictAI)

**Date :** 4 novembre 2026  
**Statut :** Validé après cadrage et Spike de faisabilité  
**Branche cible :** `codex/cloud-meeting-mode`  
**Périmètre :** Android (Poco F7, Pad 7, standard Android 11+ / API 30+), portage ultérieur macOS  

---

## 1. Contexte & Objectifs

### 1.1 Problématique historique
Fin septembre 2026, un prototype local de mode Réunion avait été conçu sur Android avec `NeMo-Speech.cpp` et deux modèles GGUF locaux (~850 Mo). Ce prototype a été abandonné le 11 octobre 2026 pour simplifier DictAI : la charge mémoire excessive, le temps de compilation JNI et la lourdeur des modèles locaux dégradaient l'autonomie et entraient en conflit avec les contraintes d'arrière-plan de Xiaomi HyperOS.

### 1.2 Opportunité et validation empirique
La disponibilité d'architectures multimodales audio performantes et économiques via OpenRouter (`google/gemini-2.5-flash-lite` et modèles dérivés) permet de repenser intégralement cette fonctionnalité :
- **Zéro poids local** : aucun fichier de plusieurs centaines de mégaoctets à télécharger sur le smartphone.
- **Diarisation et attribution précises** : identification de 1 à 8 locuteurs distincts avec balisage structuré (`<spk:0>`, `<spk:1>`, etc.).
- **Pseudo-live avec latence minime** : découpage en blocs de 10 à 14 secondes sur les silences naturels, traité en ~1,3 seconde par le cloud (différé imperceptible pour un suivi de réunion).
- **Stabilité des locuteurs par ancrage vocal (*Voice-Anchor Prefix*)** : pour contourner la nature sans état (*stateless*) des API cloud et l'ordonnancement par ordre d'arrivée (*arrival-order*), chaque bloc envoyé est précédé d'un extrait de référence de 2,5 s pour chaque intervenant déjà identifié. Validé à 100 % lors du Spike du 3 novembre 2026 (aucune inversion d'identité même en cas de changement d'ordre de prise de parole).
- **Coût dérisoire** : ~0,0001 $ par bloc de 12 s, soit ~0,02 $ à 0,03 $ pour 1 heure entière de réunion.

### 1.3 Objectifs du système
1. Offrir un enregistreur de réunion dédié accessible depuis l'écran Carnet / Notes de DictAI.
2. Garantir la continuité ininterrompue de l'enregistrement en arrière-plan via un `ForegroundService` audio certifié HyperOS.
3. Afficher en quasi-direct la transcription ordonnée par intervenant avec défilement fluide.
4. Permettre le renommage immédiat, rétroactif et proactif des intervenants en un toucher (ex. *Personne 1* $\rightarrow$ *Marc*).
5. Résister aux pannes ou coupures réseau temporaires grâce à une file FIFO locale sans perte d'échantillons.
6. Sauvegarder la séance finalisée sous forme de `TranscriptNote` exploitable et synchronisable, en purgeant intégralement les fichiers audio temporaires conformément au standard de confidentialité de DictAI.

---

## 2. Architecture Globale

Le sous-système de réunion est complètement découplé de la pastille de dictée rapide (`OverlayService`), évitant toute régression ou complexité superflue dans le service d'injection d'accessibilité.

```
                          ┌─────────────────────────┐
                          │       MainActivity      │
                          │   (Bouton "Réunion")    │
                          └────────────┬────────────┘
                                       │ Intent
                                       ▼
                          ┌─────────────────────────┐
                          │     MeetingActivity     │  <─ UI interactive (tours,
                          └────────────┬────────────┘     renommage, pause, fin)
                                       │ Binder / StateFlow
                                       ▼
                       ┌───────────────────────────────┐
                       │     MeetingSessionService     │  <─ Foreground Service
                       │ (Foreground type: microphone) │     Wakelock + AudioRecord
                       └───────────────┬───────────────┘
                                       │
        ┌──────────────────────────────┼──────────────────────────────┐
        ▼                              ▼                              ▼
┌───────────────┐            ┌───────────────────┐          ┌───────────────────┐
│  AudioChunker │            │ SpeakerAnchorCache│          │  CloudMeetingSTT  │
│ 16 kHz PCM    │            │ 2.5s / locuteur   │          │ OkHttp OpenRouter │
│ VAD silences  │            │ (max 8 voix en RAM│          │ File FIFO & retry │
└───────┬───────┘            └─────────┬─────────┘          └─────────┬─────────┘
        │                              │                              │
        └──────────────────────────────┼──────────────────────────────┘
                                       ▼
                       ┌───────────────────────────────┐
                       │       MeetingProjection       │
                       │ Réducteur de tours de parole  │
                       │ & Générateur TranscriptNote   │
                       └───────────────┬───────────────┘
                                       │
                                       ▼
                       ┌───────────────────────────────┐
                       │ AndroidTranscriptNoteStorage  │
                       │ & PreferenceSyncCoordinator   │
                       └───────────────────────────────┘
```

---

## 3. Spécification Détaillée des Composants

### 3.1 `MeetingSessionService` (Service d'arrière-plan audio)
- **Déclaration Manifest** : `android:foregroundServiceType="microphone"`, exporté `false`.
- **Démarrage & Cycle de vie** :
  - Démarré via `Context.startForegroundService(intent)` dès l'ouverture de `MeetingActivity`.
  - Notification persistante gérée via `NotificationManager` :
    - Canal : `dictai_meeting_channel` (Importance Low/Default, silencieux).
    - Titre : « DictAI — Réunion en cours ».
    - Texte : Chronomètre actif (`00:12:45`) et statut réseau (« En direct » ou « X blocs en attente »).
    - Actions de notification : Bouton « Ouvrir » et Bouton « Pause / Reprendre ».
  - `startForeground()` appelé dans les 5 secondes conformément aux règles Android 12+/14+.
  - Maintient un `PowerManager.WakeLock` (`PARTIAL_WAKE_LOCK`) actif uniquement durant l'enregistrement pour neutraliser les tueurs de tâches HyperOS.
- **Communication avec l'UI** :
  - Fournit un `LocalBinder` retournant un `StateFlow<MeetingSessionState>`.
  - `MeetingSessionState` expose : `status` (IDLE, RECORDING, PAUSED, FINALIZING, ERROR), `durationMs`, `turns: List<SpeakerTurn>`, `participants: Map<Int, String>`, `pendingChunksCount`, `amplitude`.

### 3.2 `AudioChunker` (Découpage adaptatif PCM)
- **Capture** : `AudioRecord` configuré en `AudioFormat.CHANNEL_IN_MONO`, `AudioFormat.ENCODING_PCM_16BIT`, fréquence d'échantillonnage `16000 Hz` (32 000 octets/seconde).
- **Logique de fenêtrage** :
  - Les octets sont accumulés dans un tampon glissant.
  - De 0 à 10,0 secondes : accumulation ininterrompue.
  - De 10,0 à 14,0 secondes : analyse de l'amplitude RMS sur des tranches de 100 ms. Si l'amplitude tombe sous le seuil de silence relatif ($< -35\text{ dBFS}$) pendant au moins 200 ms consécutives, une coupure naturelle est validée.
  - À 14,0 secondes : si aucune pause naturelle n'est survenue (locuteur ininterrompu), coupure ferme à 14,0 s.
- **Émission** : Le bloc PCM extrait est encapsulé dans un objet `AudioChunk(chunkIndex, startTimestampMs, endTimestampMs, pcmBytes)`.

### 3.3 `SpeakerAnchorCache` (En-tête d'ancrage vocal)
- **Mémoire vive** : Conserve une structure `Map<Int, ByteArray>` associant chaque identifiant d'intervenant ($0 \le \text{speakerId} \le 7$) à un échantillon PCM 16 kHz de 2,5 secondes (exactement 80 000 octets).
- **Acquisition d'ancrage** :
  - Dès qu'un nouveau locuteur `<spk:X>` est détecté dans le texte renvoyé pour un bloc donné, l'application extrait 2,5 secondes d'audio situées au sein de l'intervalle de temps correspondant à cette prise de parole et l'enregistre comme référence immuable pour $\text{spk}:X$.
- **Génération du préfixe** :
  - Pour transcrire le bloc $N$, `SpeakerAnchorCache` génère un préfixe ordonné :
    $$\text{Prefix} = \text{Anchor}_0 + \text{Anchor}_1 + \dots + \text{Anchor}_{K-1}$$
  - Si aucun locuteur n'est encore connu ($N=0$), le préfixe est vide.
  - Le bloc global envoyé au cloud est $\text{Payload} = \text{Prefix} + \text{Chunk}_N$.
  - La durée d'ancrage $D_{\text{anchor}} = K \times 2,5\text{ s}$ est transmise au parseur pour exclure les tours de parole appartenant au préfixe.

### 3.4 `CloudMeetingSTT` (Client OpenRouter & File FIFO)
- **Chiffrement de la clé** : Récupère la clé OpenRouter stockée de façon sécurisée via l'alias KeyStore existant (`CloudCleanup`). Si la clé est absente, l'enregistrement refuse de démarrer et oriente l'utilisateur vers la saisie de la clé.
- **Format de requête** :
  - `POST https://openrouter.ai/api/v1/chat/completions`
  - Modèle par défaut : `google/gemini-2.5-flash-lite` (configurable via `CloudModelCatalog`).
  - Messages :
    - `system` : *"Tu es un transcripteur professionnel de réunion en français. Transcris fidèlement tout cet enregistrement sans omettre de propos. Attribue chaque prise de parole à son locuteur avec les balises explicites <spk:0>, <spk:1>, <spk:2> selon l'ordre d'apparition de chaque voix. Conserve strictement l'orthographe des noms et termes techniques."*
    - `user` : audio base64 en format WAV mono 16 kHz.
- **Résilience & Gestion de file** :
  - File FIFO en mémoire (`ArrayDeque<AudioChunk>`).
  - En cas d'erreur transitoire (HTTP 429, 502, 503, `SocketTimeoutException`) : politique de réessai avec backoff exponentiel (1 s, 2 s, 4 s, max 10 s).
  - L'enregistrement micro ne s'arrête jamais. Les blocs continuent de s'empiler.
  - Quand la connexion revient, les requêtes sont envoyées strictement dans l'ordre de la file FIFO.
- **Extraction du texte** :
  - Suppression automatique des segments textuels situés dans la fenêtre $t < D_{\text{anchor}}$.
  - Regex d'extraction : `<spk:(\d+)>(.*?)(?:</spk:\1>|(?=<spk:\d+>)|$)`.
  - Nettoyage des balises résiduelles et normalisation des espaces.

### 3.5 `MeetingProjection` & `TranscriptNote`
- **Modèle de données** :
  ```kotlin
  data class SpeakerTurn(
      val turnId: String = UUID.randomUUID().toString(),
      val speakerIndex: Int,
      val text: String,
      val timestampMs: Long
  )
  
  data class MeetingParticipant(
      val speakerIndex: Int,
      val customName: String? = null
  ) {
      val displayName: String get() = customName ?: "Personne ${speakerIndex + 1}"
  }
  ```
- **Renommage dynamique** :
  - La méthode `renameParticipant(speakerIndex: Int, newName: String)` met à jour la table des noms.
  - L'Activity réémet instantanément la liste mise à jour des `SpeakerTurn` : tous les affichages passés et futurs basculent sur le nouveau nom.
- **Génération de la Note finale** :
  - À la clôture de la réunion, les tours sont concaténés selon le format canonique Markdown de DictAI :
    ```markdown
    # Réunion du 4 novembre 2026 à 10:15
    
    **Marc** (00:00) :
    Bonjour à tous, ouvrons cette réunion sur le projet DictAI.
    
    **Julie** (00:06) :
    Merci Marc. De mon côté les maquettes de l'interface sont prêtes.
    ```
  - La note est enregistrée dans `AndroidTranscriptNoteStorage` avec métadonnées complètes et prête pour la synchronisation Supabase.

---

## 4. Interface Utilisateur (`MeetingActivity`)

### 4.1 Écran de Réunion
- **En-tête supérieur** :
  - Bouton retour ($\leftarrow$) : replie l'Activity vers l'accueil sans couper la réunion (service d'arrière-plan actif).
  - Titre dynamique : *« Réunion en cours »* ou *« Réunion en pause »*.
  - Chronomètre grand format (`00:14:32`) et vumètre d'amplitude discret.
  - Badge de statut réseau : point vert *« En direct »* ou pastille orange *« Hors-ligne (3 blocs en attente) »*.
- **Barre horizontale des intervenants** :
  - Chips défilables horizontalement : `[Marc ✏️]`, `[Personne 2 ✏️]`, etc.
  - Un clic ouvre un dialogue `AlertDialog` sobre avec champ texte autofocus pour renommer l'intervenant.
- **Corps chronologique de transcription** :
  - `RecyclerView` vertical avec séparateurs élégants entre tours de parole.
  - Couleur distincte et lisible pour chaque intervenant.
  - Défilement automatique vers le bas lors de l'arrivée de nouveaux blocs.
  - Bouton flottant semi-transparent *« Revenir au direct ↓ »* si l'utilisateur fait défiler la vue vers le haut pour relire.
- **Barre inférieure d'actions** :
  - Bouton **Pause / Reprendre** : icône bascule avec retour haptique léger.
  - Bouton **Photo (📷)** : lance l'activité caméra intégrée pour capturer un document ou tableau blanc ; l'image est insérée dans la chronologie de la réunion.
  - Bouton **Terminer (⏹)** : dialogue de confirmation *« Terminer la réunion ? »* $\rightarrow$ draine le dernier buffer $\rightarrow$ génère la note $\rightarrow$ ouvre la note dans le carnet.

---

## 5. Confidentialité, Sécurité & Gestion des Pannes

1. **Suppression absolue de l'audio** :
   - Aucun fichier audio n'est conservé après la validation de la réunion.
   - Les buffers en RAM (`SpeakerAnchorCache`) sont vidés via `Arrays.fill(bytes, 0)`.
   - Les fichiers temporaires du dossier `cacheDir` sont immédiatement écrasés et purgés.
2. **Sauvegarde de secours en cas de crash (`MeetingDraftStore`)** :
   - À chaque bloc transcrit reçu, l'état textuel et la liste des participants sont sérialisés de manière atomique dans `cache/meeting_draft.json`.
   - Si le téléphone s'éteint brutalement (batterie vide), DictAI détecte ce brouillon au redémarrage et propose : *« Une réunion non terminée a été retrouvée. Enregistrer dans les notes ? »*.
3. **Protection contre l'absence de clé OpenRouter** :
   - La tentative de démarrage d'une réunion sans clé valide dans KeyStore affiche un dialogue bloquant orientant directement vers l'écran des Réglages.

---

## 6. Stratégie de Test & Critères d'Acceptation

### 6.1 Tests Unitaires JVM & Robolectric (sans réseau)
- `AudioChunkerTest` :
  - Vérifier la découpe à 10 s sur un signal contenant un silence à 10,2 s.
  - Vérifier la découpe forcée à 14 s sur un signal continu sans silence.
- `SpeakerAnchorCacheTest` :
  - Vérifier l'extraction des 80 000 octets (2,5 s).
  - Vérifier l'assemblage ordonné des préfixes de $K$ locuteurs ($K \le 8$).
- `CloudMeetingSTTParserTest` :
  - Parser des réponses contenant `<spk:0>`, `<spk:1>`, des tours imbriqués ou du texte mal formé sans planter.
- `MeetingProjectionTest` :
  - Vérifier que `renameParticipant` met à jour rétroactivement les anciens tours et les nouveaux.
  - Vérifier la compilation fidèle en Markdown compatible `TranscriptNote`.

### 6.2 Tests d'Intégration & Essais Physiques
- Vérification du cycle de vie `MeetingSessionService` sous Android 14+ (Poco F7, Pad 7).
- Validation de l'absence de coupure lors de l'extinction de l'écran (Wakelock + FGS microphone).
- Validation de la résilience réseau (coupure Wi-Fi simulée pendant 30 s puis rétablissement sans perte de mots).
