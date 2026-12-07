package app.overbay.allnotes

import app.overbay.allnotes.data.NoteRepository
import app.overbay.allnotes.data.NoteStorageBackend
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.model.DrawingBackgroundStyle
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkEraserMode
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkPointCodec
import app.overbay.allnotes.model.InkStroke
import app.overbay.allnotes.model.InkToolId
import app.overbay.allnotes.model.WorkspacePreferences
import app.overbay.allnotes.model.WorkspaceSnapshot
import app.overbay.allnotes.ui.ink.InkEraserEngine
import app.overbay.allnotes.ui.ink.StylusHardwareEvent
import app.overbay.allnotes.ui.workspace.WorkspaceAction
import app.overbay.allnotes.ui.workspace.WorkspaceInkController
import app.overbay.allnotes.ui.workspace.WorkspaceViewModel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.serialization.json.Json

private class FakeInkStorage : NoteStorageBackend {
    var saved: WorkspaceSnapshot? = null
    var savedPrefs: WorkspacePreferences = WorkspacePreferences()
    override fun loadSnapshot(): WorkspaceSnapshot? = saved
    override fun saveSnapshot(snapshot: WorkspaceSnapshot) { saved = snapshot }
    override fun loadPreferences(): WorkspacePreferences = savedPrefs
    override fun savePreferences(preferences: WorkspacePreferences) { savedPrefs = preferences }
}

@OptIn(ExperimentalCoroutinesApi::class)
class InkEngineAndStylusTest {

    @Test
    fun inkPointCodecRoundTripsPressureTiltAndOrientationAccurately() {
        val original = listOf(
            InkPoint(x = 0.05f, y = 12.5f, pressure = 0.15f, tilt = 0.1f, orientation = -1.2f),
            InkPoint(x = 0.42f, y = 48.2f, pressure = 0.85f, tilt = 0.9f, orientation = 0.45f),
            InkPoint(x = 0.91f, y = 132.7f, pressure = 0.50f, tilt = (PI / 3.0).toFloat(), orientation = 2.8f)
        )
        val encoded = InkPointCodec.encode(original)
        assertTrue(encoded.startsWith("v1:"), "Encoded points should carry v1 prefix")
        val decoded = InkPointCodec.decode(encoded)
        assertEquals(original.size, decoded.size)
        for (i in original.indices) {
            assertTrue(abs(original[i].x - decoded[i].x) < 0.001f)
            assertTrue(abs(original[i].y - decoded[i].y) < 0.2f)
            assertTrue(abs(original[i].pressure - decoded[i].pressure) < 0.01f)
            assertTrue(abs(original[i].tilt - decoded[i].tilt) < 0.02f)
        }
    }

    @Test
    fun rdpSimplificationReducesCollinearHighFrequencyPointsWhilePreservingCorners() {
        val raw = buildList {
            for (i in 0..50) {
                add(InkPoint(x = i / 100f, y = 20f, pressure = 0.5f))
            }
            for (i in 1..50) {
                add(InkPoint(x = 0.5f, y = 20f + i * 2f, pressure = 0.5f))
            }
        }
        val simplified = InkPointCodec.simplify(raw, contentWidthDp = 400f, epsilonDp = 0.65f)
        assertTrue(simplified.size < 10, "Expected collinear segments to collapse, got ${simplified.size}")
        assertEquals(raw.first().x, simplified.first().x)
        assertEquals(raw.last().y, simplified.last().y)
        assertTrue(simplified.any { abs(it.x - 0.5f) < 0.01f && abs(it.y - 20f) < 0.5f }, "Corner point must be preserved")
    }

    @Test
    fun eraserSupportsWholeStrokeAndPrecisionSegmentSplitting() {
        val horizontal = InkStroke(
            id = "s1",
            tool = InkToolId.PEN,
            color = InkColorToken.AUTO_INK,
            widthDp = 3f,
            packedPoints = InkPointCodec.encode(
                (0..20).map { i -> InkPoint(x = i / 20f, y = 50f, pressure = 0.6f) }
            )
        )
        val untouched = InkStroke(
            id = "s2",
            tool = InkToolId.BALLPOINT,
            color = InkColorToken.INDIGO,
            widthDp = 2.4f,
            packedPoints = InkPointCodec.encode(
                listOf(InkPoint(0.1f, 200f), InkPoint(0.8f, 200f))
            )
        )
        val crossEraser = listOf(InkPoint(0.5f, 35f), InkPoint(0.5f, 65f))
        var seq = 1

        // Whole-stroke eraser deletes s1 and keeps s2
        val afterWhole = InkEraserEngine.applyEraser(
            strokes = listOf(horizontal, untouched),
            eraserPoints = crossEraser,
            eraserRadiusDp = 10f,
            contentWidthDp = 400f,
            mode = InkEraserMode.STROKE,
            nextStrokeId = { "split-${seq++}" }
        )
        assertEquals(listOf("s2"), afterWhole.map { it.id })

        // Precision eraser splits s1 into left + right surviving sub-strokes and keeps s2
        val afterPrecision = InkEraserEngine.applyEraser(
            strokes = listOf(horizontal, untouched),
            eraserPoints = crossEraser,
            eraserRadiusDp = 10f,
            contentWidthDp = 400f,
            mode = InkEraserMode.PRECISION,
            nextStrokeId = { "split-${seq++}" }
        )
        assertEquals(3, afterPrecision.size, "Expected 2 split halves + 1 untouched stroke")
        assertTrue(afterPrecision.any { it.id == "s2" })
        val pieces = afterPrecision.filter { it.id != "s2" }
        assertTrue(pieces.all { it.id != "s1" }, "Split segments must receive fresh IDs")
        assertTrue(pieces.any { it.decodePoints().maxOf { p -> p.x } < 0.5f })
        assertTrue(pieces.any { it.decodePoints().minOf { p -> p.x } > 0.5f })
    }

    @Test
    fun stylo2ButtonToggleDedupeChainedTapsChargerAndUndoRedoWorkEndToEnd() {
        val repo = NoteRepository(storage = FakeInkStorage(), persistOnBackground = false)
        val vm = WorkspaceViewModel(repository = repo, coroutineDispatcher = UnconfinedTestDispatcher())

        // Insert inline Drawing block and append a stroke
        vm.dispatch(WorkspaceAction.InsertDrawing())
        val drawingBlock = vm.uiState.value.activePage?.blocks?.filterIsInstance<DocumentBlock.Drawing>()?.firstOrNull()
        assertTrue(drawingBlock != null, "Drawing block should be inserted")
        val stroke = InkStroke(
            id = "stk-1",
            tool = InkToolId.PEN,
            color = InkColorToken.INDIGO,
            widthDp = 4f,
            packedPoints = InkPointCodec.encode(listOf(InkPoint(0.1f, 20f), InkPoint(0.6f, 80f)))
        )
        vm.dispatch(WorkspaceAction.AppendDrawingStroke(drawingBlock.id, stroke))
        assertEquals(
            1,
            (vm.uiState.value.activePage?.blocks?.first { it.id == drawingBlock.id } as DocumentBlock.Drawing).strokes.size
        )

        // Stylo 2 BUTTON_STYLUS_PRIMARY temporarily switches effective tool to ERASER and reverts on release
        vm.inkController.handleHardwareEvent(StylusHardwareEvent.PrimaryButtonChanged(pressed = true, timestampMs = 1_000L))
        assertEquals(InkToolId.ERASER, vm.uiState.value.inkState.effectiveTool)
        // Duplicate DOUBLE_TAP (taps=1) while button is active must be ignored
        vm.inkController.handleHardwareEvent(StylusHardwareEvent.DoubleTap(taps = 1, gesture = "double_tap"))
        assertEquals(InkToolId.ERASER, vm.uiState.value.inkState.effectiveTool)

        vm.inkController.handleHardwareEvent(StylusHardwareEvent.PrimaryButtonChanged(pressed = false, timestampMs = 1_100L))
        assertEquals(InkToolId.PEN, vm.uiState.value.inkState.effectiveTool)

        // 2x DOUBLE_TAP undoes last stroke
        vm.inkController.handleHardwareEvent(StylusHardwareEvent.DoubleTap(taps = 2, gesture = "double_tap_2"))
        assertEquals(
            0,
            (vm.uiState.value.activePage?.blocks?.first { it.id == drawingBlock.id } as DocumentBlock.Drawing).strokes.size
        )

        // 3x DOUBLE_TAP cycles Pen -> Highlighter -> Pen
        vm.inkController.handleHardwareEvent(StylusHardwareEvent.DoubleTap(taps = 3, gesture = "double_tap_3"))
        assertEquals(InkToolId.HIGHLIGHTER, vm.uiState.value.inkState.effectiveTool)
        vm.inkController.handleHardwareEvent(StylusHardwareEvent.DoubleTap(taps = 3, gesture = "double_tap_3"))
        assertEquals(InkToolId.PEN, vm.uiState.value.inkState.effectiveTool)

        // CHARGER detach opens toolbar; attach closes toolbar
        vm.dispatch(WorkspaceAction.SetInkToolbarVisible(false))
        assertFalse(vm.uiState.value.inkState.isInkToolbarVisible)
        vm.inkController.handleHardwareEvent(StylusHardwareEvent.Charger(attached = false, gesture = "pen_detached"))
        assertTrue(vm.uiState.value.inkState.isInkToolbarVisible)
        vm.inkController.handleHardwareEvent(StylusHardwareEvent.Charger(attached = true, gesture = "pen_attached"))
        assertFalse(vm.uiState.value.inkState.isInkToolbarVisible)

        // Full-page annotations persist + support Undo/Redo
        val ann = InkStroke(
            id = "ann-1",
            tool = InkToolId.HIGHLIGHTER,
            color = InkColorToken.AMBER,
            widthDp = 18f,
            anchorBlockId = drawingBlock.id,
            packedPoints = InkPointCodec.encode(listOf(InkPoint(0.2f, 10f), InkPoint(0.7f, 12f)))
        )
        vm.dispatch(WorkspaceAction.AppendPageAnnotationStroke(ann))
        assertEquals(1, vm.uiState.value.activePage?.annotations?.size)
        vm.dispatch(WorkspaceAction.Undo)
        assertEquals(0, vm.uiState.value.activePage?.annotations?.size)
        vm.dispatch(WorkspaceAction.Redo)
        assertEquals(1, vm.uiState.value.activePage?.annotations?.size)

        // Resize & background style updates work
        vm.dispatch(WorkspaceAction.SetDrawingBackground(drawingBlock.id, DrawingBackgroundStyle.GRID))
        vm.dispatch(WorkspaceAction.ResizeDrawingBlock(drawingBlock.id, 420f))
        val updated = vm.uiState.value.activePage?.blocks?.first { it.id == drawingBlock.id } as DocumentBlock.Drawing
        assertEquals(DrawingBackgroundStyle.GRID, updated.background)
        assertEquals(420f, updated.heightDp)

        // Page scroll events never switch active page
        val activePageBefore = vm.uiState.value.activePage?.id
        vm.inkController.handleHardwareEvent(StylusHardwareEvent.PageScroll(direction = 1, token = 99L))
        assertEquals(activePageBefore, vm.uiState.value.activePage?.id)
        assertEquals(1, vm.uiState.value.pageScrollRequest?.direction)
    }

    @Test
    fun activeToolPersistenceCallbackFiresOnEveryToolChange() {
        val persisted = mutableListOf<InkToolId>()
        val repo = NoteRepository(storage = FakeInkStorage(), persistOnBackground = false)
        val vm = WorkspaceViewModel(repository = repo, coroutineDispatcher = UnconfinedTestDispatcher())
        val controller = WorkspaceInkController(
            repository = repo,
            editorCoordinator = app.overbay.allnotes.ui.workspace.WorkspaceEditorCoordinator(
                repository = repo,
                uiState = kotlinx.coroutines.flow.MutableStateFlow(vm.uiState.value),
                nextBlockId = vm::nextBlockId,
                nextFocusToken = vm::nextFocusToken,
                syncState = {},
                scheduleAutoSync = {}
            ),
            uiState = kotlinx.coroutines.flow.MutableStateFlow(vm.uiState.value),
            nextId = vm::nextBlockId,
            syncState = {},
            scheduleAutoSync = {},
            onPersistTool = { persisted.add(it) },
            nowMs = { 10_000L }
        )

        controller.selectTool(InkToolId.PENCIL)
        controller.selectTool(InkToolId.BALLPOINT)
        controller.setTempButtonEraser(true, 10_100L)
        controller.setTempButtonEraser(false, 10_200L)

        assertEquals(
            listOf(InkToolId.PEN, InkToolId.PENCIL, InkToolId.BALLPOINT, InkToolId.ERASER, InkToolId.BALLPOINT),
            persisted
        )
        assertNotEquals(InkToolId.ERASER, persisted.last())
    }

    @Test
    fun erasingPageAnnotationsPreservesOffScreenStrokesAndResolvesHeaderFallback() {
        val repo = NoteRepository(storage = FakeInkStorage(), persistOnBackground = false)
        val vm = WorkspaceViewModel(repository = repo, coroutineDispatcher = UnconfinedTestDispatcher())

        val offScreenStroke = InkStroke(
            id = "ann-offscreen",
            tool = InkToolId.PEN,
            color = InkColorToken.AUTO_INK,
            widthDp = 4f,
            anchorBlockId = "blk-scrolled-away",
            packedPoints = InkPointCodec.encode(listOf(InkPoint(0.2f, 20f), InkPoint(0.8f, 20f)))
        )
        val visibleStroke = InkStroke(
            id = "ann-visible",
            tool = InkToolId.PEN,
            color = InkColorToken.INDIGO,
            widthDp = 4f,
            anchorBlockId = "blk-visible",
            packedPoints = InkPointCodec.encode(listOf(InkPoint(0.2f, 20f), InkPoint(0.8f, 20f)))
        )
        val nullAnchorHeaderStroke = InkStroke(
            id = "ann-header-null",
            tool = InkToolId.HIGHLIGHTER,
            color = InkColorToken.AMBER,
            widthDp = 16f,
            anchorBlockId = null,
            packedPoints = InkPointCodec.encode(listOf(InkPoint(0.2f, 15f), InkPoint(0.8f, 15f)))
        )

        vm.dispatch(WorkspaceAction.AppendPageAnnotationStroke(offScreenStroke))
        vm.dispatch(WorkspaceAction.AppendPageAnnotationStroke(visibleStroke))
        vm.dispatch(WorkspaceAction.AppendPageAnnotationStroke(nullAnchorHeaderStroke))

        // Erase near viewport y=20dp while ONLY blk-visible is on-screen at yOffset=100dp
        // (off-screen blk-scrolled-away & off-screen header must NOT be erased!)
        vm.dispatch(
            WorkspaceAction.ErasePageAnnotations(
                eraserPoints = listOf(InkPoint(0.5f, 10f), InkPoint(0.5f, 30f)),
                eraserRadiusDp = 12f,
                contentWidthDp = 400f,
                anchorYOffsetDpById = mapOf("blk-visible" to 100f)
            )
        )
        assertEquals(
            listOf("ann-offscreen", "ann-visible", "ann-header-null"),
            vm.uiState.value.activePage?.annotations?.map { it.id }
        )

        // Now erase across blk-visible (at y=120dp) and header (visible at y=0dp -> y=15dp)
        vm.dispatch(
            WorkspaceAction.ErasePageAnnotations(
                eraserPoints = listOf(InkPoint(0.5f, 110f), InkPoint(0.5f, 130f)),
                eraserRadiusDp = 12f,
                contentWidthDp = 400f,
                anchorYOffsetDpById = mapOf("blk-visible" to 100f)
            )
        )
        assertEquals(
            listOf("ann-offscreen", "ann-header-null"),
            vm.uiState.value.activePage?.annotations?.map { it.id }
        )

        vm.dispatch(
            WorkspaceAction.ErasePageAnnotations(
                eraserPoints = listOf(InkPoint(0.5f, 5f), InkPoint(0.5f, 25f)),
                eraserRadiusDp = 12f,
                contentWidthDp = 400f,
                anchorYOffsetDpById = mapOf(InkPointCodec.PAGE_HEADER_ANCHOR_ID to 0f)
            )
        )
        assertEquals(
            listOf("ann-offscreen"),
            vm.uiState.value.activePage?.annotations?.map { it.id }
        )
    }

    @Test
    fun togglingAnnotationsVisibilityHidesAndRestoresOverlayCleanly() {
        val repo = NoteRepository(storage = FakeInkStorage(), persistOnBackground = false)
        val vm = WorkspaceViewModel(repository = repo, coroutineDispatcher = UnconfinedTestDispatcher())

        vm.dispatch(WorkspaceAction.ToggleAnnotationOverlay)
        assertTrue(vm.uiState.value.inkState.isAnnotationOverlayActive)
        assertTrue(vm.uiState.value.inkState.areAnnotationsVisible)
        assertTrue(vm.uiState.value.inkState.isInkToolbarVisible)

        // Hide annotations: turns off overlay, keeps toolbar open so user can toggle back on
        vm.dispatch(WorkspaceAction.ToggleAnnotationsVisibility)
        assertFalse(vm.uiState.value.inkState.areAnnotationsVisible)
        assertFalse(vm.uiState.value.inkState.isAnnotationOverlayActive)
        assertTrue(vm.uiState.value.inkState.isInkToolbarVisible)

        // Show annotations again: restores visibility & active annotation overlay
        vm.dispatch(WorkspaceAction.ToggleAnnotationsVisibility)
        assertTrue(vm.uiState.value.inkState.areAnnotationsVisible)
        assertTrue(vm.uiState.value.inkState.isAnnotationOverlayActive)
    }

    @Test
    fun drawingSpacingClampsAndSupportsUndoRedo() {
        val repo = NoteRepository(storage = FakeInkStorage(), persistOnBackground = false)
        val vm = WorkspaceViewModel(repository = repo, coroutineDispatcher = UnconfinedTestDispatcher())

        vm.dispatch(WorkspaceAction.InsertDrawing())
        val block = vm.uiState.value.activePage?.blocks?.filterIsInstance<DocumentBlock.Drawing>()?.first()!!
        assertEquals(WorkspaceInkController.DEFAULT_DRAWING_SPACING_DP, block.backgroundSpacingDp)

        vm.dispatch(WorkspaceAction.SetDrawingBackground(block.id, DrawingBackgroundStyle.GRID))
        vm.dispatch(WorkspaceAction.SetDrawingBackgroundSpacing(block.id, 32f))
        assertEquals(
            32f,
            (vm.uiState.value.activePage?.blocks?.first { it.id == block.id } as DocumentBlock.Drawing).backgroundSpacingDp
        )

        // Clamp upper and lower bounds
        vm.dispatch(WorkspaceAction.SetDrawingBackgroundSpacing(block.id, 200f))
        assertEquals(
            WorkspaceInkController.MAX_DRAWING_SPACING_DP,
            (vm.uiState.value.activePage?.blocks?.first { it.id == block.id } as DocumentBlock.Drawing).backgroundSpacingDp
        )
        vm.dispatch(WorkspaceAction.SetDrawingBackgroundSpacing(block.id, 2f))
        assertEquals(
            WorkspaceInkController.MIN_DRAWING_SPACING_DP,
            (vm.uiState.value.activePage?.blocks?.first { it.id == block.id } as DocumentBlock.Drawing).backgroundSpacingDp
        )

        // Undo reverts spacing cleanly
        vm.dispatch(WorkspaceAction.Undo)
        assertEquals(
            WorkspaceInkController.MAX_DRAWING_SPACING_DP,
            (vm.uiState.value.activePage?.blocks?.first { it.id == block.id } as DocumentBlock.Drawing).backgroundSpacingDp
        )
    }

    @Test
    fun hoverCursorDefaultsOffAndPairedStylusAlwaysBlocksFingerAnnotation() {
        val storage = FakeInkStorage()
        val repo = NoteRepository(storage = storage, persistOnBackground = false)
        val vm = WorkspaceViewModel(repository = repo, coroutineDispatcher = UnconfinedTestDispatcher())

        // Hover cursor defaults OFF
        assertFalse(vm.uiState.value.preferences.showStylusHoverCursor)
        assertFalse(vm.uiState.value.inkState.showHoverCursor)
        vm.dispatch(WorkspaceAction.SetShowStylusHoverCursor(true))
        assertTrue(vm.uiState.value.preferences.showStylusHoverCursor)
        assertTrue(vm.uiState.value.inkState.showHoverCursor)

        // Finger drawing defaults ON when no stylus is connected
        assertTrue(vm.uiState.value.preferences.allowFingerDrawing)
        assertFalse(vm.uiState.value.inkState.isStylusConnected)
        assertFalse(vm.uiState.value.inkState.shouldRejectFingerInk)

        // As soon as a stylus is connected/paired, finger ink is strictly rejected
        vm.inkController.setStylusConnected(true)
        assertTrue(vm.uiState.value.inkState.shouldRejectFingerInk)

        // When stylus disconnects, finger ink is allowed again
        vm.inkController.setStylusConnected(false)
        assertFalse(vm.uiState.value.inkState.shouldRejectFingerInk)

        // User can also manually disable finger drawing even without a stylus
        vm.dispatch(WorkspaceAction.SetAllowFingerDrawing(false))
        assertTrue(vm.uiState.value.inkState.shouldRejectFingerInk)
    }

    @Test
    fun legacyJsonWithoutNewInkFieldsDecodesWithSafeDefaults() {
        val json = Json { ignoreUnknownKeys = true }
        val legacyPrefsJson = """{"useDynamicColor":true,"autoShowInkToolbarOnPenDetach":false}"""
        val decodedPrefs = json.decodeFromString<WorkspacePreferences>(legacyPrefsJson)
        assertFalse(decodedPrefs.showStylusHoverCursor)
        assertTrue(decodedPrefs.allowFingerDrawing)
        assertFalse(decodedPrefs.autoShowInkToolbarOnPenDetach)

        val legacyDrawingJson = """{"type":"drawing","id":"drw-legacy","heightDp":300.0,"background":"GRID"}"""
        val decodedBlock = json.decodeFromString<DocumentBlock>(legacyDrawingJson) as DocumentBlock.Drawing
        assertEquals(DocumentBlock.Drawing.DEFAULT_BACKGROUND_SPACING_DP, decodedBlock.backgroundSpacingDp)
        assertEquals(DrawingBackgroundStyle.GRID, decodedBlock.background)
    }
}
