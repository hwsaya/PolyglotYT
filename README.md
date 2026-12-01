# PolyglotYT

[English](README.md) | [简体中文](README_zh.md) | [日本語](README_ja.md) | [한국어](README_ko.md) | [Español](README_es.md) | [Français](README_fr.md) | [Deutsch](README_de.md) | [Русский](README_ru.md)

PolyglotYT is an Xposed module for the YouTube Android app. It provides an immersive bilingual subtitle translation experience.

> This is a customized fork of [Dr-TSNG/PolyglotYT](https://github.com/Dr-TSNG/PolyglotYT), focused on cheaper, more reliable caption translation.

## Features

- Shows bilingual translations for YouTube captions.
- Supports three subtitle display modes: original above translation, translation above original, translation only.
- Automatically detects the source language from the caption language selected in YouTube.
- Adds a PolyglotYT configuration entry to YouTube settings.
- Adds an immersive translation quick switch next to the player CC button.
- Supports the following translation services:
  - YouTube comment translation (Google)
  - Microsoft Edge translation (no key required; optional Azure F0 fallback)
  - OpenAI-compatible API

## Custom features

### Translation engine

- Batched OpenAI-compatible translation with context, plus a local SQLite cache (fingerprint-based).
- Urgent path translates the visible caption immediately; background prefetch fills the rest.
- Token usage statistics, daily token budget, model presets, custom temperature, glossary.

### Reliability

- Missed lines in a batch are retried once as a mini-batch before falling back to single-line retries.
- Tolerant parsing of the model's JSON reply (number formats, wrapper objects, arrays).
- Failure cooldown and generation-based cancellation of stale requests.

### Language handling

- "Languages to skip" list (a bare `zh` covers all Chinese variants).
- Automatic source-language detection when track metadata is missing (script + stopword based).
- Same-language videos stop translating automatically.
- Auto-translated caption tracks are skipped when the original language is in the skip list (e.g. Chinese audio with an English auto-generated track).

### Playback

- Scrubbing the progress bar no longer fires translation requests; translation resumes only after you settle (~600 ms).

### Privacy

- Config export strips API keys (import keeps your existing keys).

## Supported versions

- Android: 9.0 and later, minimum SDK 28.
- Xposed Framework: supporting libxposed API 101 and later.
- YouTube: tested on version 21.31.525.
