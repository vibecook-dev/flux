package dev.vibecook.flux.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.LocalTextStyle

/** The web client's dark tokens (web/src/styles/tokens.css). */
object Palette {
    val canvas = Color(0xFF0B0B0E)
    val panel = Color(0xFF17171C)
    val panelRaised = Color(0xFF202027)
    val panelHigh = Color(0xFF2B2B33)
    val text = Color(0xFFF3F3F0)

    /** The dimmest text that is still readable from a sofa. */
    val textDim = text.copy(alpha = 0.7f)
    val textDark = Color(0xFF0B0B0E)
    val focus = Color.White
    val warning = Color(0xFFFF8A75)
}

/**
 * The web client's light display type, in sizes for three metres. A Fire TV
 * draws 960 x 540 dp whatever its resolution.
 */
object Type {
    val hero = TextStyle(fontSize = 40.sp, lineHeight = 44.sp, fontWeight = FontWeight.Light, letterSpacing = (-0.02).em)
    val title = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Light, letterSpacing = (-0.01).em)
    val heading = TextStyle(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium)
    val body = TextStyle(fontSize = 15.sp, lineHeight = 22.sp)
    val label = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
    val caption = TextStyle(fontSize = 14.sp, lineHeight = 18.sp)
}

/** What a TV may crop from the picture's edges, about 5 percent. */
object Overscan {
    val horizontal = 48.dp
    val vertical = 27.dp
}

@Composable
fun FluxTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalContentColor provides Palette.text,
        LocalTextStyle provides Type.body,
        content = content,
    )
}
