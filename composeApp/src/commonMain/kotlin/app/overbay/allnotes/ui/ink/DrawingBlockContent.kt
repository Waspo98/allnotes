package app.overbay.allnotes.ui.ink

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.model.DrawingBackgroundStyle
import app.overbay.allnotes.model.InkPointCodec
import app.overbay.allnotes.model.InkStroke
import app.overbay.allnotes.ui.theme.AllNotesIcons
import app.overbay.allnotes.ui.theme.AllNotesInkIcons
import app.overbay.allnotes.ui.theme.AllNotesMotion
import app.overbay.allnotes.ui.workspace.WorkspaceAction
import app.overbay.allnotes.ui.workspace.WorkspaceInkController
import kotlin.math.roundToInt
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Bounded inline drawing / sketch block that flows vertically inside any page.
 *
 * Features:
 * - Paper ruling templates (`Blank`, `Ruled`, `Grid`, `Dotted`).
 * - Instant stylus drawing (stylus activates low-latency front-buffered ink without mode switches,
 *   while fingers continue scrolling the page cleanly).
 * - Bottom drag-handle vertical height resize + automatic height expansion when strokes near the bottom.
 * - Full-screen focus modal button for distraction-free sketching.
 */
@OptIn(ExperimentalUuidApi::class)
@Composable
fun DrawingBlockContent(
    block: DocumentBlock.Drawing,
    isActive: Boolean,
    inkState: InkToolState,
    onAction: (WorkspaceAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val isDark = colorScheme.background.luminance() < 0.5f
    val density = LocalDensity.current

    var canvasWidthDp by remember { mutableFloatStateOf(360f) }
    var dragHeightDp by remember(block.id, block.heightDp) { mutableFloatStateOf(block.heightDp) }
    var templateMenuOpen by remember(block.id) { mutableStateOf(false) }

    val decodedStrokes = remember(block.strokes) {
        block.strokes.map { it to it.decodePoints() }
    }
    val lineColor = colorScheme.outlineVariant.copy(alpha = if (isDark) 0.35f else 0.50f)

    // Mount live front-buffered ink surface unless full-page Annotation Mode or Full-Screen Modal is active
    val mountLiveInkSurface = !inkState.isAnnotationOverlayActive && inkState.fullScreenDrawingBlockId != block.id
    val fingerDrawActiveHere = !inkState.shouldRejectFingerInk &&
        inkState.isInkToolbarVisible &&
        inkState.activeDrawingBlockId == block.id
    val stylusOnlySurface = !fingerDrawActiveHere

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = colorScheme.surfaceContainerLowest,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(
            width = if (isActive) 1.5.dp else 1.dp,
            color = if (isActive) colorScheme.primary.copy(alpha = 0.65f) else colorScheme.outlineVariant.copy(alpha = 0.55f)
        )
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(dragHeightDp.dp)
                    .onSizeChanged { sz ->
                        canvasWidthDp = with(density) { sz.width.toDp().value }.coerceAtLeast(120f)
                    }
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    with(InkBrushRenderer) {
                        drawPaperBackground(block.background, lineColor, block.backgroundSpacingDp)
                        for ((stroke, pts) in decodedStrokes) {
                            drawStroke(
                                stroke = stroke,
                                isDark = isDark,
                                contentWidthPx = size.width,
                                decodedPoints = pts
                            )
                        }
                    }
                }

                if (block.strokes.isEmpty()) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = AllNotesInkIcons.Stylus,
                            contentDescription = null,
                            tint = colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = when {
                                inkState.shouldRejectFingerInk -> "Write or sketch with stylus"
                                fingerDrawActiveHere -> "Write or sketch here"
                                else -> "Write with stylus or tap to sketch"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                        )
                    }
                }

                if (mountLiveInkSurface) {
                    PlatformInkSurface(
                        inkState = inkState,
                        isDarkTheme = isDark,
                        stylusOnly = stylusOnlySurface,
                        dryStrokesKey = block.strokes,
                        onStrokeStarted = {
                            if (inkState.activeDrawingBlockId != block.id) {
                                onAction(WorkspaceAction.SetActiveDrawingBlock(block.id))
                            }
                        },
                        onStrokeCommitted = { rawPoints, tool, color, widthDp, _ ->
                            val simplified = InkPointCodec.simplify(rawPoints, canvasWidthDp)
                            val stroke = InkStroke(
                                id = "stk-${Uuid.random().toHexString().take(10)}",
                                tool = tool,
                                color = color,
                                widthDp = widthDp,
                                packedPoints = InkPointCodec.encode(simplified)
                            )
                            val maxY = rawPoints.maxOfOrNull { it.y } ?: 0f
                            val autoExpand = if (maxY > dragHeightDp - 32f) {
                                (dragHeightDp + 120f).coerceAtMost(WorkspaceInkController.MAX_DRAWING_HEIGHT_DP)
                            } else null
                            onAction(WorkspaceAction.AppendDrawingStroke(block.id, stroke, autoExpand))
                        },
                        onEraseCommitted = { eraserPoints, radiusDp ->
                            onAction(
                                WorkspaceAction.EraseDrawingStrokes(
                                    blockId = block.id,
                                    eraserPoints = eraserPoints,
                                    eraserRadiusDp = radiusDp,
                                    contentWidthDp = canvasWidthDp
                                )
                            )
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // Compact top-end controls when active or hovered
                DrawingBlockControlsOverlay(
                    visible = isActive || inkState.activeDrawingBlockId == block.id,
                    block = block,
                    showFingerDrawTrigger = !inkState.shouldRejectFingerInk && !fingerDrawActiveHere,
                    templateMenuOpen = templateMenuOpen,
                    onTemplateMenuOpenChange = { templateMenuOpen = it },
                    onAction = onAction,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                )
            }

            // Bottom drag-handle for vertical resizing
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .background(colorScheme.surfaceContainerLow.copy(alpha = 0.65f))
                    .pointerInput(block.id, density) {
                        detectVerticalDragGestures(
                            onDragEnd = {
                                onAction(WorkspaceAction.ResizeDrawingBlock(block.id, dragHeightDp))
                            },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                val deltaDp = with(density) { dragAmount.toDp().value }
                                dragHeightDp = (dragHeightDp + deltaDp).coerceIn(
                                    WorkspaceInkController.MIN_DRAWING_HEIGHT_DP,
                                    WorkspaceInkController.MAX_DRAWING_HEIGHT_DP
                                )
                            }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(36.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(colorScheme.outlineVariant.copy(alpha = 0.8f))
                )
            }
        }
    }
}

@Composable
private fun DrawingBlockControlsOverlay(
    visible: Boolean,
    block: DocumentBlock.Drawing,
    showFingerDrawTrigger: Boolean,
    templateMenuOpen: Boolean,
    onTemplateMenuOpenChange: (Boolean) -> Unit,
    onAction: (WorkspaceAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(AllNotesMotion.effectsFast()),
        exit = fadeOut(AllNotesMotion.effectsFast()),
        modifier = modifier
    ) {
        Surface(
            color = colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
            shape = CircleShape,
            border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = 0.45f))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showFingerDrawTrigger) {
                    IconButton(
                        onClick = { onAction(WorkspaceAction.SetActiveDrawingBlock(block.id)) },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            AllNotesInkIcons.Stylus,
                            contentDescription = "Draw with finger",
                            tint = colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Box {
                    IconButton(
                        onClick = { onTemplateMenuOpenChange(true) },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            AllNotesInkIcons.PaperGrid,
                            contentDescription = "Paper style",
                            tint = colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = templateMenuOpen,
                        onDismissRequest = { onTemplateMenuOpenChange(false) }
                    ) {
                        DrawingBackgroundStyle.entries.forEach { bgStyle ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = bgStyle.label,
                                        fontWeight = if (block.background == bgStyle) FontWeight.Bold else FontWeight.Normal
                                    )
                                },
                                onClick = {
                                    onTemplateMenuOpenChange(false)
                                    onAction(WorkspaceAction.SetDrawingBackground(block.id, bgStyle))
                                }
                            )
                        }
                    }
                }
                if (block.background != DrawingBackgroundStyle.BLANK) {
                    DrawingSpacingStepper(
                        spacingDp = block.backgroundSpacingDp,
                        onSpacingChange = { next ->
                            onAction(WorkspaceAction.SetDrawingBackgroundSpacing(block.id, next))
                        }
                    )
                    VerticalDivider(
                        modifier = Modifier.height(16.dp).padding(horizontal = 2.dp),
                        color = colorScheme.outlineVariant.copy(alpha = 0.45f)
                    )
                }
                if (block.strokes.isNotEmpty()) {
                    IconButton(
                        onClick = { onAction(WorkspaceAction.ClearDrawingBlock(block.id)) },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            AllNotesIcons.Delete,
                            contentDescription = "Clear sketch",
                            tint = colorScheme.error,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                IconButton(
                    onClick = { onAction(WorkspaceAction.OpenFullScreenDrawing(block.id)) },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        AllNotesInkIcons.ExpandCanvas,
                        contentDescription = "Expand sketch full screen",
                        tint = colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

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
