package io.github.chenye.genaitts.tts

import android.media.AudioFormat
import android.speech.tts.TextToSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GoogleTtsRateAndChunkingTest {
    private class RecordingSink(
        override val maxBufferSize: Int = 8192,
    ) : SynthesisSink {
        var startCount = 0
        val chunks = mutableListOf<ByteArray>()
        val rangeStarts = mutableListOf<Triple<Int, Int, Int>>()
        val callOrder = mutableListOf<String>()
        var doneCount = 0
        val errors = mutableListOf<Int>()

        override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int {
            startCount++
            callOrder += "start"
            return TextToSpeech.SUCCESS
        }

        override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int {
            chunks += buffer.copyOfRange(offset, offset + length)
            callOrder += "audio:$length"
            return TextToSpeech.SUCCESS
        }

        override fun rangeStart(markerInFrames: Int, start: Int, end: Int) {
            rangeStarts += Triple(markerInFrames, start, end)
            callOrder += "range:$markerInFrames:$start:$end"
        }

        override fun done(): Int {
            doneCount++
            callOrder += "done"
            return TextToSpeech.SUCCESS
        }

        override fun error(errorCode: Int) {
            errors += errorCode
            callOrder += "error:$errorCode"
        }

        override fun hasStarted(): Boolean = startCount > 0

        override fun hasFinished(): Boolean = doneCount > 0 || errors.isNotEmpty()
    }

    private class FakeChunkHandle(
        private val onSynthesize: (
            text: String,
            textProtoBytes: ByteArray?,
            tempFile: File,
            utteranceId: String,
            session: UtteranceSession,
        ) -> Int,
        private val sessions: Map<String, UtteranceSession>,
    ) : BridgeTtsHandle {
        val boundVoices = mutableListOf<String>()
        val appliedProsodies = mutableListOf<Pair<Float, Float>>()
        val synthesizedInputs = mutableListOf<Pair<String, ByteArray?>>()
        var stopCount = 0

        override fun bindVoice(voiceName: String): Boolean {
            boundVoices += voiceName
            return true
        }

        override fun applyProsody(speechRate: Float, pitch: Float) {
            appliedProsodies += speechRate to pitch
        }

        override fun synthesizeToFile(
            text: String,
            textProtoBytes: ByteArray?,
            tempFile: File,
            utteranceId: String,
        ): Int {
            synthesizedInputs += text to textProtoBytes
            val session = sessions[utteranceId]!!
            return onSynthesize(text, textProtoBytes, tempFile, utteranceId, session)
        }

        override fun stop() {
            stopCount++
        }
    }

    @Test
    fun `splitIntoUtteranceChunks splits multi-sentence and over-160-char sentences with exact rawText offsets`() {
        val rawText = "  First short sentence.   \n  " +
            "This second sentence is deliberately longer than one hundred sixty characters, " +
            "so it must split at a clean clause boundary; and then continue smoothly without " +
            "exceeding the VoiceLM cap anywhere in this paragraph.  " +
            "Final short sentence!  "

        val chunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(rawText, Locale.US)

        assertTrue("Expected at least 4 chunks, got ${chunks.size}: $chunks", chunks.size >= 4)
        for (chunk in chunks) {
            assertTrue("Chunk must be non-blank: '${chunk.text}'", chunk.text.isNotBlank())
            assertTrue(
                "Chunk exceeded 160 chars (${chunk.text.length}): '${chunk.text}'",
                chunk.text.length <= GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS,
            )
            assertEquals(chunk.text, rawText.substring(chunk.charStart, chunk.charEnd))
        }
        for (i in 1 until chunks.size) {
            assertTrue(
                "Chunks overlap or are out of order: ${chunks[i - 1]} vs ${chunks[i]}",
                chunks[i].charStart >= chunks[i - 1].charEnd,
            )
        }
        assertEquals("First short sentence.", chunks.first().text)
        assertEquals("Final short sentence!", chunks.last().text)
    }

    @Test
    fun `splitIntoUtteranceChunks handles whitespace-only sentences, decimals, CJK, and unspaced tokens`() {
        assertTrue(GoogleTtsPcmBridge.splitIntoUtteranceChunks("   \n\t  ", Locale.US).isEmpty())

        // Long sentence with formatted numbers (1,000,000 and 12:30) and spaces only (no clause break after 25%)
        val longNumbered = "We counted 1,000,000 stars at 12:30 while walking along the quiet mountain " +
            "trail under a remarkably clear midnight sky watching every constellation drift across the ridge."
        val numberedChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(longNumbered, Locale.US)
        assertTrue(numberedChunks.size >= 2)
        for (chunk in numberedChunks) {
            assertTrue(chunk.text.length <= GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS)
            assertEquals(chunk.text, longNumbered.substring(chunk.charStart, chunk.charEnd))
        }
        assertFalse("Should not split inside 1,000,000", numberedChunks.first().text.endsWith("1,"))
        assertFalse("Should not split inside 12:30", numberedChunks.first().text.endsWith("12:"))

        // Long unspaced CJK sentence > 160 chars splits cleanly on CJK punctuation / word boundaries
        val cjk = "これは音声合成のテスト用の非常に長い日本語の文であり、句読点で自然に分割されることを確認するための文章です。" +
            "さらに長さを増やすために追加の説明を記述しており、文字数制限である百六十文字を確実に超えるように構成されています、" +
            "最後の句点まで正確な文字位置が保持されます。"
        val cjkChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(cjk, Locale.JAPAN)
        assertTrue(cjkChunks.size >= 2)
        for (chunk in cjkChunks) {
            assertTrue(chunk.text.length <= GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS)
            assertEquals(chunk.text, cjk.substring(chunk.charStart, chunk.charEnd))
        }

        // Unbroken token with surrogate pair emojis > 160 chars never splits surrogate pairs
        val emojiToken = "A".repeat(159) + "\uD83D\uDE00" + "B".repeat(50)
        val emojiChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(emojiToken, Locale.US)
        assertEquals(2, emojiChunks.size)
        assertEquals("A".repeat(159), emojiChunks[0].text)
        assertEquals("\uD83D\uDE00" + "B".repeat(50), emojiChunks[1].text)
    }

    @Test
    fun `splitIntoUtteranceChunks keeps SSML single-shot even when over 160 chars`() {
        val ssml = "<speak><s>${"Word ".repeat(40)}</s><s>Another sentence here.</s></speak>"
        assertTrue(ssml.length > GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS)
        val chunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(ssml, Locale.US)
        assertEquals(1, chunks.size)
        assertEquals(ssml, chunks[0].text)
        assertEquals(0, chunks[0].charStart)
        assertEquals(ssml.length, chunks[0].charEnd)
    }

    @Test
    fun `effectiveSpeechRate clamps TextProto to 0_5 through 4_0 and matches GoogleTTSRequest piecewise mapping on legacy`() {
        // TextProto path: strict [0.5f, 4.0f] clamp matching SpeedyAudioSink (0x136d3c4)
        assertEquals(0.5f, GoogleTtsPcmBridge.effectiveSpeechRate(10, withTextProto = true), 0.0f)
        assertEquals(0.5f, GoogleTtsPcmBridge.effectiveSpeechRate(20, withTextProto = true), 0.0f)
        assertEquals(0.5f, GoogleTtsPcmBridge.effectiveSpeechRate(50, withTextProto = true), 0.0f)
        assertEquals(0.75f, GoogleTtsPcmBridge.effectiveSpeechRate(75, withTextProto = true), 0.0f)
        assertEquals(1.0f, GoogleTtsPcmBridge.effectiveSpeechRate(100, withTextProto = true), 0.0f)
        assertEquals(1.5f, GoogleTtsPcmBridge.effectiveSpeechRate(150, withTextProto = true), 0.0f)
        assertEquals(2.0f, GoogleTtsPcmBridge.effectiveSpeechRate(200, withTextProto = true), 0.0f)
        assertEquals(4.0f, GoogleTtsPcmBridge.effectiveSpeechRate(400, withTextProto = true), 0.0f)
        assertEquals(4.0f, GoogleTtsPcmBridge.effectiveSpeechRate(500, withTextProto = true), 0.0f)

        // Legacy non-TextProto path: GoogleTTSRequest.a() piecewise formula
        assertEquals(0.5f, GoogleTtsPcmBridge.effectiveSpeechRate(10, withTextProto = false), 1e-6f)
        assertEquals(0.5f, GoogleTtsPcmBridge.effectiveSpeechRate(20, withTextProto = false), 1e-6f)
        assertEquals(0.6875f, GoogleTtsPcmBridge.effectiveSpeechRate(50, withTextProto = false), 1e-6f)
        assertEquals(0.84375f, GoogleTtsPcmBridge.effectiveSpeechRate(75, withTextProto = false), 1e-6f)
        assertEquals(1.0f, GoogleTtsPcmBridge.effectiveSpeechRate(100, withTextProto = false), 1e-6f)
        assertEquals(1.5f, GoogleTtsPcmBridge.effectiveSpeechRate(150, withTextProto = false), 1e-6f)
        assertEquals(2.0f, GoogleTtsPcmBridge.effectiveSpeechRate(200, withTextProto = false), 1e-6f)
        assertEquals(4.0f, GoogleTtsPcmBridge.effectiveSpeechRate(400, withTextProto = false), 1e-6f)
        assertEquals(4.0f, GoogleTtsPcmBridge.effectiveSpeechRate(500, withTextProto = false), 1e-6f)
    }

    @Test
    fun `driveSynthesisEvents scales markers by 1 over effectiveRate and adapts StarRangeAdjuster grid across rates`() {
        val rates = listOf(0.5f, 0.75f, 1.0f, 1.5f, 2.0f, 4.0f)
        for (rate in rates) {
            val expectedStep = kotlin.math.round(4800.0 / rate).toInt()
            val adjuster = StarRangeAdjuster(
                voiceName = "en-us-x-star02-local",
                initialSampleRateHz = 24_000,
                effectiveRate = rate,
            )
            assertEquals("stepFrames mismatch at rate=$rate", expectedStep, adjuster.stepFrames)

            val queue = LinkedBlockingQueue<BridgeEvent>()
            // Pre-start marker (1.0x unscaled 4800) must be scaled once before pendingPreStartEvents
            queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
            queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
            // Active speech onset at frame 240 (10 ms at 24 kHz)
            queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 240, amplitude = 0)))
            queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = expectedStep * 3, amplitude = 1500)))
            queue.offer(BridgeEvent.RangeStart(markerInFrames = 9600, start = 6, end = 11))
            queue.offer(BridgeEvent.RangeStart(markerInFrames = 14_400, start = 12, end = 17))
            queue.offer(BridgeEvent.Done)

            val sink = RecordingSink(maxBufferSize = 65_536)
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                voiceName = "en-us-x-star02-local",
                effectiveRate = rate,
                isCancelled = { false },
                onCancelEngine = {},
            )

            assertEquals(1, sink.startCount)
            assertEquals(1, sink.doneCount)
            assertEquals(
                "Unexpected scaled/de-quantized markers at rate=$rate",
                listOf(
                    Triple(240, 0, 5),
                    Triple(expectedStep, 6, 11),
                    Triple(expectedStep * 2, 12, 17),
                ),
                sink.rangeStarts,
            )
        }

        // Fractional non-TextProto legacy rate 0.6875f (50% rate) stays grid-aligned across 20 steps without drift
        val legacyAdjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 24_000,
            effectiveRate = 0.6875f,
        )
        val scaledAtStep20 = GoogleTtsPcmBridge.scaleMarkerFrames(4800 * 20, 0.6875f)
        assertTrue(legacyAdjuster.isGridMarker(scaledAtStep20))
    }

    @Test
    fun `StarRangeAdjuster clamps EOS-flushed bucket when quantized marker exceeds chunk audio duration`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        // At 1.5x 24 kHz, stepFrames = 3200. Actual chunk audio is 10_000 frames.
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 10_000, amplitude = 1500)))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))   // scaled -> 3200
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 9600, start = 6, end = 11))  // scaled -> 6400
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 14_400, start = 12, end = 16)) // scaled -> 9600
        // Final two words quantized to 19_200 unscaled -> 12_800 scaled (> 10_000 actual chunk duration!)
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 19_200, start = 17, end = 21))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 19_200, start = 22, end = 25))
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink(maxBufferSize = 65_536)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            voiceName = "en-us-x-star02-local",
            effectiveRate = 1.5f,
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(1, sink.doneCount)
        assertEquals(5, sink.rangeStarts.size)
        val frames = sink.rangeStarts.map { it.first }
        assertTrue("EOS-flushed marker exceeded chunk duration (10000): $frames", frames.all { it <= 10_000 })
        for (i in 1 until frames.size) {
            assertTrue("Expected strictly increasing frames, got $frames", frames[i] > frames[i - 1])
        }
    }

    @Test
    fun `synthesizeChunksWithFallback aggregates start once, done once, char offsets, and cumulative frames`() {
        val rawText = "  Hello world.   Second long sentence, split right here; and finishes strong.  "
        val chunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(rawText, Locale.US, maxChunkChars = 40)
        assertEquals(3, chunks.size)
        assertEquals("Hello world.", chunks[0].text)
        assertEquals("Second long sentence, split right here;", chunks[1].text)
        assertEquals("and finishes strong.", chunks[2].text)

        val sessions = ConcurrentHashMap<String, UtteranceSession>()
        val createdTempFiles = mutableListOf<File>()
        val chunkPcmFrames = listOf(6400, 9600, 6400) // at 1.5x 24 kHz (stepFrames=3200)
        var chunkIdx = 0

        val handle = FakeChunkHandle(
            sessions = sessions,
            onSynthesize = { text, textProtoBytes, _, _, session ->
                assertTrue("Expected TextProto for chunk '$text'", textProtoBytes != null)
                val idx = chunkIdx++
                val frames = chunkPcmFrames[idx]

                session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                // 240 silent frames + remaining active frames -> firstActiveFrame = 240 on EVERY chunk
                session.queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 240, amplitude = 0)))
                session.queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = frames - 240, amplitude = 1500)))

                // Each chunk independently restarts Google TTS onRangeStart markers from 0 and rawText offsets from 0!
                val firstWordEnd = text.indexOf(' ').let { if (it > 0) it else text.length }
                // Use AOSP swapped order on chunk 0, STANDARD order on chunk 1+ to prove per-chunk OrderDetector
                if (idx == 0) {
                    session.onRangeStartAndEnqueue(4800, 0, firstWordEnd)
                    session.onRangeStartAndEnqueue(9600, firstWordEnd + 1, text.length)
                } else {
                    session.onRangeStartAndEnqueue(0, firstWordEnd, 4800)
                    session.onRangeStartAndEnqueue(firstWordEnd + 1, text.length, 9600)
                }
                session.flushAndEnqueueTerminal(BridgeEvent.Done)
                TextToSpeech.SUCCESS
            },
        )

        val sink = RecordingSink(maxBufferSize = 65_536)
        GoogleTtsPcmBridge.synthesizeChunksWithFallback(
            chunks = chunks,
            matchedVoiceName = "en-us-x-star02-local",
            speechRate = 150, // 1.5x -> stepFrames = 3200
            normalizedPitch = 1.0f,
            multiSentenceProsodyEnabled = true,
            sink = sink,
            initialHandle = handle,
            initialVoiceBound = true,
            activeUtterances = sessions,
            ensureHandle = { handle },
            invalidateHandle = {},
            createTempFile = {
                File.createTempFile("chunk_test_", ".wav").also { createdTempFiles += it }
            },
            isStopOrShutdown = { false },
        )

        assertEquals(1, sink.startCount)
        assertEquals(1, sink.doneCount)
        assertEquals(0, sink.errors.size)
        assertEquals(3, createdTempFiles.size)
        assertTrue("All temp files must be deleted", createdTempFiles.none { it.exists() })

        // Verify global char offsets match rawText slices and frames accumulate cleanly:
        // Chunk 0 (frames=6400, offset=0): word0=240, word1=3200
        // Chunk 1 (frames=9600, offset=6400): word0=6400+240=6640, word1=6400+3200=9600
        // Chunk 2 (frames=3200, offset=16000): word0=16000+240=16240, word1=16000+3200=19200
        assertEquals(
            listOf(
                Triple(240, chunks[0].charStart, chunks[0].charStart + 5),
                Triple(3200, chunks[0].charStart + 6, chunks[0].charEnd),
                Triple(6640, chunks[1].charStart, chunks[1].charStart + 6),
                Triple(9600, chunks[1].charStart + 7, chunks[1].charEnd),
                Triple(16_240, chunks[2].charStart, chunks[2].charStart + 3),
                Triple(19_200, chunks[2].charStart + 4, chunks[2].charEnd),
            ),
            sink.rangeStarts,
        )
        for ((_, s, e) in sink.rangeStarts) {
            assertFalse(rawText.substring(s, e).isBlank())
        }
        assertEquals("Hello", rawText.substring(sink.rangeStarts[0].second, sink.rangeStarts[0].third))
        assertEquals("world.", rawText.substring(sink.rangeStarts[1].second, sink.rangeStarts[1].third))
        assertEquals("Second", rawText.substring(sink.rangeStarts[2].second, sink.rangeStarts[2].third))
        assertEquals("and", rawText.substring(sink.rangeStarts[4].second, sink.rangeStarts[4].third))
    }

    @Test
    fun `TextProto pre-start fallback works on chunk k greater than 0 and switches to legacy rate mapping`() {
        val rawText = "First chunk. Second chunk."
        val chunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(rawText, Locale.US)
        assertEquals(2, chunks.size)

        val sessions = ConcurrentHashMap<String, UtteranceSession>()
        val warnings = mutableListOf<String>()
        val createdTempFiles = mutableListOf<File>()
        val attempts = mutableListOf<Pair<String, Boolean>>()

        val handle = FakeChunkHandle(
            sessions = sessions,
            onSynthesize = { text, textProtoBytes, _, _, session ->
                val withTextProto = textProtoBytes != null
                attempts += text to withTextProto
                if (text == "Second chunk." && withTextProto) {
                    // Pre-start error on chunk 1 (after chunk 0 already started global sink!)
                    session.flushAndEnqueueTerminal(BridgeEvent.Error(TextToSpeech.ERROR_INVALID_REQUEST))
                } else {
                    session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                    session.queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 10_000, amplitude = 1500)))
                    // Unquantized marker 6875 at 1.0x:
                    // On chunk 0 (TextProto at rate=50 -> effectiveRate=0.5f): 6875 / 0.5 = 13_750? Use 4000 -> 8000.
                    // On chunk 1 (legacy fallback at rate=50 -> effectiveRate=0.6875f): 6875 / 0.6875 = 10_000!
                    val marker = if (text == "First chunk.") 4000 else 6875
                    session.onRangeStartAndEnqueue(0, text.length, marker)
                    session.flushAndEnqueueTerminal(BridgeEvent.Done)
                }
                TextToSpeech.SUCCESS
            },
        )

        val sink = RecordingSink(maxBufferSize = 65_536)
        GoogleTtsPcmBridge.synthesizeChunksWithFallback(
            chunks = chunks,
            matchedVoiceName = "en-us-x-star02-local",
            speechRate = 50, // 0.5x on TextProto, 0.6875x on legacy non-TextProto fallback!
            normalizedPitch = 1.0f,
            multiSentenceProsodyEnabled = true,
            sink = sink,
            initialHandle = handle,
            initialVoiceBound = true,
            activeUtterances = sessions,
            ensureHandle = { handle },
            invalidateHandle = {},
            createTempFile = {
                File.createTempFile("fallback_chunk_", ".wav").also { createdTempFiles += it }
            },
            isStopOrShutdown = { false },
            onFallbackWarning = { warnings += it },
        )

        assertEquals(
            listOf(
                "First chunk." to true,
                "Second chunk." to true,
                "Second chunk." to false,
            ),
            attempts,
        )
        assertEquals(1, warnings.size)
        assertEquals(1, sink.startCount)
        assertEquals(1, sink.doneCount)
        assertEquals(0, sink.errors.size)
        assertTrue(createdTempFiles.none { it.exists() })

        // Chunk 0: 4000 / 0.5 = 8000 (char 0..12)
        // Chunk 1: cumulative 10_000 + (6875 / 0.6875 = 10_000) = 20_000 (char 13..26)
        assertEquals(
            listOf(
                Triple(8000, chunks[0].charStart, chunks[0].charEnd),
                Triple(20_000, chunks[1].charStart, chunks[1].charEnd),
            ),
            sink.rangeStarts,
        )
    }

    @Test
    fun `cancellation mid-stream stops remaining chunks, deletes temp files, and calls done once`() {
        val rawText = "One. Two. Three."
        val chunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(rawText, Locale.US)
        assertEquals(3, chunks.size)

        val sessions = ConcurrentHashMap<String, UtteranceSession>()
        val createdTempFiles = mutableListOf<File>()
        val stopped = AtomicBoolean(false)
        val synthCalls = AtomicInteger(0)

        val handle = FakeChunkHandle(
            sessions = sessions,
            onSynthesize = { text, _, _, _, session ->
                val call = synthCalls.incrementAndGet()
                if (call == 1) {
                    session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                    session.queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 1000, amplitude = 1500)))
                    session.flushAndEnqueueTerminal(BridgeEvent.Done)
                } else {
                    assertEquals("Two.", text)
                    session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                    stopped.set(true)
                    session.cancelled.set(true)
                    session.flushAndEnqueueTerminal(BridgeEvent.Stopped)
                }
                TextToSpeech.SUCCESS
            },
        )

        val sink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.synthesizeChunksWithFallback(
            chunks = chunks,
            matchedVoiceName = "en-us-x-star02-local",
            speechRate = 100,
            normalizedPitch = 1.0f,
            multiSentenceProsodyEnabled = true,
            sink = sink,
            initialHandle = handle,
            initialVoiceBound = true,
            activeUtterances = sessions,
            ensureHandle = { handle },
            invalidateHandle = {},
            createTempFile = {
                File.createTempFile("cancel_chunk_", ".wav").also { createdTempFiles += it }
            },
            isStopOrShutdown = { stopped.get() },
        )

        assertEquals(2, synthCalls.get())
        assertEquals(1, sink.startCount)
        assertEquals(1, sink.doneCount)
        assertEquals(0, sink.errors.size)
        assertTrue(createdTempFiles.none { it.exists() })
    }

    @Test
    fun `StarRangeAdjuster flushes multi-bucket onsetBuffer with eosMaxFrame without backward jumps`() {
        val adjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 24_000,
        )
        // 10_000 silent frames -> still in onsetBuffer (< maxOnsetBufferFrames 12_000), eosMaxFrame = 10_000 on flush.
        adjuster.onPcmFrames(pcm16MonoSamples(count = 10_000, amplitude = 0))
        assertTrue(adjuster.shouldBufferForOnset())

        assertTrue(adjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 9600, start = 0, end = 4)).isEmpty())
        assertTrue(adjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 9600, start = 5, end = 9)).isEmpty())
        assertTrue(adjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 14_400, start = 10, end = 14)).isEmpty())
        assertTrue(adjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 14_400, start = 15, end = 19)).isEmpty())
        assertTrue(adjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 19_200, start = 20, end = 24)).isEmpty())

        val flushed = adjuster.flush()
        assertEquals(5, flushed.size)
        val frames = flushed.map { it.markerInFrames }
        assertTrue("Expected all flushed frames <= eosMaxFrame (10000), got $frames", frames.all { it <= 10_000 })
        for (i in 1 until frames.size) {
            assertTrue("Expected strictly increasing frames without backward jump, got $frames", frames[i] > frames[i - 1])
        }
    }

    @Test
    fun `StarRangeAdjuster EOS clamping with less than n frames headroom preserves strictly increasing frames`() {
        // Case A1: Grid bucket pulls bucketStart back when headroom >= n frames exists after lastEmittedFrame
        val pullbackAdjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 24_000,
        )
        pullbackAdjuster.onPcmFrames(pcm16MonoSamples(count = 4802, amplitude = 1500))
        assertEquals(0L, pullbackAdjuster.firstActiveFrame)

        assertTrue(pullbackAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 3)).isEmpty())
        val firstPullbackOut = pullbackAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 9600, start = 4, end = 7))
        assertEquals(listOf(BridgeEvent.RangeStart(markerInFrames = 0, start = 0, end = 3)), firstPullbackOut)
        assertTrue(pullbackAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 9600, start = 8, end = 11)).isEmpty())
        assertTrue(pullbackAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 9600, start = 12, end = 15)).isEmpty())
        assertTrue(pullbackAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 9600, start = 16, end = 19)).isEmpty())
        assertTrue(pullbackAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 9600, start = 20, end = 23)).isEmpty())

        val pullbackFrames = (firstPullbackOut + pullbackAdjuster.flush()).map { it.markerInFrames }
        assertEquals(listOf(0, 4797, 4798, 4799, 4800, 4801), pullbackFrames)

        // Case A2: Grid bucket overflow when headroom after lastEmittedFrame is < n frames (sampleRate=100 -> step=20, rmsWindow=1)
        val overflowAdjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 100,
        )
        overflowAdjuster.onPcmFrames(pcm16MonoSamples(count = 19, amplitude = 0))
        overflowAdjuster.onPcmFrames(pcm16MonoSamples(count = 3, amplitude = 1500))
        assertEquals(19L, overflowAdjuster.firstActiveFrame)

        assertTrue(overflowAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 20, start = 0, end = 3)).isEmpty())
        val firstOverflowOut = overflowAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 40, start = 4, end = 7))
        assertEquals(listOf(BridgeEvent.RangeStart(markerInFrames = 19, start = 0, end = 3)), firstOverflowOut)
        // 5 words in bucket 40 with eosMaxFrame=22 and floor=20 -> only 2 frames headroom [20, 22)
        assertTrue(overflowAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 40, start = 8, end = 11)).isEmpty())
        assertTrue(overflowAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 40, start = 12, end = 15)).isEmpty())
        assertTrue(overflowAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 40, start = 16, end = 19)).isEmpty())
        assertTrue(overflowAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 40, start = 20, end = 23)).isEmpty())

        val overflowFrames = (firstOverflowOut + overflowAdjuster.flush()).map { it.markerInFrames }
        assertEquals(listOf(19, 20, 21, 22, 23, 24), overflowFrames)
        for (i in 1 until overflowFrames.size) {
            assertTrue("Expected strictly distinct increasing frames, got $overflowFrames", overflowFrames[i] > overflowFrames[i - 1])
        }

        // Case B: Non-grid marker following an overflowed bucket during flush() never collapses onto lastEmittedFrame
        val nonGridAdjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 24_000,
        )
        nonGridAdjuster.onPcmFrames(pcm16MonoSamples(count = 4801, amplitude = 0))
        assertTrue(nonGridAdjuster.shouldBufferForOnset())
        assertTrue(nonGridAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 3)).isEmpty())
        for (i in 1..5) {
            val s = i * 4
            assertTrue(nonGridAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 9600, start = s, end = s + 3)).isEmpty())
        }
        // Unquantized marker > eosMaxFrame (4801) buffered behind grid bucket
        assertTrue(nonGridAdjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 5200, start = 24, end = 28)).isEmpty())

        val nonGridFlushed = nonGridAdjuster.flush()
        val nonGridFrames = nonGridFlushed.map { it.markerInFrames }
        assertEquals(7, nonGridFrames.size)
        for (i in 1 until nonGridFrames.size) {
            assertTrue("Expected strictly increasing frames with trailing non-grid marker, got $nonGridFrames", nonGridFrames[i] > nonGridFrames[i - 1])
        }
    }

    @Test
    fun `StarRangeAdjuster recognizes plus or minus 2-frame pre-scaling jitter at slow rates`() {
        val slowRates = listOf(0.5f, 0.6875f, 0.75f)
        for (rate in slowRates) {
            val adjuster = StarRangeAdjuster(
                voiceName = "en-us-x-star02-local",
                initialSampleRateHz = 24_000,
                effectiveRate = rate,
            )
            for (rawBase in listOf(4800, 9600, 14_400)) {
                for (jitter in listOf(-2, -1, 0, 1, 2)) {
                    val scaled = GoogleTtsPcmBridge.scaleMarkerFrames(rawBase + jitter, rate)
                    assertTrue(
                        "Expected scaled jitter marker raw=${rawBase + jitter} -> $scaled to match grid at rate=$rate",
                        adjuster.isGridMarker(scaled),
                    )
                }
            }
            val unquantized = GoogleTtsPcmBridge.scaleMarkerFrames(4800 + 25, rate)
            assertFalse("Expected +25-frame offset marker to stay non-grid at rate=$rate", adjuster.isGridMarker(unquantized))

            // End-to-end check through driveSynthesisEvents
            val expectedStep = kotlin.math.round(4800.0 / rate).toInt()
            val queue = LinkedBlockingQueue<BridgeEvent>()
            queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
            queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 240, amplitude = 0)))
            queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = expectedStep * 3, amplitude = 1500)))
            queue.offer(BridgeEvent.RangeStart(markerInFrames = 4802, start = 0, end = 5))
            queue.offer(BridgeEvent.RangeStart(markerInFrames = 9598, start = 6, end = 11))
            queue.offer(BridgeEvent.RangeStart(markerInFrames = 14_402, start = 12, end = 17))
            queue.offer(BridgeEvent.Done)

            val sink = RecordingSink(maxBufferSize = 65_536)
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                voiceName = "en-us-x-star02-local",
                effectiveRate = rate,
                isCancelled = { false },
                onCancelEngine = {},
            )

            assertEquals(
                "Expected de-quantized grid positions at rate=$rate",
                listOf(
                    Triple(240, 0, 5),
                    Triple(expectedStep, 6, 11),
                    Triple(expectedStep * 2, 12, 17),
                ),
                sink.rangeStarts,
            )
        }
    }

    @Test
    fun `speechRate 25 TextProto fallback applies 0_5 then 0_25 prosody with 0_53125 effectiveRate and avoids float32 truncation`() {
        val text = "Slow rate test."
        val chunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(text, Locale.US)
        assertEquals(1, chunks.size)

        val sessions = ConcurrentHashMap<String, UtteranceSession>()
        val createdTempFiles = mutableListOf<File>()
        val handle = FakeChunkHandle(
            sessions = sessions,
            onSynthesize = { _, textProtoBytes, _, _, session ->
                if (textProtoBytes != null) {
                    session.flushAndEnqueueTerminal(BridgeEvent.Error(TextToSpeech.ERROR_INVALID_REQUEST))
                } else {
                    session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                    session.queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 24_000, amplitude = 1500)))
                    // 10_625 / 0.53125 = 20_000 exact!
                    session.onRangeStartAndEnqueue(0, text.length, 10_625)
                    session.flushAndEnqueueTerminal(BridgeEvent.Done)
                }
                TextToSpeech.SUCCESS
            },
        )

        val sink = RecordingSink(maxBufferSize = 65_536)
        GoogleTtsPcmBridge.synthesizeChunksWithFallback(
            chunks = chunks,
            matchedVoiceName = "en-us-x-sfg-local",
            speechRate = 25,
            normalizedPitch = 1.0f,
            multiSentenceProsodyEnabled = true,
            sink = sink,
            initialHandle = handle,
            initialVoiceBound = true,
            activeUtterances = sessions,
            ensureHandle = { handle },
            invalidateHandle = {},
            createTempFile = {
                File.createTempFile("rate25_fallback_", ".wav").also { createdTempFiles += it }
            },
            isStopOrShutdown = { false },
        )

        assertEquals(listOf(0.5f to 1.0f, 0.25f to 1.0f), handle.appliedProsodies)
        assertEquals(listOf(Triple(20_000, 0, text.length)), sink.rangeStarts)
        assertEquals(1, sink.doneCount)
        assertEquals(0, sink.errors.size)
        assertTrue(createdTempFiles.none { it.exists() })

        // Legacy AOSP TextToSpeech.setSpeechRate truncates (int)(rate * 100): verify all percents 10..400 survive truncation.
        val truncationCases = listOf(53, 59, 105, 106, 117, 118, 209, 210, 211, 212, 233, 234, 235, 236)
        for (percent in truncationCases) {
            val applied = GoogleTtsPcmBridge.prosodyRateForEngine(percent, withTextProto = false)
            assertEquals("Truncated legacy rate for $percent%", percent, (applied * 100f).toInt())
        }
        for (percent in 10..400) {
            val applied = GoogleTtsPcmBridge.prosodyRateForEngine(percent, withTextProto = false)
            assertEquals("Truncated legacy rate for $percent%", percent, (applied * 100f).toInt())
        }
    }

    @Test
    fun `non-recoverable error on chunk k greater than 0 after start calls error once, skips remaining chunks, and cleans temp files`() {
        val rawText = "One. Two. Three."
        val chunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(rawText, Locale.US)
        assertEquals(3, chunks.size)

        val sessions = ConcurrentHashMap<String, UtteranceSession>()
        val createdTempFiles = mutableListOf<File>()
        val synthCalls = AtomicInteger(0)

        val handle = FakeChunkHandle(
            sessions = sessions,
            onSynthesize = { text, _, _, _, session ->
                val call = synthCalls.incrementAndGet()
                if (call == 1) {
                    assertEquals("One.", text)
                    session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                    session.queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 1000, amplitude = 1500)))
                    session.flushAndEnqueueTerminal(BridgeEvent.Done)
                } else {
                    assertEquals("Two.", text)
                    session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                    session.flushAndEnqueueTerminal(BridgeEvent.Error(TextToSpeech.ERROR_SYNTHESIS))
                }
                TextToSpeech.SUCCESS
            },
        )

        val sink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.synthesizeChunksWithFallback(
            chunks = chunks,
            matchedVoiceName = "en-us-x-star02-local",
            speechRate = 100,
            normalizedPitch = 1.0f,
            multiSentenceProsodyEnabled = true,
            sink = sink,
            initialHandle = handle,
            initialVoiceBound = true,
            activeUtterances = sessions,
            ensureHandle = { handle },
            invalidateHandle = {},
            createTempFile = {
                File.createTempFile("err_chunk_", ".wav").also { createdTempFiles += it }
            },
            isStopOrShutdown = { false },
        )

        assertEquals(2, synthCalls.get())
        assertEquals(1, sink.startCount)
        assertEquals(0, sink.doneCount)
        assertEquals(listOf(TextToSpeech.ERROR_SYNTHESIS), sink.errors)
        assertTrue(createdTempFiles.none { it.exists() })

        // Also verify unexpected streamWavTail IOException on chunk 1 reports ERROR_OUTPUT cleanly instead of continuing.
        val ioSessions = ConcurrentHashMap<String, UtteranceSession>()
        val ioTempFiles = mutableListOf<File>()
        val ioSynthCalls = AtomicInteger(0)
        var deleteFileOnHasFinished: File? = null
        val ioBaseSink = RecordingSink(maxBufferSize = 8192)
        val ioSink = object : SynthesisSink by ioBaseSink {
            override fun hasFinished(): Boolean {
                deleteFileOnHasFinished?.let { target ->
                    target.delete()
                    deleteFileOnHasFinished = null
                }
                return ioBaseSink.hasFinished()
            }
        }
        val ioHandle = FakeChunkHandle(
            sessions = ioSessions,
            onSynthesize = { _, _, tempFile, _, session ->
                val call = ioSynthCalls.incrementAndGet()
                if (call == 1) {
                    session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                    session.queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 1000, amplitude = 1500)))
                    session.flushAndEnqueueTerminal(BridgeEvent.Done)
                } else {
                    writeSimpleWav(tempFile, pcm16MonoSamples(count = 1000, amplitude = 1500))
                    deleteFileOnHasFinished = tempFile
                    session.flushAndEnqueueTerminal(BridgeEvent.Done)
                }
                TextToSpeech.SUCCESS
            },
        )

        GoogleTtsPcmBridge.synthesizeChunksWithFallback(
            chunks = chunks,
            matchedVoiceName = "en-us-x-star02-local",
            speechRate = 100,
            normalizedPitch = 1.0f,
            multiSentenceProsodyEnabled = true,
            sink = ioSink,
            initialHandle = ioHandle,
            initialVoiceBound = true,
            activeUtterances = ioSessions,
            ensureHandle = { ioHandle },
            invalidateHandle = {},
            createTempFile = {
                File.createTempFile("io_tail_", ".wav").also { ioTempFiles += it }
            },
            isStopOrShutdown = { false },
        )

        assertEquals(2, ioSynthCalls.get())
        assertEquals(1, ioBaseSink.startCount)
        assertEquals(0, ioBaseSink.doneCount)
        assertEquals(listOf(TextToSpeech.ERROR_OUTPUT), ioBaseSink.errors)
        assertTrue(ioTempFiles.none { it.exists() })
    }

    @Test
    fun `clean stop between chunks and during setup before synthesizeToFile calls done once without ERROR_SERVICE`() {
        val rawText = "One. Two. Three."
        val chunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(rawText, Locale.US)
        assertEquals(3, chunks.size)

        // Case A: stop flips true right after chunk 0 completes -> chunk 1 is never started or enqueued.
        val betweenSessions = ConcurrentHashMap<String, UtteranceSession>()
        val betweenFiles = mutableListOf<File>()
        var chunk0Session: UtteranceSession? = null
        val betweenCalls = AtomicInteger(0)
        val betweenHandle = FakeChunkHandle(
            sessions = betweenSessions,
            onSynthesize = { text, _, _, _, session ->
                betweenCalls.incrementAndGet()
                assertEquals("One.", text)
                chunk0Session = session
                session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                session.queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 1000, amplitude = 1500)))
                session.flushAndEnqueueTerminal(BridgeEvent.Done)
                TextToSpeech.SUCCESS
            },
        )
        val betweenSink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.synthesizeChunksWithFallback(
            chunks = chunks,
            matchedVoiceName = "en-us-x-star02-local",
            speechRate = 100,
            normalizedPitch = 1.0f,
            multiSentenceProsodyEnabled = true,
            sink = betweenSink,
            initialHandle = betweenHandle,
            initialVoiceBound = true,
            activeUtterances = betweenSessions,
            ensureHandle = { betweenHandle },
            invalidateHandle = {},
            createTempFile = {
                File.createTempFile("stop_between_", ".wav").also { betweenFiles += it }
            },
            isStopOrShutdown = { chunk0Session?.queue?.isEmpty() == true },
            isShutdown = { false },
        )
        assertEquals(1, betweenCalls.get())
        assertEquals(1, betweenSink.startCount)
        assertEquals(1, betweenSink.doneCount)
        assertEquals(0, betweenSink.errors.size)
        assertTrue(betweenFiles.none { it.exists() })

        // Case B: stop flips true during chunk 1 setup (after line 1667, inside utteranceIdFactory right before synthesizeToFile)
        val setupSessions = ConcurrentHashMap<String, UtteranceSession>()
        val setupFiles = mutableListOf<File>()
        val setupStopped = AtomicBoolean(false)
        val setupCalls = AtomicInteger(0)
        val idCounter = AtomicInteger(0)
        val setupHandle = FakeChunkHandle(
            sessions = setupSessions,
            onSynthesize = { text, _, _, _, session ->
                setupCalls.incrementAndGet()
                assertEquals("One.", text)
                session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                session.queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 1000, amplitude = 1500)))
                session.flushAndEnqueueTerminal(BridgeEvent.Done)
                TextToSpeech.SUCCESS
            },
        )
        val setupSink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.synthesizeChunksWithFallback(
            chunks = chunks,
            matchedVoiceName = "en-us-x-star02-local",
            speechRate = 100,
            normalizedPitch = 1.0f,
            multiSentenceProsodyEnabled = true,
            sink = setupSink,
            initialHandle = setupHandle,
            initialVoiceBound = true,
            activeUtterances = setupSessions,
            ensureHandle = { setupHandle },
            invalidateHandle = {},
            createTempFile = {
                File.createTempFile("stop_setup_", ".wav").also { setupFiles += it }
            },
            isStopOrShutdown = { setupStopped.get() },
            isShutdown = { false },
            utteranceIdFactory = {
                val id = idCounter.incrementAndGet()
                if (id == 2) {
                    setupStopped.set(true)
                }
                "utt-$id"
            },
        )
        assertEquals(1, setupCalls.get())
        assertEquals(1, setupSink.startCount)
        assertEquals(1, setupSink.doneCount)
        assertEquals(0, setupSink.errors.size)
        assertTrue(setupSessions.isEmpty())
        assertTrue(setupFiles.none { it.exists() })

        // Case C: stop flips during chunk 0 setup before start() -> finishes cleanly with done(), never ERROR_SERVICE
        val preStartSessions = ConcurrentHashMap<String, UtteranceSession>()
        val preStartFiles = mutableListOf<File>()
        val preStartStopped = AtomicBoolean(false)
        val preStartCalls = AtomicInteger(0)
        val preStartHandle = FakeChunkHandle(
            sessions = preStartSessions,
            onSynthesize = { _, _, _, _, _ ->
                preStartCalls.incrementAndGet()
                TextToSpeech.SUCCESS
            },
        )
        val preStartSink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.synthesizeChunksWithFallback(
            chunks = chunks,
            matchedVoiceName = "en-us-x-star02-local",
            speechRate = 100,
            normalizedPitch = 1.0f,
            multiSentenceProsodyEnabled = true,
            sink = preStartSink,
            initialHandle = preStartHandle,
            initialVoiceBound = true,
            activeUtterances = preStartSessions,
            ensureHandle = { preStartHandle },
            invalidateHandle = {},
            createTempFile = {
                File.createTempFile("stop_prestart_", ".wav").also { preStartFiles += it }
            },
            isStopOrShutdown = { preStartStopped.get() },
            isShutdown = { false },
            utteranceIdFactory = {
                preStartStopped.set(true)
                "utt-prestart"
            },
        )
        assertEquals(0, preStartCalls.get())
        assertEquals(1, preStartSink.doneCount)
        assertEquals(0, preStartSink.errors.size)
        assertTrue(preStartSessions.isEmpty())
        assertTrue(preStartFiles.none { it.exists() })

        // Case D: stop flips inside synthesizeToFile without session.cancelled -> driveSynthesisEvents stops before streaming queued audio
        val inCallSessions = ConcurrentHashMap<String, UtteranceSession>()
        val inCallFiles = mutableListOf<File>()
        val inCallStopped = AtomicBoolean(false)
        val inCallHandle = FakeChunkHandle(
            sessions = inCallSessions,
            onSynthesize = { _, _, _, _, session ->
                session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                session.queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 1000, amplitude = 1500)))
                session.flushAndEnqueueTerminal(BridgeEvent.Done)
                inCallStopped.set(true)
                TextToSpeech.SUCCESS
            },
        )
        val inCallSink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.synthesizeChunksWithFallback(
            chunks = chunks,
            matchedVoiceName = "en-us-x-star02-local",
            speechRate = 100,
            normalizedPitch = 1.0f,
            multiSentenceProsodyEnabled = true,
            sink = inCallSink,
            initialHandle = inCallHandle,
            initialVoiceBound = true,
            activeUtterances = inCallSessions,
            ensureHandle = { inCallHandle },
            invalidateHandle = {},
            createTempFile = {
                File.createTempFile("stop_incall_", ".wav").also { inCallFiles += it }
            },
            isStopOrShutdown = { inCallStopped.get() },
            isShutdown = { false },
        )
        assertEquals(0, inCallSink.startCount)
        assertTrue(inCallSink.chunks.isEmpty())
        assertEquals(1, inCallSink.doneCount)
        assertEquals(0, inCallSink.errors.size)
        assertTrue(inCallFiles.none { it.exists() })
    }

    @Test
    fun `splitIntoUtteranceChunks preserves decimals like 1_000_50, handles punctuation-only, and protects title abbreviations`() {
        // Explicit decimal '1,000.50' in a >160-char sentence is never split at comma or decimal point
        val decimalSentence = "The quarterly infrastructure expenditure totaled approximately 1,000.50 " +
            "million dollars across all regional transit authorities operating along the northern corridor today."
        assertTrue(decimalSentence.length > GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS)
        val decimalChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(decimalSentence, Locale.US)
        assertTrue(decimalChunks.size >= 2)
        for (chunk in decimalChunks) {
            assertTrue(chunk.text.length <= GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS)
            assertEquals(chunk.text, decimalSentence.substring(chunk.charStart, chunk.charEnd))
        }
        assertTrue("Expected '1,000.50' to stay intact in one chunk: $decimalChunks", decimalChunks.any { it.text.contains("1,000.50") })

        // Punctuation-only inputs
        assertEquals(listOf(UtteranceChunk("...", 0, 3)), GoogleTtsPcmBridge.splitIntoUtteranceChunks("...", Locale.US))
        assertEquals(listOf(UtteranceChunk("?!", 1, 3)), GoogleTtsPcmBridge.splitIntoUtteranceChunks(" ?! ", Locale.US))
        val longPunct = "!".repeat(200)
        val longPunctChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(longPunct, Locale.US)
        assertTrue(longPunctChunks.size >= 2)
        for (chunk in longPunctChunks) {
            assertTrue(chunk.text.length <= GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS)
            assertEquals(chunk.text, longPunct.substring(chunk.charStart, chunk.charEnd))
        }

        // Title and initial abbreviations ('Dr. Smith', 'Mr. Jones', 'U.S.A.') stay intact across sentence & clause splits
        val shortAbbr = "I met Dr. Smith and Mr. Jones in the U.S.A. today."
        assertEquals(listOf(UtteranceChunk(shortAbbr, 0, shortAbbr.length)), GoogleTtsPcmBridge.splitIntoUtteranceChunks(shortAbbr, Locale.US))

        // Position 'Dr. Smith' near the 160-char boundary so naive '.' clause splitting would break right after 'Dr.'
        val prefix = "a".repeat(145)
        val drSentence = "$prefix met Dr. Smith yesterday evening near the central station platform before boarding."
        assertTrue(drSentence.length > GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS)
        val drChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(drSentence, Locale.US)
        assertTrue(drChunks.size >= 2)
        for (chunk in drChunks) {
            assertTrue(chunk.text.length <= GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS)
            assertEquals(chunk.text, drSentence.substring(chunk.charStart, chunk.charEnd))
            assertFalse("Should not split directly after 'Dr.': $drChunks", chunk.text.endsWith("Dr."))
        }

        val mrSentence = "$prefix met Mr. Jones yesterday evening near the central station platform before boarding."
        val mrChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(mrSentence, Locale.US)
        assertTrue(mrChunks.size >= 2)
        for (chunk in mrChunks) {
            assertFalse("Should not split directly after 'Mr.': $mrChunks", chunk.text.endsWith("Mr."))
        }

        val usaSentence = "$prefix visited the U.S.A. yesterday evening near the central station platform before boarding."
        val usaChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(usaSentence, Locale.US)
        assertTrue(usaChunks.size >= 2)
        for (chunk in usaChunks) {
            assertFalse("Should not split directly after 'U.S.A.': $usaChunks", chunk.text.endsWith("U.S.A."))
        }
    }

    @Test
    fun `splitIntoUtteranceChunks pre-splits at double-newline paragraph boundaries even under 160 chars`() {
        val basic = "Chapter One\n\nThe sun rose."
        assertTrue(basic.length <= GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS)
        val basicChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(basic, Locale.US)
        assertEquals(
            listOf(
                UtteranceChunk("Chapter One", 0, 11),
                UtteranceChunk("The sun rose.", 13, 26),
            ),
            basicChunks,
        )

        // Horizontal whitespace / CR between newlines and leading/trailing double newlines preserve exact offsets
        val spaced = "\n\n  Chapter One\n \t \n\r\n\r\n  The sun rose.\n  \n  Final line.\n\n"
        assertTrue(spaced.length <= GoogleTtsPcmBridge.MAX_SUB_UTTERANCE_CHARS)
        val spacedChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(spaced, Locale.US)
        assertEquals(listOf("Chapter One", "The sun rose.", "Final line."), spacedChunks.map { it.text })
        for (chunk in spacedChunks) {
            assertEquals(chunk.text, spaced.substring(chunk.charStart, chunk.charEnd))
        }

        // Single newline between clauses does not trigger a forced paragraph split when <= 160 chars
        val singleNewline = "Hello\nworld today."
        val singleNewlineChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(singleNewline, Locale.US)
        assertEquals(1, singleNewlineChunks.size)
        assertEquals("Hello\nworld today.", singleNewlineChunks.single().text)
    }

    @Test
    fun `splitIntoUtteranceChunks peeks past closing punctuation for abbreviations and keeps extended closers attached`() {
        val etcParen = "He likes apples, oranges (etc.) and pears."
        assertTrue(GoogleTtsPcmBridge.shouldMergeAbbreviationBreak(etcParen, 0, etcParen.indexOf("and")))
        assertEquals(
            listOf(UtteranceChunk(etcParen, 0, etcParen.length)),
            GoogleTtsPcmBridge.splitIntoUtteranceChunks(etcParen, Locale.US),
        )

        // Outer period after closing parenthesis still ends the sentence before the next sentence
        val etcEndSentence = "We brought snacks (chips, etc.). Next we ate."
        assertFalse(GoogleTtsPcmBridge.shouldMergeAbbreviationBreak(etcEndSentence, 0, etcEndSentence.indexOf("Next")))
        val etcEndChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(etcEndSentence, Locale.US)
        assertEquals(listOf("We brought snacks (chips, etc.).", "Next we ate."), etcEndChunks.map { it.text })
        for (chunk in etcEndChunks) {
            assertEquals(chunk.text, etcEndSentence.substring(chunk.charStart, chunk.charEnd))
        }

        // Guillemet around abbreviation merges cleanly
        val guillemetAbbr = "«Dr.» Smith arrived early."
        assertTrue(GoogleTtsPcmBridge.shouldMergeAbbreviationBreak(guillemetAbbr, 0, guillemetAbbr.indexOf("Smith")))
        assertEquals(
            listOf(UtteranceChunk(guillemetAbbr, 0, guillemetAbbr.length)),
            GoogleTtsPcmBridge.splitIntoUtteranceChunks(guillemetAbbr, Locale.US),
        )

        // Extended closing punctuation stays attached to clause splits when > maxChunkChars
        val closers = listOf('»', '›', '》', '〉', '】', '〕', '｝', '}')
        for (closer in closers) {
            val text = "${"a".repeat(25)},$closer ${"b".repeat(25)}"
            val chunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(text, Locale.US, maxChunkChars = 35)
            assertEquals("Expected 2 chunks for closer '$closer': $chunks", 2, chunks.size)
            assertTrue("Expected closer '$closer' attached to first chunk: $chunks", chunks[0].text.endsWith(",$closer"))
            assertFalse("Expected closer '$closer' not stranded on second chunk: $chunks", chunks[1].text.startsWith(closer))
            assertEquals(chunks[0].text, text.substring(chunks[0].charStart, chunks[0].charEnd))
            assertEquals(chunks[1].text, text.substring(chunks[1].charStart, chunks[1].charEnd))
        }
    }

    @Test
    fun `splitIntoUtteranceChunks keeps numbered list prefixes attached without merging genuine numeric endings`() {
        val singleItem = "1. First item."
        assertTrue(GoogleTtsPcmBridge.shouldMergeNumberedListBreak(singleItem, 0, 3))
        assertEquals(
            listOf(UtteranceChunk(singleItem, 0, singleItem.length)),
            GoogleTtsPcmBridge.splitIntoUtteranceChunks(singleItem, Locale.US),
        )

        // Direct ICU-style BreakIterator boundary checks (line-start prefix vs mid-line numeric ending)
        val lineList = "Here is a list:\n1. First item.\n  12. \"Twelfth\" item."
        val oneStart = lineList.indexOf("1. First")
        assertTrue(GoogleTtsPcmBridge.shouldMergeNumberedListBreak(lineList, oneStart, oneStart + 3))
        val twelveLineStart = lineList.indexOf("  12.")
        assertTrue(GoogleTtsPcmBridge.shouldMergeNumberedListBreak(lineList, twelveLineStart, twelveLineStart + 6))

        val yearLine = "2025. Next year begins."
        assertFalse(GoogleTtsPcmBridge.shouldMergeNumberedListBreak(yearLine, 0, 6))

        val multiParagraphList = "Here is a list:\n\n1. First item.\n\n2. Second item.\n\n  12. \"Twelfth\" item."
        val listChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(multiParagraphList, Locale.US)
        assertEquals(
            listOf("Here is a list:", "1. First item.", "2. Second item.", "12. \"Twelfth\" item."),
            listChunks.map { it.text },
        )
        for (chunk in listChunks) {
            assertEquals(chunk.text, multiParagraphList.substring(chunk.charStart, chunk.charEnd))
        }

        // Genuine numeric sentence ending mid-line must still split cleanly
        val numericEnding = "We tested version 1. Next we ran phase 2."
        assertFalse(
            GoogleTtsPcmBridge.shouldMergeNumberedListBreak(
                numericEnding,
                0,
                numericEnding.indexOf("Next"),
            ),
        )
        val numericChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(numericEnding, Locale.US)
        assertEquals(
            listOf("We tested version 1.", "Next we ran phase 2."),
            numericChunks.map { it.text },
        )
        for (chunk in numericChunks) {
            assertEquals(chunk.text, numericEnding.substring(chunk.charStart, chunk.charEnd))
        }

        // Mid-line number following a sentence break is not treated as a list prefix
        val midLineNumber = "We tested version 1. 2. Next we ran."
        assertFalse(
            GoogleTtsPcmBridge.shouldMergeNumberedListBreak(
                midLineNumber,
                midLineNumber.indexOf("2."),
                midLineNumber.indexOf("Next"),
            ),
        )
        val midLineChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(midLineNumber, Locale.US)
        assertTrue(midLineChunks.first().text.startsWith("We tested version 1."))
        assertFalse("Mid-line '2.' must not merge into 'Next we ran.': $midLineChunks", midLineChunks.any { it.text.startsWith("2. Next") })
        assertEquals("Next we ran.", midLineChunks.last().text)

        // Long numbered list item split at a tight maxChunkChars never strands '1.' as a standalone chunk
        val longListItem = "1. Hello world from a very long list item."
        val longListChunks = GoogleTtsPcmBridge.splitIntoUtteranceChunks(longListItem, Locale.US, maxChunkChars = 12)
        assertTrue(longListChunks.size >= 2)
        assertFalse("Should not strand '1.' alone: $longListChunks", longListChunks.first().text == "1.")
        assertTrue(longListChunks.first().text.startsWith("1. "))
        for (chunk in longListChunks) {
            assertEquals(chunk.text, longListItem.substring(chunk.charStart, chunk.charEnd))
        }
    }

    private fun writeSimpleWav(file: File, pcmData: ByteArray, sampleRate: Int = 24_000, channels: Int = 1) {
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val totalDataLen = pcmData.size
        val riffLen = 36 + totalDataLen
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(riffLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
        }.array()
        file.outputStream().use { out ->
            out.write(header)
            out.write(pcmData)
        }
    }

    private fun pcm16MonoSamples(count: Int, amplitude: Short): ByteArray {
        val buf = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) {
            buf.putShort(amplitude)
        }
        return buf.array()
    }
}
