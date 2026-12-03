package chromahub.rhythm.app.features.online

import chromahub.rhythm.app.features.online.account.CloudMusicRestorePreview
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class CloudDownloadIdentityTest {
    @Test fun expiredCdnUrlInBackupUsesStableVideoId() {
        val track = CloudMusicRestorePreview.decodeTrack(JsonParser.parseString("""{"id":"abcdefghijk","videoUrl":"https://rr1.googlevideo.com/videoplayback?expire=1","title":"Song"}"""))!!
        assertEquals("abcdefghijk", track.id)
        assertEquals("https://www.youtube.com/watch?v=abcdefghijk", track.json().get("videoUrl").asString)
    }
    @Test fun legacyOfflineIdWithoutUrlStillRestores() {
        val track = CloudMusicRestorePreview.decodeTrack(JsonParser.parseString("""{"id":"offline_abcdefghijk","durationMs":1234}"""))!!
        assertEquals("abcdefghijk", track.id)
        assertEquals(1234L, track.durationMs)
    }
    @Test fun unidentifiableTrackIsSkippedInsteadOfRequestingInvalidMediaUrl() {
        assertNull(CloudMusicRestorePreview.decodeTrack(JsonParser.parseString("""{"videoUrl":"https://rr1.googlevideo.com/videoplayback?expire=1"}""")))
    }
}
