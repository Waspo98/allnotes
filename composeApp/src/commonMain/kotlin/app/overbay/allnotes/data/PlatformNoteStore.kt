package app.overbay.allnotes.data

import app.overbay.allnotes.model.DeletedEntity
import app.overbay.allnotes.model.EntityKind
import app.overbay.allnotes.model.NotePage
import app.overbay.allnotes.model.WorkspacePreferences
import app.overbay.allnotes.model.WorkspaceSnapshot

sealed interface SnapshotLoadResult {
    data class Found(val snapshot: WorkspaceSnapshot) : SnapshotLoadResult
    data object Empty : SnapshotLoadResult
    data class Error(val message: String, val cause: Throwable? = null) : SnapshotLoadResult
}

interface NoteStorageBackend {
    var storageErrorHandler: ((String) -> Unit)?
        get() = null
        set(_) {}

    fun loadSnapshot(): WorkspaceSnapshot?
    fun saveSnapshot(snapshot: WorkspaceSnapshot)

    fun loadSnapshotResult(): SnapshotLoadResult = try {
        val loaded = loadSnapshot()
        if (loaded != null) SnapshotLoadResult.Found(loaded) else SnapshotLoadResult.Empty
    } catch (e: Exception) {
        SnapshotLoadResult.Error(e.message ?: "storage error", e)
    }

    fun trySaveSnapshot(snapshot: WorkspaceSnapshot): Boolean {
        saveSnapshot(snapshot)
        return true
    }

    fun trySavePage(page: NotePage, revision: Long): Boolean {
        savePage(page, revision)
        return true
    }

    fun tryDeletePage(pageId: String, revision: Long, deletedAtEpochMs: Long = 0L): Boolean {
        deletePage(pageId, revision, deletedAtEpochMs)
        return true
    }

    fun trySavePreferences(preferences: WorkspacePreferences): Boolean {
        savePreferences(preferences)
        return true
    }

    fun savePage(page: NotePage, revision: Long) {
        val current = loadSnapshot() ?: return
        val updatedPages = if (current.pages.any { it.id == page.id }) {
            current.pages.map { if (it.id == page.id) page else it }
        } else {
            listOf(page) + current.pages
        }
        val cleanedTombstones = current.tombstones.filterNot {
            it.id == page.id && it.kind == EntityKind.PAGE
        }
        saveSnapshot(current.copy(pages = updatedPages, revision = revision, tombstones = cleanedTombstones))
    }

    fun deletePage(pageId: String, revision: Long, deletedAtEpochMs: Long = 0L) {
        val current = loadSnapshot() ?: return
        val updatedTombstones = if (deletedAtEpochMs > 0L) {
            current.tombstones.filterNot { it.id == pageId && it.kind == EntityKind.PAGE } +
                DeletedEntity(id = pageId, kind = EntityKind.PAGE, deletedAtEpochMs = deletedAtEpochMs)
        } else {
            current.tombstones
        }
        saveSnapshot(
            current.copy(
                pages = current.pages.filterNot { it.id == pageId },
                revision = revision,
                tombstones = updatedTombstones
            )
        )
    }

    fun loadPreferences(): WorkspacePreferences = WorkspacePreferences()
    fun savePreferences(preferences: WorkspacePreferences) {}
}

expect class PlatformNoteStore() : NoteStorageBackend {
    override var storageErrorHandler: ((String) -> Unit)?
    override fun loadSnapshot(): WorkspaceSnapshot?
    override fun loadSnapshotResult(): SnapshotLoadResult
    override fun saveSnapshot(snapshot: WorkspaceSnapshot)
    override fun trySaveSnapshot(snapshot: WorkspaceSnapshot): Boolean
    override fun savePage(page: NotePage, revision: Long)
    override fun trySavePage(page: NotePage, revision: Long): Boolean
    override fun deletePage(pageId: String, revision: Long, deletedAtEpochMs: Long)
    override fun tryDeletePage(pageId: String, revision: Long, deletedAtEpochMs: Long): Boolean
    override fun loadPreferences(): WorkspacePreferences
    override fun savePreferences(preferences: WorkspacePreferences)
    override fun trySavePreferences(preferences: WorkspacePreferences): Boolean
}
