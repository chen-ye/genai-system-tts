package io.github.chenye.genaitts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

enum class StatusPillTone {
    PRIMARY,
    SECONDARY,
    TERTIARY,
    ERROR,
    NEUTRAL,
    ON_PRIMARY_CONTAINER,
}

private data class StatusPillColors(
    val containerColor: Color,
    val contentColor: Color,
    val dotColor: Color,
)

@Composable
fun StatusPill(
    label: String,
    tone: StatusPillTone,
    modifier: Modifier = Modifier,
    liveRegion: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val colors = when (tone) {
        StatusPillTone.PRIMARY -> StatusPillColors(
            containerColor = scheme.primaryContainer,
            contentColor = scheme.onPrimaryContainer,
            dotColor = scheme.primary,
        )
        StatusPillTone.SECONDARY -> StatusPillColors(
            containerColor = scheme.secondaryContainer,
            contentColor = scheme.onSecondaryContainer,
            dotColor = scheme.secondary,
        )
        StatusPillTone.TERTIARY -> StatusPillColors(
            containerColor = scheme.tertiaryContainer,
            contentColor = scheme.onTertiaryContainer,
            dotColor = scheme.tertiary,
        )
        StatusPillTone.ERROR -> StatusPillColors(
            containerColor = scheme.errorContainer,
            contentColor = scheme.onErrorContainer,
            dotColor = scheme.error,
        )
        StatusPillTone.NEUTRAL -> StatusPillColors(
            containerColor = scheme.surfaceContainerHighest,
            contentColor = scheme.onSurfaceVariant,
            dotColor = scheme.outline,
        )
        StatusPillTone.ON_PRIMARY_CONTAINER -> StatusPillColors(
            containerColor = scheme.primary,
            contentColor = scheme.onPrimary,
            dotColor = scheme.onPrimary,
        )
    }

    val semanticModifier = modifier.semantics(mergeDescendants = true) {
        if (liveRegion) {
            this.liveRegion = LiveRegionMode.Polite
        }
    }

    Surface(
        color = colors.containerColor,
        contentColor = colors.contentColor,
        shape = RoundedCornerShape(50),
        modifier = semanticModifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(colors.dotColor, CircleShape),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
