package dev.vibecook.flux.core

internal inline fun <reified T> decodeSample(json: String): T = wire.decodeFromString(json)

/** [fields] is more JSON, starting with a comma. */
fun sampleItem(
    id: Long = 1, kind: String = "movie", title: String = "Title", available: Boolean = true, fields: String = "",
): MediaItem = decodeSample(
    """{"id":$id,"kind":"$kind","title":"$title","available":$available,"badges":[],"added_at":0$fields}""",
)
