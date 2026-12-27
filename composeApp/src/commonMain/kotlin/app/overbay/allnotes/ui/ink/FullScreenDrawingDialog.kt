package app.overbay.allnotes.ui.ink

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.model.DrawingBackgroundStyle
import app.overbay.allnotes.model.InkPointCodec
import app.overbay.allnotes.model.InkStroke
import app.overbay.allnotes.ui.theme.AllNotesIcons
import app.overbay.allnotes.ui.theme.AllNotesInkIcons
import app.overbay.allnotes.ui.workspace.WorkspaceAction
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Distraction-free full-screen focus canvas for an inline [DocumentBlock.Drawing].
 * Preserves bounded width scaling so strokes map 1:1 back into the inline page block.
 */
@OptIn(ExperimentalUuidApi::class)
@Composable
fun FullScreenDrawingDialog(
    block: DocumentBlock.Drawing,
    inkState: InkToolState,
    canUndo: Boolean,
    canRedo: Boolean,
    onAction: (WorkspaceAction) -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    val isDark = colorScheme.background.luminance() < 0.5f
    val density = LocalDensity.current
    var canvasWidthDp by remember { mutableFloatStateOf(400f) }
    var templateMenuOpen by remember { mutableStateOf(false) }

    val decodedStrokes = remember(block.strokes) {
        block.strokes.map { it to it.decodePoints() }
    }
    val lineColor = colorScheme.outlineVariant.copy(alpha = if (isDark) 0.35f else 0.50f)

    Dialog(
        onDismissRequest = { onAction(WorkspaceAction.CloseFullScreenDrawing) },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = colorScheme.surfaceContainerLowest
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Minimal top header
                    Surface(
                        color = colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = 0.45f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { onAction(WorkspaceAction.CloseFullScreenDrawing) }) {
                                    Icon(AllNotesIcons.Close, contentDescription = "Exit focus sketch", modifier = Modifier.size(20.dp))
                                }
                                Text(
                                    text = "Sketch Focus",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colorScheme.onSurface
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (block.background != DrawingBackgroundStyle.BLANK) {
                                    DrawingSpacingStepper(
                                        spacingDp = block.backgroundSpacingDp,
                                        onSpacingChange = { next ->
                                            onAction(WorkspaceAction.SetDrawingBackgroundSpacing(block.id, next))
                                        }
                                    )
                                }
                                Box {
                                    IconButton(onClick = { templateMenuOpen = true }) {
                                        Icon(AllNotesInkIcons.PaperGrid, contentDescription = "Paper template", modifier = Modifier.size(19.dp))
                                    }
                                    DropdownMenu(
                                        expanded = templateMenuOpen,
                                        onDismissRequest = { templateMenuOpen = false }
                                    ) {
                                        DrawingBackgroundStyle.entries.forEach { bgStyle ->
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        bgStyle.label,
                                                        fontWeight = if (block.background == bgStyle) FontWeight.Bold else FontWeight.Normal
                                                    )
                                                },
                                                onClick = {
                                                    templateMenuOpen = false
                                                    onAction(WorkspaceAction.SetDrawingBackground(block.id, bgStyle))
                                                }
                                            )
                                        }
                                    }
                                }
                                if (block.strokes.isNotEmpty()) {
                                    IconButton(onClick = { onAction(WorkspaceAction.ClearDrawingBlock(block.id)) }) {
                                        Icon(
                                            AllNotesIcons.Delete,
                                            contentDescription = "Clear canvas",
                                            tint = colorScheme.error,
                                            modifier = Modifier.size(19.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Bounded low-latency canvas matching document width so strokes scale 1:1 inline
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        Box(
                            modifier = Modifier
                                .widthIn(max = 720.dp)
                                .fillMaxSize()
                                .clipToBounds()
                                .onSizeChanged { sz ->
                                    canvasWidthDp = with(density) { sz.width.toDp().value }.coerceAtLeast(160f)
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

                            PlatformInkSurface(
                                inkState = inkState,
                                isDarkTheme = isDark,
                                stylusOnly = inkState.shouldRejectFingerInk,
                                dryStrokesKey = block.strokes,
                                onStrokeStarted = { _ -> },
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
                                    val autoExpand = if (maxY > block.heightDp - 24f) maxY + 48f else null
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
                    }
                }

                InkFloatingToolbar(
                    inkState = inkState,
                    canUndo = canUndo,
                    canRedo = canRedo,
                    showAnnotationControls = false,
                    hasAnnotations = false,
                    onAction = onAction,
                    onDone = { onAction(WorkspaceAction.CloseFullScreenDrawing) },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                )
            }
        }
    }
}
