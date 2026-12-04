package chromahub.rhythm.app.features.online

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** A stable video identity, never an expiring googlevideo URL. */
data class SongSource(val id: String, val title: String, val artist: String, val durationMs: Long, val artwork: String?) {
    val videoUrl: String get() = "https://www.youtube.com/watch?v=$id"
}

internal class NoAvailableSongException(title: String, cause: Throwable) :
    IOException("YouTube не отдаёт исходную запись. Доступная замена для «$title» не найдена", cause)

/** Prefer the same song/version, rather than blindly taking the first search result. */
internal object SongSourceMatcher {
    private val ignored = setOf("official", "music", "video", "audio", "lyrics", "lyric", "visualizer", "hd", "hq", "4k", "1080p", "720p", "клип", "официальный", "текст", "remastered", "remaster", "version", "full", "feat", "ft", "featuring", "explicit", "dirty", "clean", "edit")
    private val unknown = setOf("unknown", "unknown artist", "неизвестный исполнитель", "без названия")

    private val cyrillic = mapOf('а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d", 'е' to "e",
        'ж' to "zh", 'з' to "z", 'и' to "i", 'к' to "k", 'л' to "l", 'м' to "m", 'н' to "n", 'о' to "o",
        'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t", 'у' to "u", 'ф' to "f", 'х' to "kh", 'ц' to "ts",
        'ч' to "ch", 'ш' to "sh", 'щ' to "sch", 'ъ' to "", 'ы' to "y", 'ь' to "", 'э' to "e", 'ю' to "yu", 'я' to "ya")
    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim().replace(Regex("\\s+"), " ")

    private fun latin(value: String) = normalize(value).map { cyrillic[it] ?: it.toString() }.joinToString("")
    private fun artist(value: String) = latin(value).replace(Regex("(?:\\btopic\\b|\\bofficial\\b|vevo)"), "").replace(" ", "")
    private fun words(value: String) = latin(value).split(' ').filter { it.isNotBlank() && it !in ignored }.toSet()
    private fun titleWords(value: String): Set<String> = words(value.split(Regex("\\s+[-–—]\\s+")).joinToString(" ") {
        it.replace(Regex("(?i)\\s*[\\[(]?(?:feat\\.?|ft\\.?|featuring)\\s+.*$"), "")
    })
    private fun versions(value: String): Set<String> {
        val s = normalize(value)
        return buildSet {
            if ("slowed" in s || "замедл" in s) add("slowed")
            if ("ultra slowed" in s || "super slowed" in s) add("ultra slowed")
            if ("sped up" in s || "speed up" in s || "ускор" in s || "nightcore" in s) add("sped up")
            if ("reverb" in s) add("reverb")
            if (Regex("\\b(remix|ремикс)\\b").containsMatchIn(s)) add("remix")
            if (Regex("\\b(live|concert|концерт)\\b").containsMatchIn(s)) add("live")
            if (Regex("\\b(cover|кавер)\\b").containsMatchIn(s)) add("cover")
            if (Regex("\\b(karaoke|караоке)\\b").containsMatchIn(s)) add("karaoke")
            if (Regex("\\b(instrumental|инструментал)\\b").containsMatchIn(s)) add("instrumental")
        }
    }

    fun score(original: SongSource, candidate: SongSource): Double? {
        if (candidate.id == original.id || !Regex("[A-Za-z0-9_-]{11}").matches(candidate.id)) return null
        if (normalize(original.title) in unknown || original.title.isBlank()) return null
        val originalVersions = versions(original.title)
        val candidateVersions = versions(candidate.title)
        val softVersions = setOf("reverb", "ultra slowed")
        if (originalVersions - softVersions != candidateVersions - softVersions) return null
        val versionPenalty = (originalVersions.minus(candidateVersions).size + candidateVersions.minus(originalVersions).size) * 4.0
        val owner = artist(original.artist)
        val lead = artist(original.artist.split(Regex("(?i)\\s+(?:feat\\.?|ft\\.?|featuring)\\s+|\\s*[,;&×]\\s*")).first())
        val candidateOwner = artist(candidate.artist)
        val titleArtist = latin(candidate.title).replace(" ", "")
        val ownerKnown = owner.isNotBlank() && normalize(original.artist) !in unknown
        val artistMatch = ownerKnown && (owner == candidateOwner ||
            (owner.length >= 3 && (owner in candidateOwner || owner in titleArtist)) ||
            (lead.length >= 4 && (lead == candidateOwner || lead in candidateOwner || lead in titleArtist)))
        val artistWords = words(original.artist)
        val left = titleWords(original.title) - artistWords
        val right = (titleWords(candidate.title) - artistWords).filterNot {
            Regex("(?:19|20)[0-9]{2}").matches(it) && it !in left
        }.toSet()
        if (left.isEmpty() || right.isEmpty()) return null
        val overlap = left.intersect(right).size.toDouble() / maxOf(left.size, right.size)
        if (overlap < 0.72 || (!ownerKnown && overlap < 0.95)) return null
        if (ownerKnown && !artistMatch) return null
        val durationScore = if (original.durationMs > 0 && candidate.durationMs > 0) {
            val exactSong = artistMatch && overlap >= 0.99
            val margin = if (exactSong) maxOf(12_000L, (original.durationMs * 0.35).toLong())
                else maxOf(12_000L, minOf(30_000L, (original.durationMs * 0.15).toLong()))
            val difference = abs(original.durationMs - candidate.durationMs)
            if (difference > margin) return null
            1.0 - difference.toDouble() / margin
        } else 0.0
        return overlap * 70 + (if (artistMatch) 20 else 0) + durationScore * 10 - versionPenalty
    }

    fun rank(original: SongSource, candidates: List<SongSource>): List<SongSource> = candidates
        .distinctBy { it.id }.mapNotNull { candidate -> score(original, candidate)?.let { candidate to it } }
        .sortedByDescending { it.second }.map { it.first }
}

/** Only public search results are used; paid/private/login restrictions are not overridden. */
internal class SongSourceRecovery(
    private val search: suspend (String) -> List<SongSource>,
    private val resolve: suspend (SongSource, Int) -> ResolvedAudio,
    private val unavailable: (Exception) -> Boolean,
    private val probe: suspend (ResolvedAudio) -> Unit = {}
) {
    private val confirmed = ConcurrentHashMap<String, SongSource>()
    private val selected = ConcurrentHashMap<String, SongSource>()
    private val repairs = Semaphore(3)

    fun seed(values: Map<String, SongSource>) { confirmed.putAll(values) }
    fun snapshot(): Map<String, SongSource> = confirmed.toMap()
    fun confirm(originalId: String, replacement: SongSource) {
        if (originalId != replacement.id) confirmed[originalId] = replacement
        selected.remove(originalId)
    }
    fun forgetAttempt(originalId: String) { selected.remove(originalId) }

    suspend fun audio(original: SongSource, alternative: Int): ResolvedAudio {
        val known = selected[original.id] ?: confirmed[original.id] ?: original
        val failure = try {
            return resolve(known, alternative).copy(source = known)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!unavailable(error)) throw error
            selected.remove(original.id)
            confirmed.remove(original.id)
            error
        }
        return repairs.withPermit {
            val queryArtist = original.artist.replace(Regex("(?i)\\s*-?\\s*topic$"), "").trim()
            val candidates = search("$queryArtist ${original.title}".trim())
            for (candidate in SongSourceMatcher.rank(original, candidates).take(6)) {
                try {
                    val audio = resolve(candidate, alternative).copy(source = candidate)
                    probe(audio)
                    selected[original.id] = candidate
                    return@withPermit audio
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A search result is not necessarily playable in the user's region.
                }
            }
            throw NoAvailableSongException(original.title, failure)
        }
    }
}

internal object SongReplacementCodec {
    fun encode(values: Map<String, SongSource>): String = JSONObject().apply {
        values.entries.take(2000).forEach { (id, value) ->
            put(id, JSONObject().put("id", value.id).put("title", value.title).put("artist", value.artist)
                .put("durationMs", value.durationMs).put("artwork", value.artwork ?: JSONObject.NULL))
        }
    }.toString()

    fun decode(raw: String): Map<String, SongSource> = runCatching {
        val json = JSONObject(raw)
        json.keys().asSequence().take(2000).mapNotNull { key ->
            val row = json.optJSONObject(key) ?: return@mapNotNull null
            val id = row.optString("id")
            if (!Regex("[A-Za-z0-9_-]{11}").matches(key) || !Regex("[A-Za-z0-9_-]{11}").matches(id)) return@mapNotNull null
            key to SongSource(id, row.optString("title"), row.optString("artist"), row.optLong("durationMs").coerceAtLeast(0), row.opt("artwork") as? String)
        }.toMap()
    }.getOrDefault(emptyMap())
}
