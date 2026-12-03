package chromahub.rhythm.app.features.online

import kotlinx.coroutines.CancellationException

internal data class PlaylistImportOutcome(val count: Int, val downloadError: String?)

/** Keep an imported playlist available even when preparing offline downloads fails. */
internal suspend fun importSharedPlaylist(
    fetch: suspend () -> Result<List<PlTrack>>,
    save: (List<PlTrack>) -> Unit,
    startDownloads: () -> String?
): Result<PlaylistImportOutcome> = try {
    val tracks = fetch().getOrThrow()
    save(tracks)
    val error = try {
        startDownloads()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        error.message ?: "Не удалось начать скачивание"
    }
    Result.success(PlaylistImportOutcome(tracks.size, error))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.failure(error)
}
