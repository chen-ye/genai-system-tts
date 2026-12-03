# GenAI System TTS (Android)

An Android System Text-to-Speech engine (`TextToSpeechService`) that exposes on-device ML Kit GenAI / Gemini Nano voices (`star02`–`star16`) to any Android app, screen reader, or voice assistant.

## Architecture

- **Voice discovery & model downloads (`MlKitVoiceRepository`)**: Uses `com.google.mlkit:genai-text-to-speech:1.0.0-alpha1` (`SpeechSynthesis.getClient(...)`, `getSupportedVoices`, `checkStatus`, `download`) across `[preferred, Locale.getDefault(), Locale.ROOT]`.
- **System TTS synthesis bridge (`GoogleTtsPcmBridge`)**: Inside `GenAiTextToSpeechService : TextToSpeechService()`, delegates synthesis to `android.speech.tts.TextToSpeech(applicationContext, listener, "com.google.android.tts")` using the matched `<locale>-x-starXX-local` `Voice`, `speechRate / 100f`, `pitch / 100f`, `Bundle("com.google.android.tts:DisableVoiceSelectionFallback" -> "true")`, and `synthesizeToFile(..., tempFile, utteranceId)`, streaming raw PCM chunks from `UtteranceProgressListener` directly to `SynthesisCallback`.
- **System engine integration**:
  - `GenAiTextToSpeechService` (`android.intent.action.TTS_SERVICE`)
  - `CheckVoiceDataActivity` (`CHECK_TTS_DATA`)
  - `GetSampleTextActivity` (`GET_SAMPLE_TEXT`)
  - `InstallVoiceDataActivity` (`INSTALL_TTS_DATA`)
  - `MainActivity` (`CONFIGURE_ENGINE` + launcher settings & voice manager)

## Toolchain & SDK

- **Gradle**: `9.9.3` (JDK 21)
- **Android Gradle Plugin**: `9.5.3` (AGP built-in Kotlin; `org.jetbrains.kotlin.android` is not applied)
- **Kotlin / Compose Compiler**: `2.5.0` (`org.jetbrains.kotlin.plugin.compose`)
- **Android SDK**: `compileSdk = 37` (`compileSdkMinor = 1`, `platforms;android-37.1`), `targetSdk = 37`, `minSdk = 30` (Android 11+, matching ML Kit GenAI TTS's runtime `Build.VERSION.SDK_INT > 29` requirement)
- **Compose & AndroidX**: `androidx.compose:compose-bom:2026.12.00`, `androidx.core:core-ktx:1.19.1`, `androidx.lifecycle:lifecycle-runtime-ktx:2.11.1`, `androidx.activity:activity-compose:1.13.0`, `kotlinx-coroutines-android:1.11.0`

## Build & Verify

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug --console=plain
```

With Android Studio's bundled JBR on macOS:

```bash
./gradlew -Dorg.gradle.java.home="/Applications/Android Studio.app/Contents/jbr/Contents/Home" testDebugUnitTest lintDebug assembleDebug --console=plain
```

## Device Setup

1. Install the built APK (`app/build/outputs/apk/debug/app-debug.apk`).
2. Open **GenAI System TTS** to inspect ML Kit GenAI voice readiness and download any `starXX` voice models.
3. Open **Settings → Accessibility → Text-to-speech output → Preferred engine** and select **GenAI System TTS**.

> **Note**: ML Kit GenAI TTS requires Google Speech Services (`com.google.android.tts` >= `210665810`) and AICore (`com.google.android.aicore`) on supported Pixel / Android hardware. Emulators without Google TTS / AICore report `Unavailable` with package diagnostics.
