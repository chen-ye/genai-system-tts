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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.chenye.genaitts.R
import io.github.chenye.genaitts.storage.TtsSettingsSnapshot
import io.github.chenye.genaitts.tts.GenAiVoiceDescriptor
import io.github.chenye.genaitts.tts.VoiceAvailability

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoicePickerCard(
    uiState: GenAiTtsUiState,
    settings: TtsSettingsSnapshot,
    voices: List<GenAiVoiceDescriptor>,
    onSelectLocale: (String) -> Unit,
    onSelectVoice: (String) -> Unit,
    onDownloadVoice: (GenAiVoiceDescriptor) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeLocaleTag = settings.defaultLocaleTag
    val isPresetLocale = remember(activeLocaleTag) {
        GenAiTtsUiState.PRESET_LOCALES.any { it.tag.equals(activeLocaleTag, ignoreCase = true) }
    }
    var showCustomLocaleInput by remember { mutableStateOf(false) }
    var customLocaleInput by remember(activeLocaleTag) { mutableStateOf(activeLocaleTag) }

    val readyCount = remember(voices) {
        voices.count { it.availability == VoiceAvailability.AVAILABLE }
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Voices & Downloads",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (readyCount > 0) {
                            "$readyCount of ${voices.size} voices ready on device"
                        } else {
                            "${voices.size} Gemini Nano star profiles"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Voice locale",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (option in GenAiTtsUiState.PRESET_LOCALES) {
                        val selected = activeLocaleTag.equals(option.tag, ignoreCase = true)
                        FilterChip(
                            selected = selected,
                            onClick = {
                                showCustomLocaleInput = false
                                onSelectLocale(option.tag)
                            },
                            label = { Text(option.label) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                    FilterChip(
                        selected = !isPresetLocale || showCustomLocaleInput,
                        onClick = { showCustomLocaleInput = !showCustomLocaleInput },
                        label = {
                            Text(if (!isPresetLocale) activeLocaleTag else "Custom")
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }

                if (showCustomLocaleInput) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = customLocaleInput,
                            onValueChange = { customLocaleInput = it },
                            label = { Text("BCP-47 locale tag") },
                            placeholder = { Text("e.g. en-AU") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        )
                        FilledTonalButton(
                            onClick = {
                                onSelectLocale(customLocaleInput)
                                showCustomLocaleInput = false
                            },
                            enabled = customLocaleInput.isNotBlank(),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("Apply")
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (voice in voices) {
                    val isSelected = settings.selectedVoiceName.equals(voice.name, ignoreCase = true)
                    val availability = uiState.effectiveAvailability(voice)
                    val activeDownloadForVoice = uiState.activeDownload
                        ?.takeIf { it.voiceName.equals(voice.name, ignoreCase = true) }

                    VoiceOptionRow(
                        voice = voice,
                        availability = availability,
                        isSelected = isSelected,
                        downloadProgress = activeDownloadForVoice,
                        downloadEnabled = uiState.activeDownload == null,
                        onSelect = { onSelectVoice(voice.name) },
                        onDownload = { onDownloadVoice(voice) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceOptionRow(
    voice: GenAiVoiceDescriptor,
    availability: VoiceAvailability,
    isSelected: Boolean,
    downloadProgress: VoiceDownloadProgress?,
    downloadEnabled: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
) {
    val statusLabel = when (availability) {
        VoiceAvailability.AVAILABLE -> "Ready"
        VoiceAvailability.DOWNLOADABLE -> "Download needed"
        VoiceAvailability.DOWNLOADING -> "Downloading"
        VoiceAvailability.UNAVAILABLE -> "Unavailable"
    }
    val statusTone = when (availability) {
        VoiceAvailability.AVAILABLE -> if (isSelected) {
            StatusPillTone.ON_PRIMARY_CONTAINER
        } else {
            StatusPillTone.PRIMARY
        }
        VoiceAvailability.DOWNLOADABLE -> StatusPillTone.TERTIARY
        VoiceAvailability.DOWNLOADING -> StatusPillTone.SECONDARY
        VoiceAvailability.UNAVAILABLE -> StatusPillTone.NEUTRAL
    }

    val containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val titleColor = if (isSelected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val subtitleColor = if (isSelected) {
        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .selectable(
                selected = isSelected,
                role = Role.RadioButton,
                onClick = onSelect,
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = voice.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = titleColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        StatusPill(
                            label = statusLabel,
                            tone = statusTone,
                        )
                    }
                    if (voice.description.isNotBlank()) {
                        Text(
                            text = voice.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = subtitleColor,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                when (availability) {
                    VoiceAvailability.DOWNLOADABLE -> {
                        Spacer(modifier = Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onDownload,
                            enabled = downloadEnabled,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_download),
                                contentDescription = "Download ${voice.name}",
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Get")
                        }
                    }
                    VoiceAvailability.DOWNLOADING -> {
                        Spacer(modifier = Modifier.width(12.dp))
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                    else -> {
                        if (isSelected) {
                            Spacer(modifier = Modifier.width(12.dp))
                            Icon(
                                painter = painterResource(R.drawable.ic_check),
                                contentDescription = "Selected voice",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }

            if (downloadProgress != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val fraction = downloadProgress.progressFraction
                    if (fraction != null) {
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (downloadProgress.statusText.isNotBlank()) {
                        Text(
                            text = downloadProgress.statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = subtitleColor,
                        )
                    }
                }
            }
        }
    }
}
