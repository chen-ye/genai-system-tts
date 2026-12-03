package io.github.chenye.genaitts.ui

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.chenye.genaitts.R
import io.github.chenye.genaitts.storage.TtsSettingsSnapshot
import io.github.chenye.genaitts.tts.MlKitVoiceRepository
import io.github.chenye.genaitts.tts.VoiceAvailability

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsSheet(
    uiState: GenAiTtsUiState,
    settings: TtsSettingsSnapshot,
    onRefresh: () -> Unit,
    onCopyDiagnostics: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val pkg = uiState.packageDiagnostics

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Engine Diagnostics",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onRefresh,
                    enabled = !uiState.isLoading,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_refresh),
                        contentDescription = "Refresh diagnostics",
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = "Close diagnostics",
                    )
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "ML Kit GenAI TTS",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        StatusPill(
                            label = when (uiState.overallAvailability) {
                                VoiceAvailability.AVAILABLE -> "Ready"
                                VoiceAvailability.DOWNLOADABLE -> "Download needed"
                                VoiceAvailability.DOWNLOADING -> "Downloading"
                                VoiceAvailability.UNAVAILABLE -> "Unavailable"
                            },
                            tone = when (uiState.overallAvailability) {
                                VoiceAvailability.AVAILABLE -> StatusPillTone.PRIMARY
                                VoiceAvailability.DOWNLOADABLE -> StatusPillTone.TERTIARY
                                VoiceAvailability.DOWNLOADING -> StatusPillTone.SECONDARY
                                VoiceAvailability.UNAVAILABLE -> StatusPillTone.ERROR
                            },
                        )
                    }
                    Text(
                        text = uiState.diagnosticDetail?.takeIf { it.isNotBlank() }
                            ?: "Matched locale ${uiState.matchedLocaleTag} · ${uiState.discoveredVoices.size} supported voices reported",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Required System Packages",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )

                    PackageDiagnosticRow(
                        packageName = MlKitVoiceRepository.GOOGLE_TTS_PACKAGE,
                        detail = when {
                            pkg == null -> "Not checked yet"
                            !pkg.googleTtsInstalled -> "Not installed (requires >= ${MlKitVoiceRepository.MIN_GOOGLE_TTS_VERSION_CODE})"
                            pkg.googleTtsMeetsMinimum ->
                                "Version ${pkg.googleTtsVersionName ?: "?"} (code ${pkg.googleTtsVersionCode}, >= ${MlKitVoiceRepository.MIN_GOOGLE_TTS_VERSION_CODE})"
                            else ->
                                "Version ${pkg.googleTtsVersionName ?: "?"} (code ${pkg.googleTtsVersionCode}, requires >= ${MlKitVoiceRepository.MIN_GOOGLE_TTS_VERSION_CODE})"
                        },
                        pillLabel = when {
                            pkg == null -> "Checking"
                            pkg.googleTtsMeetsMinimum -> "OK"
                            pkg.googleTtsInstalled -> "Update needed"
                            else -> "Missing"
                        },
                        pillTone = when {
                            pkg == null -> StatusPillTone.NEUTRAL
                            pkg.googleTtsMeetsMinimum -> StatusPillTone.PRIMARY
                            else -> StatusPillTone.ERROR
                        },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    PackageDiagnosticRow(
                        packageName = MlKitVoiceRepository.AICORE_PACKAGE,
                        detail = when {
                            pkg == null -> "Not checked yet"
                            pkg.aiCoreInstalled ->
                                "Version ${pkg.aiCoreVersionName ?: "?"} (code ${pkg.aiCoreVersionCode})"
                            else -> "Not installed on this device"
                        },
                        pillLabel = when {
                            pkg == null -> "Checking"
                            pkg.aiCoreInstalled -> "Installed"
                            else -> "Missing"
                        },
                        pillTone = when {
                            pkg == null -> StatusPillTone.NEUTRAL
                            pkg.aiCoreInstalled -> StatusPillTone.PRIMARY
                            else -> StatusPillTone.ERROR
                        },
                    )
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Runtime & Binding",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Device: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "System default engine: ${uiState.systemEngineStatus.defaultEnginePackage ?: "unknown"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Local engine bind: ${if (uiState.localTtsReady) "Connected" else "Waiting"} · Locale: ${settings.defaultLocaleTag}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                val installedCount = uiState.localTtsVoices.count { it.installed }
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "tts.voices (${uiState.localTtsVoices.size})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        StatusPill(
                            label = if (uiState.localTtsVoices.isEmpty()) {
                                if (uiState.localTtsReady) "0 reported" else "Waiting"
                            } else {
                                "$installedCount ready"
                            },
                            tone = when {
                                installedCount > 0 -> StatusPillTone.PRIMARY
                                uiState.localTtsVoices.isNotEmpty() -> StatusPillTone.TERTIARY
                                else -> StatusPillTone.NEUTRAL
                            },
                        )
                    }
                    if (uiState.localTtsVoices.isEmpty()) {
                        Text(
                            text = if (uiState.localTtsReady) {
                                "No voices returned by TextToSpeech.getVoices()."
                            } else {
                                "Waiting for local TextToSpeech engine bind."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        for (voice in uiState.localTtsVoices) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${voice.name} · ${voice.localeTag}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (voice.installed) "Ready" else "Missing",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (voice.installed) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                }
            }

            FilledTonalButton(
                onClick = onCopyDiagnostics,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_content_copy),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Copy Diagnostics")
            }
        }
    }
}

@Composable
private fun PackageDiagnosticRow(
    packageName: String,
    detail: String,
    pillLabel: String,
    pillTone: StatusPillTone,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = packageName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        StatusPill(
            label = pillLabel,
            tone = pillTone,
        )
    }
}
