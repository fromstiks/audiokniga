package ua.starky.audiokniga.ui.settings

import android.app.Application
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ua.starky.audiokniga.app
import ua.starky.audiokniga.data.backup.LibraryBackup
import ua.starky.audiokniga.data.local.LocalImporter
import ua.starky.audiokniga.data.model.CustomSource
import ua.starky.audiokniga.data.provider.SourceListFormat
import ua.starky.audiokniga.data.provider.SourcePreset
import ua.starky.audiokniga.data.provider.SourcePresets
import ua.starky.audiokniga.data.provider.SourceProbe
import ua.starky.audiokniga.settings.SettingsStore

/** Общая модель для «Источников» и «Настроек»: и то и другое — про подготовку приложения. */
class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = application.app.repository
    private val settings = application.app.settings

    val themeMode: StateFlow<Int> = settings.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val playbackSpeed: StateFlow<Float> = settings.playbackSpeed
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 1f)

    val skipSeconds: StateFlow<Int> = settings.skipSeconds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsStore.DEFAULT_SKIP_SECONDS)

    val customSources: StateFlow<List<CustomSource>> = repo.observeCustomSources()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Папка с книгами на устройстве — стартовая точка выбора и цель сканирования. */
    val libraryFolder: StateFlow<String?> = settings.libraryFolder
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    fun setLibraryFolder(uri: Uri) {
        viewModelScope.launch {
            settings.setLibraryFolder(uri.toString())
            scan(uri)
        }
    }

    fun forgetLibraryFolder() {
        viewModelScope.launch {
            settings.clearLibraryFolder()
            _message.value = "Папка забыта. Книги, уже добавленные на полку, остались."
        }
    }

    /** Пересканировать выбранную папку — например, после того как в неё положили новое. */
    fun rescanLibraryFolder() {
        val saved = libraryFolder.value
        if (saved == null) {
            _message.value = "Сначала выберите папку с книгами"
            return
        }
        viewModelScope.launch { scan(Uri.parse(saved)) }
    }

    private suspend fun scan(uri: Uri) {
        _scanning.value = true
        val app = getApplication<Application>()
        runCatching { LocalImporter.scanLibrary(app, uri) }
            .onSuccess { books ->
                books.forEach { repo.importLocal(it) }
                runCatching { LibraryBackup.import(app, uri) }
                runCatching { LibraryBackup.export(app, uri) }
                _scanning.value = false
                // Голое число ничего не объясняет, когда книг нашлось меньше, чем ожидалось:
                // человек не может понять, какую папку приложение не заметило и почему.
                // Список названий — самая короткая подсказка, где искать расхождение.
                _message.value = if (books.isEmpty()) {
                    "Ни одной книги не нашлось. Приложение ищет вложенные папки с аудио " +
                        "(mp3, m4a, m4b, ogg, opus, aac, wav, flac) — не глубже трёх уровней " +
                        "и не сами файлы прямо в выбранной папке. Если книга не появилась, " +
                        "загляните в её папку и проверьте расширения файлов."
                } else {
                    "Нашлось ${books.size} ${bookWord(books.size)}: " +
                        books.joinToString(", ") { "«${it.book.title}»" }
                }
            }
            .onFailure {
                _scanning.value = false
                _message.value = "Не удалось прочитать папку: ${it.message ?: "неизвестная ошибка"}"
            }
    }

    /** Встроенные источники, убранные из поиска. */
    val disabledSources: StateFlow<Set<String>> = settings.disabledSources
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun setBuiltInEnabled(providerId: String, enabled: Boolean) =
        viewModelScope.launch { settings.setSourceEnabled(providerId, enabled) }

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Результаты проверки источников: id → что нашлось по адресу. */
    private val _reports = MutableStateFlow<Map<String, SourceProbe.Report>>(emptyMap())
    val reports: StateFlow<Map<String, SourceProbe.Report>> = _reports.asStateFlow()

    private val _probing = MutableStateFlow<Set<String>>(emptySet())
    val probing: StateFlow<Set<String>> = _probing.asStateFlow()

    /** Сходить по адресу и рассказать, что там на самом деле. */
    fun probe(source: CustomSource) {
        if (source.id in _probing.value) return
        viewModelScope.launch {
            _probing.value = _probing.value + source.id
            val report = SourceProbe.probe(source)
            _reports.value = _reports.value + (source.id to report)
            _probing.value = _probing.value - source.id
        }
    }

    /** Проверить все источники разом — руками это двадцать нажатий. */
    fun probeAll() {
        val sources = customSources.value
        if (sources.isEmpty()) {
            _message.value = "Своих источников пока нет"
            return
        }
        sources.forEach { probe(it) }
        _message.value = "Проверяю ${sources.size} ${sourceWord(sources.size)}"
    }

    fun setThemeMode(mode: Int) = viewModelScope.launch { settings.setThemeMode(mode) }

    fun setSkipSeconds(seconds: Int) = viewModelScope.launch { settings.setSkipSeconds(seconds) }

    fun setPlaybackSpeed(speed: Float) {
        viewModelScope.launch {
            settings.setPlaybackSpeed(speed)
            getApplication<Application>().app.playback.setSpeed(speed)
        }
    }

    fun addSource(name: String, url: String) {
        val address = url.trim()
        if (!address.startsWith("http", ignoreCase = true)) {
            _message.value = "Адрес должен начинаться с http:// или https://"
            return
        }
        viewModelScope.launch {
            repo.addCustomSource(name, address)
            _message.value = if (address.contains(CustomSource.QUERY_PLACEHOLDER)) {
                "Источник добавлен и участвует в поиске"
            } else {
                "Источник добавлен. Откройте его кнопкой справа"
            }
        }
    }

    /**
     * Добавляет источники списком: по строке на источник, «Название | адрес» или просто адрес.
     * Вбивать два десятка адресов по одному — работа не для человека.
     */
    fun addSourcesFromText(text: String) {
        val parsed = SourceListFormat.parse(text)
        if (parsed.isEmpty()) {
            _message.value = "Не нашёл ни одного адреса. Подойдёт OPML, JSON или простой " +
                "список: по источнику в строке, «Название | адрес» или просто адрес."
            return
        }
        viewModelScope.launch {
            val added = repo.addCustomSources(parsed)
            val lines = text.lineSequence().count { it.isNotBlank() && !it.trim().startsWith("#") }
            _message.value = buildString {
                append("Добавлено ")
                append(added)
                append(' ')
                append(sourceWord(added))
                if (lines > added) append(", пропущено строк: ${lines - added}")
            }
        }
    }

    /** Адреса, которые прямо сейчас добавляются: второе нажатие по карточке их не дублирует. */
    private val addingPresets = mutableSetOf<String>()

    /** Массовое добавление идёт одно за раз, иначе быстрый двойной тап задвоит источники. */
    private var addingAll = false

    /**
     * Готовый источник добавляется одним нажатием. Проверять его перед этим не нужно:
     * ленты в готовом наборе уже проверены, а обычный адрес по-прежнему можно
     * вписать руками и проверить кнопкой в строке.
     */
    fun addPreset(preset: SourcePreset) {
        val address = preset.url.trim()
        if (customSources.value.any { it.url.equals(address, ignoreCase = true) }) {
            _message.value = "«${preset.name}» уже есть в списке"
            return
        }
        if (!addingPresets.add(address)) return
        viewModelScope.launch {
            try {
                runCatching { repo.addCustomSource(preset.name, address) }
                    .onSuccess { _message.value = "«${preset.name}» добавлен — откройте его кнопкой справа" }
                    .onFailure { _message.value = "Не удалось добавить: ${it.message ?: "неизвестная ошибка"}" }
            } finally {
                addingPresets.remove(address)
            }
        }
    }

    /**
     * Все готовые источники разом: четыре нажатия по карточкам — та же работа,
     * только дольше. Уже добавленные повторно не пишутся.
     */
    fun addMissingPresets() {
        if (addingAll) return
        val missing = SourcePresets.missing(customSources.value.map { it.url })
        if (missing.isEmpty()) {
            _message.value = "Все готовые источники уже добавлены"
            return
        }
        addingAll = true
        viewModelScope.launch {
            try {
                val added = repo.addCustomSources(missing.map { it.name to it.url })
                _message.value = "Добавлено $added ${sourceWord(added)} — откройте любой кнопкой справа"
            } finally {
                addingAll = false
            }
        }
    }

    fun updateSource(source: CustomSource, name: String, url: String) {
        val address = url.trim()
        if (!address.startsWith("http", ignoreCase = true)) {
            _message.value = "Адрес должен начинаться с http:// или https://"
            return
        }
        viewModelScope.launch {
            repo.updateCustomSource(source.id, name, address)
            _message.value = if (address.contains(CustomSource.QUERY_PLACEHOLDER)) {
                "Источник сохранён и участвует в поиске"
            } else {
                "Источник сохранён. Без {q} в адресе он не ищет, а открывается целиком"
            }
        }
    }

    /**
     * Импорт списка источников из файла. Список из другого приложения проще выгрузить
     * файлом, чем переписывать два десятка адресов руками.
     */
    fun importFromFile(uri: Uri) {
        viewModelScope.launch {
            val text = runCatching {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver
                        .openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }
            }.getOrNull()

            if (text.isNullOrBlank()) {
                _message.value = "Файл не прочитался или оказался пустым"
                return@launch
            }
            addSourcesFromText(text)
        }
    }

    /** Выгрузка своих источников в файл — чтобы перенести их или сохранить про запас. */
    fun exportToFile(uri: Uri) {
        viewModelScope.launch {
            val list = customSources.value
            if (list.isEmpty()) {
                _message.value = "Своих источников пока нет"
                return@launch
            }
            val body = SourceListFormat.format(list.map { it.name to it.url })
            runCatching {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver
                        .openOutputStream(uri)?.bufferedWriter()?.use { it.write(body) }
                        ?: error("нет доступа к файлу")
                }
            }
                .onSuccess { _message.value = "Сохранено ${list.size} ${sourceWord(list.size)}" }
                .onFailure { _message.value = "Не удалось сохранить: ${it.message}" }
        }
    }

    fun setEnabled(source: CustomSource, enabled: Boolean) =
        viewModelScope.launch { repo.setCustomSourceEnabled(source.id, enabled) }

    fun remove(source: CustomSource) =
        viewModelScope.launch { repo.removeCustomSource(source.id) }

    /** Читает источник целиком и кладёт его в библиотеку — так проверяется, что адрес рабочий. */
    fun open(source: CustomSource, onOpened: (String) -> Unit) {
        viewModelScope.launch {
            _busy.value = true
            runCatching { repo.openCustomSource(source) }
                .onSuccess { bookId ->
                    _busy.value = false
                    onOpened(bookId)
                }
                .onFailure { error ->
                    _busy.value = false
                    _message.value = "${source.name} ${error.message ?: "не открылся"}"
                }
        }
    }

    fun clearMessage() { _message.value = null }
}

private fun sourceWord(count: Int): String {
    val mod100 = count % 100
    val mod10 = count % 10
    return when {
        mod100 in 11..14 -> "источников"
        mod10 == 1 -> "источник"
        mod10 in 2..4 -> "источника"
        else -> "источников"
    }
}

private fun bookWord(count: Int): String {
    val mod100 = count % 100
    val mod10 = count % 10
    return when {
        mod100 in 11..14 -> "книг"
        mod10 == 1 -> "книга"
        mod10 in 2..4 -> "книги"
        else -> "книг"
    }
}
