package chromahub.rhythm.app.features.online

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PlaylistImportFlowTest {
    private val tracks = listOf(PlTrack("abcdefghijk", "Song", "Artist", 1000, null))

    @Test fun successfulImportSavesBeforeStartingDownloads() = runBlocking {
        val events = mutableListOf<String>()
        val result = importSharedPlaylist({ Result.success(tracks) }, { events.add("save") }, { events.add("download"); null }).getOrThrow()
        assertEquals(listOf("save", "download"), events)
        assertEquals(1, result.count)
        assertNull(result.downloadError)
    }
    @Test fun networkErrorDoesNotErasePlaylist() = runBlocking {
        val result = importSharedPlaylist({ Result.failure(IOException("network")) }, { fail("must not save") }, { fail("must not download"); null })
        assertTrue(result.isFailure)
    }
    @Test fun storageFailureIsReturnedInsteadOfEscapingCoroutine() = runBlocking {
        val result = importSharedPlaylist({ Result.success(tracks) }, { throw IOException("storage") }, { fail("must not download"); null })
        assertEquals("storage", result.exceptionOrNull()?.message)
    }
    @Test fun downloadPreparationFailurePreservesSuccessfullyImportedPlaylist() = runBlocking {
        var saved = false
        val result = importSharedPlaylist({ Result.success(tracks) }, { saved = true }, { throw IllegalStateException("download unavailable") }).getOrThrow()
        assertTrue(saved)
        assertEquals("download unavailable", result.downloadError)
    }
    @Test fun cancellationIsNotConvertedToSuccessOrUserError() = runBlocking {
        val error = runCatching { importSharedPlaylist({ throw CancellationException("cancelled") }, { fail("must not save") }, { null }) }.exceptionOrNull()
        assertTrue(error is CancellationException)
    }
}
