# SSML Reference for On-Device Google TTS & `*star*` Voices

Technical reference for SSML handling across **GenAI System TTS** (`GoogleTtsPcmBridge` / `GoogleTtsTextProto`) and **Speech Recognition & Synthesis from Google** (`com.google.android.tts` `210701400`).

---

## 1. Scope & External Documentation Gap

Google does **not** publish SSML documentation for ML Kit GenAI TTS (`*star*` / `voicelm`) or on-device `com.google.android.tts`. Google's public SSML documentation covers **Cloud Text-to-Speech** only and does not reflect the on-device portable transducer or VoiceLM (`*star02`–`*star16`) backend behavior.

Everything in this document comes from static analysis of:
- `com.google.android.tts` (`210701400`, `libgoogle_speech_sbg_tts_jni.so`): `ssml_transducer_portable.cc`, `lm_data.cc`, `composer_jni.cc`, `SsmlHandler.nativeSsmlToLucid`, `GoogleTTSRequest`, `LocalSynthesizer`, `MarkupGenerator`, and `ComposerEventProcessor`.
- **GenAI System TTS**: [`GoogleTtsTextProto.kt`](../app/src/main/java/io/github/chenye/genaitts/tts/GoogleTtsTextProto.kt) and [`GoogleTtsPcmBridge.kt`](../app/src/main/java/io/github/chenye/genaitts/tts/GoogleTtsPcmBridge.kt).

See [`QUIRKS.md`](../QUIRKS.md) for the broader `TextProto`, rate-curve, `StarRangeAdjuster`, and decode-ceiling details.

---

## 2. Detection & Bridge Routing

1. **SSML detection (`GoogleTtsTextProto.isSsml`):** Matches any input whose trimmed text starts with `<speak` (case-insensitive, followed by `>`, whitespace, or end-of-string) or starts with `<?xml` and contains `<speak` (case-insensitive).
2. **Bridge bypass (`GoogleTtsPcmBridge`):**
   - `GoogleTtsTextProto.shouldUseTextProto` returns `false` for SSML, so `"com.google.android.tts:TextProto"` is omitted.
   - `splitIntoUtteranceChunks` returns a single `UtteranceChunk(rawText, 0, rawText.length)`, bypassing paragraph, sentence, and `<= 160`-character splitting.
   - `GoogleTtsPcmBridge` passes the raw SSML string to `TextToSpeech.synthesizeToFile` alongside `DisableVoiceSelectionFallback = "true"` and caller prosody (`applyProsody`, using the non-`TextProto` float32-adjusted rate and pitch).
3. **`com.google.android.tts` routing:**
   - `GoogleTTSRequest` sets its SSML flag (`string.contains("<speak")`).
   - `MarkupGenerator.b` sees the SSML flag, attaches the caller's `Annotation.prosody` (`GoogleTTSRequest.a()` rate and pitch), calls `SsmlHandler.nativeSsmlToLucid`, and returns a single-element request list immediately (skipping `breakIntoMultipleSentences`).
   - `ssml_transducer_portable.cc` parses the XML with **`validate = false`** (no XSD schema check). If XML parsing fails (`Incorrect ssml: ...`), `SsmlHandler.nativeSsmlToLucid` wraps the raw input string in a single `LucidUtterance` / `LucidPiece` with `attempt_sentence_splitting` left unset (`0` / `false`) rather than `1` (`attempt_sentence_splitting = 1` is only set on successful SSML parsing at top-level `depth <= 0`).

---

## 3. Parsed Tag & Attribute Reference (`ssml_transducer_portable.cc`)

### 3.1 Effective on `voicelm` (`*star*` voices)

| Tag | Supported Attributes & Values | Runtime Behavior |
|---|---|---|
| `<speak>` | `xml:lang` | Root wrapper; sets depth-based `attempt_sentence_splitting = 1` when top-level (`depth <= 0`). |
| `<p>`, `<s>` | `xml:lang` | Structural paragraph and sentence boundaries; split utterances natively and reset `attempt_sentence_splitting` outside nested contexts. |
| `<lang>`, `<token>`, `<w>` | `xml:lang` | Pushes/pops `xml:lang` locale context on the transducer stack for inline spans and tokens. |
| `<say-as>` | `interpret-as` (required), `format`, `detail`, `language`, `google:style` | Rewrites text prior to tokenization. All 17 parsed `interpret-as` modes (23 string aliases): `text`, `date`, `time`, `ordinal`, `cardinal`, `currency` / `money`, `telephone`, `location` (feature-flag gated), `digit` / `digits`, `characters` / `character` / `letter` / `letters`, `verbatim`, `spell-out`, `bleep` / `expletive`, `interjection`, `fraction`, `unit`, `duration`. Unrecognized values fall back to default text handling. |
| `<sub>` | `alias` (required) | Replaces element text with `alias` before tokenization/synthesis. |
| `<prosody>` | `rate` (`N%`, multiplier float, or keyword: `x-slow`=`0.5`, `slow`=`0.75`, `medium`/`default`=`1.0`, `fast`=`1.25`, `x-fast`=`1.5`) | Mapped by VoiceLM's `SpeedyAudioSink` (`sonicSetSpeed`), strictly clamped to `[0.5f, 4.0f]`. Percentage values must be positive integers without a sign (e.g. `150%`, `80%`; signed forms like `+20%` log an error and are ignored). |

### 3.2 Conditional on `voicelm` (`*star*` voices)

| Tag | Supported Attributes & Values | Runtime Behavior |
|---|---|---|
| `<phoneme>` | `ph` (required), `alphabet` (`ipa`, `x-sampa`, `pinyin`, `jyutping`, `yomigana`) | Always active on `locovoc`. On `voicelm` (`lm_data.cc`), custom pronunciations are applied only when the voice/model enables `_custom-lucid-pron`; otherwise standard text normalization applies. Unrecognized `alphabet` strings map to enum `0`. |

### 3.3 Parsed for `locovoc` / Ignored or Degraded on `voicelm`

| Tag | Supported Attributes & Values | `voicelm` (`*star*`) Behavior | `locovoc` Behavior |
|---|---|---|---|
| `<break>` | `time` (`ms` or `s`), `strength` (`none`=`0.0`, `x-weak`=`0.0`, `weak`=`0.2`, `medium`=default, `strong`=`0.5`, `x-strong`=`0.8`) | **Degraded:** `LucidSilence` turns into literal ellipsis `"..."` and splits utterances rather than emitting native silence. | Renders native silence frames. |
| `<prosody>` | `pitch`, `volume` (`contour`, `range`, `duration` are **not parsed**) | **Ignored:** `SpeedyAudioSink` pins `sonicSetPitch(1.0f)` and VoiceLM ignores pitch/volume annotations. | Consumed by Duration/Prosody models. |
| `<emphasis>` | `level` (`strong`, `moderate`, `none`, `reduced`) | **Partially degraded (rate-only):** `ssml_transducer_portable.cc` expands `<emphasis>` into `<prosody>` (`strong`: `+1st`/`90%`/`+5dB`; `moderate` or omitted: `medium`/`90%`/`+4dB`; `none`: `medium`/`medium`/`medium`; `reduced`: `-1st`/`112%`/`-1dB`). VoiceLM ignores pitch and volume, while the rate adjustment (`90%` or `112%`) still applies via `SpeedyAudioSink`. | Expanded into `<prosody>` pitch/rate/volume annotations. |
| `<mark>` | `name` | **Dropped:** Converted to a non-token timepoint and filtered out at JNI (`"Ignoring non-token timepoint"` in `composer_jni.cc`). | Dropped at the same JNI filter. |
| `<google:emotion>`, `<google:style>` | `name` (`name="lively"`, `name="empathetic"`, `name="apologetic"`, `name="firm"`, `name="calm"`) | **Ignored:** Parsed into `LucidMarkup`, not consumed by VoiceLM. | Consumed where model supports style. |
| `<google:text-source>` | `name` (`name="short-message"`, `name="news"`) | **Ignored:** Parsed into `LucidMarkup`, not consumed by VoiceLM. | Consumed by frontend normalization. |
| `<audio>` | `src` | **Ignored on `*star*`:** `ssml_transducer_portable.cc` reads only `src` into `LucidAudio` (`Content` case 4) without recursing into child `<desc>` or fallback text; not played by VoiceLM. | Handled if audio embedding is supported by the pipeline. |

### 3.4 Unsupported

| Tag | Runtime Behavior |
|---|---|
| `<voice>` | Rejected/ignored by `ssml_transducer_portable.cc` (`"<voice> tag is not supported in portable implementation."`). Voice selection is controlled via `TextToSpeech.setVoice()` / `GenAI System TTS` active voice. |
| `<par>`, `<seq>` | Rejected/ignored by `ssml_transducer_portable.cc` (`"<par> and <seq> tags are not supported in portable implementation."`). |

---

## 4. Examples

### VoiceLM-safe SSML (`*star*` voices)

```xml
<speak>
  <p>
    <s>
      Order <say-as interpret-as="characters">AB9</say-as> arrives on
      <say-as interpret-as="date" format="ymd">2026-12-06</say-as> at
      <say-as interpret-as="time" format="hms24">14:30</say-as>.
    </s>
    <s>
      Read <sub alias="Text to Speech">TTS</sub>
      <prosody rate="125%">slightly faster</prosody> for
      <say-as interpret-as="currency">$19.95</say-as>.
    </s>
  </p>
</speak>
```

### What not to rely on for `*star*` voices

- **`<break time="500ms"/>` / `<break strength="strong"/>`**: Degrades to `"..."` and splits the utterance (which also resets frame offsets).
- **`<prosody pitch="+20%" volume="loud">` or `<prosody contour="..." range="..." duration="...">`**: `pitch` and `volume` are ignored by VoiceLM; `contour`, `range`, and `duration` are not parsed at all.
- **`<emphasis level="strong">`**: Partially degraded on VoiceLM — `ssml_transducer_portable.cc` expands `<emphasis>` into `<prosody>` (`strong`: `+1st`/`90%`/`+5dB`; `moderate`/omitted: `medium`/`90%`/`+4dB`; `none`: `medium`/`medium`/`medium`; `reduced`: `-1st`/`112%`/`-1dB`), so pitch and volume are ignored while the rate change (`90%` or `112%`) still applies via `SpeedyAudioSink`.
- **`<mark name="cue1"/>`**: Dropped at `composer_jni.cc` (`"Ignoring non-token timepoint"`).
- **`<voice name="...">`, `<par>`, `<seq>`, `<audio src="...">`, `<google:emotion>`, `<google:style>`**: Either unsupported in `ssml_transducer_portable.cc` or ignored by VoiceLM.

---

## 5. Bridge & Highlighting Caveats for SSML Callers

1. **Frame-offset 0-reset across `<s>`, `<p>`, and `<break>`:** Every structural split inside `com.google.android.tts` causes `embedded_tts_fetcher_split.cc` to process multiple sub-utterances in one `Composer` session while `ComposerState.time_offset_seconds` (`+0xf8`) stays `0.0`. Each sub-utterance restarts `onRangeStart` `markerInFrames` from `0`.
2. **`LucidPiece`-local `start`/`end` offsets:** `timing_info_provider` and `gtb` (the identity mapper in `ekg.<init>`) emit `start`/`end` indices relative to the stripped plaintext inside each `LucidPiece` (starting from `0` per piece), **not** character offsets into the caller's `<speak>...</speak>` XML string.
3. **No runtime SSML frame rebasing:** `GoogleTtsPcmBridge` intentionally keeps SSML single-shot without runtime rebasing on backward frame jumps, because:
   - `AudioChunk` callbacks advance `StarRangeAdjuster.streamedFrames` before delayed `onRangeStart` markers arrive;
   - `*star*` 200 ms grid quantization has `±2`-frame pre-scaling jitter that false-triggers backward-jump detection near bucket boundaries;
   - `LucidPiece`-local `start`/`end` indices cannot be mapped back to XML offsets by frame rebasing alone.
4. **~11.8 s single-sentence decode ceiling:** Because SSML bypasses Kotlin's `<= 160`-character `splitIntoUtteranceChunks` splitter, any single sentence or unsplit `<speak>` block exceeding ~11.8 seconds (~283,000 frames at 24 kHz) hits VoiceLM's `max_audio_context_size_` ceiling and truncates or fails.

**Recommendation:** Send **plain text** (not SSML) whenever the caller needs accurate word-level highlighting (`onRangeStart`) or speaks long prose (`> 160` characters per sentence).
