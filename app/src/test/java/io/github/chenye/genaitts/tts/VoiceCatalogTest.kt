package io.github.chenye.genaitts.tts

import android.speech.tts.TextToSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class VoiceCatalogTest {
    @Test
    fun `default voice name is always present in advertised voices list`() {
        val mlKitVoices = listOf(
            GenAiVoiceDescriptor("star02", Locale.US, VoiceGender.FEMALE, VoiceAvailability.DOWNLOADABLE),
            GenAiVoiceDescriptor("star04", Locale.US, VoiceGender.MALE, VoiceAvailability.AVAILABLE),
            GenAiVoiceDescriptor("star13", Locale.UK, VoiceGender.MALE, VoiceAvailability.AVAILABLE),
        )
        val advertised = VoiceCatalog.buildAdvertisedVoices(
            mlKitVoices = mlKitVoices,
            googleCandidates = emptyList(),
            defaultLocale = Locale.US,
        )
        val names = advertised.map { it.name }.toSet()

        val usDefault = VoiceCatalog.selectDefaultVoiceName(advertised, "eng", "USA", "", "star02")
        assertNotNull(usDefault)
        assertTrue(usDefault in names)
        // Prefers installed star04 over downloadable star02
        assertEquals("star04", usDefault)

        val ukDefault = VoiceCatalog.selectDefaultVoiceName(advertised, "eng", "GBR", "", null)
        assertEquals("star13", ukDefault)
        assertTrue(ukDefault in names)

        // Unsupported language returns null rather than an invalid ID
        assertNull(VoiceCatalog.selectDefaultVoiceName(advertised, "zzz", "", "", "star04"))
    }

    @Test
    fun `language availability handles ISO3, ISO2, missing data, and unsupported`() {
        val installedOnlyUs = listOf(
            AdvertisedVoice("star02", Locale.US, installed = true),
            AdvertisedVoice("star05", Locale.UK, installed = false),
        )

        assertEquals(
            TextToSpeech.LANG_COUNTRY_AVAILABLE,
            VoiceCatalog.resolveLanguageAvailability(installedOnlyUs, "eng", "USA", ""),
        )
        assertEquals(
            TextToSpeech.LANG_COUNTRY_AVAILABLE,
            VoiceCatalog.resolveLanguageAvailability(installedOnlyUs, "en", "US", ""),
        )
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            VoiceCatalog.resolveLanguageAvailability(installedOnlyUs, "eng", "", ""),
        )
        assertEquals(
            TextToSpeech.LANG_MISSING_DATA,
            VoiceCatalog.resolveLanguageAvailability(installedOnlyUs, "eng", "GBR", ""),
        )
        assertEquals(
            TextToSpeech.LANG_NOT_SUPPORTED,
            VoiceCatalog.resolveLanguageAvailability(installedOnlyUs, "fra", "FRA", ""),
        )
    }

    @Test
    fun `language availability returns LANG_MISSING_DATA when no voice is installed`() {
        val uninstalled = listOf(
            AdvertisedVoice("star02", Locale.US, installed = false),
        )

        assertEquals(
            TextToSpeech.LANG_MISSING_DATA,
            VoiceCatalog.resolveLanguageAvailability(uninstalled, "eng", "USA", ""),
        )
        assertEquals(
            TextToSpeech.LANG_MISSING_DATA,
            VoiceCatalog.resolveLanguageAvailability(uninstalled, "eng", "", ""),
        )
    }

    @Test
    fun `check voice data partitions available and unavailable iso3 tags`() {
        val voices = listOf(
            AdvertisedVoice("star02", Locale.US, installed = true),
            AdvertisedVoice("star08", Locale.UK, installed = false),
        )

        val (available, unavailable) = VoiceCatalog.partitionCheckVoiceData(voices, null)
        assertEquals(listOf("eng-USA"), available)
        assertEquals(listOf("eng-GBR"), unavailable)

        val (reqAvail, reqUnavail) = VoiceCatalog.partitionCheckVoiceData(
            voices,
            listOf("eng-USA", "eng-GBR", "fra-FRA"),
        )
        assertEquals(listOf("eng-USA"), reqAvail)
        assertEquals(listOf("eng-GBR", "fra-FRA"), reqUnavail)
    }

    @Test
    fun `star profile descriptions cover star02 through star16 and full names`() {
        val stars = listOf("star02", "star04", "star05", "star08", "star11", "star12", "star13", "star16")
        for (star in stars) {
            val shortDesc = MlKitVoiceRepository.describeVoiceProfile(star, "", "en-US")
            val fullDesc = MlKitVoiceRepository.describeVoiceProfile("en-us-x-$star", "", "en-US")
            assertTrue("Expected non-empty profile for $star", shortDesc.isNotBlank())
            assertEquals(shortDesc, fullDesc)
            assertTrue(shortDesc.contains("en-US"))
        }
    }

    @Test
    fun `locale search order includes preferred, system default, and root without duplicates`() {
        assertEquals(
            listOf(Locale.US, Locale.UK, Locale.ROOT),
            MlKitVoiceRepository.buildLocaleSearchOrder(Locale.US, Locale.UK),
        )
        assertEquals(
            listOf(Locale.US, Locale.ROOT),
            MlKitVoiceRepository.buildLocaleSearchOrder(Locale.US, Locale.US),
        )
        assertEquals(
            listOf(Locale.ROOT),
            MlKitVoiceRepository.buildLocaleSearchOrder(Locale.ROOT, Locale.ROOT),
        )
    }

    @Test
    fun `sample text resolves for English and returns null for unknown`() {
        assertNotNull(VoiceCatalog.sampleTextForLanguage("eng"))
        assertNotNull(VoiceCatalog.sampleTextForLanguage("en"))
        assertNull(VoiceCatalog.sampleTextForLanguage("zzz"))
    }
}
