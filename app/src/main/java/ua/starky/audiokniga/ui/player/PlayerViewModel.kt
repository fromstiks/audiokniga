package ua.starky.audiokniga.ui.player

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ua.starky.audiokniga.app
import ua.starky.audiokniga.data.model.Book
import ua.starky.audiokniga.data.model.BookSeries
import ua.starky.audiokniga.data.model.Bookmark
import ua.starky.audiokniga.data.model.Chapter
import ua.starky.audiokniga.data.model.ChapterOrder
import ua.starky.audiokniga.data.model.ChapterUi
import ua.starky.audiokniga.data.model.DownloadState
import ua.starky.audiokniga.data.model.Playlist
import ua.starky.audiokniga.data.model.SeriesItemStatus
import ua.starky.audiokniga.data.model.SourceMode
import ua.starky.audiokniga.data.provider.ProviderRegistry
import ua.starky.audiokniga.download.DownloadInfo
import ua.starky.audiokniga.playback.isOnDeviceUrl
import ua.starky.audiokniga.playback.PlaybackState
import ua.starky.audiokniga.playback.SleepPlan
import ua.starky.audiokniga.playback.SleepTimerState
import ua.starky.audiokniga.settings.SettingsStore

data class PlayerUiState(
    val book: Book? = null,
    val chapters: List<ChapterUi> = emptyList(),
    val sourceMode: SourceMode = SourceMode.AUTO,
    val playback: PlaybackState = PlaybackState(),
    val downloadedCount: Int = 0,
    /** Сколько глав в книге всего — в офлайне список короче, и это нужно объяснить. */
    val totalChapters: Int = 0,
    val skipSeconds: Int = SettingsStore.DEFAULT_SKIP_SECONDS,
    val chapterOrder: ChapterOrder = ChapterOrder.AS_IS,
    /** Книга с самого устройства: сеть ей не нужна, скачивать нечего. */
    val isLocal: Boolean = false,
    val loading: Boolean = true,
    /** Книга не открылась совсем — экран должен объяснить, почему, а не остаться пустым. */
    val failure: String? = null,
    val message: String? = null,
)

/** Что показывать в окне «в список»: сами списки и те, где книга уже есть. */
data class PlaylistPicker(
    val playlists: List<Playlist> = emptyList(),
    val selected: Set<String> = emptySet(),
)

class PlayerViewModel(application: Application, private val bookId: String) : AndroidViewModel(application) {

    private val repo = application.app.repository
    private val downloads = application.app.downloads
    private val playback = application.app.playback
    private val settings = application.app.settings

    private val downloadInfo = MutableStateFlow<Map<String, DownloadInfo>>(emptyMap())
    private val loading = MutableStateFlow(true)
    private val failure = MutableStateFlow<String?>(null)
    private val message = MutableStateFlow<String?>(null)

    val state: StateFlow<PlayerUiState> = combine(
        repo.observeBookWithChapters(bookId),
        repo.observeSourceMode(bookId),
        playback.state,
        downloadInfo,
        combine(
            loading,
            failure,
            combine(message, playback.notice) { m, notice -> m ?: notice },
            settings.skipSeconds,
            repo.observeChapterOrder(bookId),
        ) { l, f, text, skip, order -> Screen(l, f, text, skip, order) },
    ) { bookAndChapters, mode, playbackState, info, screen ->
        val (book, chapters) = bookAndChapters
        val ordered = ChapterOrder.sort(chapters, screen.order)
        // В режиме «Офлайн» на экране остаётся ровно то, что лежит на устройстве.
        // Файл, выбранный с самого телефона, тоже лежит на устройстве — фильтровать
        // его по кэшу загрузок было ошибкой: список получался пустым.
        val visible = if (mode == SourceMode.OFFLINE) {
            ordered.filter {
                it.audioUrl.isOnDeviceUrl() || info[it.id]?.state == DownloadState.DOWNLOADED
            }
        } else {
            ordered
        }
        PlayerUiState(
            book = book,
            chapters = visible.map { chapter -> chapter.toUi(info, playbackState) },
            sourceMode = mode,
            playback = playbackState,
            downloadedCount = chapters.count { info[it.id]?.state == DownloadState.DOWNLOADED },
            totalChapters = chapters.size,
            skipSeconds = screen.skipSeconds,
            chapterOrder = screen.order,
            isLocal = book?.providerId == ProviderRegistry.LOCAL_ID,
            loading = screen.loading && book == null,
            failure = screen.failure.takeIf { book == null },
            message = screen.message ?: playbackState.error,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlayerUiState())

    private data class Screen(
        val loading: Boolean,
        val failure: String?,
        val message: String?,
        val skipSeconds: Int,
        val order: ChapterOrder,
    )

    /**
     * Списки держим отдельным потоком, а не внутри PlayerUiState: окно выбора
     * открывается редко, и незачем пересобирать весь экран на каждое изменение.
     */
    val playlistPicker: StateFlow<PlaylistPicker> = combine(
        repo.observePlaylists(),
        repo.observePlaylistMembership(),
    ) { lists, membership ->
        PlaylistPicker(
            playlists = lists,
            selected = membership.filterValues { bookId in it }.keys,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlaylistPicker())

    /**
     * Таймер и закладки — отдельными потоками, а не внутри PlayerUiState: отсчёт
     * тикает дважды в секунду, и незачем пересобирать из-за него весь экран.
     */
    val sleep: StateFlow<SleepTimerState> = playback.sleep

    val bookmarks: StateFlow<List<Bookmark>> = repo.observeBookmarks(bookId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Цикл — отдельным потоком, а не в [PlayerUiState]: источник отдаёт его не сразу
     * и не всегда, экран не должен ради этого ждать или мигать остальным содержимым.
     */
    private val seriesState = MutableStateFlow<BookSeries?>(null)
    val series: StateFlow<BookSeries?> = seriesState

    private val seriesStatusState = MutableStateFlow<Map<String, SeriesItemStatus>>(emptyMap())
    val seriesStatus: StateFlow<Map<String, SeriesItemStatus>> = seriesStatusState

    init {
        viewModelScope.launch {
            downloads.observe().collect { downloadInfo.value = it }
        }
        load()
        viewModelScope.launch {
            seriesState.value = runCatching { repo.series(bookId) }.getOrNull()
        }
        viewModelScope.launch {
            // Загрузки тикают процентами постоянно, а состояние частей цикла зависит
            // только от набора докачанных глав: без distinctUntilChanged каждый тик
            // бил бы в базу запросами по всем частям сразу.
            val downloadedIds = downloadInfo
                .map { info -> info.filterValues { it.state == DownloadState.DOWNLOADED }.keys }
                .distinctUntilChanged()
            combine(seriesState, downloadedIds) { series, downloaded -> series to downloaded }
                .collect { (series, downloaded) ->
                    val ids = series?.items?.mapNotNull { it.bookId }.orEmpty()
                    seriesStatusState.value = if (ids.isEmpty()) {
                        emptyMap()
                    } else {
                        runCatching { repo.seriesStatuses(ids, downloaded) }.getOrDefault(emptyMap())
                    }
                }
        }
    }

    fun setSleepTimer(plan: SleepPlan) = playback.setSleepTimer(plan)

    /** Отметить текущий момент руками. */
    fun markCurrentPosition() {
        viewModelScope.launch {
            val mark = playback.markCurrentPosition()
            message.value = if (mark == null) {
                "Отмечать пока нечего: книга не запущена"
            } else {
                "Момент отмечен — «${mark.chapterTitle}»"
            }
        }
    }

    fun jumpTo(bookmark: Bookmark) {
        viewModelScope.launch { runCatching { playback.jumpTo(bookmark) } }
    }

    fun deleteBookmark(id: String) {
        viewModelScope.launch { repo.deleteBookmark(id) }
    }

    fun toggleFavorite() {
        val book = state.value.book ?: return
        viewModelScope.launch {
            repo.setFavorite(bookId, !book.favorite)
            message.value = if (book.favorite) "Убрано из избранного" else "Добавлено в избранное"
        }
    }

    /** Единственно верного порядка глав не бывает, поэтому его выбирает человек. */
    fun cycleChapterOrder() {
        viewModelScope.launch {
            val next = repo.chapterOrderOf(bookId).next()
            repo.setChapterOrder(bookId, next)
            // Список пересобирается сам, а очередь плеера — только здесь. Если это
            // не удалось, молчать нельзя: на экране будет один порядок, а играть
            // книга будет в другом, и понять это со стороны невозможно.
            val rebuilt = runCatching { playback.rebuildQueue(bookId) }
            message.value = rebuilt.fold(
                onSuccess = { "Порядок глав: ${next.label}" },
                onFailure = { "Порядок изменён, но плеер не перестроился: ${it.message ?: "сбой"}" },
            )
        }
    }

    fun setInPlaylist(playlistId: String, inList: Boolean) {
        viewModelScope.launch { repo.setInPlaylist(playlistId, bookId, inList) }
    }

    /** Создаёт список и сразу кладёт в него текущую книгу — иначе это два действия подряд. */
    fun createPlaylistWithBook(name: String) {
        viewModelScope.launch {
            val playlist = repo.createPlaylist(name)
            repo.setInPlaylist(playlist.id, bookId, inList = true)
            message.value = "Список «${playlist.name}» создан"
        }
    }

    private fun load() {
        viewModelScope.launch {
            loading.value = true
            failure.value = null
            runCatching { playback.open(bookId, play = false) }
                .onFailure { failure.value = it.message ?: "Не удалось открыть книгу" }
            loading.value = false
        }
    }

    fun retry() = load()

    fun playPause() = playback.playPause(bookId)

    fun playChapter(chapter: Chapter) {
        playback.playChapter(chapter.id)
        // Сохраняем место так же, как это делает плеер: идентификатор главы плюс её
        // место в очереди. Номер главы в книге для этого не годится — очередь и книга
        // совпадают далеко не всегда.
        val position = state.value.chapters.indexOfFirst { it.chapter.id == chapter.id }
        viewModelScope.launch {
            repo.saveProgress(bookId, chapter.id, position.coerceAtLeast(0), 0L)
        }
    }

    fun seekFraction(fraction: Float) = playback.seekFraction(fraction)

    fun skipForward() = playback.skipForward()

    fun skipBack() = playback.skipBack()

    fun cycleSpeed() {
        val next = when (state.value.playback.speed) {
            in 0.99f..1.01f -> 1.25f
            in 1.24f..1.26f -> 1.5f
            in 1.49f..1.51f -> 2.0f
            else -> 1.0f
        }
        playback.setSpeed(next)
        viewModelScope.launch { settings.setPlaybackSpeed(next) }
    }

    /** Тот самый переключатель. Режим запоминается для книги. */
    fun setSourceMode(mode: SourceMode) {
        viewModelScope.launch {
            repo.setSourceMode(bookId, mode)
            playback.applySourceMode(bookId, mode)
            message.value = when (mode) {
                SourceMode.OFFLINE -> "Только скачанное, сеть не используется"
                SourceMode.ONLINE -> "Играем из сети"
                SourceMode.AUTO -> "Скачанное — с устройства, остальное — из сети"
            }
        }
    }

    fun downloadChapter(chapter: Chapter) {
        // Сообщение ставим до запуска: у YouTube ссылка разбирается в фоне, и
        // ошибка разбора не должна затираться сообщением «Качаю».
        message.value = "Качаю «${chapter.title}»"
        val problem = downloads.download(chapter) { reason ->
            message.value = "Не удалось скачать: $reason"
        }
        problem?.let { message.value = "Не удалось поставить в очередь: $it" }
    }

    fun removeChapter(chapterId: String) {
        downloads.remove(chapterId)?.let { message.value = "Не удалось удалить: $it" }
    }

    fun downloadAll() {
        viewModelScope.launch {
            val chapters = runCatching { repo.ensureLoaded(bookId) }
                .getOrElse {
                    message.value = it.message ?: "Оглавление не загрузилось"
                    return@launch
                }
            val info = downloadInfo.value
            val pending = chapters.filter { info[it.id]?.state != DownloadState.DOWNLOADED }
            if (pending.isEmpty()) {
                message.value = "Все главы уже на устройстве"
                return@launch
            }
            message.value = "Качаю ${pending.size} ${chapterWord(pending.size)}"
            val problem = downloads.downloadAll(pending) { reason ->
                message.value = "Не удалось скачать: $reason"
            }
            problem?.let { message.value = "Не удалось поставить в очередь: $it" }
        }
    }

    fun clearMessage() {
        message.value = null
        playback.clearError()
    }

    override fun onCleared() {
        // viewModelScope здесь уже отменяется, поэтому сохраняем через общий плеер.
        playback.saveProgressNow()
        super.onCleared()
    }

    private fun Chapter.toUi(info: Map<String, DownloadInfo>, playbackState: PlaybackState): ChapterUi {
        val download = info[id]
        // Сравниваем по идентификатору: в офлайне очередь короче и номера не совпадают.
        val isCurrent = playbackState.chapterId == id
        return ChapterUi(
            chapter = this,
            downloadState = download?.state ?: DownloadState.NONE,
            downloadProgress = download?.progress ?: 0f,
            isPlaying = isCurrent && playbackState.isPlaying,
            isCurrent = isCurrent,
        )
    }
}

private fun chapterWord(count: Int): String {
    val mod100 = count % 100
    val mod10 = count % 10
    return when {
        mod100 in 11..14 -> "глав"
        mod10 == 1 -> "главу"
        mod10 in 2..4 -> "главы"
        else -> "глав"
    }
}
