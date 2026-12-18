package ua.starky.audiokniga.data.provider

import android.net.Uri
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response as NpResponse
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.search.SearchExtractor
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * YouTube на устройстве: NewPipeExtractor сам ходит в player API, расшифровывает подписи
 * и отдаёт готовые аудиопотоки. Поэтому не нужны ни ключи Google, ни серверы-посредники
 * вроде Piped/Invidious, которых YouTube давно режет проверкой «ты не бот».
 */
object YouTubeEngine {

    private const val URL_TTL_MS = 2 * 60 * 60 * 1000L

    /** Сколько страниц выдачи имеет смысл обойти за один поиск. */
    private const val MAX_SEARCH_PAGES = 4

    private val WORD_SEPARATOR = Regex("[^\\p{L}\\p{N}]+")
    private val SEARCH_STOP_WORDS = setOf(
        "часть", "части", "частей", "книга", "книги", "книг",
        "аудиокнига", "аудиокниги", "полная", "полностью", "серия", "серии",
    )
    private val INITIAL_DATA = Regex("""(?:var\s+ytInitialData|window\["ytInitialData"\])\s*=\s*\{""")

    private const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val resolved = ConcurrentHashMap<String, Resolved>()

    @Volatile
    private var initialized = false

    private data class Resolved(val url: String, val expiresAt: Long)

    /** NewPipe требует глобальной инициализации до первого запроса. */
    fun ensureInitialized() {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            NewPipe.init(OkHttpDownloader(Http.mediaClient), Localization.DEFAULT)
            initialized = true
        }
    }

    suspend fun search(query: String, limit: Int): List<YtHit> {
        ensureInitialized()
        var newPipeProblem: Throwable? = null
        val fromNewPipe = try {
            searchThroughNewPipe(query, limit)
        } catch (e: Exception) {
            newPipeProblem = e
            emptyList()
        }

        // NewPipe иногда не находит нужную книгу или падает на разборе выдачи.
        // Тогда дополнительно читаем ту же выдачу YouTube напрямую, чтобы не
        // оставлять пользователя с пустой вкладкой.
        if (fromNewPipe.isNotEmpty() && looksRelevant(fromNewPipe, query)) return fromNewPipe
        val fromWeb = try {
            searchWeb(query, limit)
        } catch (e: Exception) {
            if (fromNewPipe.isEmpty()) throw newPipeProblem ?: e
            emptyList()
        }
        val merged = (fromNewPipe + fromWeb)
            .distinctBy { "${it.kind}:${it.id}" }
            .take(limit)
        if (merged.isEmpty() && newPipeProblem != null) throw newPipeProblem!!
        return merged
    }

    private fun searchThroughNewPipe(query: String, limit: Int): List<YtHit> {
        val handler = YoutubeSearchQueryHandlerFactory.getInstance()
            .fromQuery(query, emptyList(), null)
        val extractor: SearchExtractor = ServiceList.YouTube.getSearchExtractor(handler)
        extractor.fetchPage()

        val hits = mutableListOf<YtHit>()
        val seen = HashSet<String>()

        // Одной страницы мало: YouTube отдаёт около 20 позиций, и нужная книга
        // может оказаться на следующей. Листаем, пока не наберём limit или не
        // кончатся страницы; ошибку продолжения глотаем — уже найденное важнее.
        var page = extractor.initialPage
        var pagesFetched = 1
        while (hits.size < limit) {
            for (item in page.items) {
                when (item) {
                    is StreamInfoItem -> {
                        val id = videoIdOf(item.url) ?: continue
                        if (!seen.add("v:$id")) continue
                        hits += YtHit(
                            kind = YtHit.Kind.VIDEO,
                            id = id,
                            title = item.name,
                            author = item.uploaderName ?: "YouTube",
                            durationSeconds = item.duration,
                        )
                    }
                    is PlaylistInfoItem -> {
                        val id = playlistIdOf(item.url) ?: continue
                        if (!seen.add("p:$id")) continue
                        hits += YtHit(
                            kind = YtHit.Kind.PLAYLIST,
                            id = id,
                            title = item.name,
                            author = item.uploaderName ?: "YouTube",
                        )
                    }
                }
                if (hits.size >= limit) break
            }
            if (hits.size >= limit) break
            val next = page.nextPage ?: break
            if (pagesFetched >= MAX_SEARCH_PAGES) break
            page = runCatching { extractor.getPage(next) }.getOrNull() ?: break
            pagesFetched++
        }
        return hits
    }

    /** Похоже ли, что среди находок есть именно то, что искали. */
    private fun looksRelevant(hits: List<YtHit>, query: String): Boolean {
        if (hits.isEmpty()) return false
        val normalized = query.lowercase().replace('ё', 'е')
        val stems = normalized.split(WORD_SEPARATOR)
            .filter { it.length >= 3 && it !in SEARCH_STOP_WORDS && !it.all(Char::isDigit) }
            .map { it.take(maxOf(4, it.length - 2)) }
        val numbers = Regex("\\d+").findAll(normalized).map { it.value }.toList()
        if (stems.isEmpty() && numbers.isEmpty()) return true
        return hits.any { hit ->
            val title = hit.title.lowercase().replace('ё', 'е')
            stems.all { title.contains(it) } && numbers.all { title.contains(it) }
        }
    }

    /**
     * Запасной разбор выдачи YouTube через ytInitialData. Не зависит от
     * NewPipeExtractor: если тот перестал понимать ответ, видео всё равно
     * находятся.
     */
    private suspend fun searchWeb(query: String, limit: Int): List<YtHit> {
        val html = Http.get(
            url = "https://www.youtube.com/results?search_query=${query.encodeQuery()}",
            headers = mapOf("Accept-Language" to "ru,en;q=0.8"),
            userAgent = DESKTOP_USER_AGENT,
            httpClient = Http.mediaClient,
        ).body
        val data = extractInitialData(html) ?: return emptyList()
        val root = Json.parseToJsonElement(data)
        val hits = ArrayList<YtHit>()
        val seen = HashSet<String>()
        collectRenderers(root, hits, seen, limit)
        return hits
    }

    private fun extractInitialData(html: String): String? {
        val match = INITIAL_DATA.find(html) ?: return null
        return balancedObject(html, match.range.last)
    }

    private fun balancedObject(text: String, start: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun collectRenderers(
        element: JsonElement,
        hits: MutableList<YtHit>,
        seen: MutableSet<String>,
        limit: Int,
    ) {
        if (hits.size >= limit) return
        when (element) {
            is JsonArray -> {
                for (item in element) {
                    collectRenderers(item, hits, seen, limit)
                    if (hits.size >= limit) return
                }
            }
            is JsonObject -> {
                val video = element["videoRenderer"] as? JsonObject
                if (video != null) {
                    val id = (video["videoId"] as? JsonPrimitive)?.contentOrNull
                    val title = textOf(video["title"])
                    if (id != null && title != null && seen.add("v:$id")) {
                        hits += YtHit(
                            kind = YtHit.Kind.VIDEO,
                            id = id,
                            title = title,
                            author = textOf(video["ownerText"])
                                ?: textOf(video["longBylineText"])
                                ?: "YouTube",
                            durationSeconds = textOf(video["lengthText"])?.let(::parseDuration) ?: 0L,
                        )
                    }
                }
                val playlist = element["playlistRenderer"] as? JsonObject
                if (playlist != null) {
                    val id = (playlist["playlistId"] as? JsonPrimitive)?.contentOrNull
                    val title = textOf(playlist["title"])
                    if (id != null && title != null && seen.add("p:$id")) {
                        hits += YtHit(
                            kind = YtHit.Kind.PLAYLIST,
                            id = id,
                            title = title,
                            author = textOf(playlist["ownerText"])
                                ?: textOf(playlist["shortBylineText"])
                                ?: "YouTube",
                        )
                    }
                }
                for ((key, value) in element) {
                    if (key == "videoRenderer" || key == "playlistRenderer") continue
                    collectRenderers(value, hits, seen, limit)
                    if (hits.size >= limit) return
                }
            }
            else -> Unit
        }
    }

    private fun textOf(element: JsonElement?): String? {
        val obj = element as? JsonObject ?: return null
        ((obj["simpleText"] as? JsonPrimitive)?.contentOrNull)
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        val runs = obj["runs"] as? JsonArray ?: return null
        val text = runs.joinToString("") { run ->
            (((run as? JsonObject)?.get("text")) as? JsonPrimitive)?.contentOrNull.orEmpty()
        }
        return text.ifBlank { null }
    }

    private fun parseDuration(text: String): Long {
        var seconds = 0L
        for (part in text.trim().split(':')) {
            val value = part.toLongOrNull() ?: return 0L
            seconds = seconds * 60 + value
        }
        return seconds
    }

    fun video(videoId: String): YtEntry {
        ensureInitialized()
        val info = StreamInfo.getInfo(ServiceList.YouTube, watchUrl(videoId))
        return YtEntry(
            videoId = videoId,
            title = info.name,
            author = info.uploaderName ?: "YouTube",
            durationSeconds = info.duration,
        )
    }

    fun playlist(playlistId: String): YtPlaylist {
        ensureInitialized()
        val info = PlaylistInfo.getInfo(ServiceList.YouTube, playlistUrl(playlistId))
        val entries = ArrayList<YtEntry>()
        for (item in info.relatedItems) {
            if (item !is StreamInfoItem) continue
            val id = videoIdOf(item.url) ?: continue
            entries += YtEntry(
                videoId = id,
                title = item.name,
                author = item.uploaderName ?: info.uploaderName ?: "YouTube",
                durationSeconds = item.duration,
            )
        }
        return YtPlaylist(
            title = info.name,
            author = info.uploaderName ?: "YouTube",
            entries = entries,
        )
    }

    /** Свежий URL аудиопотока. Ссылки YouTube живут часы, поэтому кэш короткий. */
    fun audioUrl(videoId: String, forceRefresh: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            resolved[videoId]?.let { if (it.expiresAt > now) return it.url }
        } else {
            resolved.remove(videoId)
        }

        ensureInitialized()
        val info = StreamInfo.getInfo(ServiceList.YouTube, watchUrl(videoId))
        val url = pickAudio(info.audioStreams)
            ?: throw IOException("YouTube не отдал аудиодорожку для $videoId")

        resolved[videoId] = Resolved(url, now + URL_TTL_MS)
        return url
    }

    /** M4A надёжнее на Android; Opus берём, если M4A нет. */
    private fun pickAudio(streams: List<AudioStream>): String? {
        // NewPipe называет форматы строчными буквами: «m4a» и «WebM Opus».
        // Раньше сравнение было регистрозависимым, и вместо M4A выбирался Opus:
        // у него ссылка не принимает Range с ненулевого байта, поэтому параллельная
        // загрузка получала 403 на каждом куске, кроме первого.
        val m4a = streams.filter { it.format?.name.orEmpty().contains("m4a", ignoreCase = true) }
            .maxByOrNull { it.averageBitrate }
        val opus = streams.filter { it.format?.name.orEmpty().contains("opus", ignoreCase = true) }
            .maxByOrNull { it.averageBitrate }
        return (m4a ?: opus ?: streams.maxByOrNull { it.averageBitrate })?.content
    }

    private fun watchUrl(videoId: String) = "https://www.youtube.com/watch?v=$videoId"

    private fun playlistUrl(playlistId: String) = "https://www.youtube.com/playlist?list=$playlistId"
}

/**
 * `yt://<videoId>` в базе вместо протухающей ссылки. Настоящий адрес подставляется
 * в момент открытия файла (`SourceSelector`) или постановки в очередь загрузки.
 */
object YouTubeStreams {

    const val SCHEME = "yt"

    fun videoIdOf(uri: Uri): String =
        uri.host ?: uri.schemeSpecificPart.removePrefix("//").substringBefore('/')

    fun resolve(uri: Uri): Uri {
        val videoId = videoIdOf(uri)
        if (videoId.isBlank()) throw IOException("Пустая ссылка YouTube")
        return Uri.parse(YouTubeEngine.audioUrl(videoId))
    }
}

data class YtEntry(
    val videoId: String,
    val title: String,
    val author: String,
    val durationSeconds: Long,
)

data class YtPlaylist(
    val title: String,
    val author: String,
    val entries: List<YtEntry>,
)

data class YtHit(
    val kind: Kind,
    val id: String,
    val title: String,
    val author: String,
    val durationSeconds: Long = 0L,
) {
    enum class Kind { VIDEO, PLAYLIST }
}

/** Мост между NewPipeExtractor и нашим OkHttp-клиентом: один пул соединений и таймауты. */
private class OkHttpDownloader(private val client: OkHttpClient) : Downloader() {

    override fun execute(request: Request): NpResponse {
        val builder = okhttp3.Request.Builder().url(request.url())
        for ((name, values) in request.headers()) {
            builder.header(name, values.joinToString(", "))
        }
        val body = request.dataToSend()?.toRequestBody()
        builder.method(request.httpMethod(), body)
        val httpRequest = builder.build()

        var lastError: IOException? = null
        for (attempt in 0..2) {
            try {
                client.newCall(httpRequest).execute().use { response ->
                    return NpResponse(
                        response.code,
                        response.message,
                        response.headers.toMultimap(),
                        response.body?.string().orEmpty(),
                        response.request.url.toString(),
                    )
                }
            } catch (e: IOException) {
                lastError = e
                if (attempt == 2) throw e
                // Соединение с YouTube иногда сбрасывается; повторяем запрос,
                // а не отдаём пользователю пустую вкладку с «Connection reset».
                Thread.sleep(300L * (attempt + 1))
            }
        }
        throw lastError ?: IOException("YouTube не ответил")
    }
}

internal fun String.encodeQuery(): String = URLEncoder.encode(this, "UTF-8").replace("+", "%20")

internal fun videoIdOf(url: String): String? {
    val uri = Uri.parse(url)
    return when {
        uri.host?.endsWith("youtu.be") == true -> uri.path?.trim('/')
        uri.getQueryParameter("v") != null -> uri.getQueryParameter("v")
        uri.path?.startsWith("/shorts/") == true -> uri.path?.removePrefix("/shorts/")?.trim('/')
        uri.path?.startsWith("/live/") == true -> uri.path?.removePrefix("/live/")?.trim('/')
        uri.path?.startsWith("/embed/") == true -> uri.path?.removePrefix("/embed/")?.trim('/')
        else -> null
    }
}

internal fun playlistIdOf(url: String): String? = Uri.parse(url).getQueryParameter("list")
