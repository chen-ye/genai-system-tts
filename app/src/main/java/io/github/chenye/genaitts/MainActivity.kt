package io.github.chenye.genaitts

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.github.chenye.genaitts.storage.TtsPreferences
import io.github.chenye.genaitts.tts.GenAiVoiceDescriptor
import io.github.chenye.genaitts.tts.MlKitVoiceRepository
import io.github.chenye.genaitts.tts.VoiceAvailability
import io.github.chenye.genaitts.tts.VoiceCatalog
import io.github.chenye.genaitts.tts.VoiceCatalogSnapshotStore
import io.github.chenye.genaitts.tts.VoiceDownloadEvent
import io.github.chenye.genaitts.ui.DiagnosticsSheet
import io.github.chenye.genaitts.ui.GenAiTtsUiState
import io.github.chenye.genaitts.ui.LocalTtsVoiceSnapshot
import io.github.chenye.genaitts.ui.SystemStatusCard
import io.github.chenye.genaitts.ui.SystemTtsEngineStatus
import io.github.chenye.genaitts.ui.VoiceDownloadProgress
import io.github.chenye.genaitts.ui.VoicePickerCard
import io.github.chenye.genaitts.ui.VoicePreviewCard
import io.github.chenye.genaitts.ui.buildDiagnosticsReport
import io.github.chenye.genaitts.ui.formatByteCount
import io.github.chenye.genaitts.ui.resolveSystemEngineStatus
import io.github.chenye.genaitts.ui.theme.GenAiSystemTtsTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val installMode = intent?.getBooleanExtra(EXTRA_INSTALL_MODE, false) == true
        val preferences = TtsPreferences.getInstance(applicationContext)

        setContent {
            GenAiSystemTtsTheme {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    GenAiTtsScreen(
                        preferences = preferences,
                        installMode = installMode,
                        onFinishInstall = {
                            setResult(Activity.RESULT_OK)
                            finish()
                        },
                    )
                }
            }
        }
    }

    companion object {
        const val EXTRA_INSTALL_MODE = "io.github.chenye.genaitts.EXTRA_INSTALL_MODE"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GenAiTtsScreen(
    preferences: TtsPreferences,
    installMode: Boolean,
    onFinishInstall: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val settings by preferences.settings.collectAsState()

    val repository = remember(context) { MlKitVoiceRepository(context.applicationContext) }
    DisposableEffect(repository) {
        onDispose { repository.close() }
    }

    var uiState by remember {
        mutableStateOf(
            GenAiTtsUiState(
                packageDiagnostics = MlKitVoiceRepository.inspectPackageDiagnostics(context.applicationContext),
                systemEngineStatus = queryDefaultSystemTtsEngine(context.applicationContext, null),
            ),
        )
    }

    var localTts by remember { mutableStateOf<TextToSpeech?>(null) }

    fun refreshSystemEngineStatus(tts: TextToSpeech? = localTts) {
        val status = queryDefaultSystemTtsEngine(context.applicationContext, tts)
        val voices = queryLocalTtsVoices(tts)
        uiState = uiState.copy(
            systemEngineStatus = status,
            localTtsVoices = voices.ifEmpty { uiState.localTtsVoices },
        )
    }

    DisposableEffect(context) {
        lateinit var instance: TextToSpeech
        instance = TextToSpeech(
            context.applicationContext,
            { status ->
                scope.launch(Dispatchers.Main) {
                    val ready = status == TextToSpeech.SUCCESS
                    uiState = uiState.copy(
                        localTtsReady = ready,
                        systemEngineStatus = queryDefaultSystemTtsEngine(context.applicationContext, instance),
                        localTtsVoices = if (ready) queryLocalTtsVoices(instance) else emptyList(),
                        ttsStatusMessage = if (ready) {
                            null
                        } else {
                            "Local TTS engine init failed (code=$status)"
                        },
                    )
                }
            },
            GenAiTtsUiState.ENGINE_PACKAGE,
        )
        instance.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    scope.launch(Dispatchers.Main) {
                        uiState = uiState.copy(isSpeaking = true, ttsStatusMessage = null)
                    }
                }

                override fun onDone(utteranceId: String?) {
                    scope.launch(Dispatchers.Main) {
                        uiState = uiState.copy(isSpeaking = false)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    scope.launch(Dispatchers.Main) {
                        uiState = uiState.copy(
                            isSpeaking = false,
                            ttsStatusMessage = "Synthesis failed",
                        )
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    scope.launch(Dispatchers.Main) {
                        val message = if (errorCode == TextToSpeech.ERROR_NOT_INSTALLED_YET) {
                            "Selected voice model is not installed yet"
                        } else {
                            "Synthesis failed (code=$errorCode)"
                        }
                        uiState = uiState.copy(
                            isSpeaking = false,
                            ttsStatusMessage = message,
                        )
                    }
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    scope.launch(Dispatchers.Main) {
                        uiState = uiState.copy(isSpeaking = false)
                    }
                }
            },
        )
        localTts = instance
        onDispose {
            runCatching { instance.stop() }.let { }
            runCatching { instance.shutdown() }.let { }
            localTts = null
        }
    }

    val lifecycleOwner = context as? LifecycleOwner
    DisposableEffect(lifecycleOwner) {
        if (lifecycleOwner == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    refreshSystemEngineStatus()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }
    }

    fun showMessage(message: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    fun refreshVoices() {
        scope.launch {
            val packages = MlKitVoiceRepository.inspectPackageDiagnostics(context.applicationContext)
            uiState = uiState.copy(
                isLoading = true,
                packageDiagnostics = packages,
                systemEngineStatus = queryDefaultSystemTtsEngine(context.applicationContext, localTts),
            )
            val preferredLocale = settings.resolveDefaultLocale()
            val result = repository.discoverVoices(preferredLocale)
            val advertised = VoiceCatalog.buildAdvertisedVoices(
                mlKitVoices = result.voices,
                googleCandidates = emptyList(),
                defaultLocale = preferredLocale,
            )
            VoiceCatalogSnapshotStore.update(advertised, preferences)
            if (settings.selectedVoiceName == null) {
                result.voices.firstOrNull { it.availability == VoiceAvailability.AVAILABLE }?.let {
                    preferences.setSelectedVoiceName(it.name)
                }
            }
            uiState = uiState.copy(
                isLoading = false,
                overallAvailability = result.overallAvailability,
                matchedLocaleTag = result.matchedLocale.toLanguageTag().ifBlank { settings.defaultLocaleTag },
                diagnosticDetail = result.diagnosticDetail,
                packageDiagnostics = MlKitVoiceRepository.inspectPackageDiagnostics(context.applicationContext),
                discoveredVoices = result.voices,
                localTtsVoices = queryLocalTtsVoices(localTts).ifEmpty { uiState.localTtsVoices },
            )
        }
    }

    fun downloadVoice(voice: GenAiVoiceDescriptor) {
        if (uiState.activeDownload != null) return
        scope.launch {
            uiState = uiState.copy(
                activeDownload = VoiceDownloadProgress(
                    voiceName = voice.name,
                    statusText = "Starting download for ${voice.name}…",
                ),
                lastDownloadMessage = null,
            )
            var totalBytes = 0L
            repository.downloadVoice(voice.name, settings.resolveDefaultLocale())
                .collect { event ->
                    when (event) {
                        is VoiceDownloadEvent.Started -> {
                            totalBytes = event.bytesToDownload
                            val sizeLabel = if (totalBytes > 0L) " (${formatByteCount(totalBytes)})" else ""
                            uiState = uiState.copy(
                                activeDownload = VoiceDownloadProgress(
                                    voiceName = voice.name,
                                    bytesDownloaded = 0L,
                                    totalBytes = totalBytes,
                                    statusText = "Downloading ${voice.name}$sizeLabel…",
                                ),
                            )
                        }
                        is VoiceDownloadEvent.Progress -> {
                            val downloaded = event.totalBytesDownloaded
                            val progressLabel = if (totalBytes > 0L) {
                                "${formatByteCount(downloaded)} / ${formatByteCount(totalBytes)}"
                            } else {
                                "Downloaded ${formatByteCount(downloaded)}"
                            }
                            uiState = uiState.copy(
                                activeDownload = VoiceDownloadProgress(
                                    voiceName = voice.name,
                                    bytesDownloaded = downloaded,
                                    totalBytes = totalBytes,
                                    statusText = progressLabel,
                                ),
                            )
                        }
                        is VoiceDownloadEvent.Completed -> {
                            preferences.setSelectedVoiceName(voice.name)
                            uiState = uiState.copy(
                                activeDownload = null,
                                lastDownloadMessage = "${voice.name} download complete",
                            )
                            showMessage("${voice.name} ready")
                            refreshVoices()
                        }
                        is VoiceDownloadEvent.Failed -> {
                            uiState = uiState.copy(
                                activeDownload = null,
                                lastDownloadMessage = "Download failed: ${event.message}",
                            )
                            showMessage("Download failed: ${event.message}")
                        }
                    }
                }
        }
    }

    fun openSystemTtsSettings() {
        runCatching {
            context.startActivity(
                Intent("com.android.settings.TTS_SETTINGS").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }.onFailure {
            showMessage("Unable to open Android TTS settings")
        }
    }

    fun copyDiagnostics() {
        val report = buildDiagnosticsReport(
            state = uiState,
            settings = settings,
            deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}",
            apiLevel = Build.VERSION.SDK_INT,
        )
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("GenAI System TTS Diagnostics", report))
        showMessage("Copied diagnostics")
    }

    fun togglePreviewSpeech() {
        val tts = localTts ?: return
        if (uiState.isSpeaking) {
            tts.stop()
            uiState = uiState.copy(isSpeaking = false)
            return
        }
        uiState = uiState.copy(ttsStatusMessage = null)
        tts.setSpeechRate(uiState.speechRate)
        tts.setPitch(uiState.pitch)

        val selected = settings.selectedVoiceName
        if (!selected.isNullOrBlank()) {
            val matched = tts.voices?.firstOrNull {
                it.name.equals(selected, ignoreCase = true)
            }
            if (matched != null) {
                tts.voice = matched
            } else {
                tts.language = settings.resolveDefaultLocale()
            }
        } else {
            tts.language = settings.resolveDefaultLocale()
        }

        val result = tts.speak(
            uiState.previewText,
            TextToSpeech.QUEUE_FLUSH,
            null,
            UUID.randomUUID().toString(),
        )
        if (result != TextToSpeech.SUCCESS) {
            uiState = uiState.copy(
                isSpeaking = false,
                ttsStatusMessage = "Unable to start synthesis (code=$result)",
            )
        }
    }

    LaunchedEffect(settings.defaultLocaleTag) {
        refreshVoices()
    }

    val displayedVoices = remember(uiState.discoveredVoices, settings.defaultLocaleTag) {
        uiState.displayedVoices(settings.resolveDefaultLocale())
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (installMode) "Install GenAI Voices" else "GenAI System TTS",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                scrollBehavior = scrollBehavior,
                actions = {
                    IconButton(
                        onClick = { refreshVoices() },
                        enabled = !uiState.isLoading,
                    ) {
                        if (uiState.isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                painter = painterResource(R.drawable.ic_refresh),
                                contentDescription = "Refresh voices",
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            uiState = uiState.copy(
                                showDiagnosticsSheet = true,
                                localTtsVoices = queryLocalTtsVoices(localTts).ifEmpty { uiState.localTtsVoices },
                            )
                        },
                    ) {
                        Box(modifier = Modifier.size(24.dp)) {
                            Icon(
                                painter = painterResource(R.drawable.ic_info),
                                contentDescription = if (uiState.needsDiagnosticsAttention) {
                                    "Diagnostics (attention needed)"
                                } else {
                                    "Diagnostics"
                                },
                                modifier = Modifier.align(Alignment.Center),
                            )
                            if (uiState.needsDiagnosticsAttention) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .align(Alignment.TopEnd)
                                        .background(MaterialTheme.colorScheme.error, CircleShape),
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            val isWideLayout = maxWidth >= 600.dp || (maxWidth >= 540.dp && maxWidth > maxHeight)

            if (isWideLayout) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Row(
                        modifier = Modifier
                            .widthIn(max = 1040.dp)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(0.95f)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SystemStatusCard(
                                uiState = uiState,
                                installMode = installMode,
                                onOpenSystemTtsSettings = ::openSystemTtsSettings,
                                onOpenDiagnostics = {
                                    uiState = uiState.copy(
                                        showDiagnosticsSheet = true,
                                        localTtsVoices = queryLocalTtsVoices(localTts).ifEmpty { uiState.localTtsVoices },
                                    )
                                },
                                onFinishInstall = onFinishInstall,
                            )
                            VoicePreviewCard(
                                uiState = uiState,
                                settings = settings,
                                onPreviewTextChange = { uiState = uiState.copy(previewText = it) },
                                onSpeechRateChange = { uiState = uiState.copy(speechRate = it) },
                                onPitchChange = { uiState = uiState.copy(pitch = it) },
                                onResetControls = {
                                    uiState = uiState.copy(
                                        speechRate = GenAiTtsUiState.DEFAULT_SPEECH_RATE,
                                        pitch = GenAiTtsUiState.DEFAULT_PITCH,
                                    )
                                },
                                onToggleSpeak = ::togglePreviewSpeech,
                                onToggleMultiSentenceProsody = { preferences.setMultiSentenceProsodyEnabled(it) },
                                onToggleFallback = { preferences.setAllowVoiceFallback(it) },
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                        }

                        Column(
                            modifier = Modifier
                                .weight(1.05f)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            VoicePickerCard(
                                uiState = uiState,
                                settings = settings,
                                voices = displayedVoices,
                                onSelectLocale = { tag ->
                                    val previousSample = VoiceCatalog.sampleTextForLanguage(
                                        settings.defaultLocaleTag.substringBefore('-'),
                                    )
                                    preferences.setDefaultLocaleTag(tag)
                                    val localeSample = VoiceCatalog.sampleTextForLanguage(tag.substringBefore('-'))
                                    if (
                                        localeSample != null &&
                                        (uiState.previewText == GenAiTtsUiState.DEFAULT_PREVIEW_TEXT ||
                                            uiState.previewText == previousSample)
                                    ) {
                                        uiState = uiState.copy(previewText = localeSample)
                                    }
                                    showMessage("Locale set to ${tag.trim().ifEmpty { TtsPreferences.DEFAULT_LOCALE_TAG }}")
                                },
                                onSelectVoice = { preferences.setSelectedVoiceName(it) },
                                onDownloadVoice = ::downloadVoice,
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 560.dp)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SystemStatusCard(
                            uiState = uiState,
                            installMode = installMode,
                            onOpenSystemTtsSettings = ::openSystemTtsSettings,
                            onOpenDiagnostics = {
                                uiState = uiState.copy(
                                    showDiagnosticsSheet = true,
                                    localTtsVoices = queryLocalTtsVoices(localTts).ifEmpty { uiState.localTtsVoices },
                                )
                            },
                            onFinishInstall = onFinishInstall,
                        )
                        VoicePickerCard(
                            uiState = uiState,
                            settings = settings,
                            voices = displayedVoices,
                            onSelectLocale = { tag ->
                                val previousSample = VoiceCatalog.sampleTextForLanguage(
                                    settings.defaultLocaleTag.substringBefore('-'),
                                )
                                preferences.setDefaultLocaleTag(tag)
                                val localeSample = VoiceCatalog.sampleTextForLanguage(tag.substringBefore('-'))
                                if (
                                    localeSample != null &&
                                    (uiState.previewText == GenAiTtsUiState.DEFAULT_PREVIEW_TEXT ||
                                        uiState.previewText == previousSample)
                                ) {
                                    uiState = uiState.copy(previewText = localeSample)
                                }
                                showMessage("Locale set to ${tag.trim().ifEmpty { TtsPreferences.DEFAULT_LOCALE_TAG }}")
                            },
                            onSelectVoice = { preferences.setSelectedVoiceName(it) },
                            onDownloadVoice = ::downloadVoice,
                        )
                        VoicePreviewCard(
                            uiState = uiState,
                            settings = settings,
                            onPreviewTextChange = { uiState = uiState.copy(previewText = it) },
                            onSpeechRateChange = { uiState = uiState.copy(speechRate = it) },
                            onPitchChange = { uiState = uiState.copy(pitch = it) },
                            onResetControls = {
                                uiState = uiState.copy(
                                    speechRate = GenAiTtsUiState.DEFAULT_SPEECH_RATE,
                                    pitch = GenAiTtsUiState.DEFAULT_PITCH,
                                )
                            },
                            onToggleSpeak = ::togglePreviewSpeech,
                            onToggleMultiSentenceProsody = { preferences.setMultiSentenceProsodyEnabled(it) },
                            onToggleFallback = { preferences.setAllowVoiceFallback(it) },
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                    }
                }
            }
        }
    }

    if (uiState.showDiagnosticsSheet) {
        DiagnosticsSheet(
            uiState = uiState,
            settings = settings,
            onRefresh = { refreshVoices() },
            onCopyDiagnostics = ::copyDiagnostics,
            onDismiss = { uiState = uiState.copy(showDiagnosticsSheet = false) },
        )
    }
}

private fun queryDefaultSystemTtsEngine(
    context: Context,
    tts: TextToSpeech?,
): SystemTtsEngineStatus {
    val fromSecure = runCatching {
        @Suppress("DEPRECATION")
        Settings.Secure.getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH)
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    val fromTts = runCatching { tts?.defaultEngine }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    return resolveSystemEngineStatus(
        defaultEnginePackage = fromSecure ?: fromTts,
        selfPackageName = context.packageName,
    )
}

private fun queryLocalTtsVoices(tts: TextToSpeech?): List<LocalTtsVoiceSnapshot> =
    runCatching {
        tts?.voices.orEmpty()
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .map { voice ->
                val features = voice.features ?: emptySet()
                LocalTtsVoiceSnapshot(
                    name = voice.name,
                    localeTag = voice.locale?.toLanguageTag() ?: "und",
                    installed = !features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED),
                    requiresNetwork = voice.isNetworkConnectionRequired,
                )
            }
    }.getOrDefault(emptyList())
