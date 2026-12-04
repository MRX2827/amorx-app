package chromahub.rhythm.app.features.online

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SongSourceRecoveryTest {
    private val original = SongSource("AAAAAAAAAAA", "Keep Their Heads Ringin’", "Dr. Dre - Topic", 300_000, null)
    private val replacement = SongSource("BBBBBBBBBBB", "Dr. Dre - Keep Their Heads Ringin' (Official Music Video)", "DrDreVEVO", 303_000, "https://example.com/cover.jpg")

    @Test fun recognizesOfficialVersionDespitePunctuationAndChannelSuffix() {
        assertNotNull(SongSourceMatcher.score(original, replacement))
    }
    @Test fun actualUnavailableDeviceRecordingsMatchAvailablePublicVersions() {
        assertNotNull(SongSourceMatcher.score(original.copy(durationMs=238_000),
            replacement.copy(title="Dr. Dre – Keep Their Heads Ringin' Lyrics",artist="MihLyrics",durationMs=307_000)))
        assertNotNull(SongSourceMatcher.score(original.copy(title="ESPAÇO LIMINAL (Ultra Slowed)",artist="NXGHT! - Topic",durationMs=159_000),
            replacement.copy(title="ESPAÇO LIMINAL - NXGHT! (Ultra Slowed)",artist="Xvibe",durationMs=179_000)))
    }
    @Test fun wrongArtistAndInstrumentalAreNotSilentlySubstituted() {
        assertNull(SongSourceMatcher.score(original, replacement.copy(title=original.title, artist="Other Artist")))
        assertNull(SongSourceMatcher.score(original, replacement.copy(title=replacement.title+" instrumental")))
    }
    @Test fun slowedRecordingPrefersSameSpeedAndNeverNormalSpeed() {
        val slow = original.copy(title="ESPAÇO LIMINAL (Ultra Slowed)",artist="NXGHT!",durationMs=158_000)
        val exact = replacement.copy(title="NXGHT! - Espaco Liminal (ultra slowed)",artist="NXGHT",durationMs=159_000)
        assertNotNull(SongSourceMatcher.score(slow,exact))
        assertNull(SongSourceMatcher.score(slow,exact.copy(title="NXGHT! - Espaco Liminal")))
    }
    @Test fun collaborationUsesLeadArtistAndTitleEvidence() {
        assertNotNull(SongSourceMatcher.score(original.copy(title="See You Again",artist="Wiz Khalifa, Charlie Puth"),replacement.copy(title="Wiz Khalifa - See You Again ft. Charlie Puth",artist="Wiz Khalifa")))
    }
    @Test fun featuredArtistsDoNotHideTheSameSong() {
        assertNotNull(SongSourceMatcher.score(original.copy(title="2 Of Amerikaz Most Wanted",artist="2Pac - Topic",durationMs=247_000),
            replacement.copy(title="2Pac - 2 Of Amerikaz Most Wanted (feat. Snoop Dogg)",artist="Seven Hip-Hop",durationMs=247_000)))
        assertNotNull(SongSourceMatcher.score(original.copy(title="The Next Episode",durationMs=162_000),
            replacement.copy(title="Dr. Dre - The Next Episode (Official Music Video) ft. Snoop Dogg, Kurupt, Nate Dogg",artist="Dr. Dre",durationMs=198_000)))
    }
    @Test fun cyrillicAndLatinArtistNamesMatchWithoutLosingTheTitle() {
        assertNotNull(SongSourceMatcher.score(original.copy(title="Мурас",artist="Mirbek Atabekov - Topic",durationMs=220_000),
            replacement.copy(title="Мирбек Атабеков - Мурас (Official Video)",artist="Mirbek Atabekov",durationMs=225_000)))
    }
    @Test fun longLoopsAndUnknownTitlesAreRejected() {
        assertNull(SongSourceMatcher.score(original,replacement.copy(durationMs=3_600_000)))
        assertNull(SongSourceMatcher.score(original.copy(title="Без названия"),replacement))
    }
    @Test fun unavailableOriginalFindsAndProbesAReplacement() = runBlocking {
        var searches = 0;var probes = 0
        val recovery = SongSourceRecovery({ searches++;listOf(replacement) }, { source,_ ->
            if(source.id==original.id) throw IOException("unavailable")
            ResolvedAudio("https://example.com/audio", "m4a")
        }, { it.message=="unavailable" }, { probes++ })
        val result = recovery.audio(original,0)
        assertEquals(replacement,result.source)
        assertEquals(1,searches);assertEquals(1,probes)
        assertTrue(recovery.snapshot().isEmpty())
        recovery.confirm(original.id,replacement)
        assertEquals(replacement,recovery.snapshot()[original.id])
        recovery.audio(original,1)
        assertEquals(1,searches)
    }
    @Test fun rejectedAudioStreamMovesToNextCandidate() = runBlocking {
        val second=replacement.copy(id="CCCCCCCCCCC",durationMs=304_000)
        val recovery=SongSourceRecovery({listOf(replacement,second)}, {source,_->
            if(source.id==original.id) throw IOException("unavailable")
            ResolvedAudio(source.id,"m4a")
        },{it.message=="unavailable"},{ if(it.url==replacement.id) throw IOException("HTTP403") })
        assertEquals(second,recovery.audio(original,0).source)
    }
    @Test fun networkFailureDoesNotReplaceSong() = runBlocking {
        var searches=0
        val recovery=SongSourceRecovery({searches++;listOf(replacement)},{_,_->throw IOException("network")},{false})
        assertTrue(runCatching {recovery.audio(original,0)}.isFailure)
        assertEquals(0,searches)
    }
    @Test fun unavailableWithoutMatchIsTerminalAndPreservesCause() = runBlocking {
        val recovery=SongSourceRecovery({emptyList()},{_,_->throw IOException("unavailable")},{true})
        val error=runCatching {recovery.audio(original,0)}.exceptionOrNull()
        assertTrue(error is NoAvailableSongException)
        assertEquals("unavailable",error?.cause?.message)
    }
    @Test fun cancellationDoesNotTriggerAnotherCandidate() = runBlocking {
        val recovery=SongSourceRecovery({throw CancellationException()},{_,_->throw IOException("unavailable")},{true})
        assertTrue(runCatching {recovery.audio(original,0)}.exceptionOrNull() is CancellationException)
    }
    @Test fun replacementsSurviveJsonRoundTripWithoutSignedUrls() {
        val json=SongReplacementCodec.encode(mapOf(original.id to replacement))
        assertEquals(mapOf(original.id to replacement),SongReplacementCodec.decode(json))
        assertFalse(json.contains("googlevideo"))
        assertTrue(SongReplacementCodec.decode("invalid").isEmpty())
    }
}
