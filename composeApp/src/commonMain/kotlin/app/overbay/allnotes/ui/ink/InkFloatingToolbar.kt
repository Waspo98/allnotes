package app.overbay.allnotes.ui.ink

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkEraserMode
import app.overbay.allnotes.model.InkToolId
import app.overbay.allnotes.ui.theme.AllNotesIcons
import app.overbay.allnotes.ui.theme.AllNotesInkIcons
import app.overbay.allnotes.ui.theme.AllNotesMotion
import app.overbay.allnotes.ui.workspace.WorkspaceAction
import kotlin.math.roundToInt

/**
 * Material 3 Expressive floating ink toolbar pill.
 * Houses the 5 brush tools (`pen`, `ballpoint`, `pencil`, `highlighter`, `eraser`), an expandable
 * color/width/eraser-mode popover, optional annotation visibility/clear controls, and Done button.
 */
@Composable
fun InkFloatingToolbar(
    inkState: InkToolState,
    canUndo: Boolean,
    canRedo: Boolean,
    showAnnotationControls: Boolean,
    hasAnnotations: Boolean,
    onAction: (WorkspaceAction) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val isDark = colorScheme.background.luminance() < 0.5f
    var optionsExpanded by remember { mutableStateOf(false) }

    val effectiveTool = inkState.effectiveTool
    val activeColor = InkColorPalette.resolve(inkState.activeColor, isDark)

    Column(
        modifier = modifier.widthIn(max = 520.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AnimatedVisibility(
            visible = optionsExpanded,
            enter = fadeIn(AllNotesMotion.effectsFast()) + expandVertically(AllNotesMotion.spatialFast()),
            exit = fadeOut(AllNotesMotion.effectsFast()) + shrinkVertically(AllNotesMotion.spatialFast())
        ) {
            InkToolOptionsPopover(
                inkState = inkState,
                isDark = isDark,
                onAction = onAction
            )
        }

        Surface(
            color = colorScheme.surfaceContainerHigh,
            contentColor = colorScheme.onSurface,
            shape = CircleShape,
            shadowElevation = 6.dp,
            border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = 0.55f))
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 52.dp)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                InkToolId.entries.forEach { tool ->
                    val selected = effectiveTool == tool
                    InkToolButton(
                        tool = tool,
                        selected = selected,
                        accentTint = if (tool.isEraser) colorScheme.error else activeColor,
                        onClick = {
                            if (selected) {
                                optionsExpanded = !optionsExpanded
                            } else {
                                onAction(WorkspaceAction.SelectInkTool(tool))
                            }
                        }
                    )
                }

                VerticalDivider(
                    modifier = Modifier
                        .height(22.dp)
                        .padding(horizontal = 4.dp),
                    color = colorScheme.outlineVariant.copy(alpha = 0.45f)
                )

                // Color & Size popover trigger dot
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(
                            if (optionsExpanded) colorScheme.secondaryContainer else colorScheme.surfaceContainer
                        )
                        .clickable { optionsExpanded = !optionsExpanded },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(activeColor)
                            .border(1.5.dp, colorScheme.outlineVariant, CircleShape)
                    )
                }

                if (showAnnotationControls) {
                    IconButton(
                        onClick = { onAction(WorkspaceAction.ToggleAnnotationsVisibility) },
                        modifier = Modifier.size(38.dp)
                    ) {
                        Icon(
                            imageVector = if (inkState.areAnnotationsVisible) AllNotesInkIcons.VisibilityOn else AllNotesInkIcons.VisibilityOff,
                            contentDescription = if (inkState.areAnnotationsVisible) "Hide annotations" else "Show annotations",
                            tint = if (inkState.areAnnotationsVisible) colorScheme.onSurfaceVariant else colorScheme.primary,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    if (hasAnnotations) {
                        IconButton(
                            onClick = { onAction(WorkspaceAction.ClearPageAnnotations) },
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = AllNotesIcons.Delete,
                                contentDescription = "Clear page annotations",
                                tint = colorScheme.error,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                } else {
                    IconButton(
                        onClick = { onAction(WorkspaceAction.Undo) },
                        enabled = canUndo,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            AllNotesIcons.Undo,
                            contentDescription = "Undo stroke",
                            tint = if (canUndo) colorScheme.onSurfaceVariant else colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = { onAction(WorkspaceAction.Redo) },
                        enabled = canRedo,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            AllNotesIcons.Redo,
                            contentDescription = "Redo stroke",
                            tint = if (canRedo) colorScheme.onSurfaceVariant else colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                IconButton(
                    onClick = {
                        optionsExpanded = false
                        onDone()
                    },
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        imageVector = AllNotesIcons.Check,
                        contentDescription = "Done drawing",
                        tint = colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun InkToolButton(
    tool: InkToolId,
    selected: Boolean,
    accentTint: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    val bg by animateColorAsState(
        targetValue = if (selected) colorScheme.primaryContainer else colorScheme.surfaceContainerHigh,
        animationSpec = AllNotesMotion.effectsFast(),
        label = "InkToolBg"
    )
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = iconForTool(tool),
            contentDescription = tool.label,
            tint = if (selected) accentTint else colorScheme.onSurfaceVariant,
            modifier = Modifier.size(19.dp)
        )
    }
}

@Composable
private fun InkToolOptionsPopover(
    inkState: InkToolState,
    isDark: Boolean,
    onAction: (WorkspaceAction) -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    val tool = inkState.effectiveTool
    val widthDp = inkState.widthDpFor(tool)

    Surface(
        color = colorScheme.surfaceContainerHigh,
        contentColor = colorScheme.onSurface,
        shape = MaterialTheme.shapes.large,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (tool.isEraser) {
                Text(
                    text = "Eraser Mode",
                    style = MaterialTheme.typography.labelMedium,
                    color = colorScheme.onSurfaceVariant
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    InkEraserMode.entries.forEachIndexed { idx, mode ->
                        SegmentedButton(
                            selected = inkState.eraserMode == mode,
                            onClick = { onAction(WorkspaceAction.SetInkEraserMode(mode)) },
                            shape = SegmentedButtonDefaults.itemShape(idx, InkEraserMode.entries.size)
                        ) {
                            Text(mode.label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    InkColorToken.entries.forEach { token ->
                        val swatchColor = InkColorPalette.resolve(token, isDark)
                        val isSelected = inkState.activeColor == token
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .border(
                                    width = if (isSelected) 2.5.dp else 1.dp,
                                    color = if (isSelected) colorScheme.primary else colorScheme.outlineVariant,
                                    shape = CircleShape
                                )
                                .padding(3.dp)
                                .clip(CircleShape)
                                .background(swatchColor)
                                .clickable { onAction(WorkspaceAction.SelectInkColor(token)) }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${tool.label} · ${widthDp.roundToInt()}pt",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(108.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Slider(
                    value = widthDp,
                    onValueChange = { onAction(WorkspaceAction.SetInkToolWidth(tool, it)) },
                    valueRange = tool.minWidthDp..tool.maxWidthDp,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

private fun iconForTool(tool: InkToolId): ImageVector = when (tool) {
    InkToolId.PEN -> AllNotesInkIcons.PenNib
    InkToolId.BALLPOINT -> AllNotesInkIcons.Ballpoint
    InkToolId.PENCIL -> AllNotesInkIcons.Pencil
    InkToolId.HIGHLIGHTER -> AllNotesInkIcons.HighlighterMarker
    InkToolId.ERASER -> AllNotesInkIcons.Eraser
}
