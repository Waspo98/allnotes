package app.overbay.allnotes.ui.ink

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.overbay.allnotes.ui.theme.AllNotesIcons
import app.overbay.allnotes.ui.theme.AllNotesInkIcons
import app.overbay.allnotes.ui.workspace.WorkspaceInkController
import kotlin.math.roundToInt

/**
 * Compact `-` / value / `+` stepper controlling ruled, grid, or dotted paper spacing in dp
 * for inline [app.overbay.allnotes.model.DocumentBlock.Drawing] blocks and [FullScreenDrawingDialog].
 */
@Composable
internal fun DrawingSpacingStepper(
    spacingDp: Float,
    onSpacingChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val canDecrease = spacingDp > WorkspaceInkController.MIN_DRAWING_SPACING_DP + 0.1f
    val canIncrease = spacingDp < WorkspaceInkController.MAX_DRAWING_SPACING_DP - 0.1f
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = { onSpacingChange(spacingDp - WorkspaceInkController.DRAWING_SPACING_STEP_DP) },
            enabled = canDecrease,
            modifier = Modifier.size(28.dp)
        ) {
            Icon(
                imageVector = AllNotesInkIcons.Minus,
                contentDescription = "Decrease line spacing",
                tint = if (canDecrease) colorScheme.onSurfaceVariant else colorScheme.onSurfaceVariant.copy(alpha = 0.32f),
                modifier = Modifier.size(14.dp)
            )
        }
        Text(
            text = "${spacingDp.roundToInt()}",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 2.dp)
        )
        IconButton(
            onClick = { onSpacingChange(spacingDp + WorkspaceInkController.DRAWING_SPACING_STEP_DP) },
            enabled = canIncrease,
            modifier = Modifier.size(28.dp)
        ) {
            Icon(
                imageVector = AllNotesIcons.Add,
                contentDescription = "Increase line spacing",
                tint = if (canIncrease) colorScheme.onSurfaceVariant else colorScheme.onSurfaceVariant.copy(alpha = 0.32f),
                modifier = Modifier.size(14.dp)
            )
        }
    }
}
