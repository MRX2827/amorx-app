package chromahub.rhythm.app.features.online

import android.content.Context
import android.net.Uri
import chromahub.rhythm.app.shared.data.model.Song
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class DownloadedTrack(
    val id: String,
    val videoUrl: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val audioPath: String,
    val artworkPath: String?,
    val sizeBytes: Long,
    val addedAt: Long
)

data class PendingDownload(val track: OnlineTrack, val progress: Float)

fun DownloadedTrack.toSong(): Song = Song(
    id = "offline_$id",
    title = title,
    artist = artist,
    album = "Скачанное",
    albumId = "",
    duration = durationMs,
    uri = Uri.fromFile(File(audioPath)),
    artworkUri = artworkPath?.let { Uri.fromFile(File(it)) }
)

object OnlineDownloads {

    val items = MutableStateFlow<List<DownloadedTrack>>(emptyList())
    val pending = MutableStateFlow<Map<String, PendingDownload>>(emptyMap())
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)

    private var dir: File? = null
    private var appContext: Context? = null
    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS).build()
    private val audioDownloads = AudioDownloadEngine(client)
    private val artworkSlots = Semaphore(2)
    private val active = HashSet<String>()

    @Synchronized
    fun init(context: Context) {
        if (dir != null) return
        val d = File(context.applicationContext.filesDir, "online_downloads").apply { mkdirs() }
        dir = d
        appContext = context.applicationContext
        OnlineRepository.initSourceReplacements(context)
        // Недокачанные файлы после закрытия приложения больше не нужны
        d.listFiles { f -> f.extension == "part" }?.forEach { it.delete() }
        val index = android.util.AtomicFile(File(d, "index.json"))
        if (index.baseFile.exists() || File(d, "index.json.bak").exists()) {
            items.value = runCatching {
                decodeDownloadedIndex(index.readFully().toString(Charsets.UTF_8)) { File(it).isFile }
            }.getOrDefault(emptyList())
        }
    }

    @Synchronized
    private fun saveIndex() {
        val d = dir ?: return
        val index = android.util.AtomicFile(File(d, "index.json"))
        var output: java.io.FileOutputStream? = null
        try {
            output = index.startWrite()
            output.write(gson.toJson(items.value).toByteArray(Charsets.UTF_8))
            index.finishWrite(output)
        } catch (error: Exception) {
            index.failWrite(output)
            android.util.Log.w("OnlineDownloads", "Cannot persist download index", error)
            messages.tryEmit("Аудио загружено, но не удалось сохранить список скачанного: ${error.message}")
        }
    }

    private val publicExports = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Bulk producers wait here instead of allocating a progress-map entry for every queued song. */
    suspend fun enqueue(track: OnlineTrack) {
        while (pending.value.size >= MAX_AUDIO_DOWNLOADS) delay(100)
        download(track)
    }

    fun download(track: OnlineTrack, exportToStorage: Boolean = false) {
        val d = dir ?: return
        val id = track.id
        appContext?.let { DownloadedLyrics.prepare(it, track) }
        items.value.firstOrNull { it.id == id }?.let {
            if (exportToStorage) appContext?.let { ctx -> PublicSongExport.copy(ctx, it.toSong()) }
            return
        }
        if (exportToStorage) publicExports.add(id)
        val startService = synchronized(active) {
            val first = active.isEmpty()
            if (!active.add(id)) return
            first
        }
        pending.update { it + (id to PendingDownload(track, 0f)) }
        if (startService) appContext?.let { DownloadService.start(it) }

        scope.launch {
            val part = File(d, "$id.part")
            try {
                var lastPct = -1
                val audio = audioDownloads.download(part, resolve = { attempt ->
                    OnlineRepository.resolveDownloadAudio(track, attempt - 1)
                }) { fraction ->
                    val pct = (fraction * 100).toInt()
                    if (pct != lastPct) {
                        lastPct = pct
                        pending.update { it + (id to PendingDownload(track, fraction)) }
                    }
                }
                val source = audio.source ?: SongSource(id, track.title, track.artist, track.durationMs, track.artworkUrl)
                val actualId = source.id
                val duration = source.durationMs.takeIf { it > 0 } ?: track.durationMs
                // Keep the temp/physical path unique to this request, even if two old IDs resolve to one recording.
                val target = File(d, "$id.${audio.suffix}")
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) throw IOException("не удалось сохранить файл")
                val entry = DownloadedTrack(
                    id = actualId,
                    videoUrl = source.videoUrl,
                    title = track.title,
                    artist = track.artist,
                    durationMs = duration,
                    audioPath = target.absolutePath,
                    artworkPath = File(d, "$id.jpg").takeIf { it.isFile }?.absolutePath,
                    sizeBytes = target.length(),
                    addedAt = System.currentTimeMillis()
                )
                items.update { list -> list.filter { it.id != actualId && it.id != id } + entry }
                saveIndex()
                if (actualId != id) {
                    OnlineRepository.rememberDownloadedSource(id, source)
                    PlaylistStore.replaceSource(id, PlTrack(actualId, track.title, track.artist, duration, source.artwork))
                    appContext?.let { DownloadedLyrics.prepare(it, OnlineTrack(source.videoUrl, track.title, track.artist, duration, source.artwork)) }
                    android.util.Log.i("SongSourceRecovery", "Replaced unavailable video $id with $actualId")
                }
                if (publicExports.remove(id)) appContext?.let { PublicSongExport.copy(it, entry.toSong()) }
                messages.tryEmit(if (actualId == id) "Скачано: ${track.title}" else "Скачано: ${track.title} — подобрана доступная запись")
                // Audio is ready immediately; cover requests must not hold up a 60-song batch.
                scope.launch {
                    try {
                        artworkSlots.withPermit {
                            if (items.value.none { it.id == actualId && it.audioPath == target.absolutePath }) return@withPermit
                            val art = downloadArtwork(source.artwork ?: track.artworkUrl, File(d, "$id.jpg")) ?: return@withPermit
                            items.update { list -> list.map {
                                if (it.id == actualId && it.audioPath == target.absolutePath) it.copy(artworkPath = art) else it
                            } }
                            saveIndex()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        android.util.Log.w("OnlineDownloads", "Optional cover failed for $id", error)
                    }
                }
            } catch (e: CancellationException) {
                part.delete()
                throw e
            } catch (e: Exception) {
                part.delete()
                android.util.Log.w("OnlineDownloads", "Audio download failed for $id (${e.javaClass.simpleName})", e)
                messages.tryEmit("Не удалось скачать «${track.title}»: ${e.message ?: "ошибка сети или недоступное видео"}")
            } finally {
                publicExports.remove(id)
                OnlineRepository.forgetSourceAttempt(id)
                synchronized(active) { active.remove(id) }
                pending.update { it - id }
            }
        }
    }

    fun delete(id: String) {
        val entry = items.value.firstOrNull { it.id == id } ?: return
        File(entry.audioPath).delete()
        entry.artworkPath?.let { File(it).delete() }
        items.update { list -> list.filter { it.id != id } }
        saveIndex()
    }

    private fun downloadArtwork(url: String?, out: File): String? {
        if (url.isNullOrBlank()) return null
        for (candidate in amorx.playback.ArtworkQuality.candidates(url)) {
            try {
                client.newCall(Request.Builder().url(candidate).build()).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val body = response.body ?: return@use
                    if (body.contentLength() > 12 * 1024 * 1024) return@use
                    val bytes = body.byteStream().use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val size = input.read(buffer)
                            if (size < 0) break
                            if (out.size() + size > 12 * 1024 * 1024) throw IOException("Обложка слишком большая")
                            out.write(buffer, 0, size)
                        }
                        out.toByteArray()
                    }
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val width = bounds.outWidth
                    if (width < 160 || (candidate != url && width < 480)) return@use
                    val temporary = File(out.parentFile, out.name + ".hdtmp")
                    temporary.writeBytes(bytes)
                    if (!temporary.renameTo(out)) { temporary.copyTo(out, overwrite = true); temporary.delete() }
                    return out.absolutePath
                }
            } catch (_: Exception) { }
        }
        return null
    }
}
