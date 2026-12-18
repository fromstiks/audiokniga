package ua.starky.audiokniga.data.provider

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import ua.starky.audiokniga.data.model.Book
import ua.starky.audiokniga.data.model.BookDetails
import ua.starky.audiokniga.data.model.Chapter
import ua.starky.audiokniga.data.model.SearchResult

/**
 * YouTube как источник аудиокниг.
 *
 * Искать можно словом или вставленной ссылкой: видео станет книгой с одной главой,
 * плейлист — книгой, где каждая глава это отдельное видео. Аудиопоток извлекается
 * на телефоне через [YouTubeEngine], поэтому источник не зависит от чужих серверов.
 *
 * В базе хранится `yt://<videoId>`, а не ссылка на googlevideo: она живёт несколько
 * часов и привязана к IP. Адрес подставляется в момент открытия файла
 * ([ua.starky.audiokniga.playback.SourceSelector]) и при постановке загрузки в очередь.
 */
class YouTubeProvider : AudiobookProvider {

    override val id: String = ID
    override val displayName: String = "YouTube"
    override val shortName: String = "YouTube"
    override val description: String =
        "Аудиокниги и лекции с YouTube: поиск словом, ссылка на видео или плейлист"

    override fun acceptsLink(url: String): Boolean = parseLink(url.trim()) != null

    override suspend fun search(query: String, page: Int): List<SearchResult> =
        withContext(Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext emptyList()

            parseLink(trimmed)?.let { return@withContext listOf(it) }

            var lastError: Throwable? = null
            for (attempt in 0..1) {
                try {
                    val hits = YouTubeEngine.search(trimmed, SEARCH_LIMIT)
                    return@withContext hits.map(::toSearchResult)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    lastError = e
                    if (attempt == 0) delay(500)
                }
            }
            throw ProviderException(lastError?.message ?: "YouTube не ответил", lastError)
        }

    override suspend fun details(bookId: String): BookDetails = withContext(Dispatchers.IO) {
        val local = localIdOf(bookId)
        when {
            local.startsWith(VIDEO_PREFIX) ->
                videoDetails(bookId, local.removePrefix(VIDEO_PREFIX))
            local.startsWith(PLAYLIST_PREFIX) ->
                playlistDetails(bookId, local.removePrefix(PLAYLIST_PREFIX))
            else -> throw ProviderException("Не понял ссылку YouTube: $local")
        }
    }

    private fun videoDetails(bookId: String, videoId: String): BookDetails {
        val entry = runCatching { YouTubeEngine.video(videoId) }
            .getOrElse { error -> throw ProviderException(error.message ?: "YouTube не ответил", error) }

        return BookDetails(
            book = Book(
                id = bookId,
                providerId = ID,
                title = entry.title,
                author = entry.author,
                coverUrl = thumbnail(videoId),
                durationMs = entry.durationSeconds * 1000L,
                sourceUrl = "https://youtu.be/$videoId",
            ),
            chapters = listOf(
                Chapter(
                    id = "$bookId#0",
                    bookId = bookId,
                    index = 0,
                    title = entry.title,
                    audioUrl = "${YouTubeStreams.SCHEME}://$videoId",
                    durationMs = entry.durationSeconds * 1000L,
                )
            ),
        )
    }

    private fun playlistDetails(bookId: String, playlistId: String): BookDetails {
        val playlist = runCatching { YouTubeEngine.playlist(playlistId) }
            .getOrElse { error -> throw ProviderException(error.message ?: "YouTube не ответил", error) }

        val entries = playlist.entries
            .filter { it.videoId.isNotBlank() }
            .take(MAX_CHAPTERS)
        if (entries.isEmpty()) throw ProviderException("В этом плейлисте нет видео")

        return BookDetails(
            book = Book(
                id = bookId,
                providerId = ID,
                title = playlist.title,
                author = playlist.author,
                coverUrl = entries.firstOrNull()?.let { thumbnail(it.videoId) },
                durationMs = entries.sumOf { it.durationSeconds } * 1000L,
                sourceUrl = "https://www.youtube.com/playlist?list=$playlistId",
            ),
            chapters = entries.mapIndexed { index, entry ->
                Chapter(
                    id = "$bookId#$index",
                    bookId = bookId,
                    index = index,
                    title = entry.title,
                    audioUrl = "${YouTubeStreams.SCHEME}://${entry.videoId}",
                    durationMs = entry.durationSeconds * 1000L,
                )
            },
        )
    }

    private fun toSearchResult(hit: YtHit): SearchResult = when (hit.kind) {
        YtHit.Kind.VIDEO -> SearchResult(
            book = Book(
                id = composeBookId(ID, "$VIDEO_PREFIX${hit.id}"),
                providerId = ID,
                title = hit.title,
                author = hit.author,
                coverUrl = thumbnail(hit.id),
                durationMs = hit.durationSeconds * 1000L,
                sourceUrl = "https://youtu.be/${hit.id}",
            ),
            chaptersHint = 1,
        )
        YtHit.Kind.PLAYLIST -> SearchResult(
            book = Book(
                id = composeBookId(ID, "$PLAYLIST_PREFIX${hit.id}"),
                providerId = ID,
                title = hit.title,
                author = hit.author,
                sourceUrl = "https://www.youtube.com/playlist?list=${hit.id}",
            ),
            chaptersHint = 0,
        )
    }

    companion object {
        const val ID = "youtube"
        private const val VIDEO_PREFIX = "video:"
        private const val PLAYLIST_PREFIX = "playlist:"
        private const val SEARCH_LIMIT = 60
        private const val MAX_CHAPTERS = 500

        /** Обложкой служит стандартный кадр YouTube — своего постера у видео нет. */
        private fun thumbnail(videoId: String): String = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

        /** Ссылка в поле поиска — сразу результат, без каталога. */
        private fun parseLink(raw: String): SearchResult? {
            val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
            val host = uri.host?.lowercase() ?: return null
            if (!host.endsWith("youtube.com") && host != "youtu.be") return null

            playlistIdOf(raw)?.let { playlistId ->
                if (uri.path == "/playlist" || uri.path == "/watch") {
                    return SearchResult(
                        book = Book(
                            id = composeBookId(ID, "$PLAYLIST_PREFIX$playlistId"),
                            providerId = ID,
                            title = "Плейлист YouTube",
                            author = "YouTube",
                            coverUrl = null,
                            sourceUrl = "https://www.youtube.com/playlist?list=$playlistId",
                        ),
                        chaptersHint = 0,
                    )
                }
            }

            val videoId = videoIdOf(raw) ?: return null
            return SearchResult(
                book = Book(
                    id = composeBookId(ID, "$VIDEO_PREFIX$videoId"),
                    providerId = ID,
                    title = "Видео YouTube",
                    author = "YouTube",
                    coverUrl = thumbnail(videoId),
                    sourceUrl = "https://youtu.be/$videoId",
                ),
                chaptersHint = 1,
            )
        }
    }
}
