package io.github.chenye.genaitts.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.chenye.genaitts.R
import io.github.chenye.genaitts.tts.VoiceAvailability

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SystemStatusCard(
    uiState: GenAiTtsUiState,
    installMode: Boolean,
    onOpenSystemTtsSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onFinishInstall: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isActiveDefault = uiState.systemEngineStatus.isActiveDefault
    val mlKitTitle = when {
        uiState.isLoading -> "Checking ML Kit GenAI voices…"
        uiState.overallAvailability == VoiceAvailability.AVAILABLE -> "ML Kit GenAI voices ready"
        uiState.overallAvailability == VoiceAvailability.DOWNLOADABLE -> "ML Kit voice model download needed"
        uiState.overallAvailability == VoiceAvailability.DOWNLOADING -> "Downloading ML Kit voice model…"
        else -> "ML Kit GenAI unavailable on this device"
    }
    val mlKitTone = when {
        uiState.isLoading -> StatusPillTone.NEUTRAL
        uiState.overallAvailability == VoiceAvailability.AVAILABLE -> StatusPillTone.PRIMARY
        uiState.overallAvailability == VoiceAvailability.DOWNLOADABLE -> StatusPillTone.TERTIARY
        uiState.overallAvailability == VoiceAvailability.DOWNLOADING -> StatusPillTone.SECONDARY
        else -> StatusPillTone.ERROR
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painter = painterResource(
                            if (isActiveDefault) R.drawable.ic_check_circle else R.drawable.ic_graphic_eq,
                        ),
                        contentDescription = null,
                        tint = if (isActiveDefault) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "System TTS Status",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                StatusPill(
                    label = if (isActiveDefault) "Active System Engine" else "Not Default Engine",
                    tone = if (isActiveDefault) StatusPillTone.PRIMARY else StatusPillTone.NEUTRAL,
                    liveRegion = true,
                )
            }

            Text(
                text = if (isActiveDefault) {
                    "GenAI System TTS is selected as Android's preferred speech engine across apps."
                } else {
                    val currentEngine = uiState.systemEngineStatus.defaultEnginePackage
                    if (currentEngine != null) {
                        "Current system default is $currentEngine. Switch to GenAI System TTS in Android settings."
                    } else {
                        "Select GenAI System TTS as your preferred engine in Android settings to route system speech here."
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Surface(
                color = if (mlKitTone == StatusPillTone.ERROR) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                contentColor = if (mlKitTone == StatusPillTone.ERROR) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = mlKitTitle,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = when {
                            !uiState.lastDownloadMessage.isNullOrBlank() -> uiState.lastDownloadMessage
                            !uiState.diagnosticDetail.isNullOrBlank() -> uiState.diagnosticDetail
                            else -> "On-device synthesis via com.google.android.tts"
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (mlKitTone == StatusPillTone.ERROR) {
                                MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (uiState.needsDiagnosticsAttention) {
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(
                            onClick = onOpenDiagnostics,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("Details")
                        }
                    }
                }
            }

            if (isActiveDefault) {
                FilledTonalButton(
                    onClick = onOpenSystemTtsSettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_open_in_new),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Open System TTS Settings")
                }
            } else {
                Button(
                    onClick = onOpenSystemTtsSettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_open_in_new),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Open System TTS Settings")
                }
            }

            if (installMode) {
                FilledTonalButton(
                    onClick = onFinishInstall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_check),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Done Installing Voices")
                }
            }
        }
    }
}
