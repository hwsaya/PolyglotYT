# PolyglotYT

[English](README.md) | [简体中文](README_zh.md) | [日本語](README_ja.md) | [한국어](README_ko.md) | [Español](README_es.md) | [Français](README_fr.md) | [Deutsch](README_de.md) | [Русский](README_ru.md)

PolyglotYT ist ein Xposed-Modul für die YouTube-App unter Android, das eine immersive zweisprachige Untertitelübersetzung hinzufügt. Bringen Sie Ihre eigene OpenAI-kompatible API mit: Untertitel werden in Stapeln mit Kontext übersetzt, lokal zwischengespeichert und Zeile für Zeile ausgerichtet gehalten.

> Dies ist ein angepasster Fork von [Dr-TSNG/PolyglotYT](https://github.com/Dr-TSNG/PolyglotYT) mit Fokus auf günstigere und zuverlässigere Untertitelübersetzung.

## Höhepunkte

- **Zweisprachige Untertitel** in drei Modi: Original oben, Übersetzung oben oder nur Übersetzung
- **Stapelübersetzung** mit Kontext der Nachbarzeilen, damit Pronomen und Terminologie über fragmentierte Untertitel hinweg stimmig bleiben
- **Ausrichtungsprüfung**: falsch ausgerichtete Stapelergebnisse werden verworfen, statt angezeigt oder zwischengespeichert zu werden
- **Adaptive Stapelgröße**: Fehlschläge senken sie, Erfolge heben sie wieder an
- **Lokaler SQLite-Cache**: ein Video erneut zu sehen, kostet dieselben Zeilen nicht zweimal
- **Token-Kontrolle**: Nutzungsstatistiken, Trefferquote des Präfix-Caches und ein optionales tägliches Token-Budget

## Übersetzungs-Engine

- OpenAI-kompatible API mit dynamischen Modell-Presets: Presets hinzufügen, umbenennen, überschreiben oder löschen, jedes mit eigenem Endpoint, Modell, temperature und Denk-Optionen
- Anpassbarer System-Prompt, Stapel-Prompt und Glossar, um Namen und Terminologie festzulegen
- Der Eilweg übersetzt die sichtbare Zeile sofort, während das Vorladen im Hintergrund den Rest auffüllt
- Konfigurierbare Stapelgröße (einschließlich 6- und 8-Zeilen-Optionen), Vorladetiefe, Zeitlimit und Wiederholungen
- Unterstützt außerdem YouTube-Kommentarübersetzung (Google) und Microsoft Edge Übersetzung (kein Schlüssel nötig; optionaler Azure F0-Fallback)

## Untertitel-Ausrichtung

YouTube-Untertitelzeilen sind beliebige Fragmente, keine Sätze, und kleinere Modelle neigen dazu, sie zu natürlichen Sätzen zu verschmelzen, wodurch die Übersetzung dem Original vorauseilt. PolyglotYT wehrt sich dagegen in mehreren Schichten:

- Übersetzungen werden an ihre zugehörige Zeile gebunden, nicht aus Fragmentüberlappung erraten
- Ein Stapel mit fehlenden, leeren oder verschmolzenen Zeilen oder mit benachbarten Übersetzungen, die sich doppeln, während die Originale es nicht tun, wird als Ganzes verworfen und nichts davon zwischengespeichert
- Nach einer Verwerfung sinkt die Stapelgröße anhand des fehlgeschlagenen Stapels, und die Wiederherstellung teilt sich entsprechend auf (zum Beispiel erholen sich 15 Zeilen als 10+5), statt sofort auf zeilenweise Übersetzung zu fallen
- Die Stapelgröße steigt erst nach vier aufeinanderfolgenden erfolgreichen vollen Stapeln wieder, um Pendeln zu vermeiden
- Stapelgrenzen bevorzugen Satzenden und Pausen, und nachfolgender Kontext wird nicht gesendet, damit das Modell sich nichts aus dem nächsten Stapel borgen und vorausübersetzen kann
- Wiederherstellungsreste von drei Zeilen oder weniger werden zeilenweise behandelt

## Token-Effizienz

- Größere Übersetzungsfenster und ein schlankerer Stapel-Prompt senken die festen Kosten pro Zeile
- Kurze Reste laufen zeilenweise, statt bei winzigen Stapeln die festen Prompt-Kosten zu zahlen
- Zeilen in der Zielsprache werden übersprungen, bevor irgendeine Anfrage gesendet wird
- Das Ziehen der Fortschrittsleiste löst keine Anfragen aus; die Übersetzung geht erst nach dem Einpendeln weiter (~600 ms)
- Veraltete Anfragen früherer Videos oder Positionen werden per Generation abgebrochen, und Fehlschläge gehen in eine Abkühlphase, statt in Schleife zu wiederholen

## Sprachbehandlung

- Liste „Zu überspringende Sprachen“: ein bloßes `zh` deckt alle chinesischen Varianten ab
- Die Ausgangssprache wird aus den Metadaten der Untertitelspur gelesen, mit automatischer Erkennung (nach Schrift und Stoppwörtern), wenn sie fehlen
- Videos in der Zielsprache hören automatisch auf, übersetzt zu werden
- Automatisch übersetzte Untertitelspuren werden übersprungen, wenn die Originalsprache auf der Überspringliste steht, zum Beispiel chinesisches Audio mit englischer automatisch erzeugter Spur

## Anzeige und Einstellungen

- Optionales zentriertes Untertitel-Layout mit einstellbaren Seitenrändern
- Schnellmenü per langem Druck im Player plus Schnellschalter neben der CC-Schaltfläche
- Stiländerungen wirken sofort, ohne die Wiedergabe neu zu starten
- Einstellungen sind in den YouTube-Einstellungen nach Kategorien geordnet, mit Cache- und Nutzungsstatistiken sowie Diagnose

## Datenschutz

- Der Konfigurationsexport entfernt API-Schlüssel; der Import behält Ihre vorhandenen Schlüssel
- Übersetzungs-Cache und Protokolle bleiben auf dem Gerät, und API-Schlüssel werden in Protokollen maskiert

## Installation

- Android 9.0 und neuer (mindestens SDK 28)
- Xposed-Framework mit Unterstützung für libxposed API 101 und neuer, etwa LSPosed
- Getestet mit YouTube 21.31.525
- APK installieren, Modul in LSPosed aktivieren und dann API-Endpoint und Schlüssel in den Moduleinstellungen innerhalb von YouTube eintragen

Wenn Sie von einer mit anderem Schlüssel signierten Version wechseln, deinstallieren Sie zuerst und exportieren Sie vorher Ihre Konfiguration, da Einstellungen und Cache bei der Deinstallation verloren gehen.
