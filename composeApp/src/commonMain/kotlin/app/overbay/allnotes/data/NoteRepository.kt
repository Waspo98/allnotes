package app.overbay.allnotes.data

import app.overbay.allnotes.model.ChecklistItem
import app.overbay.allnotes.model.DeletedEntity
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.model.EntityKind
import app.overbay.allnotes.model.InkStroke
import app.overbay.allnotes.model.NotePage
import app.overbay.allnotes.model.NoteSection
import app.overbay.allnotes.model.Notebook
import app.overbay.allnotes.model.SectionAccentKey
import app.overbay.allnotes.model.WorkspacePreferences
import app.overbay.allnotes.model.WorkspaceSnapshot
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

class NoteRepository(
    private val storage: NoteStorageBackend = PlatformNoteStore(),
    private var syncProvider: SyncProvider = LocalLoopbackSyncProvider(),
    private val typingDebounceMs: Long = 0L,
    private val repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val persistOnBackground: Boolean = false,
    private val allowAutoHttpSync: Boolean = storage is PlatformNoteStore
) {
    private val _storageErrors = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 4)
    val storageErrors: SharedFlow<String> = _storageErrors.asSharedFlow()

    private val initialLoadResult: SnapshotLoadResult = run {
        storage.storageErrorHandler = { msg -> _storageErrors.tryEmit(msg) }
        storage.loadSnapshotResult()
    }
    private var isUntouchedStarterSeed: Boolean = initialLoadResult is SnapshotLoadResult.Empty
    private var storageLoadFailed: Boolean = initialLoadResult is SnapshotLoadResult.Error

    private val _snapshot = MutableStateFlow(
        when (initialLoadResult) {
            is SnapshotLoadResult.Found -> initialLoadResult.snapshot
            is SnapshotLoadResult.Empty -> SampleWorkspaceFactory.createStarterSnapshot().also {
                storage.trySaveSnapshot(it)
            }
            is SnapshotLoadResult.Error -> {
                _storageErrors.tryEmit(
                    "Could not load local workspace (${initialLoadResult.message}). Existing storage was preserved."
                )
                SampleWorkspaceFactory.createStarterSnapshot()
            }
        }
    )
    val snapshot: StateFlow<WorkspaceSnapshot> = _snapshot.asStateFlow()

    private val _preferences = MutableStateFlow(storage.loadPreferences())
    val preferences: StateFlow<WorkspacePreferences> = _preferences.asStateFlow()

    private val stateLock = Any()
    private val persistence = WorkspacePersistenceCoordinator(
        storage = storage,
        typingDebounceMs = typingDebounceMs,
        scope = repositoryScope,
        persistOnBackground = persistOnBackground,
        initialRevision = _snapshot.value.revision,
        snapshotProvider = { _snapshot.value },
        preferencesProvider = { _preferences.value }
    )

    private var idCounter = 1000L
    private var maxKnownEntityEpochMs = computeMaxEpochMs(_snapshot.value)
    private var lastEpochMs = maxKnownEntityEpochMs

    init {
        val prefs = _preferences.value
        if (allowAutoHttpSync && prefs.useRemoteHttpSync && syncProvider is LocalLoopbackSyncProvider) {
            syncProvider = HttpSyncProvider(
                endpointUrl = prefs.syncEndpointUrl,
                authTokenProvider = { _preferences.value.syncAuthToken }
            )
        }
    }

    val isRemoteSyncEnabled: Boolean
        get() = (allowAutoHttpSync && _preferences.value.useRemoteHttpSync) || syncProvider !is LocalLoopbackSyncProvider

    private fun computeMaxEpochMs(snap: WorkspaceSnapshot): Long {
        val maxPage = snap.pages.maxOfOrNull { it.updatedAtEpochMs } ?: 0L
        val maxSec = snap.sections.maxOfOrNull { it.updatedAtEpochMs } ?: 0L
        val maxNb = snap.notebooks.maxOfOrNull { it.updatedAtEpochMs } ?: 0L
        val maxTomb = snap.tombstones.maxOfOrNull { it.deletedAtEpochMs } ?: 0L
        return maxOf(maxPage, maxSec, maxNb, maxTomb)
    }

    private fun refreshMaxEpochLocked(snap: WorkspaceSnapshot) {
        val snapMax = computeMaxEpochMs(snap)
        if (snapMax > maxKnownEntityEpochMs) maxKnownEntityEpochMs = snapMax
        if (maxKnownEntityEpochMs > lastEpochMs) lastEpochMs = maxKnownEntityEpochMs
    }

    @OptIn(ExperimentalUuidApi::class)
    fun nextId(prefix: String): String {
        val (rev, seq) = platformSynchronized(stateLock) {
            idCounter += 1
            _snapshot.value.revision to idCounter
        }
        val shortUuid = Uuid.random().toHexString().take(8)
        return "$prefix-$rev-$seq-$shortUuid"
    }

    fun nextTimestampMs(): Long = platformSynchronized(stateLock) {
        nextTimestampMsLocked()
    }

    private fun nextTimestampMsLocked(): Long {
        val wallNow = currentEpochMillis()
        val candidate = maxOf(wallNow, maxKnownEntityEpochMs + 1L, lastEpochMs + 1L)
        lastEpochMs = candidate
        maxKnownEntityEpochMs = candidate
        return candidate
    }

    val currentSyncEndpoint: String
        get() = platformSynchronized(stateLock) { syncProvider.endpointUrl }

    fun configureSyncProvider(provider: SyncProvider) {
        platformSynchronized(stateLock) { syncProvider = provider }
    }

    fun updatePreferences(transform: (WorkspacePreferences) -> WorkspacePreferences): WorkspacePreferences {
        val updated = platformSynchronized(stateLock) {
            val next = transform(_preferences.value)
            _preferences.value = next
            next
        }
        persistence.recordPreferencesChanged(updated)
        return updated
    }

    /**
     * Immediately commits any debounced or queued in-memory edits to SQLite / durable storage.
     */
    fun flushPendingWrites() = persistence.flush()

    private fun commitFullSnapshot(transform: (current: WorkspaceSnapshot, now: Long) -> WorkspaceSnapshot) {
        if (!persistOnBackground) {
            persistence.flush()
        }
        val updated = platformSynchronized(stateLock) {
            isUntouchedStarterSeed = false
            storageLoadFailed = false
            val now = nextTimestampMsLocked()
            val next = transform(_snapshot.value, now).let { it.copy(revision = it.revision + 1) }
            _snapshot.value = next
            refreshMaxEpochLocked(next)
            next
        }
        persistence.recordFullSnapshot(updated)
    }

    private fun commitPageMutation(
        pageId: String,
        debounced: Boolean = false,
        mutatePage: (NotePage, Long) -> NotePage
    ) {
        val mutated = platformSynchronized(stateLock) {
            val current = _snapshot.value
            val now = nextTimestampMsLocked()
            var mutatedTarget: NotePage? = null
            val updatedPages = current.pages.map { page ->
                if (page.id == pageId) mutatePage(page, now).also { mutatedTarget = it } else page
            }
            val target = mutatedTarget ?: return@platformSynchronized null
            isUntouchedStarterSeed = false
            storageLoadFailed = false
            val nextRev = current.revision + 1
            val cleanedTombstones = current.tombstones.filterNot {
                it.id == pageId && it.kind == EntityKind.PAGE
            }
            _snapshot.value = current.copy(pages = updatedPages, revision = nextRev, tombstones = cleanedTombstones)
            if (target.updatedAtEpochMs > maxKnownEntityEpochMs) {
                maxKnownEntityEpochMs = target.updatedAtEpochMs
            }
            target
        } ?: return
        persistence.recordPageWrite(mutated.id, debounced = debounced)
    }

    fun createNotebook(title: String, subtitle: String, accent: SectionAccentKey): Notebook {
        lateinit var created: Notebook
        commitFullSnapshot { current, now ->
            val (newNotebook, nextSnapshot) = WorkspaceHierarchyMutator.createNotebook(
                current = current,
                title = title,
                subtitle = subtitle,
                accent = accent,
                now = now,
                nextId = ::nextId
            )
            created = newNotebook
            nextSnapshot
        }
        return created
    }

    fun updateNotebook(notebookId: String, title: String, subtitle: String, accent: SectionAccentKey) {
        commitFullSnapshot { current, now ->
            WorkspaceHierarchyMutator.updateNotebook(current, notebookId, title, subtitle, accent, now)
        }
    }

    fun reorderNotebook(notebookId: String, delta: Int) {
        commitFullSnapshot { current, now ->
            WorkspaceHierarchyMutator.reorderNotebook(current, notebookId, delta, now)
        }
    }

    fun deleteNotebook(notebookId: String) {
        commitFullSnapshot { current, now ->
            WorkspaceHierarchyMutator.deleteNotebook(current, notebookId, now)
        }
        if (_snapshot.value.notebooks.isEmpty()) {
            createNotebook("AllNotes Workspace", "Default notebook", SectionAccentKey.INDIGO)
        }
    }

    fun createSection(notebookId: String, title: String, accent: SectionAccentKey): NoteSection {
        lateinit var created: NoteSection
        commitFullSnapshot { current, now ->
            val (newSection, nextSnapshot) = WorkspaceHierarchyMutator.createSection(
                current = current,
                notebookId = notebookId,
                title = title,
                accent = accent,
                now = now,
                nextId = ::nextId
            )
            created = newSection
            nextSnapshot
        }
        return created
    }

    fun updateSection(
        sectionId: String,
        title: String,
        accent: SectionAccentKey,
        isPinned: Boolean? = null
    ) {
        commitFullSnapshot { current, now ->
            WorkspaceHierarchyMutator.updateSection(current, sectionId, title, accent, isPinned, now)
        }
    }

    fun toggleSectionPin(sectionId: String) {
        commitFullSnapshot { current, now ->
            WorkspaceHierarchyMutator.toggleSectionPin(current, sectionId, now)
        }
    }

    fun reorderSection(sectionId: String, delta: Int) {
        commitFullSnapshot { current, now ->
            WorkspaceHierarchyMutator.reorderSection(current, sectionId, delta, now)
        }
    }

    fun deleteSection(sectionId: String) {
        commitFullSnapshot { current, now ->
            WorkspaceHierarchyMutator.deleteSection(current, sectionId, now)
        }
    }

    fun createPage(sectionId: String, title: String = "Untitled Page", parentPageId: String? = null, allowBlankTitle: Boolean = false): NotePage {
        flushPendingWrites()
        val resolvedTitle = if (allowBlankTitle) title.trim() else title.trim().ifEmpty { "Untitled Page" }
        return insertConstructedPage(
            NotePage(
                id = nextId("page"),
                sectionId = sectionId,
                parentPageId = parentPageId,
                title = resolvedTitle,
                blocks = listOf(DocumentBlock.Paragraph(id = nextId("blk"), text = "")),
                updatedAtEpochMs = 0L
            ),
            assignTimestamp = true
        )
    }

    fun insertConstructedPage(newPage: NotePage, assignTimestamp: Boolean = false): NotePage {
        if (!persistOnBackground) {
            persistence.flush()
        }
        val inserted = platformSynchronized(stateLock) {
            isUntouchedStarterSeed = false
            storageLoadFailed = false
            val current = _snapshot.value
            val stamped = if (assignTimestamp || newPage.updatedAtEpochMs <= 0L) {
                newPage.copy(updatedAtEpochMs = nextTimestampMsLocked())
            } else {
                newPage
            }
            val rev = current.revision + 1
            val cleanedTombstones = current.tombstones.filterNot {
                it.id == stamped.id && it.kind == EntityKind.PAGE
            }
            _snapshot.value = current.copy(
                pages = listOf(stamped) + current.pages.filterNot { it.id == stamped.id },
                revision = rev,
                tombstones = cleanedTombstones
            )
            if (stamped.updatedAtEpochMs > maxKnownEntityEpochMs) {
                maxKnownEntityEpochMs = stamped.updatedAtEpochMs
            }
            stamped
        }
        persistence.recordPageWrite(inserted.id, debounced = false)
        return inserted
    }

    fun movePageToSection(pageId: String, targetSectionId: String) {
        flushPendingWrites()
        commitFullSnapshot { current, now ->
            if (current.sections.none { it.id == targetSectionId }) return@commitFullSnapshot current
            current.copy(
                pages = current.pages.map { page ->
                    when {
                        page.id == pageId -> page.copy(
                            sectionId = targetSectionId,
                            parentPageId = null,
                            updatedAtEpochMs = now
                        )
                        page.parentPageId == pageId -> page.copy(
                            parentPageId = null,
                            updatedAtEpochMs = now
                        )
                        else -> page
                    }
                }
            )
        }
    }

    fun deletePage(pageId: String) {
        if (!persistOnBackground) {
            persistence.flush()
        }
        val outcome = platformSynchronized(stateLock) {
            val current = _snapshot.value
            if (current.pages.none { it.id == pageId }) return@platformSynchronized null
            val now = nextTimestampMsLocked()
            isUntouchedStarterSeed = false
            storageLoadFailed = false
            val nextRev = current.revision + 1
            val hasOrphanedChildren = current.pages.any { it.parentPageId == pageId }
            val updatedPages = current.pages
                .filterNot { it.id == pageId }
                .map { page ->
                    if (page.parentPageId == pageId) page.copy(parentPageId = null, updatedAtEpochMs = now) else page
                }
            val updatedTombstones = WorkspaceHierarchyMutator.upsertTombstones(
                current.tombstones,
                listOf(DeletedEntity(pageId, EntityKind.PAGE, now))
            )
            val updated = current.copy(pages = updatedPages, revision = nextRev, tombstones = updatedTombstones)
            _snapshot.value = updated
            Triple(updated, hasOrphanedChildren, now)
        } ?: return

        val (updated, hasOrphanedChildren, now) = outcome
        persistence.recordPageDelete(
            pageId = pageId,
            deletedAtEpochMs = now,
            hasOrphanedChildren = hasOrphanedChildren,
            snapshot = updated
        )
    }

    fun updatePageParent(pageId: String, parentPageId: String?) {
        if (pageId == parentPageId) return
        commitPageMutation(pageId) { page, now ->
            page.copy(parentPageId = parentPageId, updatedAtEpochMs = now)
        }
    }

    fun togglePagePin(pageId: String) {
        commitPageMutation(pageId) { page, now ->
            page.copy(isPinned = !page.isPinned, updatedAtEpochMs = now)
        }
    }

    fun updatePageTitle(pageId: String, newTitle: String, debounced: Boolean = false) {
        commitPageMutation(pageId, debounced = debounced) { page, now ->
            page.copy(title = newTitle, updatedAtEpochMs = now)
        }
    }

    fun updatePageBlocks(pageId: String, blocks: List<DocumentBlock>, debounced: Boolean = false) {
        commitPageMutation(pageId, debounced = debounced) { page, now ->
            page.copy(blocks = blocks, updatedAtEpochMs = now)
        }
    }

    fun updatePageAnnotations(pageId: String, annotations: List<InkStroke>, debounced: Boolean = false) {
        commitPageMutation(pageId, debounced = debounced) { page, now ->
            page.copy(annotations = annotations, updatedAtEpochMs = now)
        }
    }

    fun updatePageContent(
        pageId: String,
        blocks: List<DocumentBlock>,
        annotations: List<InkStroke>,
        debounced: Boolean = false
    ) {
        commitPageMutation(pageId, debounced = debounced) { page, now ->
            page.copy(blocks = blocks, annotations = annotations, updatedAtEpochMs = now)
        }
    }

    fun appendBlock(pageId: String, block: DocumentBlock) {
        commitPageMutation(pageId) { page, now ->
            page.copy(blocks = page.blocks + block, updatedAtEpochMs = now)
        }
    }

    fun toggleChecklistItem(pageId: String, blockId: String, itemId: String) {
        commitPageMutation(pageId) { page, now ->
            page.copy(
                updatedAtEpochMs = now,
                blocks = page.blocks.map { block ->
                    if (block.id == blockId && block is DocumentBlock.Checklist) {
                        block.copy(items = block.items.map { item -> if (item.id == itemId) item.copy(isChecked = !item.isChecked) else item })
                    } else block
                }
            )
        }
    }

    fun addChecklistItem(pageId: String, blockId: String, text: String) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return
        val newItem = ChecklistItem(id = nextId("chk"), text = cleanText, isChecked = false)
        commitPageMutation(pageId) { page, now ->
            page.copy(
                updatedAtEpochMs = now,
                blocks = page.blocks.map { block ->
                    if (block.id == blockId && block is DocumentBlock.Checklist) block.copy(items = block.items + newItem) else block
                }
            )
        }
    }

    fun <R> transformPageAtomically(
        pageId: String,
        debounced: (R) -> Boolean = { false },
        compute: (NotePage) -> Pair<NotePage?, R>
    ): R? {
        val outcome = platformSynchronized(stateLock) {
            val current = _snapshot.value
            val targetPage = current.pages.firstOrNull { it.id == pageId } ?: return@platformSynchronized null
            val (nextPage, result) = compute(targetPage)
            if (nextPage != null) {
                val now = nextTimestampMsLocked()
                val stamped = nextPage.copy(updatedAtEpochMs = now)
                isUntouchedStarterSeed = false
                storageLoadFailed = false
                val updatedPages = current.pages.map { if (it.id == pageId) stamped else it }
                val cleanedTombstones = current.tombstones.filterNot {
                    it.id == pageId && it.kind == EntityKind.PAGE
                }
                _snapshot.value = current.copy(
                    pages = updatedPages,
                    revision = current.revision + 1,
                    tombstones = cleanedTombstones
                )
                if (now > maxKnownEntityEpochMs) {
                    maxKnownEntityEpochMs = now
                }
            }
            Triple(nextPage != null, debounced(result), result)
        } ?: return null
        val (didWrite, isDebounced, result) = outcome
        if (didWrite) {
            persistence.recordPageWrite(pageId, debounced = isDebounced)
        }
        return result
    }

    suspend fun syncWithServer(): Result<WorkspaceSnapshot> {
        if (platformSynchronized(stateLock) { storageLoadFailed }) {
            return Result.failure(
                IllegalStateException("Sync paused because local workspace storage could not be loaded. Existing storage was preserved.")
            )
        }
        flushPendingWrites()
        val untouchedSeed = platformSynchronized(stateLock) { isUntouchedStarterSeed }
        if (untouchedSeed) {
            val pullOutcome = pullFromServerInternal()
            if (pullOutcome.isFailure) return pullOutcome.map { it.first }
            val (pulledSnapshot, needsPush) = pullOutcome.getOrThrow()
            if (!needsPush) {
                updatePreferences { it.copy(lastSyncedEpochMs = currentEpochMillis()) }
                return Result.success(pulledSnapshot)
            }
        }
        val (activeProvider, snapshotToPush) = platformSynchronized(stateLock) {
            syncProvider to _snapshot.value
        }
        val result = activeProvider.pushSnapshot(snapshotToPush)
        return result.map { acknowledged ->
            val committed = platformSynchronized(stateLock) {
                isUntouchedStarterSeed = false
                val currentLive = _snapshot.value
                val resolved = if (currentLive.revision > snapshotToPush.revision) {
                    WorkspaceMerger.merge(acknowledged, currentLive)
                } else {
                    acknowledged
                }
                _snapshot.value = resolved
                refreshMaxEpochLocked(resolved)
                resolved
            }
            persistence.recordFullSnapshot(committed)
            updatePreferences { it.copy(lastSyncedEpochMs = currentEpochMillis()) }
            committed
        }
    }

    suspend fun pullFromServer(): Result<WorkspaceSnapshot> = pullFromServerInternal().map { it.first }

    internal suspend fun syncOnLaunch(pushLocalIfAhead: Boolean): Result<WorkspaceSnapshot> {
        val outcome = pullFromServerInternal()
        if (outcome.isFailure) return outcome.map { it.first }
        val (committed, needsPush) = outcome.getOrThrow()
        return if (pushLocalIfAhead && needsPush) {
            syncWithServer()
        } else {
            updatePreferences { it.copy(lastSyncedEpochMs = currentEpochMillis()) }
            Result.success(committed)
        }
    }

    private suspend fun pullFromServerInternal(): Result<Pair<WorkspaceSnapshot, Boolean>> {
        if (platformSynchronized(stateLock) { storageLoadFailed }) {
            return Result.failure(
                IllegalStateException("Sync paused because local workspace storage could not be loaded. Existing storage was preserved.")
            )
        }
        flushPendingWrites()
        val provider = platformSynchronized(stateLock) { syncProvider }
        val result = provider.pullSnapshot()
        return result.map { remote ->
            var didMutate = false
            var needsPush = false
            val committed = platformSynchronized(stateLock) {
                val current = _snapshot.value
                val wasUntouchedSeed = isUntouchedStarterSeed || current == SampleWorkspaceFactory.createStarterSnapshot()
                val remoteHasContent = remote.notebooks.isNotEmpty() || remote.tombstones.isNotEmpty()
                when {
                    wasUntouchedSeed && remoteHasContent -> {
                        didMutate = true
                        isUntouchedStarterSeed = false
                        _snapshot.value = remote
                        refreshMaxEpochLocked(remote)
                        remote
                    }
                    remote.revision <= current.revision && WorkspaceMerger.isSecondSubsumedByFirst(current, remote) -> {
                        isUntouchedStarterSeed = false
                        needsPush = wasUntouchedSeed || !WorkspaceMerger.isSecondSubsumedByFirst(remote, current)
                        current
                    }
                    remote.revision > current.revision && WorkspaceMerger.isSecondSubsumedByFirst(remote, current) -> {
                        didMutate = true
                        isUntouchedStarterSeed = false
                        _snapshot.value = remote
                        refreshMaxEpochLocked(remote)
                        remote
                    }
                    else -> {
                        didMutate = true
                        isUntouchedStarterSeed = false
                        val merged = WorkspaceMerger.merge(current, remote)
                        _snapshot.value = merged
                        refreshMaxEpochLocked(merged)
                        needsPush = !WorkspaceMerger.isSecondSubsumedByFirst(remote, merged)
                        merged
                    }
                }
            }
            if (didMutate) {
                persistence.recordFullSnapshot(committed)
            }
            committed to needsPush
        }
    }
}
