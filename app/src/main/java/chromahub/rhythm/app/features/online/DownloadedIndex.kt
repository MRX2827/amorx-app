package chromahub.rhythm.app.features.online

import org.json.JSONArray

/** Read legacy/partially restored indices without trusting Gson's non-null Kotlin fields. */
internal fun decodeDownloadedIndex(raw: String, exists: (String) -> Boolean): List<DownloadedTrack> {
    val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        val row = array.optJSONObject(index) ?: return@mapNotNull null
        val id = (row.opt("id") as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val path = (row.opt("audioPath") as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        if (!runCatching { exists(path) }.getOrDefault(false)) return@mapNotNull null
        DownloadedTrack(
            id, (row.opt("videoUrl") as? String)?.takeIf { it.isNotBlank() } ?: "https://www.youtube.com/watch?v=$id",
            row.opt("title") as? String ?: id, row.opt("artist") as? String ?: "",
            row.optLong("durationMs").coerceAtLeast(0), path, row.opt("artworkPath") as? String,
            row.optLong("sizeBytes").coerceAtLeast(0), row.optLong("addedAt").coerceAtLeast(0)
        )
    }.distinctBy { it.id }
}
