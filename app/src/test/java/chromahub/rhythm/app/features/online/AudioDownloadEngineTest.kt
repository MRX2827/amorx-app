package chromahub.rhythm.app.features.online

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AudioDownloadEngineTest {
    private val client = OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build()
    private val payload = "abcdefgh".toByteArray()

    private fun HttpExchange.reply(code: Int, data: ByteArray = byteArrayOf(), range: String? = null) {
        range?.let { responseHeaders.add("Content-Range", it) }
        sendResponseHeaders(code, if (data.isEmpty()) -1 else data.size.toLong())
        responseBody.use { if (data.isNotEmpty()) it.write(data) }
        close()
    }

    private fun server(handler: (HttpExchange) -> Unit, check: suspend (String, File) -> Unit) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { handler(it) }
        val directory = Files.createTempDirectory("audio-download-test").toFile()
        server.start()
        try { check("http://127.0.0.1:${server.address.port}/", File(directory, "audio.part")) }
        finally { server.stop(0); directory.deleteRecursively() }
    }

    private fun engine(attempts: Int = 3) = AudioDownloadEngine(client, chunkBytes = 4, attempts = attempts, backoff = { _, _ -> })

    @Test fun rangeChunksProduceExactlyOneCompleteFile() = server({ request ->
        val start = request.requestHeaders.getFirst("Range").substringAfter("=").substringBefore("-").toInt()
        request.reply(206, payload.copyOfRange(start, minOf(start + 4, payload.size)), "bytes $start-${minOf(start + 3, 7)}/8")
    }) { url, output ->
        engine().download(output, { ResolvedAudio(url, "m4a") }, {})
        assertArrayEquals(payload, output.readBytes())
    }

    @Test fun ignoredRangeAfterFirstChunkDoesNotAppendAnotherFullFile() {
        val requests = AtomicInteger()
        server({ request ->
            if (requests.incrementAndGet() == 1) request.reply(206, payload.copyOfRange(0, 4), "bytes 0-3/8")
            else request.reply(200, payload)
        }) { url, output ->
            engine().download(output, { ResolvedAudio(url, "m4a") }, {})
            assertEquals(2, requests.get())
            assertArrayEquals(payload, output.readBytes())
        }
    }

    @Test fun forbiddenAudioUrlIsResolvedAgainAndAlternativeSucceeds() {
        val resolutions = mutableListOf<Int>()
        server({ request ->
            if (request.requestURI.path == "/expired") request.reply(403) else request.reply(200, payload)
        }) { url, output ->
            engine().download(output, { attempt ->
                resolutions.add(attempt)
                ResolvedAudio(url + if (attempt == 1) "expired" else "fresh", "m4a")
            }, {})
            assertEquals(listOf(1, 2), resolutions)
            assertArrayEquals(payload, output.readBytes())
        }
    }

    @Test fun truncatedRangeIsRetriedFromZero() {
        val requests = AtomicInteger()
        server({ request ->
            if (requests.incrementAndGet() == 1) request.reply(206, payload.copyOfRange(0, 2), "bytes 0-3/8")
            else request.reply(200, payload)
        }) { url, output ->
            engine().download(output, { ResolvedAudio(url, "m4a") }, {})
            assertEquals(2, requests.get())
            assertArrayEquals(payload, output.readBytes())
        }
    }

    @Test fun unknownTotalAtExactChunkBoundaryAcceptsMatching416() = server({ request ->
        val start = request.requestHeaders.getFirst("Range").substringAfter("=").substringBefore("-").toInt()
        if (start == 8) request.reply(416, range = "bytes */8")
        else request.reply(206, payload.copyOfRange(start, start + 4), "bytes $start-${start + 3}/*")
    }) { url, output ->
        engine().download(output, { ResolvedAudio(url, "m4a") }, {})
        assertArrayEquals(payload, output.readBytes())
    }

    @Test fun wrongRangeNeverBecomesDownloadedAudio() = server({ it.reply(206, payload.copyOfRange(0, 4), "bytes 4-7/8") }) { url, output ->
        val error = runCatching { engine().download(output, { ResolvedAudio(url, "m4a") }, {}) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertFalse(output.exists())
    }

    @Test fun empty200IsRejectedAndRetriesAreBounded() {
        val requests = AtomicInteger()
        server({ requests.incrementAndGet(); it.reply(200) }) { url, output ->
            assertTrue(runCatching { engine().download(output, { ResolvedAudio(url, "m4a") }, {}) }.isFailure)
            assertEquals(3, requests.get())
            assertFalse(output.exists())
        }
    }

    @Test fun rateLimitHonoursServerRetryAfter() {
        var requestedDelay = 0L
        val requests = AtomicInteger()
        server({ request ->
            if (requests.incrementAndGet() == 1) {
                request.responseHeaders.add("Retry-After", "20")
                request.reply(429)
            } else request.reply(200, payload)
        }) { url, output ->
            AudioDownloadEngine(client, backoff = { _, serverDelay -> requestedDelay = serverDelay })
                .download(output, { ResolvedAudio(url, "m4a") }, {})
            assertEquals(20_000L, requestedDelay)
            assertArrayEquals(payload, output.readBytes())
        }
    }

    @Test fun sixtyJobsEnterPoolAndAdditionalJobsWait() = runBlocking {
        val entered = AtomicInteger()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val directory = Files.createTempDirectory("audio-pool-test").toFile()
        val downloader = AudioDownloadEngine(client, attempts = 1, backoff = { _, _ -> })
        try {
            val jobs = (1..75).map { index -> async(Dispatchers.Default) {
                runCatching { downloader.download(File(directory, "$index.part"), {
                    entered.incrementAndGet()
                    peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                    try { release.await() } finally { active.decrementAndGet() }
                    throw IOException("fixture unavailable")
                }, {}) }
            } }
            withTimeout(5_000) { while (entered.get() < 60) delay(10) }
            delay(50)
            assertEquals(60, entered.get())
            release.complete(Unit)
            jobs.awaitAll()
            assertEquals(75, entered.get())
            assertEquals(60, peak.get())
        } finally { release.complete(Unit); directory.deleteRecursively() }
    }
}
