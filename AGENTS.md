# GenAI System TTS agent and engineering invariants

See `README.md` for the overview, build commands, and device setup. This file records non-obvious runtime, ABI, and verification invariants for contributors and agents.

## 1. ML Kit GenAI AAR `$default` ABI hazard
- `com.google.mlkit:genai-text-to-speech:1.0.0-alpha1` strips Kotlin `$default` synthetic helpers and default-arg constructors from its packaged AAR (`speechSynthesizerOptions$default`, `SpeechSynthesizerRequest.<init>(..., DefaultConstructorMarker)`).
- **Always** use `SpeechSynthesizerOptions.builder(locale).setVoiceFallbackEnabled(false).build()` — never the `speechSynthesizerOptions { ... }` Kotlin DSL.
- If constructing `SpeechSynthesizerRequest`, **always** use the explicit 3-arg constructor `SpeechSynthesizerRequest(input, audioAttributes, queueMode)`.
- Never collapse ML Kit `getClient` or `checkStatus` failures into a bare `"Unavailable"` string; always include raw status or exception details plus `com.google.android.tts` (`>= 210665810`) and `com.google.android.aicore` package diagnostics.

## 2. `TextToSpeechService` & manifest contracts
- **No `android:permission` on `<service>`**: Android defines no permission for `TTS_SERVICE` (`BIND_TEXT_SERVICE` is for `SpellCheckerService`). Leaving `android:permission` off `GenAiTextToSpeechService` with `android:exported="true"` and `<category android:name="android.intent.category.DEFAULT" />` prevents `SecurityException` on system bind.
- **`res/xml/tts_engine.xml`**: Keep `<tts-engine android:settingsActivity="io.github.chenye.genaitts.MainActivity" />` and `<meta-data android:name="android.speech.tts" android:resource="@xml/tts_engine" />` so Android and OEM TTS settings discover the engine and gear icon.
- **`Theme.NoDisplay` synchronous finish**: `CheckVoiceDataActivity` and `GetSampleTextActivity` use `@android:style/Theme.NoDisplay` and must call `finish()` synchronously inside `onCreate()`.
- **Voice list consistency**: `onGetDefaultVoiceNameFor(lang, country, variant)` must never return a voice name absent from `onGetVoices()`. `onIsLanguageAvailable` and `onLoadLanguage` must agree on ISO-3 and ISO-2 locale codes.
- **`super.onCreate()` calls `onLoadLanguage()`**: Android's `TextToSpeechService.onCreate()` synchronously invokes `onLoadLanguage(...)`. Initialize `preferences`, repositories, and state needed by `onLoadLanguage()` **before** calling `super.onCreate()`.

## 3. Google TTS `synthesizeToFile` PCM streaming bridge (`GoogleTtsPcmBridge`)
- **Synthesis thread affinity**: `TextToSpeechService.onSynthesizeText` executes on Android's single synthesis thread, whereas `UtteranceProgressListener` callbacks arrive on Google TTS binder threads. Queue `BeginSynthesis`, `AudioChunk`, `Done`, `Error`, and `Stopped` events into a per-utterance `BlockingQueue` and invoke `SynthesisCallback` (`start`, chunked `audioAvailable`, `done`/`error`) strictly on the synthesis thread.
- **Buffer size & terminal once**: Always slice PCM buffers to `<= callback.maxBufferSize`, verify `audioAvailable(...) == TextToSpeech.SUCCESS`, handle blank text with `start(...)` + `done()`, clean up temporary synthesis files in `finally`, and guard terminal completion (`done()` / `error()`) with an `AtomicBoolean` so neither is ever called twice.
- **Voice matching**: Match `<locale>-x-starXX-local` voices on `com.google.android.tts`, strictly preferring installed voices (`!KEY_FEATURE_NOT_INSTALLED`) and passing `Bundle` `"com.google.android.tts:DisableVoiceSelectionFallback" -> "true"`.

## 4. Compose & build rules
- **AGP 9 built-in Kotlin**: This project uses AGP `9.5.3` with built-in Kotlin enabled, Gradle `9.9.3`, and Kotlin `2.5.0` via `org.jetbrains.kotlin.plugin.compose`. Do **not** apply `org.jetbrains.kotlin.android`. Keep `kotlin.code.style=official` and `android.nonTransitiveRClass=true` in `gradle.properties`.
- **SDK targets & Compose BOM**: Targets `compileSdk = 37` with `compileSdkMinor = 1` (`platforms;android-37.1`, required by Compose `1.13.1`), `targetSdk = 37`, `minSdk = 30` (matching ML Kit GenAI TTS's runtime `Build.VERSION.SDK_INT > 29` check), and `androidx.compose:compose-bom:2026.12.00` (`core-ktx:1.19.1`, `lifecycle-runtime-ktx:2.11.1`, `activity-compose:1.13.0`).
- **Kotlin 2.5.0 return-value checks**: Consume `Result` values from `runCatching { ... }` (e.g., `.let { }`) rather than leaving bare `runCatching` statements with unused return values.
- Avoid `material-icons-extended`; use curated vector drawables in `res/drawable/ic_*.xml`.
- Keep `>=48dp` minimum touch targets on interactive controls, `MaterialTheme.colorScheme` semantic roles (no hardcoded color literals in UI composables), and support light/dark themes.
- **Same-key debug signing**: `app/build.gradle.kts` configures `buildTypes.debug` to reuse `signingConfigs.release` when `hasReleaseSigning` is `true` (used by `./scripts/install-debug.sh` + `signing.env.op`), leaving the default debug keystore intact when signing env vars/properties are unset so CI and fresh checkouts work with zero setup.
