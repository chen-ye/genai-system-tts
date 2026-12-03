package io.github.chenye.genaitts.tts

import android.speech.tts.TextToSpeech
import io.github.chenye.genaitts.storage.InMemorySharedPreferences
import io.github.chenye.genaitts.storage.TtsPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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

    @Test
    fun `serialize and deserialize voices round-trips fields including special characters`() {
        val original = listOf(
            AdvertisedVoice("en-us-x-star02", Locale.US, installed = true, quality = 500, latency = 100, requiresNetwork = false),
            AdvertisedVoice("custom|voice%name", Locale.UK, installed = false, quality = 300, latency = 200, requiresNetwork = true),
        )
        val encoded = VoiceCatalog.serializeVoices(original)
        val decoded = VoiceCatalog.deserializeVoices(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun `cold start hydrates persisted installed voices and returns valid default voice before refresh completes`() {
        val backingStore = InMemorySharedPreferences()
        val persistedStars = listOf("star02", "star04", "star05", "star08", "star11", "star12", "star13", "star16")
            .map { star ->
                AdvertisedVoice(
                    name = "en-us-x-$star",
                    locale = Locale.US,
                    installed = true,
                )
            }

        // Previous process run persisted the installed voice catalog
        val priorPrefs = TtsPreferences(backingStore)
        VoiceCatalogSnapshotStore.clearForTesting()
        VoiceCatalogSnapshotStore.update(persistedStars, priorPrefs)

        // Simulate am force-stop: clear in-memory snapshot and create fresh TtsPreferences + controller
        VoiceCatalogSnapshotStore.clearForTesting()
        val coldPrefs = TtsPreferences(backingStore)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val gate = CompletableDeferred<Unit>()
        try {
            val controller = VoiceCatalogController(
                preferences = coldPrefs,
                discoverMlKitVoices = {
                    gate.await()
                    emptyList()
                },
                queryGoogleVoices = {
                    gate.await()
                    emptyList()
                },
                scope = scope,
                canBlockForInitialRefresh = { true },
            )

            // Must hydrate synchronously before super.onCreate() / onLoadLanguage()
            controller.hydrateFromCache()
            controller.startInitialRefresh(Locale.US)

            // Even while async refresh is still blocked on gate, cold voices & defaultVoice are ready immediately
            val coldVoices = controller.currentAdvertisedVoices()
            assertEquals(8, coldVoices.size)
            assertEquals(8, coldVoices.count { it.installed })
            assertEquals(
                TextToSpeech.LANG_COUNTRY_AVAILABLE,
                VoiceCatalog.resolveLanguageAvailability(coldVoices, "eng", "USA", ""),
            )
            val defaultVoice = VoiceCatalog.selectDefaultVoiceName(
                voices = coldVoices,
                lang = "eng",
                country = "USA",
                variant = "",
                preferredVoiceName = coldPrefs.getSelectedVoiceName(),
            )
            assertNotNull(defaultVoice)
            assertTrue(defaultVoice in coldVoices.map { it.name })
        } finally {
            gate.complete(Unit)
            scope.cancel()
            VoiceCatalogSnapshotStore.clearForTesting()
        }
    }

    @Test
    fun `cold start with empty cache waits boundedly for initial refresh on binder thread`() {
        val backingStore = InMemorySharedPreferences()
        val coldPrefs = TtsPreferences(backingStore)
        VoiceCatalogSnapshotStore.clearForTesting()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val stars = listOf("star02", "star04", "star05", "star08", "star11", "star12", "star13", "star16")
            val controller = VoiceCatalogController(
                preferences = coldPrefs,
                discoverMlKitVoices = { locale ->
                    delay(40)
                    stars.map { star ->
                        GenAiVoiceDescriptor("en-us-x-$star", locale, VoiceGender.UNKNOWN, VoiceAvailability.AVAILABLE)
                    }
                },
                queryGoogleVoices = {
                    delay(40)
                    stars.map { star ->
                        GoogleVoiceCandidate("en-us-x-$star-local", Locale.US, false, emptySet())
                    }
                },
                scope = scope,
                canBlockForInitialRefresh = { true },
                initialRefreshTimeoutMs = 1_500L,
            )

            controller.hydrateFromCache()
            controller.startInitialRefresh(Locale.US)

            val voices = controller.currentAdvertisedVoices()
            assertEquals(8, voices.size)
            assertEquals(8, voices.count { it.installed })
            assertEquals(8, coldPrefs.getCachedVoiceCatalog().count { it.installed })

            val defaultVoice = VoiceCatalog.selectDefaultVoiceName(
                voices = voices,
                lang = "eng",
                country = "USA",
                variant = "",
                preferredVoiceName = null,
            )
            assertNotNull(defaultVoice)
            assertTrue(defaultVoice in voices.map { it.name })
        } finally {
            scope.cancel()
            VoiceCatalogSnapshotStore.clearForTesting()
        }
    }

    @Test
    fun `cold start with empty cache never blocks when main thread check returns false`() {
        val backingStore = InMemorySharedPreferences()
        val coldPrefs = TtsPreferences(backingStore)
        VoiceCatalogSnapshotStore.clearForTesting()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val gate = CompletableDeferred<Unit>()
        try {
            val controller = VoiceCatalogController(
                preferences = coldPrefs,
                discoverMlKitVoices = {
                    gate.await()
                    emptyList()
                },
                queryGoogleVoices = {
                    gate.await()
                    emptyList()
                },
                scope = scope,
                canBlockForInitialRefresh = { false },
                initialRefreshTimeoutMs = 1_500L,
            )

            controller.hydrateFromCache()
            controller.startInitialRefresh(Locale.US)

            val voices = controller.currentAdvertisedVoices()
            assertEquals(8, voices.size)
            assertEquals(0, voices.count { it.installed })
        } finally {
            gate.complete(Unit)
            scope.cancel()
            VoiceCatalogSnapshotStore.clearForTesting()
        }
    }
}
