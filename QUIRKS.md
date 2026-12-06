# Google TTS & ML Kit GenAI Runtime Quirks

Verified runtime, ABI, protobuf, and timing quirks discovered in **Speech Recognition & Synthesis from Google** (`com.google.android.tts`, verified against version `210701400`, minimum supported `210665810`) and `com.google.mlkit:genai-text-to-speech:1.0.0-alpha1`, together with the exact mitigations implemented in **GenAI System TTS** (`io.github.chenye.genaitts`).

For reader-side mitigations in the companion Android reading app (utterance pacing, playback queue/seek handling, and highlight alignment), see [`tts-reader/QUIRKS.md`](https://github.com/chen-ye/tts-reader/blob/main/QUIRKS.md).

---

## 1. `com.google.android.tts` (`210701400`) Architecture Summary

`com.google.android.tts` routes voices through three distinct synthesis backends depending on voice family:

| Backend | Voice Naming | Pipeline | Notes |
|---|---|---|---|
| **VoiceLM (`*star*`)** | `<locale>-x-starXX-local` (`star02`–`star16`) | Codec / AudioLM acoustic token model + SoundStream neural decoder + `SpeedyAudioSink` | Exposed via ML Kit GenAI TTS; 24 kHz mono 16-bit PCM (`DEFAULT_SAMPLE_RATE_HZ = 24_000`, `DEFAULT_CHANNEL_COUNT = 1`) |
| **`locovoc` / `locomel`** | Standard local neural voices (e.g. `en-us-x-sfg-local`) | Neural TFLite Duration / Prosody / Mel spectrogram models + `HAVoc` / `nVOC` neural vocoders | Supports richer linguistic frontend annotations (`ssml_transducer_portable.cc`) |
| **Hybrid DSP / HMM** | Legacy parametric voices | Older hybrid `CHiVE` + `Vocaine` DSP pipeline; defunct HMM pipeline | Kept only for legacy/fallback paths |

**GenAI System TTS** sits between Android `TextToSpeechService` callers and `com.google.android.tts`:
- `MlKitVoiceRepository` discovers and downloads `star02`–`star16` models through ML Kit GenAI and inspects `GOOGLE_TTS_PACKAGE` (`>= 210_665_810L`) and `AICORE_PACKAGE` (`com.google.android.aicore`).
- `GoogleTtsPcmBridge` binds directly to `com.google.android.tts`, selects the installed `<locale>-x-starXX-local` voice with `DISABLE_VOICE_FALLBACK_KEY = "com.google.android.tts:DisableVoiceSelectionFallback"` (`"true"`), caches voice discovery (`EngineVoiceCache`, `VoiceCatalogSnapshotStore`), and bridges `synthesizeToFile` binder callbacks onto Android's synthesis thread via a per-utterance `LinkedBlockingQueue<BridgeEvent>`, `PcmFrameAligner`, and RIFF/WAVE tail recovery (`parseWavInfo`, `streamFileTailToCallback`).

---

## 2. ML Kit GenAI AAR `$default` ABI Stripping

- **Quirk:** `com.google.mlkit:genai-text-to-speech:1.0.0-alpha1` strips Kotlin `$default` synthetic bridge helpers and default-argument constructors from its packaged AAR (`speechSynthesizerOptions$default`, `SpeechSynthesizerRequest.<init>(..., DefaultConstructorMarker)`), causing `NoSuchMethodError` at runtime if invoked via Kotlin DSL or default arguments. Also enforces `Build.VERSION.SDK_INT > 29` (`minSdk = 30`).
- **Fix (`MlKitVoiceRepository`):**
  - Always construct options via `SpeechSynthesizerOptions.builder(locale).setVoiceFallbackEnabled(false).build()` — never the `speechSynthesizerOptions { ... }` Kotlin DSL.
  - Always invoke the explicit 3-argument `SpeechSynthesizerRequest(input, audioAttributes, queueMode)` constructor if constructing requests directly.
  - Preserve raw status codes and exception details paired with `PackageDiagnosticSnapshot` (`tts=<versionCode>`, `aicore=<versionCode>`) instead of collapsing failures to `"Unavailable"`.

---

## 3. `TextProto` vs. `MarkupGenerator` Bypass, Rate Curves & Float32 Truncation

### 3.1 `TextProto` Wire Schema & `MarkupGenerator` (`Lgte.b`) Bypass

When `multiSentenceProsodyEnabled` is true and input is non-blank plain text `<= MAX_TEXT_PROTO_LENGTH` (`600` chars) without SSML (`!GoogleTtsTextProto.isSsml`), `GoogleTtsPcmBridge` attaches `GoogleTtsTextProto.TEXT_PROTO_KEY` (`"com.google.android.tts:TextProto"`) encoded as `speech.tts.Text`:

```text
Text (Lpmc) {
  2: LucidMarkup (Lpkt) {
    1: Content (Lpkr) {
      2: LucidUtterance (Lpkw) {
        1: LucidPiece (Lpkv) {
          2: string input_text (UTF-8)
        }
        4: bool attempt_sentence_splitting = false
      }
    }
    2: Annotation (Lpkq) {
      3: Prosody (Lpkx) {
        1: float speech_rate (fixed32)
        6: float f0_scale (fixed32, emitted when pitch != 1.0f)
      }
    }
  }
}
```

- **Quirk (`MarkupGenerator` bypass):** Whenever `com.google.android.tts:TextProto` is present in the `synthesizeToFile` `Bundle`, `com.google.android.tts` skips `MarkupGenerator` (`Lgte.b`) completely. Calls to `TextToSpeech.setSpeechRate()` and `TextToSpeech.setPitch()` are **ignored** unless encoded inside `Annotation.prosody`.
- **Pre-start fallback (`runSynthesisWithTextProtoFallback`):** If `com.google.android.tts` returns a pre-start error (`onBeforePreStartError`, tracked per sub-utterance before `sink.hasStarted()`), `GoogleTtsPcmBridge` logs a warning and retries that chunk once without `TextProto`.

### 3.2 Speech Rate Divergence (`SpeedyAudioSink` vs. `GoogleTTSRequest.a()`)

`TextProto` and plain-text (`MarkupGenerator`) requests apply different rate mappings inside `com.google.android.tts`:

| Path | `< 100%` (`speechRatePercent < 100`) | `>= 100%` (`speechRatePercent >= 100`) | Source / Clamp |
|---|---|---|---|
| **`TextProto` (`SpeedyAudioSink`)** | `(rate / 100f).coerceIn(0.5f, 4.0f)` | `(rate / 100f).coerceIn(0.5f, 4.0f)` | `SpeedyAudioSink` strict `[0.5f, 4.0f]` (`MIN_SPEECH_RATE`..`MAX_SPEECH_RATE`) |
| **Plain-text (`GoogleTTSRequest.a()`)** | `0.5f + ((max(rate, 20) - 20) / 80f) * 0.5f` | `1.0f + ((min(rate, 400) - 100) / 300f) * 3.0f` | Non-linear `< 100%` curve (`50%` → `0.6875f`, `<= 20%` → `0.5f`) |

`GoogleTtsPcmBridge.effectiveSpeechRate(speechRatePercent, withTextProto)` models both paths exactly so marker timepoint scaling matches the engine's actual PCM playback rate on both primary `TextProto` attempts and plain-text fallbacks.

### 3.3 AOSP Float32 `(int)(rate * 100)` Truncation

- **Quirk:** On the non-`TextProto` path, Android's `TextToSpeech.setSpeechRate(float)` converts the `float` back to integer percent via `(int)(speechRate * 100)`. IEEE-754 float32 representations of values like `0.53f`, `0.59f`, `1.05f`, `1.06f`, `1.17f`, `1.18f`, `2.09f`–`2.12f`, and `2.33f`–`2.36f` truncate downward by 1% (e.g. `(0.53f * 100f).toInt() == 52`).
- **Fix (`GoogleTtsPcmBridge.prosodyRateForEngine`):** When `withTextProto == false`, step `adjusted` upward via `Math.nextUp(adjusted)` whenever `(adjusted * 100f).toInt() < clampedPercent` (verified across all integer percents `10..400`).

---

## 4. VoiceLM ~11.8 s Decode Ceiling & `ComposerState.time_offset_seconds` 0-Reset

- **Quirk 1 (Decode ceiling):** VoiceLM enforces `max_audio_context_size_`, capping single-utterance synthesis at ~11.8 seconds (~283,000 frames at 24 kHz). Long single-shot inputs truncate or fail.
- **Quirk 2 (Frame-offset 0-reset):** Whenever `com.google.android.tts` splits long text natively across `embedded_tts_fetcher_split` (or when `LucidUtterance.attempt_sentence_splitting = true`), `ComposerState.time_offset_seconds` (`+0xf8`) resets to `0.0` at the start of every sub-utterance, restarting `onRangeStart` frame markers from `0` mid-stream.
- **Fix (`GoogleTtsPcmBridge.splitIntoUtteranceChunks` + `synthesizeChunksWithFallback`):**
  - Keep SSML single-shot (`GoogleTtsTextProto.isSsml` bypasses splitting and `TextProto`).
  - Pre-split non-SSML plain text at double-newline paragraph boundaries (`splitParagraphs`: `>= 2 '\n'` separated only by horizontal whitespace or `'\r'`, matching native `sentence_boundary2.cc` `0x160e2e0` `"Forced split: double newline"`) before sentence/length checks.
  - Split paragraphs with locale `BreakIterator.getSentenceInstance(locale)`, merging title/initial abbreviations (`TITLE_ABBREVIATIONS`, `shouldMergeAbbreviationBreak` peeking past `isClosingPunctuation` for `(etc.)` / guillemets `»`, `›`, `》`, `〉`, `】`, `〕`, `｝`, `}`) and line-start numbered list prefixes (`shouldMergeNumberedListBreak` for e.g. `1. First item`, without merging mid-line numeric endings like `version 1. Next`).
  - Split sentences longer than `MAX_SUB_UTTERANCE_CHARS` (`160` chars) at clause punctuation, whitespace, `BreakIterator.getWordInstance`, `BreakIterator.getCharacterInstance`, or surrogate-safe bounds, preserving exact `rawText.substring(charStart, charEnd) == text` offsets.
  - Send every chunk with `attempt_sentence_splitting = false` in `TextProto`. `ChunkSynthesisSink` invokes `sink.start(...)` and `sink.done()`/`sink.error()` once globally, runs fresh `RangeStartOrderDetector` and `StarRangeAdjuster` instances per chunk, and translates emitted markers by `+chunk.charStart` and `+cumulativeStreamedFrames` (with strict monotonic clamping).

---

## 5. `onRangeStart` Swapped Args, 200 ms Star Grid Quantization & Rate Marker Scaling

### 5.1 AOSP `(frame, start, end)` Argument Swap (`RangeStartOrderDetector`)
- **Quirk:** Depending on binder/framework path (`SynthesisCallback.rangeStart(markerInFrames, start, end)` vs. `UtteranceProgressListener.onRangeStart(utteranceId, start, end, frame)`), AOSP `FileSynthesisCallback` adapters can deliver `(frame, start, end)` in the `(start, end, frame)` parameter slots.
- **Fix (`RangeStartOrderDetector`):** Checks index bounds (`standardValid` vs. `swappedValid`), buffers up to `MAX_BUFFERED_AMBIGUOUS` (`16`) ambiguous early callbacks, disambiguates via monotonic ordering and frame-jump gaps (`FRAME_JUMP_DISAMBIGUATION_THRESHOLD = 240`, `MAX_ADJACENT_TEXT_GAP = 32`) or word-boundary alignment (`resolveByWordBoundariesLocked`), and locks the detected `RangeStartOrder` (`STANDARD` vs. `AOSP_SWAPPED`) per sub-utterance.

### 5.2 Unscaled `1.0x` Markers vs. `SpeedyAudioSink` PCM Stretching
- **Quirk:** `SpeedyAudioSink` time-stretches PCM output by `1 / effectiveRate`, while VoiceLM / linguistic timepoint markers emitted to `onRangeStart` remain unscaled (`1.0x`).
- **Fix (`GoogleTtsPcmBridge.scaleMarkerFrames`):** Scales incoming `BridgeEvent.RangeStart.markerInFrames` by `1 / effectiveRate` once before `pendingPreStartEvents` and `StarRangeAdjuster`.

### 5.3 Star 200 ms Grid Quantization & Leading Silence (`StarRangeAdjuster`)
- **Quirk:** `*star*` VoiceLM voices quantize `onRangeStart` markers onto a 200 ms frame grid (`sampleRateHz / 5.0` = `4800` frames at 24 kHz at `1.0x`) with up to `±2` frames of pre-scaling jitter (`QUANTIZATION_TOLERANCE_FRAMES = 2L`), and often emit leading silence before active speech starts.
- **Fix (`StarRangeAdjuster`):**
  - Scales grid step and tolerance by `safeRate`:
    - `exactStepFrames = (sampleRateHz / 5.0) / safeRate`
    - `stepFrames = exactStepFrames.roundToInt().coerceAtLeast(1)`
    - `toleranceFrames = maxOf(2L, ceil(2L / safeRate).toLong())`
  - Scans PCM across 8-bit, 16-bit, and 32-bit float formats in 10 ms RMS windows (`rmsWindowFrames = sampleRateHz / 100`, `DEFAULT_RMS_THRESHOLD = 0.00398`, ~`-48 dBFS`) to detect `firstActiveFrame`, buffering onset up to `maxOnsetBufferFrames = maxOf(stepFrames * 2L, ((sampleRateHz / 2.0) / safeRate).roundToLong())`.
  - Buffers 1 `PendingBucket` ahead and interpolates words proportionally by character span `(end - start)` within `[bucketStart, bucketEnd)`, clamping against `eosMaxFrame = streamedFrames` on `flush()` while preserving strictly increasing frames.

---

## 6. SSML Support (`ssml_transducer_portable.cc`) & No Single-Shot Frame Rebasing

For the complete parsed tag/attribute reference, copy-pasteable examples, and caller caveats, see [`docs/ssml.md`](docs/ssml.md).

### 6.1 Tag Behavior: `voicelm` (`*star*`) vs. `locovoc`

`com.google.android.tts` parses SSML through `ssml_transducer_portable.cc`, whose downstream effect differs sharply between VoiceLM and `locovoc`:

| SSML Tag / Feature | `voicelm` (`*star*`) | `locovoc` / `locomel` | Notes |
|---|---|---|---|
| `<speak>`, `<p>`, `<s>` | Supported | Supported | Splits utterances at structural boundaries |
| `<say-as>`, `<sub>` | Supported | Supported | Rewrites text prior to tokenization |
| `<prosody rate="...">` | Supported | Supported | Maps to `SpeedyAudioSink` `[0.5f, 4.0f]` on VoiceLM |
| `<break>` | **Degraded (`"..."`)** | Supported | `ssml_transducer_portable.cc` emits `LucidSilence`, and VoiceLM's `lm_data.cc` converts `LucidSilence` to literal `"..."` (while `locovoc` renders native silence frames) |
| `<prosody pitch/volume>` | **Ignored** | Supported | `locovoc` Duration/Prosody models consume pitch and volume; VoiceLM (`SpeedyAudioSink`) pins `sonicSetPitch(1.0f)` and ignores volume |
| `<emphasis>` | **Partially degraded (rate-only)** | Supported | `ssml_transducer_portable.cc` expands `<emphasis>` into `<prosody>` (`strong`: `+1st`/`90%`/`+5dB`; `moderate`/omitted: `medium`/`90%`/`+4dB`; `none`: `medium`/`medium`/`medium`; `reduced`: `-1st`/`112%`/`-1dB`); VoiceLM ignores pitch/volume while applying rate (`90%` / `112%`) via `SpeedyAudioSink` |
| `<mark>` | **Dropped at JNI** | **Dropped at JNI** | Dropped at `composer_jni.cc` (`"Ignoring non-token timepoint"`) for both VoiceLM and `locovoc` / `locomel` |

### 6.2 Why Single-Shot SSML Runtime Frame Rebasing Is Unviable (NO-GO)

Because SSML bypasses Kotlin chunking (`splitIntoUtteranceChunks` returns a single chunk for `<speak>...</speak>`), runtime frame rebasing on `onRangeStart` backward jumps was evaluated and **explicitly rejected**:

1. **Audio streams ahead of markers:** `BridgeEvent.AudioChunk` callbacks arrive and update `StarRangeAdjuster.streamedFrames` / `firstActiveFrame` *before* the corresponding `onRangeStart` markers arrive; by the time a frame-reset drop is observed, the preceding audio has already been written to `SynthesisCallback`.
2. **Star `±2`-frame jitter false-triggers:** Pre-scaling jitter (`QUANTIZATION_TOLERANCE_FRAMES = 2L`) around quantized grid steps causes false-positive backward-jump detections when markers sit near adjacent buckets.
3. **`LucidPiece`-local `start`/`end` offsets:** Google TTS's `timing_info_provider` and `gtb` reset `start`/`end` character indices relative to each stripped plaintext `LucidPiece` (starting from `0` per piece) rather than the caller's original XML character positions, so frame rebasing alone cannot reconstruct XML highlights.
