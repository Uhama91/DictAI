# Feuille de Route — DictAI (Open-Source & 100 % Local)

DictAI est une application **open-source** de dictée vocale **100 % locale** (Android & macOS), conçue pour écrire rapidement dans n'importe quel champ texte et pour la prise de notes rapide, sans jamais envoyer d'audio ni de texte vers un fournisseur d'IA cloud.

---

## Direction Produit & Modèle Économique

1. **Cœur 100 % local & open-source (gratuit)**
   - **Transcription locale** : TinyASR (et moteurs locaux intégrés) + vocabulaire personnalisé apprenant au fil de l'usage pour une dictée normale instantanée, sans aucun appel LLM.
   - **Mise en forme locale ciblée** : LFM3 1.7B (hors-ligne, accéléré KleidiAI + `i8mm` sur Android et Metal sur macOS) dédié aux formats structurés (**Liste à puces** et **Mail**), accessible en un geste (glisser la pastille vers le haut, mode one-shot avec retour automatique en Normal).
   - **Zéro provider IA cloud** : aucun compte OpenRouter, aucune clé API externe, aucune fuite de dictée vers un LLM tiers.

2. **Distribution ouverte & dons volontaires**
   - Mise en place d'un **site web dédié** présentant le projet open-source avec téléchargement direct de l'application **macOS** et de l'APK **Android**.
   - Proposition discrète de **dons volontaires** sur le site pour soutenir et encourager le développement continu de projets open-source.

3. **Prise de notes rapide**
   - Faire évoluer l'expérience de prise de notes rapide (dictée vers notes, organisation par dossiers, ajout rapide et recherche) en complément de l'injection directe dans les champs texte externes.

4. **Option payante : Synchronisation chiffrée de bout en bout (E2EE) hors-Supabase**
   - Proposer en option (abonnement / formule de soutien) la **synchronisation chiffrée de bout en bout (E2EE)** entre appareils (Android ↔ Tablette ↔ macOS) : le serveur ne peut jamais lire ni le vocabulaire, ni les notes, ni les préférences.
   - **Migration d'infrastructure** : remplacer le backend Supabase (qui se met en veille/pause en période d'inactivité) par une solution **auto-hébergée sur VPS** (ou service sans mise en veille forcée), simple à opérer, toujours disponible et pleinement maîtrisée.
