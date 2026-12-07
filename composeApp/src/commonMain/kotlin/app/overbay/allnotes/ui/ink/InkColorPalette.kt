package app.overbay.allnotes.ui.ink

import androidx.compose.ui.graphics.Color
import app.overbay.allnotes.model.InkColorToken

/**
 * Theme-adaptive ink swatch resolver so strokes written in Light mode remain effortlessly
 * legible in Dark mode (and vice versa) across Android, Windows Desktop, and Web.
 */
object InkColorPalette {
    fun resolve(token: InkColorToken, isDark: Boolean): Color = when (token) {
        InkColorToken.AUTO_INK -> if (isDark) Color(0xFFECEFF4) else Color(0xFF1A1C20)
        InkColorToken.INDIGO -> if (isDark) Color(0xFF8FA8FF) else Color(0xFF3949AB)
        InkColorToken.CRIMSON -> if (isDark) Color(0xFFFF7A85) else Color(0xFFC62828)
        InkColorToken.EMERALD -> if (isDark) Color(0xFF5CE1A6) else Color(0xFF1B7F56)
        InkColorToken.AMBER -> if (isDark) Color(0xFFFFCA58) else Color(0xFFD47B00)
        InkColorToken.VIOLET -> if (isDark) Color(0xFFC792FF) else Color(0xFF7B3FE4)
        InkColorToken.SKY -> if (isDark) Color(0xFF67D1FF) else Color(0xFF0277BD)
        InkColorToken.SLATE -> if (isDark) Color(0xFFA8B3C2) else Color(0xFF546274)
    }

    fun resolveArgb(token: InkColorToken, isDark: Boolean): Int {
        val c = resolve(token, isDark)
        val a = (c.alpha * 255f).toInt().coerceIn(0, 255)
        val r = (c.red * 255f).toInt().coerceIn(0, 255)
        val g = (c.green * 255f).toInt().coerceIn(0, 255)
        val b = (c.blue * 255f).toInt().coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }
}
