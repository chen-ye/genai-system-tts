package io.github.chenye.genaitts.tts

import android.speech.tts.TextToSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class GoogleTtsVoiceMatchingTest {
    private fun installedLocal(name: String, locale: Locale = Locale.US) = GoogleVoiceCandidate(
        name = name,
        locale = locale,
        isNetworkConnectionRequired = false,
        features = emptySet(),
    )

    private fun notInstalledLocal(name: String, locale: Locale = Locale.US) = GoogleVoiceCandidate(
        name = name,
        locale = locale,
        isNetworkConnectionRequired = false,
        features = setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED),
    )

    private fun installedNetwork(name: String, locale: Locale = Locale.US) = GoogleVoiceCandidate(
        name = name,
        locale = locale,
        isNetworkConnectionRequired = true,
        features = setOf("networkTts"),
    )

    @Test
    fun `matches star token to locale-x-starXX-local and prefers installed over notInstalled`() {
        val candidates = listOf(
            notInstalledLocal("en-us-x-star02-local", Locale.US),
            installedNetwork("en-us-x-star02-network", Locale.US),
            installedLocal("en-us-x-star02-local", Locale.US),
        )

        val matched = GoogleTtsPcmBridge.matchGoogleVoice(
            candidates = candidates,
            targetVoiceName = "star02",
            targetLocale = Locale.US,
            allowFallback = false,
        )

        assertEquals("en-us-x-star02-local", matched?.name)
    }

    @Test
    fun `ignores notInstalled voice even when exact name matches`() {
        val candidates = listOf(
            notInstalledLocal("en-us-x-star04-local", Locale.US),
            installedLocal("en-us-x-star05-local", Locale.US),
        )

        val strict = GoogleTtsPcmBridge.matchGoogleVoice(
            candidates = candidates,
            targetVoiceName = "star04",
            targetLocale = Locale.US,
            allowFallback = false,
        )
        assertNull(strict)

        val fallback = GoogleTtsPcmBridge.matchGoogleVoice(
            candidates = candidates,
            targetVoiceName = "star04",
            targetLocale = Locale.US,
            allowFallback = true,
        )
        assertEquals("en-us-x-star05-local", fallback?.name)
    }

    @Test
    fun `matches exact and suffix-stripped voice names case-insensitively`() {
        val candidates = listOf(
            installedLocal("en-us-x-star11-local", Locale.US),
            installedLocal("en-us-x-star12-local", Locale.US),
        )

        val matchedNoSuffix = GoogleTtsPcmBridge.matchGoogleVoice(
            candidates = candidates,
            targetVoiceName = "EN-US-X-STAR12",
            targetLocale = Locale.US,
            allowFallback = false,
        )
        assertEquals("en-us-x-star12-local", matchedNoSuffix?.name)
    }

    @Test
    fun `prefers matching country when multiple star voices share language`() {
        val candidates = listOf(
            installedLocal("en-gb-x-star08-local", Locale.UK),
            installedLocal("en-us-x-star08-local", Locale.US),
        )

        val usMatch = GoogleTtsPcmBridge.matchGoogleVoice(
            candidates = candidates,
            targetVoiceName = "star08",
            targetLocale = Locale.US,
            allowFallback = false,
        )
        assertEquals("en-us-x-star08-local", usMatch?.name)

        val ukMatch = GoogleTtsPcmBridge.matchGoogleVoice(
            candidates = candidates,
            targetVoiceName = "star08",
            targetLocale = Locale.UK,
            allowFallback = false,
        )
        assertEquals("en-gb-x-star08-local", ukMatch?.name)
    }

    @Test
    fun `null requested voice selects installed star voice when available`() {
        val candidates = listOf(
            installedLocal("en-us-x-sfg-local", Locale.US),
            installedLocal("en-us-x-star16-local", Locale.US),
        )

        val matched = GoogleTtsPcmBridge.matchGoogleVoice(
            candidates = candidates,
            targetVoiceName = null,
            targetLocale = Locale.US,
            allowFallback = false,
        )
        assertEquals("en-us-x-star16-local", matched?.name)
    }

    @Test
    fun `fallback enabled selects standard local voice when no star voice installed`() {
        val candidates = listOf(
            installedLocal("en-us-x-sfg-local", Locale.US),
        )

        assertNull(
            GoogleTtsPcmBridge.matchGoogleVoice(
                candidates = candidates,
                targetVoiceName = "star02",
                targetLocale = Locale.US,
                allowFallback = false,
            ),
        )

        val fallback = GoogleTtsPcmBridge.matchGoogleVoice(
            candidates = candidates,
            targetVoiceName = "star02",
            targetLocale = Locale.US,
            allowFallback = true,
        )
        assertEquals("en-us-x-sfg-local", fallback?.name)
    }
}
