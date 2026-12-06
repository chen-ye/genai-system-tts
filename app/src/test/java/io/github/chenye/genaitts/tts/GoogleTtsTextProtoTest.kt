package io.github.chenye.genaitts.tts

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GoogleTtsTextProtoTest {
    private data class ProtoField(
        val number: Int,
        val wireType: Int,
        val varint: Long? = null,
        val fixed32Bits: Int? = null,
        val bytes: ByteArray? = null,
    )

    private fun parseProtoFields(data: ByteArray): List<ProtoField> {
        val fields = mutableListOf<ProtoField>()
        var offset = 0

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                require(offset < data.size) { "Truncated varint at offset=$offset" }
                val b = data[offset++].toInt() and 0xFF
                result = result or ((b.toLong() and 0x7FL) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
                require(shift < 64) { "Varint overflow" }
            }
        }

        while (offset < data.size) {
            val key = readVarint()
            val fieldNumber = (key ushr 3).toInt()
            val wireType = (key and 0x7L).toInt()
            when (wireType) {
                0 -> fields += ProtoField(fieldNumber, wireType, varint = readVarint())
                2 -> {
                    val len = readVarint().toInt()
                    require(len >= 0 && offset + len <= data.size) {
                        "Invalid length-delimited field #$fieldNumber len=$len"
                    }
                    val slice = data.copyOfRange(offset, offset + len)
                    offset += len
                    fields += ProtoField(fieldNumber, wireType, bytes = slice)
                }
                5 -> {
                    require(offset + 4 <= data.size) { "Truncated fixed32 at offset=$offset" }
                    val bits = (data[offset].toInt() and 0xFF) or
                        ((data[offset + 1].toInt() and 0xFF) shl 8) or
                        ((data[offset + 2].toInt() and 0xFF) shl 16) or
                        ((data[offset + 3].toInt() and 0xFF) shl 24)
                    offset += 4
                    fields += ProtoField(fieldNumber, wireType, fixed32Bits = bits)
                }
                else -> error("Unexpected wireType=$wireType for field #$fieldNumber")
            }
        }
        return fields
    }

    @Test
    fun `encode produces exact speech_tts_Text wire hierarchy with attempt_sentence_splitting false and float speech_rate`() {
        val text = "First sentence. Second sentence!"
        val encoded = GoogleTtsTextProto.encode(text = text, speechRate = 1.5f)

        // Text (Lpmc): field 2 = LucidMarkup (wire type 2)
        val textFields = parseProtoFields(encoded)
        assertEquals(1, textFields.size)
        assertEquals(2, textFields[0].number)
        assertEquals(2, textFields[0].wireType)

        // LucidMarkup (Lpkt): field 1 = Content, field 2 = Annotation
        val markupFields = parseProtoFields(textFields[0].bytes!!)
        assertEquals(2, markupFields.size)
        assertEquals(1, markupFields[0].number)
        assertEquals(2, markupFields[0].wireType)
        assertEquals(2, markupFields[1].number)
        assertEquals(2, markupFields[1].wireType)

        // Content (Lpkr): field 2 = LucidUtterance
        val contentFields = parseProtoFields(markupFields[0].bytes!!)
        assertEquals(1, contentFields.size)
        assertEquals(2, contentFields[0].number)
        assertEquals(2, contentFields[0].wireType)

        // LucidUtterance (Lpkw): field 1 = LucidPiece, field 4 = attempt_sentence_splitting (false)
        val utteranceFields = parseProtoFields(contentFields[0].bytes!!)
        assertEquals(2, utteranceFields.size)
        assertEquals(1, utteranceFields[0].number)
        assertEquals(2, utteranceFields[0].wireType)
        assertEquals(4, utteranceFields[1].number)
        assertEquals(0, utteranceFields[1].wireType)
        assertEquals(0L, utteranceFields[1].varint)

        // LucidPiece (Lpkv): field 2 = input_text (UTF-8)
        val pieceFields = parseProtoFields(utteranceFields[0].bytes!!)
        assertEquals(1, pieceFields.size)
        assertEquals(2, pieceFields[0].number)
        assertEquals(2, pieceFields[0].wireType)
        assertEquals(text, pieceFields[0].bytes!!.toString(Charsets.UTF_8))

        // Annotation (Lpkq): field 3 = Prosody
        val annotationFields = parseProtoFields(markupFields[1].bytes!!)
        assertEquals(1, annotationFields.size)
        assertEquals(3, annotationFields[0].number)
        assertEquals(2, annotationFields[0].wireType)

        // Prosody (Lpkx): field 1 = speech_rate (fixed32 IEEE-754 float), f0_scale omitted at 1.0f
        val prosodyFields = parseProtoFields(annotationFields[0].bytes!!)
        assertEquals(1, prosodyFields.size)
        assertEquals(1, prosodyFields[0].number)
        assertEquals(5, prosodyFields[0].wireType)
        val decodedRate = java.lang.Float.intBitsToFloat(prosodyFields[0].fixed32Bits!!)
        assertEquals(1.5f, decodedRate, 0.0f)
    }

    @Test
    fun `encode exact wire bytes match hand-verified protobuf framing`() {
        val text = "Hi. Bye."
        val encoded = GoogleTtsTextProto.encode(text = text, speechRate = 1.5f)
        val textBytes = text.toByteArray(Charsets.UTF_8) // 8 bytes
        val rateLe = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(1.5f).array()

        // Prosody: 0x0D (f1, wt5) + 4-byte float (1.5f = 0x3FC00000 -> 00 00 C0 3F) -> 5 bytes
        val expectedProsody = byteArrayOf(0x0D) + rateLe
        // Annotation: 0x1A (f3, wt2), len=5, prosody -> 7 bytes
        val expectedAnnotation = byteArrayOf(0x1A, 0x05) + expectedProsody
        // LucidPiece: 0x12 (f2, wt2), len=8, textBytes -> 10 bytes
        val expectedPiece = byteArrayOf(0x12, 0x08) + textBytes
        // LucidUtterance: 0x0A (f1, wt2), len=10, piece, 0x20 (f4, wt0), 0x00 -> 14 bytes
        val expectedUtterance = byteArrayOf(0x0A, 0x0A) + expectedPiece + byteArrayOf(0x20, 0x00)
        // Content: 0x12 (f2, wt2), len=14, utterance -> 16 bytes
        val expectedContent = byteArrayOf(0x12, 0x0E) + expectedUtterance
        // LucidMarkup: 0x0A (f1, wt2), len=16, content, 0x12 (f2, wt2), len=7, annotation -> 27 bytes
        val expectedMarkup = byteArrayOf(0x0A, 0x10) + expectedContent + byteArrayOf(0x12, 0x07) + expectedAnnotation
        // Text: 0x12 (f2, wt2), len=27, markup
        val expectedRoot = byteArrayOf(0x12, 0x1B) + expectedMarkup

        assertArrayEquals(expectedRoot, encoded)
    }

    @Test
    fun `encode preserves UTF-8 multibyte text and encodes f0_scale only when pitch differs from 1_0`() {
        val text = "こんにちは世界。Second sentence — café!"
        val encoded = GoogleTtsTextProto.encode(text = text, speechRate = 1.2f, pitch = 0.85f)

        val root = parseProtoFields(encoded)
        val markup = parseProtoFields(root[0].bytes!!)
        val content = parseProtoFields(markup[0].bytes!!)
        val utterance = parseProtoFields(content[0].bytes!!)
        val piece = parseProtoFields(utterance[0].bytes!!)
        assertEquals(text, piece[0].bytes!!.toString(Charsets.UTF_8))

        val annotation = parseProtoFields(markup[1].bytes!!)
        val prosody = parseProtoFields(annotation[0].bytes!!)
        assertEquals(2, prosody.size)
        assertEquals(1, prosody[0].number)
        assertEquals(5, prosody[0].wireType)
        assertEquals(1.2f, java.lang.Float.intBitsToFloat(prosody[0].fixed32Bits!!), 0.0f)

        assertEquals(6, prosody[1].number)
        assertEquals(5, prosody[1].wireType)
        assertEquals(0.85f, java.lang.Float.intBitsToFloat(prosody[1].fixed32Bits!!), 0.0f)
    }

    @Test
    fun `encode clamps out-of-range or non-finite speechRate and pitch`() {
        val encoded = GoogleTtsTextProto.encode(text = "Test.", speechRate = Float.NaN, pitch = 9.0f)
        val root = parseProtoFields(encoded)
        val markup = parseProtoFields(root[0].bytes!!)
        val annotation = parseProtoFields(markup[1].bytes!!)
        val prosody = parseProtoFields(annotation[0].bytes!!)

        assertEquals(1.0f, java.lang.Float.intBitsToFloat(prosody[0].fixed32Bits!!), 0.0f)
        assertEquals(4.0f, java.lang.Float.intBitsToFloat(prosody[1].fixed32Bits!!), 0.0f)

        val lowEncoded = GoogleTtsTextProto.encode(text = "Test.", speechRate = 0.2f, pitch = 0.2f)
        val lowRoot = parseProtoFields(lowEncoded)
        val lowMarkup = parseProtoFields(lowRoot[0].bytes!!)
        val lowAnnotation = parseProtoFields(lowMarkup[1].bytes!!)
        val lowProsody = parseProtoFields(lowAnnotation[0].bytes!!)

        assertEquals(0.5f, java.lang.Float.intBitsToFloat(lowProsody[0].fixed32Bits!!), 0.0f)
        assertEquals(0.2f, java.lang.Float.intBitsToFloat(lowProsody[1].fixed32Bits!!), 0.0f)
    }

    @Test
    fun `shouldUseTextProto gates on toggle, blank text, 600-char limit, and SSML`() {
        assertTrue(GoogleTtsTextProto.shouldUseTextProto("Hello world. Second sentence.", true))
        assertTrue(GoogleTtsTextProto.shouldUseTextProto("Single sentence.", true))
        assertTrue(GoogleTtsTextProto.shouldUseTextProto("a".repeat(600), true))

        assertFalse(GoogleTtsTextProto.shouldUseTextProto("Hello world. Second sentence.", false))
        assertFalse(GoogleTtsTextProto.shouldUseTextProto("", true))
        assertFalse(GoogleTtsTextProto.shouldUseTextProto("   \n\t ", true))
        assertFalse(GoogleTtsTextProto.shouldUseTextProto("a".repeat(601), true))

        // SSML inputs must bypass TextProto
        assertFalse(GoogleTtsTextProto.shouldUseTextProto("<speak>Hello</speak>", true))
        assertFalse(GoogleTtsTextProto.shouldUseTextProto("  <SPEAK xml:lang=\"en-US\">Hi</SPEAK>", true))
        assertFalse(GoogleTtsTextProto.shouldUseTextProto("<?xml version=\"1.0\"?><speak>Hi</speak>", true))

        // Non-SSML angle brackets or word "speaking" still use TextProto
        assertTrue(GoogleTtsTextProto.shouldUseTextProto("<speaking> is not SSML.", true))
        assertTrue(GoogleTtsTextProto.shouldUseTextProto("x < y and y > z.", true))
    }

    @Test
    fun `long text over 127 UTF-8 bytes encodes multi-byte varint lengths cleanly`() {
        val longText = "Sentence one. ".repeat(40) // 560 chars (> 127 bytes)
        assertTrue(longText.length <= GoogleTtsTextProto.MAX_TEXT_PROTO_LENGTH)
        val encoded = GoogleTtsTextProto.encode(longText, speechRate = 1.0f)
        val root = parseProtoFields(encoded)
        val markup = parseProtoFields(root[0].bytes!!)
        val content = parseProtoFields(markup[0].bytes!!)
        val utterance = parseProtoFields(content[0].bytes!!)
        val piece = parseProtoFields(utterance[0].bytes!!)
        assertEquals(longText, piece[0].bytes!!.toString(Charsets.UTF_8))
        assertNull(utterance.firstOrNull { it.number == 99 })
    }
}
