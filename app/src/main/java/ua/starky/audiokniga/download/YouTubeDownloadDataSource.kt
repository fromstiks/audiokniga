package ua.starky.audiokniga.download

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import ua.starky.audiokniga.data.provider.YouTubeEngine
import ua.starky.audiokniga.data.provider.YouTubeStreams
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Апстрим для загрузчика. Обычные ссылки качаются как раньше, одним потоком,
 * а аудиопоток YouTube — несколькими соединениями [ParallelYouTubeDataSource].
 */
@OptIn(UnstableApi::class)
internal class DownloadUpstreamFactory(
    private val client: OkHttpClient,
    private val userAgent: String,
) : DataSource.Factory {

    override fun createDataSource(): DataSource = DownloadUpstreamDataSource(client, userAgent)
}

@OptIn(UnstableApi::class)
private class DownloadUpstreamDataSource(
    private val client: OkHttpClient,
    private val userAgent: String,
) : DataSource {

    private val listeners = CopyOnWriteArrayList<TransferListener>()
    private val plain by lazy {
        OkHttpDataSource.Factory(client).setUserAgent(userAgent).createDataSource()
    }
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        plain.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        close()
        val source: DataSource = if (dataSpec.isYouTubeStream()) {
            ParallelYouTubeDataSource(client, userAgent).also { parallel ->
                listeners.forEach(parallel::addTransferListener)
            }
        } else {
            plain
        }
        active = source
        return source.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        active?.responseHeaders ?: emptyMap()

    override fun close() {
        active?.close()
        active = null
    }

    private fun DataSpec.isYouTubeStream(): Boolean {
        val host = uri.host?.lowercase().orEmpty()
        return host.endsWith("googlevideo.com") ||
            uri.scheme == YouTubeStreams.SCHEME ||
            key?.startsWith("${YouTubeStreams.SCHEME}://") == true
    }
}

/**
 * Скачивает один аудиопоток YouTube несколькими Range-запросами.
 *
 * googlevideo отдаёт файл по частям и не любит, когда его тянут одним соединением:
 * по одному соединению скорость часто упирается в потолок. Поэтому файл режется на
 * куски и тянется параллельно, а наружу этот DataSource отдаёт байты строго по
 * порядку — кэш Media3 и ProgressiveDownloader о внутренней параллельности не знают.
 *
 * Запасной путь — обычный OkHttpDataSource, если сервер не поддержал Range.
 */
@OptIn(UnstableApi::class)
private class ParallelYouTubeDataSource(
    private val client: OkHttpClient,
    private val userAgent: String,
) : DataSource {

    private val lock = Object()
    private val listeners = CopyOnWriteArrayList<TransferListener>()
    private val chunks = HashMap<Int, ByteArray>()
    private val calls: MutableSet<Call> =
        Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())
    private val nextChunk = AtomicInteger(0)

    @Volatile private var currentUrl = ""
    private var videoId: String? = null
    private var openedSpec: DataSpec? = null
    private var openedUri: Uri? = null
    private var responseHeaders: Map<String, List<String>> = emptyMap()
    private var startPosition = 0L
    private var endPosition = 0L
    private var totalChunks = 0
    private var nextToServe = 0
    private var currentChunk: ByteArray? = null
    private var currentChunkOffset = 0
    private var closed = false
    private var failure: IOException? = null
    private var executor: ExecutorService? = null
    private var fallback: DataSource? = null
    private var lastRefreshAt = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
    }

    override fun open(dataSpec: DataSpec): Long {
        close()
        synchronized(lock) {
            closed = false
            failure = null
            chunks.clear()
            currentChunk = null
            currentChunkOffset = 0
            nextToServe = 0
            nextChunk.set(0)
            totalChunks = 0
            lastRefreshAt = 0L
        }
        openedSpec = dataSpec
        videoId = videoIdOf(dataSpec)
        currentUrl = when {
            dataSpec.uri.scheme == YouTubeStreams.SCHEME && videoId != null ->
                YouTubeEngine.audioUrl(videoId!!)
            else -> dataSpec.uri.toString()
        }

        listeners.forEach {
            it.onTransferInitializing(this, dataSpec, true)
            it.onTransferStart(this, dataSpec, true)
        }

        val probe = probe(currentUrl, dataSpec.position, videoId)
        openedUri = Uri.parse(probe.url)
        responseHeaders = probe.headers
        val resolvedSpec = dataSpec.buildUpon().setUri(openedUri!!).build()
        openedSpec = resolvedSpec

        // Сервер не представил длину файла или не поддержал Range — обычный путь.
        if (probe.totalLength == C.LENGTH_UNSET.toLong()) {
            val single = OkHttpDataSource.Factory(client).setUserAgent(userAgent).createDataSource()
            listeners.forEach(single::addTransferListener)
            fallback = single
            return single.open(resolvedSpec.buildUpon().setUri(resolvedSpec.uri).build())
        }

        val start = dataSpec.position
        if (start >= probe.totalLength) return 0L
        val requested = dataSpec.length
        val length = if (requested != C.LENGTH_UNSET.toLong()) {
            min(requested, probe.totalLength - start)
        } else {
            probe.totalLength - start
        }
        if (length <= 0) return 0L

        // Некоторые потоки (например, Opus) отдают Range только с нулевого байта.
        // Один запрос на смещении сразу показывает, можно ли резать файл на куски;
        // если нельзя — честно качаем одним соединением, а не ловим 403 на каждом.
        if (length > CHUNK_BYTES && !supportsRange(probe.url, start + CHUNK_BYTES)) {
            val single = OkHttpDataSource.Factory(client).setUserAgent(userAgent).createDataSource()
            listeners.forEach(single::addTransferListener)
            fallback = single
            return single.open(resolvedSpec)
        }

        startPosition = start
        endPosition = start + length - 1
        totalChunks = ((length + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()

        val pool = Executors.newFixedThreadPool(WORKERS) { runnable ->
            Thread(runnable, "yt-audio-download").apply { isDaemon = true }
        }
        executor = pool
        repeat(WORKERS) { pool.execute { workerLoop() } }
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val single = fallback
        if (single != null) return single.read(buffer, offset, length)

        var bytesRead = 0
        synchronized(lock) {
            while (true) {
                if (closed) return C.RESULT_END_OF_INPUT
                val chunk = currentChunk
                if (chunk != null) {
                    val count = min(length, chunk.size - currentChunkOffset)
                    System.arraycopy(chunk, currentChunkOffset, buffer, offset, count)
                    currentChunkOffset += count
                    if (currentChunkOffset >= chunk.size) {
                        currentChunk = null
                        currentChunkOffset = 0
                        nextToServe++
                        lock.notifyAll()
                    }
                    bytesRead = count
                    break
                }

                if (nextToServe >= totalChunks) return C.RESULT_END_OF_INPUT
                val received = chunks.remove(nextToServe)
                if (received != null) {
                    currentChunk = received
                    currentChunkOffset = 0
                    continue
                }
                failure?.let { throw it }
                try {
                    lock.wait()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Загрузка YouTube прервана", e)
                }
            }
        }

        val spec = openedSpec
        if (spec != null) listeners.forEach { it.onBytesTransferred(this, spec, true, bytesRead) }
        return bytesRead
    }

    override fun getUri(): Uri? = fallback?.uri ?: openedUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        fallback?.responseHeaders ?: responseHeaders

    override fun close() {
        val single: DataSource?
        val endSpec: DataSpec?
        synchronized(lock) {
            if (closed) return
            closed = true
            single = fallback
            fallback = null
            endSpec = openedSpec
            chunks.clear()
            currentChunk = null
            lock.notifyAll()
        }
        cancelCalls()
        executor?.shutdownNow()
        executor = null
        single?.close()
        if (endSpec != null) listeners.forEach { it.onTransferEnd(this, endSpec, true) }
    }

    private fun workerLoop() {
        while (true) {
            val index = nextChunk.getAndIncrement()
            if (index >= totalChunks) return
            synchronized(lock) {
                while (!closed && failure == null && index >= nextToServe + WINDOW_CHUNKS) {
                    try {
                        lock.wait()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
                if (closed || failure != null) return
            }

            val chunkStart = startPosition + index.toLong() * CHUNK_BYTES
            val chunkEnd = min(chunkStart + CHUNK_BYTES - 1, endPosition)
            try {
                val bytes = downloadChunk(chunkStart, chunkEnd)
                synchronized(lock) {
                    if (closed) return
                    chunks[index] = bytes
                    lock.notifyAll()
                }
            } catch (e: IOException) {
                synchronized(lock) {
                    if (failure == null) failure = e
                    lock.notifyAll()
                }
                cancelCalls()
                return
            }
        }
    }

    private fun downloadChunk(start: Long, end: Long): ByteArray {
        val expected = (end - start + 1).toInt()
        var lastError: IOException? = null
        for (attempt in 0 until 4) {
            if (Thread.currentThread().isInterrupted) throw IOException("Загрузка YouTube прервана")
            val url = currentUrl
            val call = client.newCall(
                Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                    .header("Range", "bytes=$start-$end")
                    .get()
                    .build()
            )
            calls.add(call)
            try {
                call.execute().use { response ->
                    when (response.code) {
                        206 -> {
                            val body = response.body?.byteStream()
                                ?: throw IOException("YouTube вернул пустой ответ")
                            return body.use { readExactly(it, expected) }
                        }
                        200 -> {
                            // Range проигнорирован, пришёл весь файл — отрезаем нужный кусок.
                            val body = response.body?.byteStream()
                                ?: throw IOException("YouTube вернул пустой ответ")
                            return body.use { readRange(it, start, expected) }
                        }
                        else -> lastError = IOException("YouTube ответил ${response.code}")
                    }
                }
            } catch (e: IOException) {
                lastError = e
            } finally {
                calls.remove(call)
            }

            val id = videoId ?: break
            currentUrl = try {
                refreshUrl(id, url)
            } catch (e: IOException) {
                lastError = e
                break
            }
        }
        throw lastError ?: IOException("YouTube не отдал часть файла")
    }

    /** Проверяет, что сервер отдаёт Range не только с нулевой позиции. */
    private fun supportsRange(url: String, offset: Long): Boolean {
        val call = client.newCall(
            Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Range", "bytes=$offset-$offset")
                .get()
                .build()
        )
        calls.add(call)
        return try {
            call.execute().use { response -> response.code == 206 }
        } catch (e: IOException) {
            false
        } finally {
            calls.remove(call)
        }
    }

    private fun probe(initialUrl: String, position: Long, videoId: String?): Probe {
        var url = initialUrl
        var lastError: IOException? = null
        for (attempt in 0..2) {
            val call = client.newCall(
                Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                    .header("Range", "bytes=$position-$position")
                    .get()
                    .build()
            )
            calls.add(call)
            try {
                call.execute().use { response ->
                    when (response.code) {
                        206 -> {
                            val total = response.header("Content-Range")
                                ?.substringAfterLast('/')
                                ?.toLongOrNull()
                            return Probe(
                                totalLength = total ?: C.LENGTH_UNSET.toLong(),
                                headers = response.headers.toMultimap(),
                                url = url,
                            )
                        }
                        200 -> return Probe(
                            totalLength = C.LENGTH_UNSET.toLong(),
                            headers = response.headers.toMultimap(),
                            url = url,
                        )
                        416 -> return Probe(
                            totalLength = position,
                            headers = response.headers.toMultimap(),
                            url = url,
                        )
                        else -> lastError = IOException("YouTube ответил ${response.code}")
                    }
                }
            } catch (e: IOException) {
                lastError = e
            } finally {
                calls.remove(call)
            }
            val id = videoId ?: break
            if (attempt < 2) {
                url = try {
                    refreshUrl(id, url)
                } catch (e: IOException) {
                    lastError = e
                    break
                }
            }
        }
        throw lastError ?: IOException("YouTube не ответил")
    }

    /**
     * Ссылка YouTube живёт несколько часов. Если среди кусков она протухла, берём
     * свежую и продолжаем с того же места. Повторный refresh в соседних потоках
     * не устраиваем — ограничиваем два раза в секунду.
     */
    private fun refreshUrl(videoId: String, old: String): String = synchronized(lock) {
        val now = System.currentTimeMillis()
        if (currentUrl.isNotEmpty() && currentUrl != old && now - lastRefreshAt < 2_000L) {
            return currentUrl
        }
        val fresh = YouTubeEngine.audioUrl(videoId, forceRefresh = true)
        currentUrl = fresh
        lastRefreshAt = now
        fresh
    }

    private fun videoIdOf(dataSpec: DataSpec): String? {
        val key = dataSpec.key.orEmpty()
        if (key.startsWith("${YouTubeStreams.SCHEME}://")) {
            return key.removePrefix("${YouTubeStreams.SCHEME}://").substringBefore('/')
        }
        if (dataSpec.uri.scheme == YouTubeStreams.SCHEME) {
            return YouTubeStreams.videoIdOf(dataSpec.uri)
        }
        return null
    }

    private fun cancelCalls() {
        calls.toList().forEach { runCatching { it.cancel() } }
    }

    private fun readExactly(stream: java.io.InputStream, count: Int): ByteArray {
        val result = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = stream.read(result, offset, count - offset)
            if (read < 0) throw IOException("YouTube оборвал часть файла")
            offset += read
        }
        return result
    }

    private fun readRange(stream: java.io.InputStream, skip: Long, count: Int): ByteArray {
        var leftToSkip = skip
        val scratch = ByteArray(8 * 1024)
        while (leftToSkip > 0) {
            val chunk = min(scratch.size.toLong(), leftToSkip).toInt()
            val read = stream.read(scratch, 0, chunk)
            if (read < 0) throw IOException("YouTube не отдал нужную часть файла")
            leftToSkip -= read
        }
        return readExactly(stream, count)
    }

    private data class Probe(
        val totalLength: Long,
        val headers: Map<String, List<String>>,
        val url: String,
    )

    private companion object {
        /**
         * 1 МБ: на замерах четыре соединения по 1 МБ дали около 5–6 МБ/с против
         * ~1,4 МБ/с у одного потока. Куски 2–8 МБ оказались медленнее: YouTube
         * режет скорость длинному запросу, а короткие успевают проскочить.
         */
        const val CHUNK_BYTES = 1024 * 1024L
        const val WORKERS = 4

        /** Сколько кусков держать скачанными впереди, чтобы не тратить память. */
        const val WINDOW_CHUNKS = 8
    }
}
