# GenAI System TTS (Android)

Use Google’s on-device **Gemini Nano / ML Kit GenAI** neural voices (`star02`–`star16`) as your system-wide Android Text-to-Speech engine—in TalkBack, ebook readers, voice assistants, [`tts-reader`](https://github.com/chen-ye/tts-reader), and any app that speaks through Android’s standard TTS API.

<p align="center">
  <img src="docs/screenshots/pixel-11-pro.png" width="340" alt="GenAI System TTS on Pixel 11 Pro showing Active System Engine status and 8 of 8 Gemini Nano star voices ready on device" />
</p>

## Why this exists

Google’s ML Kit GenAI Text-to-Speech API ships 8 expressive, low-latency neural voices (`star02`–`star16`) powered by **Speech Recognition & Synthesis from Google** (`com.google.android.tts`). However, Android’s built-in Google TTS settings do not expose those `star*` voices by name as a selectable system-wide default voice.

**GenAI System TTS** (`io.github.chenye.genaitts`) bridges that gap:

- It discovers and downloads the on-device `star*` voice models via ML Kit GenAI.
- It registers a standard Android `TextToSpeechService` so any app using Android’s system TTS gets your chosen `star02`–`star16` voice automatically—completely offline, with zero cloud calls or API keys.

---

## What it enables

- **System-wide default voice:** Select **GenAI System TTS** once under **Settings → Text-to-speech output → Preferred engine** (or tap **Open System TTS Settings** inside the app) and every standard TTS-enabled app uses your active `star*` voice.
- **Voice catalog & on-device downloads:** Browse all 8 `star*` voice profiles across preset locales (`en-US`, `en-GB`, `es-ES`, `fr-FR`, `de-DE`, `ja-JP`) or any custom BCP-47 locale tag, see what is ready vs. downloadable, and fetch models directly on-device.
- **100% offline synthesis:** Once a voice model is downloaded, synthesis runs locally on your phone with no network requests or API keys.
- **Full `TextToSpeechService` fidelity beyond raw ML Kit `SpeechSynthesizer`:**
  - **Real-time 24 kHz mono 16-bit PCM streaming** into Android’s `SynthesisCallback` (no waiting for whole-utterance playback).
  - **Speech rate and pitch controls** (tested in-app from `0.5x`–`2.0x` and respected across system TTS callers).
  - **Multi-sentence prosody (`TextProto`):** `GoogleTtsPcmBridge` splits plain text into `<= 160`-character sub-utterances before encoding `TextProto` (while `MAX_TEXT_PROTO_LENGTH = 600` remains the encoder cap), avoiding VoiceLM’s ~11.8 s decode ceiling and frame-offset resets (toggleable in-app, with automatic plain-text fallback on pre-start errors).
  - **Word-level highlighting (`onRangeStart` / `SynthesisCallback.rangeStart`):** Normalizes word boundary events across both standard Android and AOSP `FileSynthesisCallback` parameter orderings so reading apps can highlight words as they are spoken.
  - **RIFF/WAVE tail recovery:** Parses the synthesized WAV stream (`fmt ` + `data`) and recovers any trailing PCM bytes if Google TTS binder callbacks drop or time out near the end of an utterance.
  - **Cold-start catalog hydration:** Caches the discovered voice catalog in `SharedPreferences` (`VoiceCatalogSnapshotStore`) so `onLoadLanguage`, `onGetVoices`, and `CheckVoiceDataActivity` respond immediately before async service discovery finishes.

---

## Voice catalog (`star02`–`star16`)

| Voice ID | Profile |
|---|---|
| `star02` | Female · medium pitch |
| `star04` | Male · medium-high pitch |
| `star05` | Male · low pitch |
| `star08` | Female · low pitch |
| `star11` | Male · medium pitch, youthful |
| `star12` | Female · medium-high pitch |
| `star13` | Male · medium pitch |
| `star16` | Female · medium-low pitch |

---

## Install

### Download a signed APK (recommended)

Grab the latest APK from [GitHub Releases](https://github.com/chen-ye/genai-system-tts/releases) on your Android device (Android 11+ / API 30+):

- **Tagged releases (`v*`):** Tested milestone builds (`genai-system-tts-<version>.apk`).
- **Rolling prerelease (`prerelease`):** Latest signed build from `main` (`genai-system-tts-prerelease.apk`).

Both release channels use the same signing key, so you can update directly in place without uninstalling.

### Or install over ADB

If you already built or downloaded an APK locally and have ADB connected over USB or wireless debugging:

```bash
adb connect <device-ip>:<port>
adb install -r path/to/genai-system-tts.apk
```

*(Plain local debug builds and CI debug artifacts use the default/ephemeral debug keystore, so switching between them and a signed release APK requires uninstalling the earlier package first—unless you build locally with `./scripts/install-debug.sh` below.)*

---

## Quick start

1. **Check readiness & pick a locale:** Open **GenAI System TTS** and choose your preferred **Voice locale** (`en-US`, `en-GB`, `es-ES`, `fr-FR`, `de-DE`, `ja-JP`, or **Custom**).
2. **Download & select a voice:** Tap **Get** on any `star02`–`star16` voice marked **Download needed**, then tap the voice row to set it as your active voice.
3. **Preview:** Edit the sample text or adjust **Speech rate** and **Pitch** (`0.5x`–`2.0x`), then tap **Play Preview**.
4. **Enable system-wide:** Tap **Open System TTS Settings** (or navigate to **Settings → Text-to-speech output → Preferred engine**) and select **GenAI System TTS**.

---

## Device requirements & caveats

- **Android version:** Android 11+ (`minSdk = 30`, matching ML Kit GenAI TTS’s runtime requirement).
- **Supported hardware & system packages:** Requires a supported device with **AICore** (`com.google.android.aicore`) and **Speech Recognition & Synthesis from Google** (`com.google.android.tts` version code `>= 210665810`), such as Pixel 8–11 or Galaxy S25–S26 series devices.
- **Emulators & unsupported devices:** Android emulators and devices without GenAI voice data or AICore will not list `star*` voices and will report `Unavailable`. Tap the info icon in the top bar (or **Details** on the status banner) to open **Engine Diagnostics**, which inspects `com.google.android.tts` and `com.google.android.aicore` package versions, `tts.voices`, and raw ML Kit status, with one-tap **Copy Diagnostics**.
- **Apps that hardcode Google TTS:** Some apps (such as Google’s **Reading Mode**) bind directly to `com.google.android.tts` internally and ignore Android’s **Preferred engine** setting. Standard apps that use `TextToSpeech(context, listener)` without pinning a package will route through **GenAI System TTS**.

---

## Architecture

- **`MlKitVoiceRepository`** (`com.google.mlkit:genai-text-to-speech:1.0.0-alpha1`): Queries `getSupportedVoices`, `checkStatus`, and `download` across `[preferred, Locale.getDefault(), Locale.ROOT]`, and inspects `com.google.android.tts` / `com.google.android.aicore` diagnostics.
- **`GoogleTtsPcmBridge`**: Binds to `com.google.android.tts`, selects the matching `<locale>-x-starXX-local` installed voice with `DisableVoiceSelectionFallback = "true"`, applies caller `speechRate` and `pitch`, and streams `synthesizeToFile` PCM chunks, `onRangeStart` word markers, and WAV tail recovery events onto Android’s synthesis thread via a per-utterance `BlockingQueue`.
- **Android TTS entry points:**
  - `GenAiTextToSpeechService` (`android.intent.action.TTS_SERVICE`) with `VoiceCatalogSnapshotStore` cold-start cache hydration
  - `CheckVoiceDataActivity` (`CHECK_TTS_DATA`)
  - `GetSampleTextActivity` (`GET_SAMPLE_TEXT`)
  - `InstallVoiceDataActivity` (`INSTALL_TTS_DATA`)
  - `MainActivity` (`CONFIGURE_ENGINE` + Material 3 voice manager & diagnostics UI)

---

## Building from source & CI

### Prerequisites

- **JDK 25 LTS** (recommended; works on JDK 21+)
- **Gradle `9.9.3`** (included via `./gradlew`)
- **Android Gradle Plugin `9.5.3`** (built-in Kotlin) and **Kotlin `2.5.0`** (`org.jetbrains.kotlin.plugin.compose`)
- **Android SDK:** `compileSdk = 37` (`compileSdkMinor = 1`, `platforms;android-37.1`), `targetSdk = 37`, `minSdk = 30`
- **Dependencies:** `androidx.compose:compose-bom:2026.12.00`, `com.google.mlkit:genai-text-to-speech:1.0.0-alpha1`

### Test, lint, and build

```bash
ANDROID_HOME=$HOME/Android/Sdk \
./gradlew testDebugUnitTest lintDebug assembleDebug --console=plain
```

*(If no system JDK or `JAVA_HOME` is configured on macOS, set `JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew ...` to use Android Studio’s bundled JBR, since `./gradlew` requires `JAVA_HOME` or `java` on `PATH` before `-Dorg.gradle.java.home` is read.)*

Output APK: `app/build/outputs/apk/debug/app-debug.apk`.

### Same-key local debug install (1Password)

To build and install a local `debug` APK signed with the same key as GitHub Releases (updating in place over `prerelease` or tagged release installs without uninstalling):

```bash
./scripts/install-debug.sh
```

By default this runs `installDebug`; pass any Gradle tasks to override (for example `./scripts/install-debug.sh assembleDebug`). It resolves `signing.env.op` and the keystore attachment via the 1Password CLI (`OP_ACCOUNT` defaults to `my.1password.com`).

### CI and releases

- [CI workflow](.github/workflows/ci.yml) runs `testDebugUnitTest`, `lintDebug`, and `assembleDebug` on every pull request and push to `main`.
- [Release workflow](.github/workflows/release.yml) builds and verifies a signed release APK on every push to `main` (updating the rolling `prerelease` tag) and on `v*` tag pushes or manual `workflow_dispatch` runs (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`).

---

## Further reading & license

- [Google TTS & ML Kit GenAI Quirks (`QUIRKS.md`)](QUIRKS.md)
- [SSML Reference for `*star*` Voices (`docs/ssml.md`)](docs/ssml.md)
- [Companion Reader Quirks (`tts-reader/QUIRKS.md`)](https://github.com/chen-ye/tts-reader/blob/main/QUIRKS.md)
- [Design System (`DESIGN.md`)](DESIGN.md)
- [Engineering & Agent Invariants (`AGENTS.md`)](AGENTS.md)
- [MIT License (`LICENSE`)](LICENSE)
