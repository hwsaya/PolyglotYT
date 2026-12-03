# PolyglotYT

[English](README.md) | [简体中文](README_zh.md) | [日本語](README_ja.md) | [한국어](README_ko.md) | [Español](README_es.md) | [Français](README_fr.md) | [Deutsch](README_de.md) | [Русский](README_ru.md)

PolyglotYT is an Xposed module for the YouTube Android app that adds immersive bilingual subtitle translation. Bring your own OpenAI-compatible API, and captions are translated in batches with context, cached locally, and kept aligned line by line.

> This is a customized fork of [Dr-TSNG/PolyglotYT](https://github.com/Dr-TSNG/PolyglotYT), focused on cheaper, more reliable caption translation.

## Highlights

- **Bilingual subtitles** in three modes: original above translation, translation above original, or translation only
- **Batched translation** with neighbouring-line context, so pronouns and terminology stay consistent across fragmented caption cues
- **Alignment quality gate**: misaligned batch results are rejected instead of being displayed or cached
- **Adaptive batch sizing**: failures step the batch size down, successes step it back up
- **Local SQLite cache**: replaying a video does not pay for the same lines twice
- **Token controls**: usage statistics, prefix-cache hit rate, and an optional daily token budget

## Translation engine

- OpenAI-compatible API with dynamic model presets: add, rename, overwrite, or delete presets, each with its own endpoint, model, temperature, and thinking options
- Custom system prompt, batch prompt, and glossary for names and terminology
- Urgent path translates the visible caption immediately while background prefetch fills the rest
- Configurable batch size (including 6- and 8-line options), prefetch depth, request timeout, and retries
- Also supports YouTube comment translation (Google) and Microsoft Edge translation (no key required; optional Azure F0 fallback)

## Caption alignment

YouTube caption cues are arbitrary fragments, not sentences, and smaller models tend to merge them into natural sentences, which shifts translations ahead of the original. PolyglotYT defends against this in layers:

- Translations are bound to their matched cue, not guessed from fragment overlap
- A batch with missing lines, empty lines, merged lines, or adjacent translations that duplicate each other while the originals do not is rejected as a whole, and nothing from it is cached
- After a rejection the batch size steps down based on the failed batch and recovery splits accordingly (for example 15 lines recover as 10+5), instead of falling back to per-line translation immediately
- The batch size steps back up only after four consecutive full batches succeed, avoiding oscillation
- Batch boundaries prefer sentence endings and pauses, and trailing context is not sent, so the model cannot borrow from the next batch and translate ahead
- Recovery tails of three lines or fewer are handled per line

## Token efficiency

- Larger translation windows and a leaner batch prompt reduce the fixed overhead paid per line
- Short tails go per line instead of paying batch prompt overhead on tiny batches
- Same-language lines are skipped before any request is made
- Scrubbing the progress bar fires no requests; translation resumes only after you settle (~600 ms)
- Stale requests from previous videos or positions are cancelled by generation, and failures enter a cooldown instead of retrying in a loop

## Language handling

- "Languages to skip" list: a bare `zh` covers all Chinese variants
- Source language is read from caption track metadata, with automatic detection (script + stopword based) when metadata is missing
- Same-language videos stop translating automatically
- Auto-translated caption tracks are skipped when the original language is in the skip list, for example Chinese audio with an English auto-generated track

## Display and settings

- Optional centered subtitle layout with adjustable side margins
- Long-press quick menu in the player, plus a quick switch next to the CC button
- Style changes apply immediately, without restarting playback
- Settings are organized into categories inside YouTube settings, with cache and usage statistics and diagnostics

## Privacy

- Config export strips API keys; importing keeps your existing keys
- The translation cache and logs stay on the device, and API keys are masked in logs

## Install

- Android 9.0 and later (minimum SDK 28)
- Xposed framework supporting libxposed API 101 and later, such as LSPosed
- Tested with YouTube 21.31.525
- Install the APK, enable the module in LSPosed, then set your API endpoint and key in the module settings inside YouTube

If you are switching from a build signed with a different key, uninstall first and export your config beforehand, since settings and cache are lost on uninstall.
