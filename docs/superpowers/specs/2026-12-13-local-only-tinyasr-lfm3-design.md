# Spec — DictAI 100 % Local (TinyASR + LFM3 1.7B : Normal / Liste / Mail)

**Date :** 2026-12-13  
**Branche :** `feat/local-only-tinyasr-lfm3` (fusion de `origin/main` TinyASR `676f0d9` + `feat/dictai-wave-lfm3` LFM3 `ab9a094`)  
**Plateformes :** Android (Poco F7, Pad 7 — `versionCode = 51` / `0.9.22-dictai`) & macOS (MacBook — `0.4.16` / build `26`)

---

## 1. Décisions verrouillées (S0)
1. **Zéro provider IA cloud** : suppression complète d'OpenRouter, des modèles cloud, des écrans/champs de clé API OpenRouter, du sélecteur `Cloud`, du mode `Texte corrigé` et des formats personnalisés sur Android et macOS.
2. **Séparation stricte ASR vs LLM local** :
   - **`Normal`** *(défaut)* : **TinyASR seul + Vocabulaire** (zéro appel LLM, insertion immédiate).
   - **`Liste à puces`** (`list`) : **LFM3 1.7B local** avec prompt système + 1-shot dédiés à la mise en liste (`• `).
   - **`Mail`** (`email`) : **LFM3 1.7B local** avec prompt système + 1-shot dédiés à la mise en forme d'e-mail structuré.
3. **Geste pastille Android (glisser vers le haut)** :
   - Ouvre le **menu unifié** affichant les **3 modes en tête** (`Normal`, `Liste à puces`, `Mail`) suivis d'une entrée **`Mes notes & historique`** (conservant l'accès complet aux notes/dossiers/historique en 1 tap).
4. **Comportement one-shot** :
   - Sélectionner `Liste à puces` ou `Mail` s'applique uniquement à la dictée en cours/suivante, puis **revient automatiquement à `Normal`** dès la fin de cette dictée (succès, échec, timeout ou annulation).
   - Sur macOS, le même contrat one-shot (`Normal` par défaut, retour automatique à `Normal` après une dictée `Liste à puces` ou `Mail`) s'applique dans l'overlay.
5. **Synchronisation conservée** :
   - La synchronisation multi-appareils existante (vocabulaire, notes, préférences) reste active et rétrocompatible ; aucune clé IA cloud n'est demandée ni transmise.
6. **Feuille de route (`docs/ROADMAP.md`)** :
   - Consigne la vision open-source 100 % locale, le site web de téléchargement direct, les dons volontaires, la prise de notes rapide, et la future synchro E2EE auto-hébergée (VPS, hors mise en veille Supabase) en option payante.

---

## 2. Cas limites & modes d'échec tranchés
- **LFM3 1.7B absent lors de la sélection `Liste à puces` ou `Mail`** :
  - Android : l'entrée affiche le sous-titre `Télécharger LFM3 1.7B (~0,98 Go)` ; toucher ouvre directement `LocalLlmSettingsActivity` et le mode reste sur `Normal`.
  - macOS : message actionnable renvoyant vers **Réglages → Modèle local (LFM3 1.7B)**, et le mode reste sur `Normal`.
- **Échec / timeout / annulation LFM3 pendant une dictée** :
  - Le texte brut issu de **TinyASR + Vocabulaire** est toujours conservé et inséré, accompagné d'un toast discret (`Mise en forme locale indisponible — texte brut inséré`), suivi du retour automatique en `Normal`.
- **Rétrocompatibilité des préférences synchronisées** :
  - Les anciennes valeurs `formatting_engine = cloud` ou `selected_format = cleanup / corrected / <uuid>` retombent silencieusement sur `normal` sans provoquer d'erreur de synchro ; les clés secrètes (`api_key`, `token`, `secret`, `password`, etc.) restent strictement rejetées.
- **Prompts LFM3 dédiés (Liste & Mail)** :
  - `LfmFormattingPrompt.build` (Android) et `LocalFormattingPrompt.messages` (macOS) ne traitent que `list` et `email` (tout autre mode n'appelle jamais le LLM), conservent `<think></think>`, l'enveloppe `<transcript>...</transcript>`, la neutralisation `<|`, la grammaire GBNF JSON stricte `{"text":"..."}`, la préservation du vocabulaire protégé et la résistance anti-injection.
  - Validation empirique obligatoire sur le vrai modèle `LFM3-1.7B-QAD-Q4_0.gguf` pour `Liste à puces`, `Mail` et un test d'injection de prompt.

---

## 3. Hors-périmètre explicite (*Non-Goals*)
- Site web public, intégration de dons/paiements, nouvelle infrastructure de synchro E2EE/VPS (inscrits dans `docs/ROADMAP.md`).
- Mode Réunion, mode `Texte corrigé`, formats personnalisés, tout appel réseau vers OpenRouter ou tout autre provider IA cloud.

---

## 4. Contraintes globales & sécurité
- `MainActivity.kt` strictement `< 1 000` lignes.
- Zéro poids `.gguf` embarqué dans l'APK ou le `.pkg`.
- Toutes les bibliothèques natives (`libtinyasr_jni.so`, `libtranscribe*.so`, `libggml*.so`, `libdictai_llm.so`, `libdictai_llm_arm82.so`) alignées 16 Ko, `liblitertlm_jni.so` strictement rejetée.
- Aucune donnée de dictée loggée en clair ; aucune clé API cloud dans le code ou les préférences actives.
