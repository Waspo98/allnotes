package app.overbay.allnotes.ui.ink

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import app.overbay.allnotes.model.InkPointCodec
import app.overbay.allnotes.model.InkStroke
import app.overbay.allnotes.model.NotePage
import app.overbay.allnotes.ui.editor.pageHeaderItemKey
import app.overbay.allnotes.ui.workspace.WorkspaceAction
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Full-page block-anchored ink annotation layer rendered above the active [NotePage]'s `LazyColumn`.
 *
 * - Each annotation [InkStroke] stores `anchorBlockId` (a block ID or [InkPointCodec.PAGE_HEADER_ANCHOR_ID])
 *   plus normalized `x` (`0..1`) and `y` in `dp` relative to that anchor block's top edge, so
 *   annotations stay attached to their target paragraphs even as text above reflows or is edited.
 * - Always draws dry annotations when [InkToolState.areAnnotationsVisible] is true.
 * - Mounts [PlatformInkSurface] only while [InkToolState.isAnnotationOverlayActive] is true;
 *   on Android, stylus draws with front-buffered zero-lag ink while fingers pass through to scroll.
 */
@OptIn(ExperimentalUuidApi::class)
@Composable
fun PageAnnotationOverlay(
    page: NotePage,
    listState: LazyListState,
    inkState: InkToolState,
    onAction: (WorkspaceAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val density = LocalDensity.current
    var viewportWidthDp by remember { mutableFloatStateOf(360f) }
    var strokeStartAnchor by remember { mutableStateOf<Pair<String, Float>?>(null) }

    val headerKey = pageHeaderItemKey(page.id)
    val decodedAnnotations = remember(page.annotations) {
        page.annotations.map { it to it.decodePoints() }
    }

    // Live mapping of anchorBlockId -> current vertical offset in pixels inside the LazyColumn viewport
    val anchorTopPxById by remember(listState, headerKey) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val map = HashMap<String, Float>(layoutInfo.visibleItemsInfo.size)
            for (item in layoutInfo.visibleItemsInfo) {
                val rawKey = item.key as? String ?: continue
                val anchorId = if (rawKey == headerKey) InkPointCodec.PAGE_HEADER_ANCHOR_ID else rawKey
                map[anchorId] = (item.offset + layoutInfo.beforeContentPadding).toFloat()
            }
            map
        }
    }

    if (!inkState.areAnnotationsVisible && !inkState.isAnnotationOverlayActive) {
        return
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { sz ->
                viewportWidthDp = with(density) { sz.width.toDp().value }.coerceAtLeast(120f)
            }
    ) {
        if (inkState.areAnnotationsVisible && decodedAnnotations.isNotEmpty()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val offsets = anchorTopPxById
                with(InkBrushRenderer) {
                    for ((stroke, pts) in decodedAnnotations) {
                        val anchorId = stroke.anchorBlockId ?: InkPointCodec.PAGE_HEADER_ANCHOR_ID
                        val yOffsetPx = offsets[anchorId] ?: continue
                        drawStroke(
                            stroke = stroke,
                            isDark = isDark,
                            contentWidthPx = size.width,
                            yOffsetPx = yOffsetPx,
                            decodedPoints = pts
                        )
                    }
                }
            }
        }

        if (inkState.isAnnotationOverlayActive) {
            PlatformInkSurface(
                inkState = inkState,
                isDarkTheme = isDark,
                stylusOnly = inkState.shouldRejectFingerInk,
                dryStrokesKey = page.annotations,
                onStrokeStarted = { startYDp ->
                    val startYPx = with(density) { startYDp.dp.toPx() }
                    strokeStartAnchor = resolveAnchorBlockForY(
                        listState = listState,
                        headerKey = headerKey,
                        touchYPx = startYPx
                    )
                },
                onStrokeCommitted = { rawPoints, tool, color, widthDp, startYDp ->
                    val (anchorId, anchorTopPx) = strokeStartAnchor ?: resolveAnchorBlockForY(
                        listState = listState,
                        headerKey = headerKey,
                        touchYPx = with(density) { startYDp.dp.toPx() }
                    )
                    strokeStartAnchor = null
                    val anchorTopDp = with(density) { anchorTopPx.toDp().value }
                    val relativePoints = rawPoints.map { pt -> pt.copy(y = pt.y - anchorTopDp) }
                    val simplified = InkPointCodec.simplify(relativePoints, viewportWidthDp)
                    val stroke = InkStroke(
                        id = "ann-${Uuid.random().toHexString().take(10)}",
                        tool = tool,
                        color = color,
                        widthDp = widthDp,
                        anchorBlockId = anchorId,
                        packedPoints = InkPointCodec.encode(simplified)
                    )
                    onAction(WorkspaceAction.AppendPageAnnotationStroke(stroke))
                },
                onEraseCommitted = { eraserPoints, radiusDp ->
                    val offsetsDp = anchorTopPxById.mapValues { (_, px) ->
                        with(density) { px.toDp().value }
                    }
                    onAction(
                        WorkspaceAction.ErasePageAnnotations(
                            eraserPoints = eraserPoints,
                            eraserRadiusDp = radiusDp,
                            contentWidthDp = viewportWidthDp,
                            anchorYOffsetDpById = offsetsDp
                        )
                    )
                },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

private fun resolveAnchorBlockForY(
    listState: LazyListState,
    headerKey: String,
    touchYPx: Float
): Pair<String, Float> {
    val layoutInfo = listState.layoutInfo
    val beforePad = layoutInfo.beforeContentPadding.toFloat()
    var bestAnchorId = InkPointCodec.PAGE_HEADER_ANCHOR_ID
    var bestTopPx = beforePad
    var bestDist = Float.POSITIVE_INFINITY

    for (item in layoutInfo.visibleItemsInfo) {
        val rawKey = item.key as? String ?: continue
        val anchorId = if (rawKey == headerKey) InkPointCodec.PAGE_HEADER_ANCHOR_ID else rawKey
        val itemTop = item.offset + beforePad
        val itemBottom = itemTop + item.size
        if (touchYPx in itemTop..itemBottom) {
            return anchorId to itemTop
        }
        val dist = minOf(kotlin.math.abs(touchYPx - itemTop), kotlin.math.abs(touchYPx - itemBottom))
        if (dist < bestDist) {
            bestDist = dist
            bestAnchorId = anchorId
            bestTopPx = itemTop
        }
    }
    return bestAnchorId to bestTopPx
}
