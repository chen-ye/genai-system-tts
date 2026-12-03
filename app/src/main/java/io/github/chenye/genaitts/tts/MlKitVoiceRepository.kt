package io.github.chenye.genaitts.tts

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.texttospeech.SpeechSynthesis
import com.google.mlkit.genai.texttospeech.SpeechSynthesizer
import com.google.mlkit.genai.texttospeech.SpeechSynthesizerOptions
import com.google.mlkit.genai.texttospeech.VoiceInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.Locale

enum class VoiceAvailability {
    AVAILABLE,
    DOWNLOADABLE,
    DOWNLOADING,
    UNAVAILABLE,
}

enum class VoiceGender(val label: String) {
    UNKNOWN(""),
    FEMALE("Female"),
    MALE("Male"),
}

data class GenAiVoiceDescriptor(
    val name: String,
    val locale: Locale,
    val gender: VoiceGender = VoiceGender.UNKNOWN,
    val availability: VoiceAvailability = VoiceAvailability.UNAVAILABLE,
) {
    val localeTag: String
        get() = locale.toLanguageTag()

    val description: String
        get() = MlKitVoiceRepository.describeVoiceProfile(name, gender.label, localeTag)
}

data class VoiceDiscoveryResult(
    val overallAvailability: VoiceAvailability,
    val matchedLocale: Locale,
    val voices: List<GenAiVoiceDescriptor>,
    val diagnosticDetail: String? = null,
)

data class PackageDiagnosticSnapshot(
    val googleTtsInstalled: Boolean,
    val googleTtsVersionCode: Long?,
    val googleTtsVersionName: String?,
    val aiCoreInstalled: Boolean,
    val aiCoreVersionCode: Long?,
    val aiCoreVersionName: String?,
) {
    val googleTtsMeetsMinimum: Boolean
        get() = googleTtsInstalled &&
            (googleTtsVersionCode ?: 0L) >= MlKitVoiceRepository.MIN_GOOGLE_TTS_VERSION_CODE

    val needsAttention: Boolean
        get() = !googleTtsMeetsMinimum || !aiCoreInstalled

    fun toCompactString(): String {
        val ttsPart = if (googleTtsInstalled && googleTtsVersionCode != null) {
            val flag = if (!googleTtsMeetsMinimum) {
                " (needs >=${MlKitVoiceRepository.MIN_GOOGLE_TTS_VERSION_CODE})"
            } else {
                ""
            }
            "tts=$googleTtsVersionCode$flag"
        } else {
            "tts=missing"
        }
        val aiCorePart = if (aiCoreInstalled && aiCoreVersionCode != null) {
            "aicore=$aiCoreVersionCode"
        } else {
            "aicore=missing"
        }
        return "$ttsPart, $aiCorePart"
    }
}

sealed interface VoiceDownloadEvent {
    data class Started(val bytesToDownload: Long) : VoiceDownloadEvent
    data class Progress(val totalBytesDownloaded: Long) : VoiceDownloadEvent
    data object Completed : VoiceDownloadEvent
    data class Failed(val message: String) : VoiceDownloadEvent
}

class MlKitVoiceRepository(
    private val context: Context,
) : Closeable {
    private val clientLock = Any()
    private var cachedLocale: Locale? = null
    private var synthesizer: SpeechSynthesizer? = null
    @Volatile
    private var closed = false

    private fun getOrCreateClient(locale: Locale): Pair<SpeechSynthesizer?, String?> =
        synchronized(clientLock) {
            if (closed) return null to "repository closed"
            val existing = synthesizer
            if (existing != null && cachedLocale == locale) {
                return existing to null
            }
            if (existing != null) {
                runCatching { existing.close() }.let { }
                synthesizer = null
                cachedLocale = null
            }
            return try {
                // Mandatory ML Kit AAR $default ABI rule: always use Builder, never speechSynthesizerOptions DSL.
                val options: SpeechSynthesizerOptions = SpeechSynthesizerOptions.builder(locale)
                    .setVoiceFallbackEnabled(false)
                    .build()
                val created = SpeechSynthesis.getClient(options)
                synthesizer = created
                cachedLocale = locale
                created to null
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                null to "getClient failed: ${t::class.simpleName}: ${t.message ?: "unknown"}"
            }
        }

    private suspend fun resolveSupportedVoices(
        client: SpeechSynthesizer,
        preferredLocale: Locale,
    ): Pair<Locale, List<VoiceInfo>> {
        val candidates = buildLocaleSearchOrder(preferredLocale, Locale.getDefault())
        for (candidate in candidates) {
            val found = client.getSupportedVoices(candidate)
            if (found.isNotEmpty()) {
                return candidate to found
            }
        }
        return preferredLocale to emptyList()
    }

    suspend fun discoverVoices(
        preferredLocale: Locale = Locale.US,
    ): VoiceDiscoveryResult = withContext(Dispatchers.IO) {
        val pkgHint = buildPackageDiagnostic(context)
        val (client, clientError) = getOrCreateClient(preferredLocale)
        if (client == null) {
            val detail = listOfNotNull(clientError, pkgHint).joinToString(" | ").ifBlank { null }
            return@withContext VoiceDiscoveryResult(
                overallAvailability = VoiceAvailability.UNAVAILABLE,
                matchedLocale = preferredLocale,
                voices = emptyList(),
                diagnosticDetail = detail,
            )
        }

        try {
            val (matchedLocale, rawVoices) = resolveSupportedVoices(client, preferredLocale)
            if (rawVoices.isEmpty()) {
                val tried = buildLocaleSearchOrder(preferredLocale, Locale.getDefault())
                    .joinToString("/") { loc ->
                        loc.toLanguageTag().takeIf { tag -> tag.isNotBlank() && tag != "und" } ?: "root"
                    }
                return@withContext VoiceDiscoveryResult(
                    overallAvailability = VoiceAvailability.UNAVAILABLE,
                    matchedLocale = preferredLocale,
                    voices = emptyList(),
                    diagnosticDetail = "0 supported voices [$tried] ($pkgHint)",
                )
            }

            val descriptors = rawVoices.map { info ->
                val rawStatus = runCatching { client.checkStatus(info) }.getOrNull()
                val avail = mapFeatureStatus(rawStatus)
                val gender = when (info.gender) {
                    VoiceInfo.Gender.FEMALE -> VoiceGender.FEMALE
                    VoiceInfo.Gender.MALE -> VoiceGender.MALE
                    else -> VoiceGender.UNKNOWN
                }
                GenAiVoiceDescriptor(
                    name = info.name,
                    locale = info.locale,
                    gender = gender,
                    availability = avail,
                )
            }

            val overall = when {
                descriptors.any { it.availability == VoiceAvailability.AVAILABLE } -> VoiceAvailability.AVAILABLE
                descriptors.any { it.availability == VoiceAvailability.DOWNLOADING } -> VoiceAvailability.DOWNLOADING
                descriptors.any { it.availability == VoiceAvailability.DOWNLOADABLE } -> VoiceAvailability.DOWNLOADABLE
                else -> VoiceAvailability.UNAVAILABLE
            }

            val detail = if (overall == VoiceAvailability.UNAVAILABLE) {
                "voices=${descriptors.size} (${matchedLocale.toLanguageTag()}), $pkgHint"
            } else {
                null
            }

            VoiceDiscoveryResult(
                overallAvailability = overall,
                matchedLocale = matchedLocale,
                voices = descriptors,
                diagnosticDetail = detail,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            VoiceDiscoveryResult(
                overallAvailability = VoiceAvailability.UNAVAILABLE,
                matchedLocale = preferredLocale,
                voices = emptyList(),
                diagnosticDetail = "${t::class.simpleName}: ${t.message ?: "unknown"} ($pkgHint)",
            )
        }
    }

    fun downloadVoice(
        voiceName: String,
        preferredLocale: Locale = Locale.US,
    ): Flow<VoiceDownloadEvent> = flow {
        val (client, clientError) = getOrCreateClient(preferredLocale)
        if (client == null) {
            emit(VoiceDownloadEvent.Failed(clientError ?: "ML Kit SpeechSynthesis client unavailable"))
            return@flow
        }

        val (_, voices) = resolveSupportedVoices(client, preferredLocale)
        val target = findMatchingVoiceInfo(voices, voiceName)
        if (target == null) {
            emit(VoiceDownloadEvent.Failed("Voice '$voiceName' is not supported on this device"))
            return@flow
        }

        client.download(target).collect { status ->
            when (status) {
                is DownloadStatus.DownloadStarted ->
                    emit(VoiceDownloadEvent.Started(status.bytesToDownload))
                is DownloadStatus.DownloadProgress ->
                    emit(VoiceDownloadEvent.Progress(status.totalBytesDownloaded))
                is DownloadStatus.DownloadCompleted ->
                    emit(VoiceDownloadEvent.Completed)
                is DownloadStatus.DownloadFailed ->
                    emit(VoiceDownloadEvent.Failed(status.e.message ?: "Download failed"))
            }
        }
    }

    override fun close() {
        val toClose = synchronized(clientLock) {
            closed = true
            val existing = synthesizer
            synthesizer = null
            cachedLocale = null
            existing
        }
        runCatching { toClose?.stop() }.let { }
        runCatching { toClose?.close() }.let { }
    }

    companion object {
        const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"
        const val AICORE_PACKAGE = "com.google.android.aicore"
        const val MIN_GOOGLE_TTS_VERSION_CODE = 210_665_810L

        private val STAR_TOKEN_REGEX = Regex("""(star\d+)""", RegexOption.IGNORE_CASE)

        private val starVoiceProfiles: Map<String, Pair<VoiceGender, String>> = linkedMapOf(
            "star02" to (VoiceGender.FEMALE to "Female · medium pitch"),
            "star04" to (VoiceGender.MALE to "Male · medium-high pitch"),
            "star05" to (VoiceGender.MALE to "Male · low pitch"),
            "star08" to (VoiceGender.FEMALE to "Female · low pitch"),
            "star11" to (VoiceGender.MALE to "Male · medium pitch, youthful"),
            "star12" to (VoiceGender.FEMALE to "Female · medium-high pitch"),
            "star13" to (VoiceGender.MALE to "Male · medium pitch"),
            "star16" to (VoiceGender.FEMALE to "Female · medium-low pitch"),
        )

        fun buildLocaleSearchOrder(
            preferred: Locale,
            systemDefault: Locale,
        ): List<Locale> = buildList {
            add(preferred)
            if (systemDefault != preferred) {
                add(systemDefault)
            }
            if (preferred != Locale.ROOT && systemDefault != Locale.ROOT) {
                add(Locale.ROOT)
            }
        }

        fun extractStarToken(voiceName: String?): String? {
            if (voiceName.isNullOrBlank()) return null
            return STAR_TOKEN_REGEX.find(voiceName)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        }

        fun describeVoiceProfile(
            name: String,
            genderLabel: String = "",
            localeTag: String = "",
        ): String {
            val starToken = extractStarToken(name)
            val profile = starToken?.let { starVoiceProfiles[it]?.second }
            val parts = buildList {
                if (profile != null) {
                    add(profile)
                } else if (genderLabel.isNotBlank()) {
                    add(genderLabel)
                }
                if (localeTag.isNotBlank() && localeTag != "und") {
                    add(localeTag)
                }
            }
            return parts.joinToString(" · ")
        }

        fun defaultCatalogVoices(locale: Locale = Locale.US): List<GenAiVoiceDescriptor> =
            starVoiceProfiles.entries.map { (starId, info) ->
                GenAiVoiceDescriptor(
                    name = starId,
                    locale = locale,
                    gender = info.first,
                    availability = VoiceAvailability.UNAVAILABLE,
                )
            }

        fun mapFeatureStatus(status: Int?): VoiceAvailability = when (status) {
            FeatureStatus.AVAILABLE -> VoiceAvailability.AVAILABLE
            FeatureStatus.DOWNLOADABLE -> VoiceAvailability.DOWNLOADABLE
            FeatureStatus.DOWNLOADING -> VoiceAvailability.DOWNLOADING
            else -> VoiceAvailability.UNAVAILABLE
        }

        internal fun findMatchingVoiceInfo(
            voices: List<VoiceInfo>,
            voiceName: String,
        ): VoiceInfo? {
            if (voices.isEmpty()) return null
            voices.firstOrNull { it.name.equals(voiceName, ignoreCase = true) }?.let { return it }
            val targetStar = extractStarToken(voiceName)
            if (targetStar != null) {
                voices.firstOrNull { extractStarToken(it.name) == targetStar }?.let { return it }
            }
            return null
        }

        fun inspectPackageDiagnostics(context: Context): PackageDiagnosticSnapshot {
            val pm = context.packageManager
            val ttsInfo = runCatching { pm.getPackageInfo(GOOGLE_TTS_PACKAGE, 0) }.getOrNull()
            val aiCoreInfo = runCatching { pm.getPackageInfo(AICORE_PACKAGE, 0) }.getOrNull()
            return PackageDiagnosticSnapshot(
                googleTtsInstalled = ttsInfo != null,
                googleTtsVersionCode = ttsInfo?.let { PackageInfoCompat.getLongVersionCode(it) },
                googleTtsVersionName = ttsInfo?.versionName,
                aiCoreInstalled = aiCoreInfo != null,
                aiCoreVersionCode = aiCoreInfo?.let { PackageInfoCompat.getLongVersionCode(it) },
                aiCoreVersionName = aiCoreInfo?.versionName,
            )
        }

        fun buildPackageDiagnostic(context: Context): String =
            inspectPackageDiagnostics(context).toCompactString()
    }
}
