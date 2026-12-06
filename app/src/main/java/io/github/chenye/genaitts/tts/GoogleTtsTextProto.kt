package io.github.chenye.genaitts.tts

import java.io.ByteArrayOutputStream

/**
 * Zero-dependency protobuf wire encoder for `com.google.android.tts:TextProto` (`speech.tts.Text`).
 *
 * Schema verified against `com.google.android.tts` (`Lpmc`/`Lpkt`/`Lpkr`/`Lpkw`/`Lpkv`/`Lpkq`/`Lpkx`)
 * and Google Reading Mode (`Leqh`/`Leqa`/`Lepy`/`Leqd`/`Leqc`/`Lepx`/`Leqf`):
 *
 * ```
 * Text (Lpmc) {
 *   2: LucidMarkup (Lpkt) {
 *     1: Content (Lpkr) {
 *       2: LucidUtterance (Lpkw) {
 *         1: LucidPiece (Lpkv) {
 *           2: string input_text
 *         }
 *         4: bool attempt_sentence_splitting = false
 *       }
 *     }
 *     2: Annotation (Lpkq) {
 *       3: Prosody (Lpkx) {
 *         1: float speech_rate (fixed32)
 *         6: float f0_scale (fixed32, optional when != 1.0f)
 *       }
 *     }
 *   }
 * }
 * ```
 *
 * Note: When `TextProto` is attached, `com.google.android.tts` skips its `MarkupGenerator` (`Lgte.b`),
 * so `TextToSpeech.setSpeechRate()` and `setPitch()` are ignored unless encoded in `Annotation.prosody`.
 */
object GoogleTtsTextProto {
    const val TEXT_PROTO_KEY = "com.google.android.tts:TextProto"
    const val MAX_TEXT_PROTO_LENGTH = 600

    private const val WIRE_VARINT = 0
    private const val WIRE_LENGTH_DELIMITED = 2
    private const val WIRE_FIXED32 = 5

    const val MIN_SPEECH_RATE = 0.5f
    const val MAX_SPEECH_RATE = 4.0f
    private const val MIN_PITCH_FACTOR = 0.1f
    private const val MAX_PITCH_FACTOR = 4.0f

    fun isSsml(text: CharSequence): Boolean {
        val trimmed = text.toString().trimStart()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("<speak", ignoreCase = true)) {
            if (trimmed.length == 6) return true
            val next = trimmed[6]
            return next == '>' || next.isWhitespace()
        }
        return trimmed.startsWith("<?xml", ignoreCase = true) &&
            trimmed.contains("<speak", ignoreCase = true)
    }

    fun shouldUseTextProto(
        text: CharSequence,
        multiSentenceProsodyEnabled: Boolean,
    ): Boolean {
        if (!multiSentenceProsodyEnabled) return false
        if (text.isBlank()) return false
        if (text.length > MAX_TEXT_PROTO_LENGTH) return false
        return !isSsml(text)
    }

    fun encode(
        text: String,
        speechRate: Float = 1.0f,
        pitch: Float = 1.0f,
    ): ByteArray {
        val safeRate = if (speechRate.isFinite()) {
            speechRate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE)
        } else {
            1.0f
        }
        val safePitch = if (pitch.isFinite()) {
            pitch.coerceIn(MIN_PITCH_FACTOR, MAX_PITCH_FACTOR)
        } else {
            1.0f
        }

        // Prosody (Lpkx): field 1 = speech_rate (float, fixed32), field 6 = f0_scale (float, fixed32)
        val prosody = ByteArrayOutputStream().apply {
            writeFixed32FloatField(1, safeRate)
            if (safePitch != 1.0f) {
                writeFixed32FloatField(6, safePitch)
            }
        }.toByteArray()

        // Annotation (Lpkq): field 3 = Prosody
        val annotation = ByteArrayOutputStream().apply {
            writeBytesField(3, prosody)
        }.toByteArray()

        // LucidPiece (Lpkv): field 2 = input_text (UTF-8)
        val piece = ByteArrayOutputStream().apply {
            writeStringField(2, text)
        }.toByteArray()

        // LucidUtterance (Lpkw): field 1 = piece, field 4 = attempt_sentence_splitting (false)
        val utterance = ByteArrayOutputStream().apply {
            writeBytesField(1, piece)
            writeVarintField(4, 0L)
        }.toByteArray()

        // Content (Lpkr): field 2 = LucidUtterance
        val content = ByteArrayOutputStream().apply {
            writeBytesField(2, utterance)
        }.toByteArray()

        // LucidMarkup (Lpkt): field 1 = Content, field 2 = Annotation
        val lucidMarkup = ByteArrayOutputStream().apply {
            writeBytesField(1, content)
            writeBytesField(2, annotation)
        }.toByteArray()

        // Text (Lpmc): field 2 = LucidMarkup
        return ByteArrayOutputStream().apply {
            writeBytesField(2, lucidMarkup)
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeVarint(value: Long) {
        var v = value
        while ((v and -0x80L) != 0L) {
            write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        write(v.toInt())
    }

    private fun ByteArrayOutputStream.writeTag(fieldNumber: Int, wireType: Int) {
        writeVarint(((fieldNumber.toLong()) shl 3) or wireType.toLong())
    }

    private fun ByteArrayOutputStream.writeVarintField(fieldNumber: Int, value: Long) {
        writeTag(fieldNumber, WIRE_VARINT)
        writeVarint(value)
    }

    private fun ByteArrayOutputStream.writeBytesField(fieldNumber: Int, payload: ByteArray) {
        writeTag(fieldNumber, WIRE_LENGTH_DELIMITED)
        writeVarint(payload.size.toLong())
        write(payload)
    }

    private fun ByteArrayOutputStream.writeStringField(fieldNumber: Int, value: String) {
        writeBytesField(fieldNumber, value.toByteArray(Charsets.UTF_8))
    }

    private fun ByteArrayOutputStream.writeFixed32FloatField(fieldNumber: Int, value: Float) {
        writeTag(fieldNumber, WIRE_FIXED32)
        val bits = java.lang.Float.floatToRawIntBits(value)
        write(bits and 0xFF)
        write((bits ushr 8) and 0xFF)
        write((bits ushr 16) and 0xFF)
        write((bits ushr 24) and 0xFF)
    }
}
