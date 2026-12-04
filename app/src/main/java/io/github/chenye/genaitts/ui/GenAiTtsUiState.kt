package io.github.chenye.genaitts.ui

import io.github.chenye.genaitts.storage.TtsSettingsSnapshot
import io.github.chenye.genaitts.tts.GenAiVoiceDescriptor
import io.github.chenye.genaitts.tts.MlKitVoiceRepository
import io.github.chenye.genaitts.tts.PackageDiagnosticSnapshot
import io.github.chenye.genaitts.tts.VoiceAvailability
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class LocaleOption(
    val tag: String,
    val label: String,
)

data class SystemTtsEngineStatus(
    val defaultEnginePackage: String?,
    val isActiveDefault: Boolean,
)

data class LocalTtsVoiceSnapshot(
    val name: String,
    val localeTag: String,
    val installed: Boolean,
    val requiresNetwork: Boolean,
)

data class VoiceDownloadProgress(
    val voiceName: String,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val statusText: String = "",
) {
    val progressFraction: Float?
        get() = if (totalBytes > 0L) {
            (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}

data class GenAiTtsUiState(
    val isLoading: Boolean = true,
    val overallAvailability: VoiceAvailability = VoiceAvailability.UNAVAILABLE,
    val matchedLocaleTag: String = "en-US",
    val diagnosticDetail: String? = null,
    val packageDiagnostics: PackageDiagnosticSnapshot? = null,
    val systemEngineStatus: SystemTtsEngineStatus = SystemTtsEngineStatus(
        defaultEnginePackage = null,
        isActiveDefault = false,
    ),
    val discoveredVoices: List<GenAiVoiceDescriptor> = emptyList(),
    val localTtsVoices: List<LocalTtsVoiceSnapshot> = emptyList(),
    val activeDownload: VoiceDownloadProgress? = null,
    val lastDownloadMessage: String? = null,
    val previewText: String = DEFAULT_PREVIEW_TEXT,
    val speechRate: Float = DEFAULT_SPEECH_RATE,
    val pitch: Float = DEFAULT_PITCH,
    val isSpeaking: Boolean = false,
    val localTtsReady: Boolean = false,
    val ttsStatusMessage: String? = null,
    val showDiagnosticsSheet: Boolean = false,
) {
    val needsDiagnosticsAttention: Boolean
        get() = (!isLoading && overallAvailability == VoiceAvailability.UNAVAILABLE) ||
            (packageDiagnostics?.needsAttention == true)

    val hasCustomVoiceControls: Boolean
        get() = abs(speechRate - DEFAULT_SPEECH_RATE) > CONTROL_EPSILON ||
            abs(pitch - DEFAULT_PITCH) > CONTROL_EPSILON

    fun displayedVoices(defaultLocale: Locale): List<GenAiVoiceDescriptor> =
        discoveredVoices.ifEmpty { MlKitVoiceRepository.defaultCatalogVoices(defaultLocale) }

    fun effectiveAvailability(voice: GenAiVoiceDescriptor): VoiceAvailability =
        if (activeDownload?.voiceName.equals(voice.name, ignoreCase = true)) {
            VoiceAvailability.DOWNLOADING
        } else {
            voice.availability
        }

    companion object {
        const val ENGINE_PACKAGE = "io.github.chenye.genaitts"
        const val DEFAULT_PREVIEW_TEXT =
            "This is an example of on-device speech synthesis powered by Gemini Nano."
        const val DEFAULT_SPEECH_RATE = 1.0f
        const val DEFAULT_PITCH = 1.0f
        const val MIN_CONTROL_MULTIPLIER = 0.5f
        const val MAX_CONTROL_MULTIPLIER = 2.0f
        const val CONTROL_SLIDER_STEPS = 14
        private const val CONTROL_EPSILON = 0.01f

        val PRESET_LOCALES: List<LocaleOption> = listOf(
            LocaleOption(tag = "en-US", label = "en-US"),
            LocaleOption(tag = "en-GB", label = "en-GB"),
            LocaleOption(tag = "es-ES", label = "es-ES"),
            LocaleOption(tag = "fr-FR", label = "fr-FR"),
            LocaleOption(tag = "de-DE", label = "de-DE"),
            LocaleOption(tag = "ja-JP", label = "ja-JP"),
        )
    }
}

fun normalizeVoiceControlValue(value: Float): Float {
    val clamped = value.coerceIn(
        GenAiTtsUiState.MIN_CONTROL_MULTIPLIER,
        GenAiTtsUiState.MAX_CONTROL_MULTIPLIER,
    )
    return (clamped * 10f).roundToInt() / 10f
}

fun formatMultiplier(value: Float): String =
    String.format(Locale.US, "%.1fx", normalizeVoiceControlValue(value))

fun formatByteCount(bytes: Long): String {
    if (bytes < 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    return when {
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}

fun resolveSystemEngineStatus(
    defaultEnginePackage: String?,
    selfPackageName: String = GenAiTtsUiState.ENGINE_PACKAGE,
): SystemTtsEngineStatus {
    val cleaned = defaultEnginePackage?.trim()?.takeIf { it.isNotEmpty() }
    return SystemTtsEngineStatus(
        defaultEnginePackage = cleaned,
        isActiveDefault = cleaned.equals(selfPackageName, ignoreCase = true),
    )
}

fun buildDiagnosticsReport(
    state: GenAiTtsUiState,
    settings: TtsSettingsSnapshot,
    deviceLabel: String,
    apiLevel: Int,
): String = buildString {
    appendLine("GenAI System TTS Diagnostics")
    appendLine("Device: $deviceLabel (API $apiLevel)")
    appendLine("Default system TTS engine: ${state.systemEngineStatus.defaultEnginePackage ?: "unknown"} (active=${state.systemEngineStatus.isActiveDefault})")
    appendLine("Local engine bound: ${state.localTtsReady}")
    appendLine("Locale: ${settings.defaultLocaleTag} (matched=${state.matchedLocaleTag})")
    appendLine("Selected voice: ${settings.selectedVoiceName ?: "auto"} | Google fallback: ${settings.allowVoiceFallback} | Multi-sentence prosody: ${settings.multiSentenceProsodyEnabled}")
    appendLine("ML Kit overall availability: ${state.overallAvailability.name}")
    val pkg = state.packageDiagnostics
    if (pkg != null) {
        val ttsSummary = if (pkg.googleTtsInstalled) {
            "installed (code=${pkg.googleTtsVersionCode}, name=${pkg.googleTtsVersionName ?: "unknown"}, meetsMin=${pkg.googleTtsMeetsMinimum}, min=${MlKitVoiceRepository.MIN_GOOGLE_TTS_VERSION_CODE})"
        } else {
            "missing (required >=${MlKitVoiceRepository.MIN_GOOGLE_TTS_VERSION_CODE})"
        }
        val aiCoreSummary = if (pkg.aiCoreInstalled) {
            "installed (code=${pkg.aiCoreVersionCode}, name=${pkg.aiCoreVersionName ?: "unknown"})"
        } else {
            "missing"
        }
        appendLine("${MlKitVoiceRepository.GOOGLE_TTS_PACKAGE}: $ttsSummary")
        appendLine("${MlKitVoiceRepository.AICORE_PACKAGE}: $aiCoreSummary")
    } else {
        appendLine("Packages: not inspected")
    }
    val counts = state.discoveredVoices.groupingBy { it.availability }.eachCount()
    appendLine(
        "Discovered voices: ${state.discoveredVoices.size} " +
            "(ready=${counts[VoiceAvailability.AVAILABLE] ?: 0}, " +
            "downloadable=${counts[VoiceAvailability.DOWNLOADABLE] ?: 0}, " +
            "downloading=${counts[VoiceAvailability.DOWNLOADING] ?: 0}, " +
            "unavailable=${counts[VoiceAvailability.UNAVAILABLE] ?: 0})",
    )
    val installedLocalCount = state.localTtsVoices.count { it.installed }
    appendLine("tts.voices: ${state.localTtsVoices.size} (installed=$installedLocalCount)")
    if (state.localTtsVoices.isNotEmpty()) {
        val summary = state.localTtsVoices.joinToString(", ") { voice ->
            val flag = if (voice.installed) "ready" else "missing"
            "${voice.name}[${voice.localeTag},$flag]"
        }
        appendLine("tts.voices detail: $summary")
    }
    if (!state.diagnosticDetail.isNullOrBlank()) {
        append("Raw ML Kit detail: ${state.diagnosticDetail}")
    } else {
        append("Raw ML Kit detail: none")
    }
}
