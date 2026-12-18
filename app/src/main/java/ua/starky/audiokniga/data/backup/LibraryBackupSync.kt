package ua.starky.audiokniga.data.backup

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.room.InvalidationTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import ua.starky.audiokniga.data.db.AppDatabase
import ua.starky.audiokniga.settings.SettingsStore

/**
 * Держит `audiokniga-library.json` в выбранной папке с книгами в актуальном
 * состоянии: изменения базы складываются туда с небольшой задержкой, а при
 * запуске приложения файл сначала вливается обратно в базу.
 */
class LibraryBackupSync(
    context: Context,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val db = AppDatabase.get(appContext)
    private var exportJob: Job? = null

    private val observer = object : InvalidationTracker.Observer(
        "books",
        "chapters",
        "bookmarks",
        "playlists",
        "playlist_books",
        "custom_sources",
    ) {
        override fun onInvalidated(tables: Set<String>) {
            scheduleExport()
        }
    }

    fun start() {
        db.invalidationTracker.addObserver(observer)
        scope.launch {
            val saved = settings.libraryFolder.first() ?: return@launch
            val uri = runCatching { Uri.parse(saved) }.getOrNull() ?: return@launch
            runCatching {
                LibraryBackup.import(appContext, uri)
                LibraryBackup.export(appContext, uri)
            }.onFailure { Log.w(TAG, "Не удалось синхронизировать базу с папкой книг", it) }
        }
    }

    private fun scheduleExport() {
        exportJob?.cancel()
        exportJob = scope.launch {
            delay(EXPORT_DEBOUNCE_MS)
            val saved = settings.libraryFolder.first() ?: return@launch
            val uri = runCatching { Uri.parse(saved) }.getOrNull() ?: return@launch
            LibraryBackup.export(appContext, uri)
        }
    }

    private companion object {
        const val TAG = "LibraryBackupSync"
        const val EXPORT_DEBOUNCE_MS = 1_500L
    }
}
