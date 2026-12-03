package io.github.chenye.genaitts.tts

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

data class AdvertisedVoice(
    val name: String,
    val locale: Locale,
    val installed: Boolean,
    val quality: Int = Voice.QUALITY_VERY_HIGH,
    val latency: Int = Voice.LATENCY_LOW,
    val requiresNetwork: Boolean = false,
) {
    fun toAndroidVoice(): Voice {
        val features = if (installed) {
            emptySet()
        } else {
            setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
        }
        return Voice(name, locale, quality, latency, requiresNetwork, features)
    }
}

object VoiceCatalog {
    fun buildAdvertisedVoices(
        mlKitVoices: List<GenAiVoiceDescriptor>,
        googleCandidates: List<GoogleVoiceCandidate>,
        defaultLocale: Locale = Locale.US,
    ): List<AdvertisedVoice> {
        val baseDescriptors = if (mlKitVoices.isNotEmpty()) {
            mlKitVoices
        } else {
            MlKitVoiceRepository.defaultCatalogVoices(defaultLocale)
        }

        val advertised = baseDescriptors.map { descriptor ->
            val installedInGoogle = GoogleTtsPcmBridge.matchGoogleVoice(
                candidates = googleCandidates,
                targetVoiceName = descriptor.name,
                targetLocale = descriptor.locale,
                allowFallback = false,
            ) != null
            AdvertisedVoice(
                name = descriptor.name,
                locale = descriptor.locale,
                installed = descriptor.availability == VoiceAvailability.AVAILABLE || installedInGoogle,
            )
        }.toMutableList()

        // Also surface any extra starXX voices installed in com.google.android.tts that ML Kit didn't list.
        val knownTokens = advertised.mapNotNull { MlKitVoiceRepository.extractStarToken(it.name) }.toSet()
        for (candidate in googleCandidates) {
            val token = MlKitVoiceRepository.extractStarToken(candidate.name) ?: continue
            val isInstalled = !candidate.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            if (token !in knownTokens && isInstalled && !candidate.isNetworkConnectionRequired) {
                advertised += AdvertisedVoice(
                    name = candidate.name.removeSuffix("-local"),
                    locale = candidate.locale,
                    installed = true,
                )
            }
        }

        return advertised.distinctBy { it.name.lowercase(Locale.ROOT) }
    }

    fun matchesLanguage(locale: Locale, lang: String?): Boolean {
        val target = lang?.trim().orEmpty()
        if (target.isEmpty()) return false
        if (locale.language.equals(target, ignoreCase = true)) return true
        return runCatching { locale.isO3Language.equals(target, ignoreCase = true) }.getOrDefault(false)
    }

    fun matchesCountry(locale: Locale, country: String?): Boolean {
        val target = country?.trim().orEmpty()
        if (target.isEmpty()) return false
        if (locale.country.equals(target, ignoreCase = true)) return true
        return runCatching { locale.isO3Country.equals(target, ignoreCase = true) }.getOrDefault(false)
    }

    fun resolveLocale(
        voices: List<AdvertisedVoice>,
        lang: String?,
        country: String?,
        variant: String?,
        fallback: Locale = Locale.US,
    ): Locale {
        val cleanLang = lang?.trim().orEmpty()
        if (cleanLang.isEmpty()) return fallback
        val cleanCountry = country?.trim().orEmpty()
        val cleanVariant = variant?.trim().orEmpty()

        val exact = voices.firstOrNull {
            matchesLanguage(it.locale, cleanLang) &&
                (cleanCountry.isEmpty() || matchesCountry(it.locale, cleanCountry)) &&
                (cleanVariant.isEmpty() || it.locale.variant.equals(cleanVariant, ignoreCase = true))
        }
        if (exact != null) return exact.locale

        val langOnly = voices.firstOrNull { matchesLanguage(it.locale, cleanLang) }
        if (langOnly != null) return langOnly.locale

        return fallback
    }

    fun resolveLanguageAvailability(
        voices: List<AdvertisedVoice>,
        lang: String?,
        country: String?,
        variant: String?,
    ): Int {
        val cleanLang = lang?.trim().orEmpty()
        if (cleanLang.isEmpty()) return TextToSpeech.LANG_NOT_SUPPORTED
        val langVoices = voices.filter { matchesLanguage(it.locale, cleanLang) }
        if (langVoices.isEmpty()) return TextToSpeech.LANG_NOT_SUPPORTED

        val cleanCountry = country?.trim().orEmpty()
        val cleanVariant = variant?.trim().orEmpty()

        if (cleanCountry.isEmpty()) {
            return if (langVoices.any { it.installed }) {
                TextToSpeech.LANG_AVAILABLE
            } else {
                TextToSpeech.LANG_MISSING_DATA
            }
        }

        val countryVoices = langVoices.filter { matchesCountry(it.locale, cleanCountry) }
        if (countryVoices.isEmpty()) {
            return if (langVoices.any { it.installed }) {
                TextToSpeech.LANG_AVAILABLE
            } else {
                TextToSpeech.LANG_MISSING_DATA
            }
        }

        if (cleanVariant.isNotEmpty()) {
            val varVoices = countryVoices.filter { it.locale.variant.equals(cleanVariant, ignoreCase = true) }
            if (varVoices.isNotEmpty()) {
                return if (varVoices.any { it.installed }) {
                    TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
                } else {
                    TextToSpeech.LANG_MISSING_DATA
                }
            }
        }

        return if (countryVoices.any { it.installed }) {
            TextToSpeech.LANG_COUNTRY_AVAILABLE
        } else {
            TextToSpeech.LANG_MISSING_DATA
        }
    }

    fun selectDefaultVoiceName(
        voices: List<AdvertisedVoice>,
        lang: String?,
        country: String?,
        variant: String?,
        preferredVoiceName: String?,
    ): String? {
        val cleanLang = lang?.trim().orEmpty()
        if (cleanLang.isEmpty()) return null
        val langVoices = voices.filter { matchesLanguage(it.locale, cleanLang) }
        if (langVoices.isEmpty()) return null

        val cleanCountry = country?.trim().orEmpty()
        val cleanVariant = variant?.trim().orEmpty()
        val preferredStar = MlKitVoiceRepository.extractStarToken(preferredVoiceName)

        val best = langVoices.maxWithOrNull(
            compareBy<AdvertisedVoice>(
                { it.installed },
                {
                    preferredVoiceName != null && (
                        it.name.equals(preferredVoiceName, ignoreCase = true) ||
                            (preferredStar != null && MlKitVoiceRepository.extractStarToken(it.name) == preferredStar)
                        )
                },
                { cleanCountry.isNotEmpty() && matchesCountry(it.locale, cleanCountry) },
                { cleanVariant.isNotEmpty() && it.locale.variant.equals(cleanVariant, ignoreCase = true) },
            ),
        )
        return best?.name
    }

    fun formatIso3VoiceTag(locale: Locale): String {
        val isoLang = runCatching { locale.isO3Language }.getOrDefault("").ifBlank { locale.language }
        val isoCountry = runCatching { locale.isO3Country }.getOrDefault("").ifBlank { locale.country }
        val variant = locale.variant
        return buildList {
            if (isoLang.isNotBlank()) add(isoLang)
            if (isoCountry.isNotBlank()) add(isoCountry)
            if (isoCountry.isNotBlank() && variant.isNotBlank()) add(variant)
        }.joinToString("-")
    }

    fun partitionCheckVoiceData(
        voices: List<AdvertisedVoice>,
        requestedVoiceTags: List<String>?,
    ): Pair<ArrayList<String>, ArrayList<String>> {
        val available = LinkedHashSet<String>()
        val unavailable = LinkedHashSet<String>()

        val byTag = voices.groupBy { formatIso3VoiceTag(it.locale) }
        if (!requestedVoiceTags.isNullOrEmpty()) {
            for (tag in requestedVoiceTags) {
                val parts = tag.split('-')
                val lang = parts.getOrNull(0).orEmpty()
                val country = parts.getOrNull(1).orEmpty()
                val variant = parts.getOrNull(2).orEmpty()
                val status = resolveLanguageAvailability(voices, lang, country, variant)
                if (status >= TextToSpeech.LANG_AVAILABLE) {
                    available += tag
                } else {
                    unavailable += tag
                }
            }
        } else {
            for ((tag, group) in byTag) {
                if (tag.isBlank()) continue
                if (group.any { it.installed }) {
                    available += tag
                } else {
                    unavailable += tag
                }
            }
            if (available.isEmpty() && unavailable.isEmpty()) {
                unavailable += "eng-USA"
            }
        }

        return ArrayList(available) to ArrayList(unavailable)
    }

    fun sampleTextForLanguage(lang: String?): String? {
        val clean = lang?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            clean.isEmpty() || clean == "en" || clean == "eng" ->
                "This is an example of on-device speech synthesis powered by Gemini Nano."
            clean == "es" || clean == "spa" ->
                "Este es un ejemplo de síntesis de voz en el dispositivo con Gemini Nano."
            clean == "fr" || clean == "fra" || clean == "fre" ->
                "Ceci est un exemple de synthèse vocale sur l'appareil propulsée par Gemini Nano."
            clean == "de" || clean == "deu" || clean == "ger" ->
                "Dies ist ein Beispiel für die Sprachsynthese auf dem Gerät mit Gemini Nano."
            clean == "ja" || clean == "jpn" ->
                "これは Gemini Nano を搭載したデバイス上の音声合成の例です。"
            clean == "ko" || clean == "kor" ->
                "이것은 Gemini Nano로 구동되는 온디바이스 음성 합성 예시입니다."
            else -> null
        }
    }
}
