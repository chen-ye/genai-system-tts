package io.github.chenye.genaitts.ui

import io.github.chenye.genaitts.storage.TtsSettingsSnapshot
import io.github.chenye.genaitts.tts.GenAiVoiceDescriptor
import io.github.chenye.genaitts.tts.MlKitVoiceRepository
import io.github.chenye.genaitts.tts.PackageDiagnosticSnapshot
import io.github.chenye.genaitts.tts.VoiceAvailability
import io.github.chenye.genaitts.tts.VoiceGender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class GenAiTtsUiStateTest {
    @Test
    fun `resolveSystemEngineStatus detects active default engine case-insensitively`() {
        val active = resolveSystemEngineStatus("io.github.chenye.genaitts")
        assertTrue(active.isActiveDefault)
        assertEquals("io.github.chenye.genaitts", active.defaultEnginePackage)

        val other = resolveSystemEngineStatus("com.google.android.tts")
        assertFalse(other.isActiveDefault)
        assertEquals("com.google.android.tts", other.defaultEnginePackage)

        val blank = resolveSystemEngineStatus("   ")
        assertFalse(blank.isActiveDefault)
        assertNull(blank.defaultEnginePackage)
    }

    @Test
    fun `needsDiagnosticsAttention flags missing packages, outdated Google TTS, or unavailable ML Kit`() {
        val healthyPackages = PackageDiagnosticSnapshot(
            googleTtsInstalled = true,
            googleTtsVersionCode = MlKitVoiceRepository.MIN_GOOGLE_TTS_VERSION_CODE,
            googleTtsVersionName = "2026.1",
            aiCoreInstalled = true,
            aiCoreVersionCode = 123456L,
            aiCoreVersionName = "1.0",
        )
        assertFalse(healthyPackages.needsAttention)

        val healthyState = GenAiTtsUiState(
            isLoading = false,
            overallAvailability = VoiceAvailability.AVAILABLE,
            packageDiagnostics = healthyPackages,
        )
        assertFalse(healthyState.needsDiagnosticsAttention)

        val outdatedTts = healthyPackages.copy(
            googleTtsVersionCode = MlKitVoiceRepository.MIN_GOOGLE_TTS_VERSION_CODE - 1L,
        )
        assertTrue(outdatedTts.needsAttention)
        assertTrue(healthyState.copy(packageDiagnostics = outdatedTts).needsDiagnosticsAttention)

        val missingAiCore = healthyPackages.copy(aiCoreInstalled = false, aiCoreVersionCode = null)
        assertTrue(missingAiCore.needsAttention)
        assertTrue(healthyState.copy(packageDiagnostics = missingAiCore).needsDiagnosticsAttention)

        val mlKitUnavailable = healthyState.copy(overallAvailability = VoiceAvailability.UNAVAILABLE)
        assertTrue(mlKitUnavailable.needsDiagnosticsAttention)
    }

    @Test
    fun `voice control normalization clamps and formats multipliers`() {
        assertEquals(0.5f, normalizeVoiceControlValue(0.1f))
        assertEquals(2.0f, normalizeVoiceControlValue(3.4f))
        assertEquals(1.3f, normalizeVoiceControlValue(1.26f))
        assertEquals("1.0x", formatMultiplier(1.0f))
        assertEquals("1.5x", formatMultiplier(1.54f))

        val defaultState = GenAiTtsUiState()
        assertFalse(defaultState.hasCustomVoiceControls)
        assertTrue(defaultState.copy(speechRate = 1.2f).hasCustomVoiceControls)
        assertTrue(defaultState.copy(pitch = 0.8f).hasCustomVoiceControls)
    }

    @Test
    fun `effectiveAvailability reflects active download and progress fraction`() {
        val voice = GenAiVoiceDescriptor(
            name = "star02",
            locale = Locale.US,
            gender = VoiceGender.FEMALE,
            availability = VoiceAvailability.DOWNLOADABLE,
        )
        val idle = GenAiTtsUiState()
        assertEquals(VoiceAvailability.DOWNLOADABLE, idle.effectiveAvailability(voice))

        val downloading = GenAiTtsUiState(
            activeDownload = VoiceDownloadProgress(
                voiceName = "star02",
                bytesDownloaded = 250L,
                totalBytes = 1000L,
                statusText = "250 B / 1000 B",
            ),
        )
        assertEquals(VoiceAvailability.DOWNLOADING, downloading.effectiveAvailability(voice))
        assertEquals(0.25f, downloading.activeDownload?.progressFraction)
        assertEquals("1.0 MB", formatByteCount(1024L * 1024L))
    }

    @Test
    fun `buildDiagnosticsReport includes raw ML Kit detail and package metadata`() {
        val state = GenAiTtsUiState(
            isLoading = false,
            overallAvailability = VoiceAvailability.UNAVAILABLE,
            matchedLocaleTag = "en-US",
            diagnosticDetail = "0 supported voices [en-US/root] (tts=missing, aicore=missing)",
            packageDiagnostics = PackageDiagnosticSnapshot(
                googleTtsInstalled = false,
                googleTtsVersionCode = null,
                googleTtsVersionName = null,
                aiCoreInstalled = false,
                aiCoreVersionCode = null,
                aiCoreVersionName = null,
            ),
            systemEngineStatus = resolveSystemEngineStatus("com.google.android.tts"),
            localTtsReady = true,
            localTtsVoices = listOf(
                LocalTtsVoiceSnapshot(
                    name = "star02",
                    localeTag = "en-US",
                    installed = true,
                    requiresNetwork = false,
                ),
            ),
        )
        val report = buildDiagnosticsReport(
            state = state,
            settings = TtsSettingsSnapshot(selectedVoiceName = "star02", defaultLocaleTag = "en-US"),
            deviceLabel = "Google Pixel 10",
            apiLevel = 35,
        )
        assertTrue(report.contains("Google Pixel 10 (API 35)"))
        assertTrue(report.contains("Multi-sentence prosody: true"))
        assertTrue(report.contains("com.google.android.tts: missing"))
        assertTrue(report.contains("com.google.android.aicore: missing"))
        assertTrue(report.contains("tts.voices: 1 (installed=1)"))
        assertTrue(report.contains("star02[en-US,ready]"))
        assertTrue(report.contains("Raw ML Kit detail: 0 supported voices"))
    }
}
