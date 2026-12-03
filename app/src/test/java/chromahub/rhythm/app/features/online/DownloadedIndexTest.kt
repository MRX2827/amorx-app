package chromahub.rhythm.app.features.online

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class DownloadedIndexTest {
    @Test fun oldReaderCrashesOnRestoredNullPathButNewReaderKeepsValidTracks() {
        val raw = """[{"id":"bad","audioPath":null},{"id":"good","audioPath":"/audio/good","title":null,"artist":null}]"""
        val legacy = Gson().fromJson(raw, Array<DownloadedTrack>::class.java).toList()
        assertTrue(runCatching { legacy.filter { File(it.audioPath).exists() } }.isFailure)
        val recovered = decodeDownloadedIndex(raw) { it == "/audio/good" }
        assertEquals(listOf("good"), recovered.map { it.id })
        assertEquals("good", recovered.single().title)
        assertEquals("", recovered.single().artist)
    }
    @Test fun malformedJsonDoesNotCrashStartup() {
        assertTrue(decodeDownloadedIndex("[unfinished") { true }.isEmpty())
    }
    @Test fun missingFilesAndDuplicateIdsAreIgnored() {
        val raw = """[{"id":"a","audioPath":"/a"},{"id":"a","audioPath":"/other"},{"id":"b","audioPath":"/missing"}]"""
        assertEquals(listOf("a"), decodeDownloadedIndex(raw) { it != "/missing" }.map { it.id })
    }
    @Test fun deniedFileAccessDoesNotCrashImport() {
        assertTrue(decodeDownloadedIndex("""[{"id":"a","audioPath":"/a"}]""") { throw SecurityException("denied") }.isEmpty())
    }
}
