package ua.starky.audiokniga.data.backup

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import ua.starky.audiokniga.data.db.AppDatabase
import ua.starky.audiokniga.data.db.BookEntity
import ua.starky.audiokniga.data.db.BookmarkEntity
import ua.starky.audiokniga.data.db.ChapterEntity
import ua.starky.audiokniga.data.db.CustomSourceEntity
import ua.starky.audiokniga.data.db.PlaylistBookEntity
import ua.starky.audiokniga.data.db.PlaylistEntity
import ua.starky.audiokniga.data.local.LocalImporter
import java.io.IOException

/**
 * Снимок всей библиотеки в JSON. Файл лежит в выбранной папке с книгами
 * (`audiokniga-library.json`) и переживает переустановку приложения.
 */
@Serializable
data class LibraryBackupFile(
    val version: Int = BACKUP_VERSION,
    val exportedAt: Long = 0L,
    val books: List<BookEntity> = emptyList(),
    val chapters: List<ChapterEntity> = emptyList(),
    val bookmarks: List<BookmarkEntity> = emptyList(),
    val playlists: List<PlaylistEntity> = emptyList(),
    val playlistBooks: List<PlaylistBookEntity> = emptyList(),
    val customSources: List<CustomSourceEntity> = emptyList(),
) {
    companion object {
        const val BACKUP_VERSION = 1
    }
}

object LibraryBackup {
    const val FILE_NAME = "audiokniga-library.json"

    private const val MIME = "application/json"
    private const val TAG = "LibraryBackup"

    private val ioMutex = Mutex()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    /** Записывает текущее состояние базы в папку с книгами. */
    suspend fun export(context: Context, treeUri: Uri): Boolean = ioMutex.withLock {
        withContext(Dispatchers.IO) {
        runCatching {
            val db = AppDatabase.get(context)
            val data = LibraryBackupFile(
                exportedAt = System.currentTimeMillis(),
                books = db.bookDao().getAll(),
                chapters = db.chapterDao().getAll(),
                bookmarks = db.bookmarkDao().getAll(),
                playlists = db.playlistDao().getAllPlaylists(),
                playlistBooks = db.playlistDao().getAllMemberships(),
                customSources = db.customSourceDao().getAll(),
            )
            val tree = DocumentFile.fromTreeUri(context, treeUri)
                ?: error("Папка с книгами недоступна")
            val file = tree.findFile(FILE_NAME)
                ?: tree.createFile(MIME, FILE_NAME)
                ?: error("Не удалось создать файл базы")
            writeText(context, file.uri, json.encodeToString(data))
        }
            .onFailure { Log.w(TAG, "Не удалось сохранить базу в папку с книгами", it) }
            .isSuccess
        }
    }

    /**
     * Читает файл из папки и вливает его в локальную базу. Локальные более свежие
     * отметки не затираются; удалённые книги и закладки добавляются.
     */
    suspend fun import(context: Context, treeUri: Uri): Boolean = ioMutex.withLock {
        withContext(Dispatchers.IO) {
        runCatching {
            val tree = DocumentFile.fromTreeUri(context, treeUri) ?: return@runCatching false
            val file = tree.findFile(FILE_NAME) ?: return@runCatching false
            val text = context.contentResolver.openInputStream(file.uri)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                ?: return@runCatching false
            val data = json.decodeFromString<LibraryBackupFile>(text)
            apply(AppDatabase.get(context), data)
            true
        }
            .onFailure { Log.w(TAG, "Не удалось прочитать базу из папки с книгами", it) }
            .getOrDefault(false)
        }
    }

    private fun writeText(context: Context, uri: Uri, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val stream = runCatching { context.contentResolver.openOutputStream(uri, "wt") }
            .getOrNull()
            ?: context.contentResolver.openOutputStream(uri, "w")
            ?: throw IOException("Не удалось открыть файл базы на запись")
        stream.use { it.write(bytes) }
    }

    private suspend fun apply(db: AppDatabase, data: LibraryBackupFile) {
        if (data.version > LibraryBackupFile.BACKUP_VERSION) return

        val bookDao = db.bookDao()
        val chapterDao = db.chapterDao()
        val bookmarkDao = db.bookmarkDao()
        val playlistDao = db.playlistDao()
        val sourceDao = db.customSourceDao()

        val localBooks = bookDao.getAll()
        val localById = localBooks.associateBy { it.id }
        val localChaptersByBook = chapterDao.getAll().groupBy { it.bookId }
        val localChaptersById = localChaptersByBook.values.flatten().associateBy { it.id }
        val backupChaptersByBook = data.chapters.groupBy { it.bookId }
        val localByTitle = localBooks
            .filter { it.providerId == LocalImporter.PROVIDER_ID }
            .groupBy { it.bookKey() }
            .mapValues { (_, list) -> list.singleOrNull() }
            .filterValues { it != null }
            .mapValues { it.value!! }

        val bookIdRemap = HashMap<String, String>()
        val booksToWrite = ArrayList<BookEntity>()

        for (backup in data.books) {
            val local = localById[backup.id]
                ?: if (backup.providerId == LocalImporter.PROVIDER_ID) localByTitle[backup.bookKey()] else null
            val targetId = local?.id ?: backup.id
            bookIdRemap[backup.id] = targetId

            if (local == null) {
                booksToWrite += backup
                continue
            }

            val localHasProgress = local.lastChapterId.isNotBlank() || local.lastPositionMs > 0L
            val backupHasProgress = backup.lastChapterId.isNotBlank() || backup.lastPositionMs > 0L
            val backupWins = (backupHasProgress && !localHasProgress) ||
                backup.lastOpenedAt > local.lastOpenedAt
            val mappedChapter = if (backupWins) {
                translateChapter(
                    backupChapterId = backup.lastChapterId.takeIf { it.isNotBlank() },
                    backupChapterIndex = backup.lastChapterIndex,
                    localChapters = localChaptersByBook[local.id].orEmpty(),
                    backupChapters = backupChaptersByBook[backup.id].orEmpty(),
                )
            } else {
                null
            }

            booksToWrite += local.copy(
                lastOpenedAt = if (backupWins) backup.lastOpenedAt else local.lastOpenedAt,
                lastChapterIndex = if (backupWins) {
                    mappedChapter?.chapterIndex ?: backup.lastChapterIndex
                } else {
                    local.lastChapterIndex
                },
                lastChapterId = if (backupWins) {
                    mappedChapter?.id ?: local.lastChapterId
                } else {
                    local.lastChapterId
                },
                lastPositionMs = if (backupWins) backup.lastPositionMs else local.lastPositionMs,
                favorite = local.favorite || backup.favorite,
                chapterOrder = if (backupWins) backup.chapterOrder else local.chapterOrder,
                sourceMode = if (backupWins) backup.sourceMode else local.sourceMode,
                addedAt = minOf(local.addedAt, backup.addedAt),
            )
        }
        if (booksToWrite.isNotEmpty()) bookDao.upsertAll(booksToWrite)

        val chaptersToWrite = ArrayList<ChapterEntity>()
        for (backup in data.chapters) {
            val targetBookId = bookIdRemap[backup.bookId] ?: backup.bookId
            val local = localChaptersById[backup.id]
                ?: localChaptersByBook[targetBookId]?.firstOrNull { it.chapterIndex == backup.chapterIndex }
            if (local == null) {
                // Главы новой книги из копии. Для книги с другим локальным id
                // ориентир — номер главы; если её там нет, добавлять нечего.
                if (targetBookId == backup.bookId) chaptersToWrite += backup
            } else {
                chaptersToWrite += local.copy(
                    positionMs = maxOf(local.positionMs, backup.positionMs),
                    completed = local.completed || backup.completed,
                )
            }
        }
        if (chaptersToWrite.isNotEmpty()) chapterDao.upsertAll(chaptersToWrite)

        val bookmarksToWrite = data.bookmarks.map { backup ->
            val targetBookId = bookIdRemap[backup.bookId] ?: backup.bookId
            val backupChapters = backupChaptersByBook[backup.bookId].orEmpty()
            val backupChapter = backupChapters.firstOrNull { it.id == backup.chapterId }
            val localChapter = translateChapter(
                backupChapterId = backup.chapterId,
                backupChapterIndex = backupChapter?.chapterIndex,
                localChapters = localChaptersByBook[targetBookId].orEmpty(),
                backupChapters = backupChapters,
            )
            backup.copy(
                bookId = targetBookId,
                chapterId = localChapter?.id ?: backup.chapterId,
            )
        }
        if (bookmarksToWrite.isNotEmpty()) bookmarkDao.upsertAll(bookmarksToWrite)

        if (data.playlists.isNotEmpty()) playlistDao.upsertAll(data.playlists)
        val links = data.playlistBooks.map { link ->
            link.copy(bookId = bookIdRemap[link.bookId] ?: link.bookId)
        }
        if (links.isNotEmpty()) playlistDao.addBooks(links)
        if (data.customSources.isNotEmpty()) sourceDao.upsertAll(data.customSources)
    }

    private fun translateChapter(
        backupChapterId: String?,
        backupChapterIndex: Int?,
        localChapters: List<ChapterEntity>,
        backupChapters: List<ChapterEntity>,
    ): ChapterEntity? {
        if (backupChapterId != null) {
            localChapters.firstOrNull { it.id == backupChapterId }?.let { return it }
        }
        val index = backupChapterIndex
            ?: backupChapterId?.let { id -> backupChapters.firstOrNull { it.id == id }?.chapterIndex }
            ?: return null
        return localChapters.firstOrNull { it.chapterIndex == index }
    }

    private fun BookEntity.bookKey(): String =
        "$providerId\u0000${title.trim().lowercase().replace('ё', 'е')}" +
            "\u0000${author.trim().lowercase().replace('ё', 'е')}"
}
