package dev.vibecook.flux.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** The web client's icons (web/src/components/Icon.tsx). */
object Icons {
    val search = line("search", "M10.5 17a6.5 6.5 0 1 0 0-13 6.5 6.5 0 0 0 0 13zM15.5 15.5 20 20")
    val play = solid("play", "M7 4.5v15l12.5-7.5z")
    val pause = solid("pause", "M7 5h3.5v14H7zM13.5 5H17v14h-3.5z")
    val check = line("check", "m5 12.5 4.5 4.5L19 7.5")
    val restart = line("restart", "M4.5 12a7.5 7.5 0 1 0 2.2-5.3M4.5 4v4h4")
    val subtitles = line("subtitles", "M3.5 5.5h17v13h-17zM7 11h4M13 11h4M7 14.5h7M16 14.5h1")
    val audio = line(
        "audio",
        "M9 18V6l10-2v12M9 18a2.5 2.5 0 1 1-5 0 2.5 2.5 0 0 1 5 0zM19 16a2.5 2.5 0 1 1-5 0 2.5 2.5 0 0 1 5 0z",
    )
    val folder = line("folder", "M3.5 6.5h6l2 2h9v10h-17z")
    val film = line("film", "M4 4h16v16H4zM8 4v16M16 4v16M4 8h4M4 12h4M4 16h4M16 8h4M16 12h4M16 16h4")
    val tv = line("tv", "M3.5 6.5h17v11h-17zM8 21h8M9 2.5l3 4 3-4")

    /** The Flux mark, two slashes on a grid of 31 x 24. */
    val mark = ImageVector.Builder("mark", 31.dp, 24.dp, 31f, 24f)
        .addPath(addPathNodes("M0 24 18 0h7L7 24z"), fill = SolidColor(Color.White))
        .addPath(addPathNodes("M14 24 26 8h5L19 24z"), fill = SolidColor(Color.White), fillAlpha = 0.45f)
        .build()

    private fun line(name: String, path: String) = icon(name).addPath(
        addPathNodes(path), stroke = SolidColor(Color.White), strokeLineWidth = 1.6f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
    ).build()

    private fun solid(name: String, path: String) =
        icon(name).addPath(addPathNodes(path), fill = SolidColor(Color.White)).build()

    private fun icon(name: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
}
