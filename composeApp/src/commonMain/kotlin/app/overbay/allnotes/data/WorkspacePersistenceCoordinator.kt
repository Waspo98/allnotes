package app.overbay.allnotes.data

import app.overbay.allnotes.model.WorkspacePreferences
import app.overbay.allnotes.model.WorkspaceSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Serializes and debounces disk persistence for [NoteRepository].
 *
 * When [persistOnBackground] is enabled, UI mutations complete with zero main-thread
 * disk I/O while a coalescing single-writer coroutine drains snapshots, page updates,
 * deletions, and preferences to [storage]. Calling [flush] drains all pending writes
 * synchronously under [storageLock] before app stop or sync.
 */
internal class WorkspacePersistenceCoordinator(
    private val storage: NoteStorageBackend,
    private val typingDebounceMs: Long,
    private val scope: CoroutineScope,
    private val persistOnBackground: Boolean,
    initialRevision: Long,
    private val snapshotProvider: () -> WorkspaceSnapshot,
    private val preferencesProvider: () -> WorkspacePreferences
) {
    // Strict lock ordering: always acquire storageLock BEFORE pendingLock.
    private val pendingLock = Any()
    private val storageLock = Any()

    private val dirtyPageIds = LinkedHashSet<String>()
    private val debouncedPageIds = LinkedHashSet<String>()
    private val pendingDeletedPages = LinkedHashMap<String, Long>()
    private val pendingDebounceJobs = LinkedHashMap<String, Pair<Long, Job>>()

    private var debounceSeq = 0L
    private var dirtyFullSnapshot = false
    private var lastFullSnapshotRevRequired = 0L
    private var lastPersistedRevision = initialRevision
    private var prefsVersion = 0L
    private var lastPersistedPrefsVersion = 0L
    private var backgroundPersistJob: Job? = null

    fun recordPreferencesChanged(preferences: WorkspacePreferences) {
        val targetVer = platformSynchronized(pendingLock) { ++prefsVersion }
        if (persistOnBackground) {
            scheduleBackgroundFlush()
        } else {
            platformSynchronized(storageLock) {
                if (storage.trySavePreferences(preferences)) {
                    platformSynchronized(pendingLock) {
                        if (targetVer > lastPersistedPrefsVersion) {
                            lastPersistedPrefsVersion = targetVer
                        }
                    }
                }
            }
        }
    }

    fun recordFullSnapshot(snapshot: WorkspaceSnapshot) {
        if (!persistOnBackground) {
            flush()
        }
        platformSynchronized(pendingLock) {
            if (snapshot.revision > lastFullSnapshotRevRequired) {
                lastFullSnapshotRevRequired = snapshot.revision
            }
        }
        if (persistOnBackground) {
            platformSynchronized(pendingLock) {
                pendingDebounceJobs.values.forEach { it.second.cancel() }
                pendingDebounceJobs.clear()
                debouncedPageIds.clear()
                dirtyPageIds.clear()
                pendingDeletedPages.clear()
                dirtyFullSnapshot = true
            }
            scheduleBackgroundFlush()
        } else {
            platformSynchronized(storageLock) {
                if (storage.trySaveSnapshot(snapshot)) {
                    platformSynchronized(pendingLock) {
                        if (snapshot.revision > lastPersistedRevision) {
                            lastPersistedRevision = snapshot.revision
                        }
                    }
                } else {
                    platformSynchronized(pendingLock) {
                        dirtyFullSnapshot = true
                    }
                }
            }
        }
    }

    fun recordPageWrite(pageId: String, debounced: Boolean) {
        if (debounced && typingDebounceMs > 0L) {
            platformSynchronized(pendingLock) {
                val token = ++debounceSeq
                debouncedPageIds.add(pageId)
                pendingDebounceJobs.remove(pageId)?.second?.cancel()
                val job = scope.launch {
                    delay(typingDebounceMs)
                    val shouldFlush = platformSynchronized(pendingLock) {
                        val active = pendingDebounceJobs[pageId]
                        if (active?.first != token) return@platformSynchronized false
                        pendingDebounceJobs.remove(pageId)
                        if (!debouncedPageIds.remove(pageId)) return@platformSynchronized false
                        if (persistOnBackground) {
                            dirtyPageIds.add(pageId)
                        }
                        true
                    }
                    if (shouldFlush) {
                        if (persistOnBackground) {
                            scheduleBackgroundFlush()
                        } else {
                            writeSinglePageNow(pageId)
                        }
                    }
                }
                pendingDebounceJobs[pageId] = token to job
            }
            return
        }

        platformSynchronized(pendingLock) {
            pendingDebounceJobs.remove(pageId)?.second?.cancel()
            debouncedPageIds.remove(pageId)
            pendingDeletedPages.remove(pageId)
            if (persistOnBackground) {
                dirtyPageIds.add(pageId)
            } else {
                dirtyPageIds.remove(pageId)
            }
        }
        if (persistOnBackground) {
            scheduleBackgroundFlush()
        } else {
            writeSinglePageNow(pageId)
        }
    }

    fun recordPageDelete(pageId: String, deletedAtEpochMs: Long, hasOrphanedChildren: Boolean, snapshot: WorkspaceSnapshot) {
        if (!persistOnBackground) {
            flush()
        }
        if (hasOrphanedChildren) {
            recordFullSnapshot(snapshot)
            return
        }
        if (persistOnBackground) {
            platformSynchronized(pendingLock) {
                pendingDebounceJobs.remove(pageId)?.second?.cancel()
                debouncedPageIds.remove(pageId)
                dirtyPageIds.remove(pageId)
                pendingDeletedPages[pageId] = deletedAtEpochMs
            }
            scheduleBackgroundFlush()
        } else {
            platformSynchronized(pendingLock) {
                pendingDebounceJobs.remove(pageId)?.second?.cancel()
                debouncedPageIds.remove(pageId)
                dirtyPageIds.remove(pageId)
            }
            platformSynchronized(storageLock) {
                if (storage.tryDeletePage(pageId, snapshot.revision, deletedAtEpochMs)) {
                    platformSynchronized(pendingLock) {
                        if (snapshot.revision > lastPersistedRevision) {
                            lastPersistedRevision = snapshot.revision
                        }
                    }
                } else {
                    platformSynchronized(pendingLock) {
                        pendingDeletedPages[pageId] = deletedAtEpochMs
                    }
                }
            }
        }
    }

    fun flush() {
        drainToStorage(cancelDebounces = true)
    }

    private fun writeSinglePageNow(pageId: String) {
        platformSynchronized(storageLock) {
            val snap = snapshotProvider()
            val page = snap.pages.firstOrNull { it.id == pageId }
            if (page != null) {
                if (storage.trySavePage(page, snap.revision)) {
                    platformSynchronized(pendingLock) {
                        if (snap.revision > lastPersistedRevision) {
                            lastPersistedRevision = snap.revision
                        }
                    }
                } else {
                    platformSynchronized(pendingLock) {
                        dirtyPageIds.add(pageId)
                    }
                }
            }
        }
    }

    private fun scheduleBackgroundFlush() {
        platformSynchronized(pendingLock) {
            if (backgroundPersistJob?.isActive == true) return@platformSynchronized
            backgroundPersistJob = scope.launch {
                while (true) {
                    val succeeded = drainToStorage(cancelDebounces = false)
                    if (!succeeded) break
                    val moreWork = platformSynchronized(pendingLock) {
                        dirtyFullSnapshot ||
                            dirtyPageIds.isNotEmpty() ||
                            pendingDeletedPages.isNotEmpty() ||
                            lastPersistedRevision < lastFullSnapshotRevRequired ||
                            lastPersistedPrefsVersion < prefsVersion
                    }
                    if (!moreWork) break
                }
            }
        }
    }

    private fun drainToStorage(cancelDebounces: Boolean): Boolean = platformSynchronized(storageLock) {
        val batch = platformSynchronized(pendingLock) {
            if (cancelDebounces) {
                pendingDebounceJobs.values.forEach { it.second.cancel() }
                pendingDebounceJobs.clear()
                dirtyPageIds.addAll(debouncedPageIds)
                debouncedPageIds.clear()
            }
            popBatchLocked()
        }
        executeBatchLocked(batch)
    }

    private fun popBatchLocked(): PersistBatch {
        val pages = dirtyPageIds.toList().also { dirtyPageIds.clear() }
        val deletions = pendingDeletedPages.toMap().also { pendingDeletedPages.clear() }
        val full = dirtyFullSnapshot.also { dirtyFullSnapshot = false }
        return PersistBatch(
            fullSnapshot = full,
            fullRevRequired = lastFullSnapshotRevRequired,
            prefsVerRequired = prefsVersion,
            pageIds = pages,
            deletedPages = deletions
        )
    }

    private fun executeBatchLocked(batch: PersistBatch): Boolean {
        val (curFullRev, curPrefsVer, persistedRev, persistedPrefsVer) = platformSynchronized(pendingLock) {
            BatchSnapshotMeta(
                curFullRev = maxOf(batch.fullRevRequired, lastFullSnapshotRevRequired),
                curPrefsVer = maxOf(batch.prefsVerRequired, prefsVersion),
                persistedRev = lastPersistedRevision,
                persistedPrefsVer = lastPersistedPrefsVersion
            )
        }
        val latestSnap = snapshotProvider()
        val latestPrefs = preferencesProvider()
        var allSucceeded = true

        val needFull = batch.fullSnapshot || persistedRev < curFullRev
        if (needFull) {
            if (storage.trySaveSnapshot(latestSnap)) {
                platformSynchronized(pendingLock) {
                    if (latestSnap.revision > lastPersistedRevision) {
                        lastPersistedRevision = latestSnap.revision
                    }
                }
            } else {
                allSucceeded = false
                platformSynchronized(pendingLock) {
                    dirtyFullSnapshot = true
                }
            }
        } else if (batch.pageIds.isNotEmpty() || batch.deletedPages.isNotEmpty()) {
            val failedDeletes = LinkedHashMap<String, Long>()
            for ((deletedId, deletedAt) in batch.deletedPages) {
                if (!storage.tryDeletePage(deletedId, latestSnap.revision, deletedAt)) {
                    failedDeletes[deletedId] = deletedAt
                    allSucceeded = false
                }
            }
            val failedPages = mutableListOf<String>()
            for (pageId in batch.pageIds) {
                val page = latestSnap.pages.firstOrNull { it.id == pageId }
                if (page != null && !storage.trySavePage(page, latestSnap.revision)) {
                    failedPages.add(pageId)
                    allSucceeded = false
                }
            }
            platformSynchronized(pendingLock) {
                for ((id, ts) in failedDeletes) {
                    if (id !in pendingDeletedPages && id !in dirtyPageIds) {
                        pendingDeletedPages[id] = ts
                    }
                }
                for (pageId in failedPages) {
                    if (pageId !in pendingDeletedPages) {
                        dirtyPageIds.add(pageId)
                    }
                }
                if (failedDeletes.isEmpty() && failedPages.isEmpty() && latestSnap.revision > lastPersistedRevision) {
                    lastPersistedRevision = latestSnap.revision
                }
            }
        }

        if (persistedPrefsVer < curPrefsVer) {
            if (storage.trySavePreferences(latestPrefs)) {
                platformSynchronized(pendingLock) {
                    if (curPrefsVer > lastPersistedPrefsVersion) {
                        lastPersistedPrefsVersion = curPrefsVer
                    }
                }
            } else {
                allSucceeded = false
            }
        }

        return allSucceeded
    }

    private data class BatchSnapshotMeta(
        val curFullRev: Long,
        val curPrefsVer: Long,
        val persistedRev: Long,
        val persistedPrefsVer: Long
    )

    private data class PersistBatch(
        val fullSnapshot: Boolean,
        val fullRevRequired: Long,
        val prefsVerRequired: Long,
        val pageIds: List<String>,
        val deletedPages: Map<String, Long>
    )
}
