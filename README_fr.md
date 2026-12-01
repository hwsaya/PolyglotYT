# PolyglotYT

[English](README.md) | [简体中文](README_zh.md) | [日本語](README_ja.md) | [한국어](README_ko.md) | [Español](README_es.md) | [Français](README_fr.md) | [Deutsch](README_de.md) | [Русский](README_ru.md)

PolyglotYT est un module Xposed pour l'application YouTube sur Android. Il offre une expérience immersive de traduction bilingue des sous-titres.

> Il s'agit d'un fork personnalisé de [Dr-TSNG/PolyglotYT](https://github.com/Dr-TSNG/PolyglotYT), axé sur une traduction des sous-titres moins chère et plus fiable.

## Fonctionnalités

- Affiche des traductions bilingues pour les sous-titres YouTube.
- Prend en charge trois modes d'affichage des sous-titres : original au-dessus de la traduction, traduction au-dessus de l'original, traduction seule.
- Détecte automatiquement la langue source à partir de la langue des sous-titres sélectionnée dans YouTube.
- Ajoute une entrée de configuration PolyglotYT dans les paramètres de YouTube.
- Ajoute un interrupteur rapide de traduction immersive à côté du bouton CC du lecteur.
- Prend en charge les services de traduction suivants :
  - Traduction des commentaires YouTube (Google)
  - Traduction Microsoft Edge (sans clé ; secours Azure F0 facultatif)
  - API compatible OpenAI

## Fonctionnalités personnalisées

### Moteur de traduction

- Traduction par lots avec contexte via une API compatible OpenAI, plus un cache local SQLite (basé sur des empreintes).
- Le chemin urgent traduit immédiatement le sous-titre visible ; le préchargement en arrière-plan complète le reste.
- Statistiques d'utilisation des jetons, budget quotidien de jetons, préréglages de modèle, température personnalisée, glossaire.

### Fiabilité

- Les lignes manquantes d'un lot sont réessayées une fois sous forme de mini-lot avant de recourir à des réessais ligne par ligne.
- Analyse tolérante du JSON renvoyé par le modèle (formats de numéros, objets enveloppes, tableaux).
- Refroidissement après échec et annulation des requêtes obsolètes par génération.

### Gestion des langues

- Liste des « Langues à ne pas traduire » (un simple `zh` couvre toutes les variantes du chinois).
- Détection automatique de la langue source quand les métadonnées de la piste sont absentes (par écriture et mots vides).
- Les vidéos dans la même langue que la langue cible arrêtent automatiquement la traduction.
- Les pistes de sous-titres traduites automatiquement sont ignorées lorsque la langue d'origine figure dans la liste d'exclusion (p. ex. audio en chinois avec sous-titres automatiques en anglais).

### Lecture

- Glisser la barre de progression ne déclenche plus de requêtes de traduction ; la traduction ne reprend qu'après un arrêt (~600 ms).

### Confidentialité

- L'exportation de la configuration supprime les clés API (l'importation conserve les clés existantes).

## Versions prises en charge

- Android 9.0 et versions ultérieures, SDK minimal 28.
- Framework Xposed : compatible avec libxposed API 101 et versions ultérieures.
- YouTube : testé avec la version 21.31.525.
