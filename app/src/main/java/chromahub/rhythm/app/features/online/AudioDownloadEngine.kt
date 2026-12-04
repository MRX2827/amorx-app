package chromahub.rhythm.app.features.online

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

data class ResolvedAudio @JvmOverloads constructor(val url: String, val suffix: String, val source: SongSource? = null)

internal const val MAX_AUDIO_DOWNLOADS = 60
internal const val AUDIO_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; rv:153.0) Gecko/20100101 Firefox/153.0"

/** One shared pool for manual downloads, playlist imports and cloud restores. */
internal class AudioDownloadEngine(
    private val client: OkHttpClient,
    parallelism: Int = MAX_AUDIO_DOWNLOADS,
    private val chunkBytes: Long = 2L * 1024 * 1024,
    private val attempts: Int = 3,
    private val backoff: suspend (Int, Long) -> Unit = { attempt, serverDelay -> delay(maxOf(1000L * attempt * attempt, serverDelay)) }
) {
    private val slots = Semaphore(parallelism)

    suspend fun download(
        output: File,
        resolve: suspend (attempt: Int) -> ResolvedAudio,
        progress: (Float) -> Unit
    ): ResolvedAudio = slots.withPermit {
        for (attempt in 1..attempts) {
            currentCoroutineContext().ensureActive()
            try {
                // Resolve again for every attempt: a CDN URL may expire or reject one format.
                val audio = resolve(attempt)
                withContext(Dispatchers.IO) { transfer(audio.url, output, progress) }
                return@withPermit audio
            } catch (cancelled: CancellationException) {
                output.delete()
                throw cancelled
            } catch (error: Exception) {
                output.delete()
                if (attempt == attempts || error is NoAvailableSongException || (error is AudioHttpFailure && !error.retryable)) throw error
                progress(0f)
                backoff(attempt, (error as? AudioHttpFailure)?.retryAfterMillis ?: 0L)
            }
        }
        throw IOException("Не удалось скачать аудио")
    }

    private suspend fun transfer(url: String, output: File, progress: (Float) -> Unit) {
        val context = currentCoroutineContext()
        FileOutputStream(output, false).use { stream ->
            var offset = 0L
            var total: Long? = null
            while (true) {
                if (total?.let { offset >= it } == true) return
                context.ensureActive()
                val request = Request.Builder().url(url)
                    .header("User-Agent", AUDIO_USER_AGENT)
                    .header("Range", "bytes=$offset-${offset + chunkBytes - 1}")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.code == 416 && offset > 0 &&
                        response.header("Content-Range")?.trim()?.substringAfter("bytes */", "")?.toLongOrNull() == offset) {
                        return
                    }
                    if (!response.isSuccessful) throw AudioHttpFailure(response.code, response.header("Retry-After")?.toLongOrNull()?.coerceIn(0, 120)?.times(1000) ?: if (response.code == 429) 15_000L else 0L)
                    val type = response.header("Content-Type").orEmpty().lowercase()
                    if (type.startsWith("text/html") || type.startsWith("application/json")) {
                        throw IOException("Сервер вернул страницу ошибки вместо аудио")
                    }
                    val body = response.body ?: throw IOException("Сервер вернул пустой ответ")
                    if (response.code == 200) {
                        // A server may stop honouring Range midway. Never append a full file to a prefix.
                        stream.channel.truncate(0)
                        stream.channel.position(0)
                        val length = body.contentLength()
                        val count = copy(body.byteStream(), stream) { copied ->
                            context.ensureActive()
                            progress(if (length > 0) (copied.toFloat() / length).coerceIn(0f, 1f) else 0f)
                        }
                        if (count == 0L || (length >= 0 && count != length)) throw IOException("Аудиофайл загружен не полностью")
                        return
                    }
                    if (response.code != 206) throw IOException("Неожиданный ответ сервера: ${response.code}")
                    val range = CONTENT_RANGE.matchEntire(response.header("Content-Range").orEmpty().trim())
                        ?: throw IOException("Сервер не указал границы аудиофрагмента")
                    val start = range.groupValues[1].toLongOrNull()
                    val end = range.groupValues[2].toLongOrNull()
                    total = range.groupValues[3].takeUnless { it == "*" }?.toLongOrNull()
                    if (start != offset || end == null || end < offset || (total != null && end >= total)) {
                        throw IOException("Сервер вернул неверный аудиофрагмент")
                    }
                    val base = offset
                    val count = copy(body.byteStream(), stream) { copied ->
                        context.ensureActive()
                        progress(total?.let { ((base + copied).toFloat() / it).coerceIn(0f, 1f) } ?: 0f)
                    }
                    if (count != end - offset + 1) throw IOException("Аудиофрагмент загружен не полностью")
                    offset += count
                }
            }
        }
    }

    private fun copy(input: java.io.InputStream, output: java.io.OutputStream, progress: (Long) -> Unit): Long {
        val buffer = ByteArray(32 * 1024)
        var count = 0L
        while (true) {
            val size = input.read(buffer)
            if (size < 0) return count
            output.write(buffer, 0, size)
            count += size
            progress(count)
        }
    }

    private class AudioHttpFailure(val status: Int, val retryAfterMillis: Long) : IOException("Сервер аудио: HTTP $status") {
        val retryable = status in setOf(403, 404, 408, 410, 416, 425, 429) || status in 500..599
    }

    companion object {
        private val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)", RegexOption.IGNORE_CASE)
    }
}
