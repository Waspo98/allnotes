package app.overbay.allnotes.ui.workspace

import app.overbay.allnotes.data.NoteRepository
import app.overbay.allnotes.data.currentEpochMillis
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.model.DrawingBackgroundStyle
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkEraserMode
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkPointCodec
import app.overbay.allnotes.model.InkStroke
import app.overbay.allnotes.model.InkToolId
import app.overbay.allnotes.ui.ink.InkEraserEngine
import app.overbay.allnotes.ui.ink.InkToolState
import app.overbay.allnotes.ui.ink.PlatformStylusBridge
import app.overbay.allnotes.ui.ink.StylusHardwareEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Coordinates stylus/ink tool state, Stylo 2 button & broadcast events, `"active_tool"`
 * SharedPreferences persistence, inline [DocumentBlock.Drawing] mutations, and full-page
 * [NotePage.annotations] mutations for [WorkspaceViewModel].
 */
internal class WorkspaceInkController(
    private val repository: NoteRepository,
    private val editorCoordinator: WorkspaceEditorCoordinator,
    private val uiState: MutableStateFlow<WorkspaceUiState>,
    private val nextId: () -> String,
    private val syncState: () -> Unit,
    private val scheduleAutoSync: () -> Unit,
    private val onPersistTool: (InkToolId) -> Unit = PlatformStylusBridge::persistActiveTool,
    private val nowMs: () -> Long = ::currentEpochMillis
) {
    private var lastPrimaryButtonEventMs: Long = -10_000L

    init {
        onPersistTool(uiState.value.inkState.effectiveTool)
    }

    fun selectTool(tool: InkToolId) {
        updateInkState { current ->
            val prevNonEraser = if (!tool.isEraser) tool else current.previousNonEraserTool
            current.copy(
                activeTool = tool,
                previousNonEraserTool = prevNonEraser,
                isTempButtonEraserActive = false
            )
        }
    }

    fun selectColor(color: InkColorToken) {
        updateInkState { current ->
            val nextTool = if (current.activeTool.isEraser) current.previousNonEraserTool else current.activeTool
            current.copy(activeColor = color, activeTool = nextTool, isTempButtonEraserActive = false)
        }
    }

    fun setToolWidth(tool: InkToolId, widthDp: Float) {
        val clamped = widthDp.coerceIn(tool.minWidthDp, tool.maxWidthDp)
        updateInkState { current ->
            current.copy(strokeWidthByTool = current.strokeWidthByTool + (tool to clamped))
        }
    }

    fun setEraserMode(mode: InkEraserMode) {
        updateInkState { it.copy(eraserMode = mode) }
    }

    fun toggleAnnotationOverlay() {
        val turningOn = !uiState.value.inkState.isAnnotationOverlayActive
        updateInkState { current ->
            current.copy(
                isAnnotationOverlayActive = turningOn,
                areAnnotationsVisible = if (turningOn) true else current.areAnnotationsVisible,
                isInkToolbarVisible = turningOn,
                activeDrawingBlockId = if (turningOn) null else current.activeDrawingBlockId,
                isTempButtonEraserActive = false
            )
        }
        if (turningOn) {
            uiState.update {
                it.copy(
                    activeBlockId = null,
                    isBlockInsertSheetOpen = false,
                    mobileAccessoryMenu = MobileAccessoryMenu.NONE,
                    isPageMenuOpen = false
                )
            }
        }
    }

    fun toggleAnnotationsVisibility() {
        updateInkState { current ->
            val nextVisible = !current.areAnnotationsVisible
            current.copy(
                areAnnotationsVisible = nextVisible,
                isAnnotationOverlayActive = when {
                    !nextVisible -> false
                    current.isInkToolbarVisible && current.activeDrawingBlockId == null -> true
                    else -> current.isAnnotationOverlayActive
                }
            )
        }
    }

    fun setInkToolbarVisible(visible: Boolean) {
        updateInkState { current ->
            current.copy(
                isInkToolbarVisible = visible,
                isAnnotationOverlayActive = if (!visible) false else current.isAnnotationOverlayActive,
                activeDrawingBlockId = if (!visible) null else current.activeDrawingBlockId,
                isTempButtonEraserActive = if (!visible) false else current.isTempButtonEraserActive
            )
        }
    }

    fun activateDrawingBlock(blockId: String?) {
        updateInkState { current ->
            current.copy(
                activeDrawingBlockId = blockId,
                isInkToolbarVisible = blockId != null || current.isAnnotationOverlayActive,
                isAnnotationOverlayActive = if (blockId != null) false else current.isAnnotationOverlayActive
            )
        }
        if (blockId != null) {
            uiState.update {
                it.copy(
                    activeBlockId = blockId,
                    mobileAccessoryMenu = MobileAccessoryMenu.NONE
                )
            }
        }
    }

    fun openFullScreenDrawing(blockId: String) {
        updateInkState { current ->
            current.copy(
                fullScreenDrawingBlockId = blockId,
                activeDrawingBlockId = blockId,
                isInkToolbarVisible = true,
                isAnnotationOverlayActive = false
            )
        }
    }

    fun closeFullScreenDrawing() {
        updateInkState { current ->
            current.copy(fullScreenDrawingBlockId = null)
        }
    }

    fun setTempButtonEraser(pressed: Boolean, timestampMs: Long = nowMs()) {
        val prev = uiState.value.inkState.isTempButtonEraserActive
        if (prev != pressed) {
            lastPrimaryButtonEventMs = timestampMs
        }
        updateInkState { current ->
            current.copy(isTempButtonEraserActive = pressed)
        }
    }

    fun handleHardwareEvent(event: StylusHardwareEvent) {
        when (event) {
            is StylusHardwareEvent.PrimaryButtonChanged -> {
                setTempButtonEraser(event.pressed, event.timestampMs)
            }
            is StylusHardwareEvent.DoubleTap -> handleStylo2DoubleTap(event.taps)
            is StylusHardwareEvent.Charger -> handleStylo2Charger(event.attached)
            is StylusHardwareEvent.PageScroll -> {
                uiState.update {
                    it.copy(pageScrollRequest = PageScrollRequest(direction = event.direction, token = event.token))
                }
            }
            is StylusHardwareEvent.VerticalScrollDelta -> {
                uiState.update {
                    it.copy(pageScrollDeltaRequest = PageScrollDeltaRequest(deltaPx = event.deltaPx, token = event.token))
                }
            }
        }
    }

    internal fun handleStylo2DoubleTap(taps: Int) {
        when (taps) {
            1 -> {
                val elapsed = nowMs() - lastPrimaryButtonEventMs
                if (uiState.value.inkState.isTempButtonEraserActive || elapsed in 0..PRIMARY_BUTTON_DEDUPE_MS) {
                    return
                }
                updateInkState { current ->
                    val nextTool = if (current.activeTool.isEraser) {
                        current.previousNonEraserTool
                    } else {
                        InkToolId.ERASER
                    }
                    current.copy(activeTool = nextTool)
                }
            }
            2 -> {
                editorCoordinator.performUndo()
            }
            else -> {
                // 3+ taps: cycle Pen <-> Highlighter
                updateInkState { current ->
                    val nextTool = if (current.activeTool == InkToolId.PEN) {
                        InkToolId.HIGHLIGHTER
                    } else {
                        InkToolId.PEN
                    }
                    current.copy(
                        activeTool = nextTool,
                        previousNonEraserTool = nextTool,
                        isTempButtonEraserActive = false
                    )
                }
            }
        }
    }

    private fun handleStylo2Charger(attached: Boolean) {
        if (!uiState.value.preferences.autoShowInkToolbarOnPenDetach) return
        if (!attached) {
            // Pen detached from magnetic charger: reveal ink toolbar ready to draw
            updateInkState { it.copy(isInkToolbarVisible = true) }
        } else {
            // Pen re-attached to charger: collapse ink toolbar & exit overlay
            setInkToolbarVisible(false)
        }
    }

    fun setAutoShowInkToolbarOnPenDetach(enabled: Boolean) {
        repository.updatePreferences { it.copy(autoShowInkToolbarOnPenDetach = enabled) }
    }

    fun setShowStylusHoverCursor(enabled: Boolean) {
        repository.updatePreferences { it.copy(showStylusHoverCursor = enabled) }
        updateInkState { it.copy(showHoverCursor = enabled) }
    }

    fun setAllowFingerDrawing(enabled: Boolean) {
        repository.updatePreferences { it.copy(allowFingerDrawing = enabled) }
        updateInkState { it.copy(allowFingerDrawing = enabled) }
    }

    fun setStylusConnected(connected: Boolean) {
        updateInkState { if (it.isStylusConnected == connected) it else it.copy(isStylusConnected = connected) }
    }

    fun insertDrawingBlock(afterBlockId: String? = null) {
        val drawingId = nextId()
        val block = DocumentBlock.Drawing(
            id = drawingId,
            heightDp = 260f,
            background = DrawingBackgroundStyle.BLANK,
            strokes = emptyList()
        )
        editorCoordinator.insertBlock(block, afterBlockId, focusInserted = false)
        activateDrawingBlock(drawingId)
    }

    fun appendDrawingStroke(blockId: String, stroke: InkStroke, autoExpandToHeightDp: Float? = null) {
        editorCoordinator.mutateActivePageBlocks(keepBlockActive = blockId, debounced = false) { blocks ->
            blocks.map { block ->
                if (block.id == blockId && block is DocumentBlock.Drawing) {
                    val nextHeight = if (autoExpandToHeightDp != null && autoExpandToHeightDp > block.heightDp) {
                        autoExpandToHeightDp.coerceAtMost(MAX_DRAWING_HEIGHT_DP)
                    } else block.heightDp
                    block.copy(strokes = block.strokes + stroke, heightDp = nextHeight)
                } else block
            }
        }
    }

    fun eraseDrawingStrokes(
        blockId: String,
        eraserPoints: List<InkPoint>,
        eraserRadiusDp: Float,
        contentWidthDp: Float
    ) {
        val mode = uiState.value.inkState.eraserMode
        editorCoordinator.mutateActivePageBlocks(keepBlockActive = blockId, debounced = false) { blocks ->
            blocks.map { block ->
                if (block.id == blockId && block is DocumentBlock.Drawing) {
                    val remaining = InkEraserEngine.applyEraser(
                        strokes = block.strokes,
                        eraserPoints = eraserPoints,
                        eraserRadiusDp = eraserRadiusDp,
                        contentWidthDp = contentWidthDp,
                        mode = mode,
                        nextStrokeId = nextId
                    )
                    if (remaining === block.strokes) block else block.copy(strokes = remaining)
                } else block
            }
        }
    }

    fun resizeDrawingBlock(blockId: String, newHeightDp: Float) {
        val clamped = newHeightDp.coerceIn(MIN_DRAWING_HEIGHT_DP, MAX_DRAWING_HEIGHT_DP)
        editorCoordinator.mutateActivePageBlocks(keepBlockActive = blockId, debounced = true) { blocks ->
            blocks.map { block ->
                if (block.id == blockId && block is DocumentBlock.Drawing) block.copy(heightDp = clamped) else block
            }
        }
    }

    fun setDrawingBackground(blockId: String, background: DrawingBackgroundStyle) {
        editorCoordinator.mutateActivePageBlocks(keepBlockActive = blockId, debounced = false) { blocks ->
            blocks.map { block ->
                if (block.id == blockId && block is DocumentBlock.Drawing) block.copy(background = background) else block
            }
        }
    }

    fun setDrawingBackgroundSpacing(blockId: String, spacingDp: Float) {
        val clamped = spacingDp.coerceIn(MIN_DRAWING_SPACING_DP, MAX_DRAWING_SPACING_DP)
        editorCoordinator.mutateActivePageBlocks(keepBlockActive = blockId, debounced = false) { blocks ->
            blocks.map { block ->
                if (block.id == blockId && block is DocumentBlock.Drawing) {
                    block.copy(backgroundSpacingDp = clamped)
                } else block
            }
        }
    }

    fun clearDrawingBlock(blockId: String) {
        editorCoordinator.mutateActivePageBlocks(keepBlockActive = blockId, debounced = false) { blocks ->
            blocks.map { block ->
                if (block.id == blockId && block is DocumentBlock.Drawing) block.copy(strokes = emptyList()) else block
            }
        }
    }

    fun appendPageAnnotationStroke(stroke: InkStroke) {
        val page = uiState.value.activePage ?: return
        editorCoordinator.recordBeforeMutation(page.id, page.blocks, page.annotations)
        repository.updatePageAnnotations(page.id, page.annotations + stroke, debounced = false)
        syncState()
        scheduleAutoSync()
    }

    fun erasePageAnnotations(
        eraserPoints: List<InkPoint>,
        eraserRadiusDp: Float,
        contentWidthDp: Float,
        anchorYOffsetDpById: Map<String, Float>
    ) {
        val page = uiState.value.activePage ?: return
        if (page.annotations.isEmpty()) return
        val mode = uiState.value.inkState.eraserMode
        val remaining = InkEraserEngine.applyEraser(
            strokes = page.annotations,
            eraserPoints = eraserPoints,
            eraserRadiusDp = eraserRadiusDp,
            contentWidthDp = contentWidthDp,
            mode = mode,
            nextStrokeId = nextId,
            strokeYOffsetDp = { stroke ->
                val anchorId = stroke.anchorBlockId ?: InkPointCodec.PAGE_HEADER_ANCHOR_ID
                anchorYOffsetDpById[anchorId]
            }
        )
        if (remaining === page.annotations) return
        editorCoordinator.recordBeforeMutation(page.id, page.blocks, page.annotations)
        repository.updatePageAnnotations(page.id, remaining, debounced = false)
        syncState()
        scheduleAutoSync()
    }

    fun clearPageAnnotations() {
        val page = uiState.value.activePage ?: return
        if (page.annotations.isEmpty()) return
        editorCoordinator.recordBeforeMutation(page.id, page.blocks, page.annotations)
        repository.updatePageAnnotations(page.id, emptyList(), debounced = false)
        syncState()
        scheduleAutoSync()
    }

    private fun updateInkState(transform: (InkToolState) -> InkToolState) {
        var prevTool: InkToolId? = null
        var nextTool: InkToolId? = null
        uiState.update { state ->
            prevTool = state.inkState.effectiveTool
            val updated = transform(state.inkState)
            nextTool = updated.effectiveTool
            state.copy(inkState = updated)
        }
        val nt = nextTool
        if (nt != null && nt != prevTool) {
            onPersistTool(nt)
        }
    }

    companion object {
        const val MIN_DRAWING_HEIGHT_DP = 140f
        const val MAX_DRAWING_HEIGHT_DP = 2400f
        const val MIN_DRAWING_SPACING_DP = 12f
        const val MAX_DRAWING_SPACING_DP = 64f
        const val DRAWING_SPACING_STEP_DP = 4f
        const val DEFAULT_DRAWING_SPACING_DP = DocumentBlock.Drawing.DEFAULT_BACKGROUND_SPACING_DP
        private const val PRIMARY_BUTTON_DEDUPE_MS = 350L
    }
}
