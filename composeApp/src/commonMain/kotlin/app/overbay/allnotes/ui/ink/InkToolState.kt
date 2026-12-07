package app.overbay.allnotes.ui.ink

import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkEraserMode
import app.overbay.allnotes.model.InkToolId

/**
 * Retained UI state for inline [app.overbay.allnotes.model.DocumentBlock.Drawing] blocks
 * and the toggleable full-page Annotation overlay.
 */
data class InkToolState(
    val isAnnotationOverlayActive: Boolean = false,
    val areAnnotationsVisible: Boolean = true,
    val isInkToolbarVisible: Boolean = false,
    val activeDrawingBlockId: String? = null,
    val fullScreenDrawingBlockId: String? = null,
    val activeTool: InkToolId = InkToolId.PEN,
    val previousNonEraserTool: InkToolId = InkToolId.PEN,
    val isTempButtonEraserActive: Boolean = false,
    val eraserMode: InkEraserMode = InkEraserMode.STROKE,
    val activeColor: InkColorToken = InkColorToken.AUTO_INK,
    val strokeWidthByTool: Map<InkToolId, Float> = defaultStrokeWidths(),
    val showHoverCursor: Boolean = false,
    val allowFingerDrawing: Boolean = true,
    val isStylusConnected: Boolean = false
) {
    /** The tool actually in effect right now (honoring Stylo 2 BUTTON_STYLUS_PRIMARY hold-to-erase). */
    val effectiveTool: InkToolId
        get() = if (isTempButtonEraserActive) InkToolId.ERASER else activeTool

    /** True whenever finger touches must be blocked from drawing/annotating (paired stylus or finger toggle off). */
    val shouldRejectFingerInk: Boolean
        get() = isStylusConnected || !allowFingerDrawing

    fun widthDpFor(tool: InkToolId = effectiveTool): Float =
        strokeWidthByTool[tool] ?: tool.defaultWidthDp

    companion object {
        fun defaultStrokeWidths(): Map<InkToolId, Float> = mapOf(
            InkToolId.PEN to InkToolId.PEN.defaultWidthDp,
            InkToolId.BALLPOINT to InkToolId.BALLPOINT.defaultWidthDp,
            InkToolId.PENCIL to InkToolId.PENCIL.defaultWidthDp,
            InkToolId.HIGHLIGHTER to InkToolId.HIGHLIGHTER.defaultWidthDp,
            InkToolId.ERASER to InkToolId.ERASER.defaultWidthDp
        )
    }
}

/**
 * Hardware stylus, Stylo 2 broadcast, and presentation-remote navigation events emitted by
 * platform hosts (Android `MainActivity` / `FrontBufferedInkView`).
 */
sealed interface StylusHardwareEvent {
    data class DoubleTap(val taps: Int, val gesture: String) : StylusHardwareEvent
    data class Charger(val attached: Boolean, val gesture: String) : StylusHardwareEvent
    data class PrimaryButtonChanged(val pressed: Boolean, val timestampMs: Long) : StylusHardwareEvent
    /** [direction] = -1 for Page Up (scroll up), +1 for Page Down (scroll down). */
    data class PageScroll(val direction: Int, val token: Long) : StylusHardwareEvent
    /** Vertical mouse-wheel / Stylo 2 scroll delta in pixels (positive = scroll down). */
    data class VerticalScrollDelta(val deltaPx: Float, val token: Long) : StylusHardwareEvent
}
