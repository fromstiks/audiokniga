package ua.starky.audiokniga.data.provider

import android.net.Uri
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

    private val resolved = ConcurrentHashMap<String, Resolved>()

    @Volatile
    private var initialized = false

    private data class Resolved(val url: String, val expiresAt: Long)

    /** NewPipe требует глобальной инициализации до первого запроса. */
    fun ensureInitialized() {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            NewPipe.init(OkHttpDownloader(Http.client), Localization.DEFAULT)
            initialized = true
        }
    }

    fun search(query: String, limit: Int): List<YtHit> {
        ensureInitialized()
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

        client.newCall(builder.build()).execute().use { response ->
            return NpResponse(
                response.code,
                response.message,
                response.headers.toMultimap(),
                response.body?.string().orEmpty(),
                request.url(),
            )
        }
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
