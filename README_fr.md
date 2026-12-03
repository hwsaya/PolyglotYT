# PolyglotYT

[English](README.md) | [简体中文](README_zh.md) | [日本語](README_ja.md) | [한국어](README_ko.md) | [Español](README_es.md) | [Français](README_fr.md) | [Deutsch](README_de.md) | [Русский](README_ru.md)

PolyglotYT est un module Xposed pour l'application YouTube sur Android qui ajoute une traduction immersive de sous-titres bilingues. Apportez votre propre API compatible OpenAI : les sous-titres sont traduits par lots avec contexte, mis en cache localement et gardés alignés ligne par ligne.

> Il s'agit d'un fork personnalisé de [Dr-TSNG/PolyglotYT](https://github.com/Dr-TSNG/PolyglotYT), axé sur une traduction de sous-titres moins chère et plus fiable.

## Points forts

- **Sous-titres bilingues** en trois modes : original au-dessus, traduction au-dessus, ou traduction seule
- **Traduction par lots** avec le contexte des lignes voisines, pour garder pronoms et terminologie cohérents malgré des sous-titres fragmentés
- **Contrôle d'alignement** : les résultats de lot désalignés sont rejetés au lieu d'être affichés ou mis en cache
- **Taille de lot adaptative** : les échecs la réduisent, les réussites la remontent
- **Cache local SQLite** : revoir une vidéo ne fait pas payer deux fois les mêmes lignes
- **Contrôle des Token** : statistiques d'utilisation, taux de réussite du cache de préfixes et budget quotidien de Token facultatif

## Moteur de traduction

- API compatible OpenAI et préréglages de modèle dynamiques : ajoutez, renommez, écrasez ou supprimez des préréglages, chacun avec son endpoint, son modèle, sa temperature et ses options de réflexion
- Prompt système, prompt par lots et glossaire personnalisables pour fixer noms et terminologie
- La voie urgente traduit aussitôt le sous-titre visible pendant que le préchargement en arrière-plan complète le reste
- Taille de lot configurable (y compris des options de 6 et 8 lignes), profondeur de préchargement, délai d'attente et réessais
- Prend aussi en charge la traduction des commentaires YouTube (Google) et la traduction Microsoft Edge (sans clé ; repli Azure F0 facultatif)

## Alignement des sous-titres

Les lignes de sous-titres YouTube sont des fragments arbitraires, pas des phrases, et les petits modèles tendent à les fusionner en phrases naturelles, ce qui avance la traduction par rapport à l'original. PolyglotYT s'en défend par couches :

- Les traductions sont liées à leur ligne correspondante, pas devinées d'après le chevauchement des fragments
- Un lot comportant des lignes manquantes, vides, fusionnées, ou des traductions voisines qui se dupliquent alors que les originaux ne le font pas, est rejeté en entier et rien n'en est mis en cache
- Après un rejet, la taille de lot descend selon le lot en échec et la récupération se divise en conséquence (par exemple 15 lignes récupèrent en 10+5), au lieu de passer aussitôt à la traduction ligne par ligne
- La taille de lot ne remonte qu'après quatre lots pleins réussis de suite, pour éviter les oscillations
- Les limites de lot privilégient les fins de phrase et les pauses, et aucun contexte suivant n'est envoyé, afin que le modèle ne puisse pas emprunter au lot suivant et traduire en avance
- Les queues de récupération de trois lignes ou moins sont traitées ligne par ligne

## Efficacité en Token

- Des fenêtres de traduction plus grandes et un prompt par lots plus léger réduisent le coût fixe par ligne
- Les queues courtes passent ligne par ligne au lieu de payer le coût fixe du prompt sur de minuscules lots
- Les lignes déjà dans la langue cible sont sautées avant tout envoi de requête
- Faire glisser la barre de progression n'envoie aucune requête ; la traduction reprend après stabilisation (~600 ms)
- Les requêtes périmées des vidéos ou positions précédentes sont annulées par génération, et les échecs entrent en refroidissement au lieu de réessayer en boucle

## Gestion des langues

- Liste « langues à ignorer » : un simple `zh` couvre toutes les variantes du chinois
- La langue source est lue dans les métadonnées de la piste de sous-titres, avec détection automatique (par écriture et mots vides) quand elles manquent
- Les vidéos déjà dans la langue cible cessent automatiquement d'être traduites
- Les pistes de sous-titres traduites automatiquement sont ignorées lorsque la langue d'origine figure dans la liste, par exemple un audio chinois avec une piste automatique en anglais

## Affichage et réglages

- Mise en page de sous-titres centrée facultative, avec marges latérales réglables
- Menu rapide par appui long dans le lecteur, plus un interrupteur rapide à côté du bouton CC
- Les changements de style s'appliquent aussitôt, sans redémarrer la lecture
- Les réglages sont organisés par catégories dans les réglages YouTube, avec statistiques de cache et d'utilisation et diagnostics

## Confidentialité

- L'export de configuration retire les clés API ; l'import conserve les vôtres
- Le cache de traduction et les journaux restent sur l'appareil, et les clés API sont masquées dans les journaux

## Installation

- Android 9.0 ou ultérieur (SDK minimum 28)
- Framework Xposed prenant en charge libxposed API 101 ou ultérieur, comme LSPosed
- Testé avec YouTube 21.31.525
- Installez l'APK, activez le module dans LSPosed, puis définissez votre endpoint et votre clé API dans les réglages du module au sein de YouTube

Si vous venez d'une version signée avec une autre clé, désinstallez d'abord et exportez votre configuration au préalable, car la désinstallation efface réglages et cache.
