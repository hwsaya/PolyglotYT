# PolyglotYT

[English](README.md) | [简体中文](README_zh.md) | [日本語](README_ja.md) | [한국어](README_ko.md) | [Español](README_es.md) | [Français](README_fr.md) | [Deutsch](README_de.md) | [Русский](README_ru.md)

PolyglotYT ist ein Xposed-Modul für die YouTube-App auf Android. Es bietet ein immersives zweisprachiges Untertitel-Übersetzungserlebnis.

> Dies ist ein angepasster Fork von [Dr-TSNG/PolyglotYT](https://github.com/Dr-TSNG/PolyglotYT), mit dem Ziel einer günstigeren und zuverlässigeren Untertitelübersetzung.

## Funktionen

- Zeigt zweisprachige Übersetzungen für YouTube-Untertitel an.
- Unterstützt drei Anzeige-Modi für Untertitel: Original über der Übersetzung, Übersetzung über dem Original, nur Übersetzung.
- Erkennt die Ausgangssprache automatisch anhand der in YouTube gewählten Untertitelsprache.
- Fügt einen PolyglotYT-Konfigurationseintrag in den YouTube-Einstellungen hinzu.
- Fügt neben der CC-Schaltfläche des Players einen Schnellschalter für die immersive Übersetzung hinzu.
- Unterstützt die folgenden Übersetzungsdienste:
  - Übersetzung von YouTube-Kommentaren (Google)
  - Microsoft-Edge-Übersetzung (kein Schlüssel erforderlich; optionaler Azure-F0-Fallback)
  - OpenAI-kompatible API

## Eigene Funktionen

### Übersetzungs-Engine

- Stapelübersetzung mit Kontext über eine OpenAI-kompatible API, plus ein lokaler SQLite-Cache (fingerabdruckbasiert).
- Der dringende Pfad übersetzt den sichtbaren Untertitel sofort; das Vorabladen im Hintergrund füllt den Rest auf.
- Token-Nutzungsstatistiken, tägliches Token-Budget, Modell-Presets, benutzerdefinierte Temperature, Glossar.

### Zuverlässigkeit

- Fehlende Zeilen in einem Stapel werden einmal als Mini-Stapel erneut versucht, bevor auf zeilenweise Wiederholungen zurückgegriffen wird.
- Tolerantes Parsen der vom Modell zurückgegebenen JSON-Antwort (Nummernformate, Wrapper-Objekte, Arrays).
- Abkühlung nach Fehlern und generationsbasiertes Abbrechen veralteter Anfragen.

### Sprachbehandlung

- Liste „Nicht zu übersetzende Sprachen" (ein bloßes `zh` deckt alle chinesischen Varianten ab).
- Automatische Erkennung der Ausgangssprache, wenn Metadaten der Spur fehlen (anhand von Schrift und Stoppwörtern).
- Videos in derselben Sprache wie die Zielsprache stoppen die Übersetzung automatisch.
- Automatisch übersetzte Untertitelspuren werden übersprungen, wenn die Originalsprache in der Ausnahmeliste steht (z. B. chinesischer Ton mit englischen automatisch erzeugten Untertiteln).

### Wiedergabe

- Das Ziehen des Fortschrittsbalkens löst keine Übersetzungsanfragen mehr aus; die Übersetzung wird erst nach dem Anhalten fortgesetzt (~600 ms).

### Datenschutz

- Beim Export der Konfiguration werden API-Schlüssel entfernt (beim Import bleiben vorhandene Schlüssel erhalten).

## Unterstützte Versionen

- Android 9.0 und höher, Mindest-SDK 28.
- Xposed-Framework: unterstützt libxposed API 101 und höher.
- YouTube: getestet mit Version 21.31.525.
