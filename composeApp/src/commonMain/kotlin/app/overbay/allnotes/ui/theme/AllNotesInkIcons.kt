package app.overbay.allnotes.ui.theme

import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Rounded 24x24 vector icons dedicated to stylus, ink tools, and drawing canvas controls.
 */
object AllNotesInkIcons {

    val Stylus: ImageVector by lazy {
        strokedVectorIcon("Stylus") {
            moveTo(17.8f, 3.4f)
            arcTo(2.0f, 2.0f, 0f, false, true, 20.6f, 6.2f)
            lineTo(9.2f, 17.6f)
            lineTo(4.5f, 19.5f)
            lineTo(6.4f, 14.8f)
            close()
            moveTo(15.2f, 6f)
            lineTo(18f, 8.8f)
            moveTo(13.5f, 19.5f)
            lineTo(19.5f, 19.5f)
        }
    }

    val PenNib: ImageVector by lazy {
        strokedVectorIcon("PenNib") {
            moveTo(12f, 3.5f)
            lineTo(17.5f, 10.5f)
            lineTo(15f, 19.5f)
            lineTo(9f, 19.5f)
            lineTo(6.5f, 10.5f)
            close()
            moveTo(12f, 3.5f)
            lineTo(12f, 11.5f)
            moveTo(12f, 13.5f)
            arcTo(1.2f, 1.2f, 0f, true, true, 11.99f, 13.5f)
            close()
        }
    }

    val Ballpoint: ImageVector by lazy {
        strokedVectorIcon("Ballpoint") {
            moveTo(16.8f, 3.8f)
            lineTo(20.2f, 7.2f)
            lineTo(9.4f, 18f)
            lineTo(5f, 19f)
            lineTo(6f, 14.6f)
            close()
            moveTo(14.5f, 6.1f)
            lineTo(17.9f, 9.5f)
        }
    }

    val Pencil: ImageVector by lazy {
        strokedVectorIcon("Pencil") {
            moveTo(15.5f, 4.2f)
            lineTo(19.8f, 8.5f)
            lineTo(9.2f, 19.1f)
            lineTo(4.2f, 19.8f)
            lineTo(4.9f, 14.8f)
            close()
            moveTo(6.5f, 13.2f)
            lineTo(10.8f, 17.5f)
            moveTo(13.4f, 6.3f)
            lineTo(17.7f, 10.6f)
        }
    }

    val HighlighterMarker: ImageVector by lazy {
        strokedVectorIcon("HighlighterMarker") {
            moveTo(14.5f, 4f)
            lineTo(20f, 9.5f)
            lineTo(11.5f, 18f)
            lineTo(6f, 12.5f)
            close()
            moveTo(6f, 12.5f)
            lineTo(4f, 17.5f)
            lineTo(7.5f, 19.5f)
            lineTo(11.5f, 18f)
            moveTo(4f, 20.5f)
            lineTo(20f, 20.5f)
        }
    }

    val Eraser: ImageVector by lazy {
        strokedVectorIcon("Eraser") {
            moveTo(14.2f, 4.6f)
            lineTo(20.2f, 10.6f)
            lineTo(11.6f, 19.2f)
            lineTo(6.4f, 19.2f)
            lineTo(3.8f, 16.6f)
            arcTo(1.8f, 1.8f, 0f, false, true, 3.8f, 14f)
            close()
            moveTo(9.4f, 9.4f)
            lineTo(15.4f, 15.4f)
            moveTo(11.6f, 19.2f)
            lineTo(20f, 19.2f)
        }
    }

    val ExpandCanvas: ImageVector by lazy {
        strokedVectorIcon("ExpandCanvas") {
            moveTo(14.5f, 4.5f)
            lineTo(19.5f, 4.5f)
            lineTo(19.5f, 9.5f)
            moveTo(19.5f, 4.5f)
            lineTo(13.5f, 10.5f)
            moveTo(9.5f, 19.5f)
            lineTo(4.5f, 19.5f)
            lineTo(4.5f, 14.5f)
            moveTo(4.5f, 19.5f)
            lineTo(10.5f, 13.5f)
        }
    }

    val VisibilityOn: ImageVector by lazy {
        strokedVectorIcon("VisibilityOn") {
            moveTo(2.8f, 12f)
            curveTo(5.2f, 7.6f, 8.4f, 5.8f, 12f, 5.8f)
            curveTo(15.6f, 5.8f, 18.8f, 7.6f, 21.2f, 12f)
            curveTo(18.8f, 16.4f, 15.6f, 18.2f, 12f, 18.2f)
            curveTo(8.4f, 18.2f, 5.2f, 16.4f, 2.8f, 12f)
            close()
            moveTo(12f, 9.4f)
            arcTo(2.6f, 2.6f, 0f, true, true, 11.99f, 9.4f)
            close()
        }
    }

    val VisibilityOff: ImageVector by lazy {
        strokedVectorIcon("VisibilityOff") {
            moveTo(4f, 4f)
            lineTo(20f, 20f)
            moveTo(9.6f, 6.2f)
            curveTo(10.4f, 5.9f, 11.2f, 5.8f, 12f, 5.8f)
            curveTo(15.6f, 5.8f, 18.8f, 7.6f, 21.2f, 12f)
            curveTo(20.1f, 14f, 18.8f, 15.5f, 17.2f, 16.6f)
            moveTo(6.6f, 7.6f)
            curveTo(5.1f, 8.7f, 3.8f, 10.2f, 2.8f, 12f)
            curveTo(5.2f, 16.4f, 8.4f, 18.2f, 12f, 18.2f)
            curveTo(13.1f, 18.2f, 14.1f, 18f, 15.1f, 17.6f)
        }
    }

    val PaperGrid: ImageVector by lazy {
        strokedVectorIcon("PaperGrid") {
            moveTo(4.5f, 4.5f)
            lineTo(19.5f, 4.5f)
            lineTo(19.5f, 19.5f)
            lineTo(4.5f, 19.5f)
            close()
            moveTo(4.5f, 9.5f)
            lineTo(19.5f, 9.5f)
            moveTo(4.5f, 14.5f)
            lineTo(19.5f, 14.5f)
            moveTo(9.5f, 4.5f)
            lineTo(9.5f, 19.5f)
            moveTo(14.5f, 4.5f)
            lineTo(14.5f, 19.5f)
        }
    }

    val Minus: ImageVector by lazy {
        strokedVectorIcon("Minus") {
            moveTo(5.5f, 12f)
            lineTo(18.5f, 12f)
        }
    }
}
