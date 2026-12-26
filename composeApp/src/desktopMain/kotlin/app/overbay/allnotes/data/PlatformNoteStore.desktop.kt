package app.overbay.allnotes.data

import app.overbay.allnotes.db.AllNotesDatabase
import app.overbay.allnotes.model.NotePage
import app.overbay.allnotes.model.WorkspacePreferences
import app.overbay.allnotes.model.WorkspaceSnapshot
import java.io.File
import kotlinx.serialization.json.Json

/**
 * Desktop implementation of [NoteStorageBackend].
 *
 * Delegates persistence to [SqlDelightNoteStore] backed by `%APPDATA%/AllNotes/allnotes.db`.
 * Migrates legacy `allnotes_workspace_v1.json` on first run if found.
 */
actual class PlatformNoteStore actual constructor() : NoteStorageBackend {
    @Volatile
    private var sqlStoreInitialized = false

    actual override var storageErrorHandler: ((String) -> Unit)? = null
        set(value) {
            field = value
            if (sqlStoreInitialized) {
                sqlStore.storageErrorHandler = value
            }
        }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val sqlStore: SqlDelightNoteStore by lazy {
        val driver = DatabaseDriverFactory().createDriver()
        val database = AllNotesDatabase(driver)
        SqlDelightNoteStore(database).also {
            it.storageErrorHandler = storageErrorHandler
            sqlStoreInitialized = true
        }
    }

    private fun resolveLegacyJsonFile(): File {
        val dir = DatabaseDriverFactory.resolveStorageDirectory()
        return File(dir, "allnotes_workspace_v1.json")
    }

    actual override fun loadSnapshot(): WorkspaceSnapshot? =
        (loadSnapshotResult() as? SnapshotLoadResult.Found)?.snapshot

    actual override fun loadSnapshotResult(): SnapshotLoadResult {
        return try {
            val dbSnapshot = sqlStore.loadSnapshot()
            if (dbSnapshot != null) {
                return SnapshotLoadResult.Found(dbSnapshot)
            }

            // Migration from legacy JSON if present
            val legacyFile = resolveLegacyJsonFile()
            if (legacyFile.exists()) {
                val legacySnapshot = json.decodeFromString<WorkspaceSnapshot>(legacyFile.readText())
                sqlStore.saveSnapshot(legacySnapshot)
                legacyFile.renameTo(File(legacyFile.parentFile, "allnotes_workspace_v1.json.migrated"))
                return SnapshotLoadResult.Found(legacySnapshot)
            }

            SnapshotLoadResult.Empty
        } catch (e: Exception) {
            System.err.println("AllNotes DesktopStorage: Failed to load snapshot: ${e.message}")
            SnapshotLoadResult.Error(e.message ?: "storage error", e)
        }
    }

    actual override fun saveSnapshot(snapshot: WorkspaceSnapshot) {
        trySaveSnapshot(snapshot)
    }

    actual override fun trySaveSnapshot(snapshot: WorkspaceSnapshot): Boolean {
        return try {
            sqlStore.saveSnapshot(snapshot)
            true
        } catch (e: Exception) {
            System.err.println("AllNotes DesktopStorage: Failed to save snapshot: ${e.message}")
            storageErrorHandler?.invoke("Failed to save workspace locally: ${e.message ?: "storage error"}")
            false
        }
    }

    actual override fun savePage(page: NotePage, revision: Long) {
        trySavePage(page, revision)
    }

    actual override fun trySavePage(page: NotePage, revision: Long): Boolean {
        return try {
            sqlStore.savePage(page, revision)
            true
        } catch (e: Exception) {
            System.err.println("AllNotes DesktopStorage: Failed to save page ${page.id}: ${e.message}")
            storageErrorHandler?.invoke("Failed to save page locally: ${e.message ?: "storage error"}")
            false
        }
    }

    actual override fun deletePage(pageId: String, revision: Long, deletedAtEpochMs: Long) {
        tryDeletePage(pageId, revision, deletedAtEpochMs)
    }

    actual override fun tryDeletePage(pageId: String, revision: Long, deletedAtEpochMs: Long): Boolean {
        return try {
            sqlStore.deletePage(pageId, revision, deletedAtEpochMs)
            true
        } catch (e: Exception) {
            System.err.println("AllNotes DesktopStorage: Failed to delete page $pageId: ${e.message}")
            storageErrorHandler?.invoke("Failed to delete page locally: ${e.message ?: "storage error"}")
            false
        }
    }

    actual override fun loadPreferences(): WorkspacePreferences {
        return try {
            sqlStore.loadPreferencesWithSyncMigration()
        } catch (e: Exception) {
            System.err.println("AllNotes DesktopStorage: Failed to load preferences: ${e.message}")
            WorkspacePreferences()
        }
    }

    actual override fun savePreferences(preferences: WorkspacePreferences) {
        trySavePreferences(preferences)
    }

    actual override fun trySavePreferences(preferences: WorkspacePreferences): Boolean {
        return try {
            sqlStore.savePreferences(preferences)
            true
        } catch (e: Exception) {
            System.err.println("AllNotes DesktopStorage: Failed to save preferences: ${e.message}")
            storageErrorHandler?.invoke("Failed to save settings locally: ${e.message ?: "storage error"}")
            false
        }
    }
}
