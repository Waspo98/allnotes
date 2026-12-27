package app.overbay.allnotes

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.overbay.allnotes.data.NoteRepository
import app.overbay.allnotes.data.NoteStorageBackend
import app.overbay.allnotes.data.SampleWorkspaceFactory
import app.overbay.allnotes.data.SnapshotLoadResult
import app.overbay.allnotes.data.SqlDelightNoteStore
import app.overbay.allnotes.data.SyncProvider
import app.overbay.allnotes.data.SyncStatus
import app.overbay.allnotes.data.markdown.MarkdownCodec
import app.overbay.allnotes.db.AllNotesDatabase
import app.overbay.allnotes.model.ChecklistItem
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkEraserMode
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkPointCodec
import app.overbay.allnotes.model.InkStroke
import app.overbay.allnotes.model.InkToolId
import app.overbay.allnotes.model.NotePage
import app.overbay.allnotes.model.NoteSection
import app.overbay.allnotes.model.Notebook
import app.overbay.allnotes.model.RichSpanKind
import app.overbay.allnotes.model.RichTextSpan
import app.overbay.allnotes.model.SectionAccentKey
import app.overbay.allnotes.model.WorkspaceSnapshot
import app.overbay.allnotes.ui.editor.spans.RichSpanEngine
import app.overbay.allnotes.ui.ink.InkEraserEngine
import app.overbay.allnotes.ui.workspace.BlockMutationEngine
import app.overbay.allnotes.ui.workspace.EditorInputController
import app.overbay.allnotes.ui.workspace.PageSnippetExtractor
import app.overbay.allnotes.ui.workspace.WorkspaceAction
import app.overbay.allnotes.ui.workspace.WorkspaceSyncController
import app.overbay.allnotes.ui.workspace.WorkspaceViewModel
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

private class RegressionMemoryStorage(
    var loadResult: SnapshotLoadResult = SnapshotLoadResult.Empty
) : NoteStorageBackend {
    var saveSnapshotCalls = 0
    var savedSnapshot: WorkspaceSnapshot? = null
    var savedPages = mutableListOf<String>()
    var failNextWrites = false
    override var storageErrorHandler: ((String) -> Unit)? = null

    override fun loadSnapshot(): WorkspaceSnapshot? = (loadResult as? SnapshotLoadResult.Found)?.snapshot
    override fun loadSnapshotResult(): SnapshotLoadResult = loadResult

    override fun saveSnapshot(snapshot: WorkspaceSnapshot) {
        saveSnapshotCalls++
        savedSnapshot = snapshot
    }

    override fun trySaveSnapshot(snapshot: WorkspaceSnapshot): Boolean {
        if (failNextWrites) return false
        saveSnapshot(snapshot)
        return true
    }

    override fun trySavePage(page: NotePage, revision: Long): Boolean {
        if (failNextWrites) return false
        savedPages.add(page.id)
        val cur = savedSnapshot ?: return true
        savedSnapshot = cur.copy(
            pages = cur.pages.map { if (it.id == page.id) page else it }.let { list ->
                if (list.any { it.id == page.id }) list else listOf(page) + list
            },
            revision = revision
        )
        return true
    }
}

class BugHuntRegressionTest {

    private fun createInMemorySqlStore(): Pair<AllNotesDatabase, SqlDelightNoteStore> {
        val props = Properties().apply { put("foreign_keys", "on") }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, props)
        AllNotesDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON;", 0)
        val db = AllNotesDatabase(driver)
        return db to SqlDelightNoteStore(db)
    }

    @Test
    fun loadSnapshotErrorDoesNotOverwriteExistingStorageWithStarter() = runBlocking {
        val storage = RegressionMemoryStorage(
            loadResult = SnapshotLoadResult.Error("SQLiteBlobTooBigException")
        )
        var pullCalls = 0
        var pushCalls = 0
        val provider = object : SyncProvider {
            override val endpointUrl: String = "https://test.overbay.app/api/v1/sync"
            override suspend fun pullSnapshot(): Result<WorkspaceSnapshot> {
                pullCalls++
                return Result.success(SampleWorkspaceFactory.createStarterSnapshot())
            }
            override suspend fun pushSnapshot(snapshot: WorkspaceSnapshot): Result<WorkspaceSnapshot> {
                pushCalls++
                return Result.success(snapshot)
            }
        }
        val repo = NoteRepository(storage = storage, syncProvider = provider)
        assertEquals(0, storage.saveSnapshotCalls)
        assertNull(storage.savedSnapshot)
        assertTrue(repo.storageErrors.replayCache.isNotEmpty())
        assertTrue(repo.storageErrors.replayCache.first().contains("preserved"))

        assertTrue(repo.syncWithServer().isFailure, "syncWithServer must pause after storage load error")
        assertTrue(repo.pullFromServer().isFailure, "pullFromServer must pause after storage load error")
        assertEquals(0, pullCalls)
        assertEquals(0, pushCalls)
        assertEquals(0, storage.saveSnapshotCalls)
    }

    @Test
    fun syncWithServerMergesConcurrentLocalEditDuringPush() = runBlocking {
        val initial = SampleWorkspaceFactory.createStarterSnapshot().copy(revision = 10L)
        val storage = RegressionMemoryStorage(loadResult = SnapshotLoadResult.Found(initial))
        val targetPage = initial.pages.first()
        var pushedRevisionSeen = -1L

        lateinit var repo: NoteRepository
        val provider = object : SyncProvider {
            override val endpointUrl: String = "https://test.overbay.app/api/v1/sync"
            override suspend fun pullSnapshot(): Result<WorkspaceSnapshot> = Result.success(initial)
            override suspend fun pushSnapshot(snapshot: WorkspaceSnapshot): Result<WorkspaceSnapshot> {
                pushedRevisionSeen = snapshot.revision
                // Simulate a concurrent local edit arriving while push is in flight.
                repo.updatePageTitle(targetPage.id, "Concurrent Local Edit")
                return Result.success(snapshot.copy(revision = snapshot.revision + 1))
            }
        }
        repo = NoteRepository(storage = storage, syncProvider = provider)

        val result = repo.syncWithServer()
        assertTrue(result.isSuccess)
        assertEquals(10L, pushedRevisionSeen)
        val resolvedPage = repo.snapshot.value.pages.first { it.id == targetPage.id }
        assertEquals("Concurrent Local Edit", resolvedPage.title)
    }

    @Test
    fun failedPersistenceWriteRetriesOnNextFlush() {
        val initial = SampleWorkspaceFactory.createStarterSnapshot()
        val storage = RegressionMemoryStorage(loadResult = SnapshotLoadResult.Found(initial)).apply {
            savedSnapshot = initial
            failNextWrites = true
        }
        val repo = NoteRepository(storage = storage, persistOnBackground = false)
        val pageId = initial.pages.first().id

        repo.updatePageTitle(pageId, "Unsaved Retry Title")
        assertTrue(storage.savedPages.isEmpty())

        storage.failNextWrites = false
        repo.flushPendingWrites()
        assertTrue(storage.savedPages.contains(pageId))
        assertEquals("Unsaved Retry Title", storage.savedSnapshot?.pages?.first { it.id == pageId }?.title)
    }

    @Test
    fun sqlDelightPreservesCorruptBlocksAndEscapesSearchWildcards() {
        val (db, store) = createInMemorySqlStore()
        val errors = mutableListOf<String>()
        store.storageErrorHandler = { errors.add(it) }

        val nb = Notebook("nb1", "Work", "", SectionAccentKey.INDIGO, 0, 100L)
        val sec = NoteSection("sec1", "nb1", "General", SectionAccentKey.EMERALD, 0, 100L)
        val validPage = NotePage(
            id = "p-valid",
            sectionId = "sec1",
            title = "Notes",
            blocks = listOf(DocumentBlock.Paragraph("b1", "Discount is 50% for user_name")),
            updatedAtEpochMs = 100L
        )
        store.saveSnapshot(WorkspaceSnapshot(listOf(nb), listOf(sec), listOf(validPage), revision = 1L))

        // Inject corrupt blocks_json directly
        val corruptRaw = "[{\"type\":\"future_block_v99\",\"id\":\"x\"}]"
        db.allNotesQueries.insertPage(
            id = "p-corrupt",
            sectionId = "sec1",
            parentPageId = null,
            title = "Corrupt",
            blocksJson = corruptRaw,
            annotationsJson = "[]",
            isPinned = 0L,
            updatedAtEpochMs = 200L
        )

        val loaded = store.loadSnapshot()
        assertNotNull(loaded)
        assertTrue(errors.isNotEmpty(), "Expected corrupt decode warning")
        val corruptPage = loaded.pages.first { it.id == "p-corrupt" }
        assertTrue(corruptPage.blocks.isEmpty())

        // Re-saving snapshot must NOT overwrite corruptRaw with "[]"
        store.saveSnapshot(loaded.copy(revision = 2L))
        val rawAfterSave = db.allNotesQueries.selectPageById("p-corrupt").executeAsOne().blocks_json
        assertEquals(corruptRaw, rawAfterSave)

        // searchPages must escape LIKE wildcards and avoid matching raw JSON keys
        assertTrue(store.searchPages("paragraph").isEmpty(), "Raw JSON type name must not match")
        assertEquals(listOf("p-valid"), store.searchPages("50%").map { it.id })
        assertEquals(listOf("p-valid"), store.searchPages("user_name").map { it.id })
    }

    @Test
    fun sqlDelightChunkedReadHandlesOverTwoMegabytePayload() {
        val (db, store) = createInMemorySqlStore()
        val nb = Notebook("nb1", "Work", "", SectionAccentKey.INDIGO, 0, 100L)
        val sec = NoteSection("sec1", "nb1", "General", SectionAccentKey.EMERALD, 0, 100L)
        val bigText = "A".repeat(2_200_000)
        val bigPage = NotePage(
            id = "p-big",
            sectionId = "sec1",
            title = "Big Note",
            blocks = listOf(DocumentBlock.Paragraph("b1", bigText)),
            updatedAtEpochMs = 100L
        )
        store.saveSnapshot(WorkspaceSnapshot(listOf(nb), listOf(sec), listOf(bigPage), revision = 1L))

        val summary = db.allNotesQueries.selectPageSummaryById("p-big").executeAsOne()
        assertTrue(summary.blocks_len > 2_200_000L)
        val rebuilt = buildString {
            var pos = 1L
            while (pos <= summary.blocks_len) {
                val chunk = db.allNotesQueries.selectPageBlocksChunk(pos.toString(), "524288", "p-big").executeAsOne()
                if (chunk.isEmpty()) break
                append(chunk)
                pos += 524_288L
            }
        }
        assertTrue(rebuilt.contains(bigText))
        assertEquals(bigText.length, (store.getPage("p-big")!!.blocks.single() as DocumentBlock.Paragraph).text.length)
    }

    @Test
    fun activePagePreservedDuringNonMatchingSearchAndSubpageCollapseClearsSelection() {
        val repo = NoteRepository(storage = RegressionMemoryStorage())
        val vm = WorkspaceViewModel(repository = repo, coroutineDispatcher = Dispatchers.Unconfined)
        val sec = vm.uiState.value.activeSection!!
        val parent = repo.createPage(sec.id, "Parent Note")
        val child = repo.createPage(sec.id, "Child Note", parentPageId = parent.id)
        val other = repo.createPage(sec.id, "Completely Different")

        vm.selectPage(child.id)
        vm.setSearchQuery("Completely Different")
        assertEquals(child.id, vm.uiState.value.activePage?.id, "Active page must not jump to search match")
        assertEquals(listOf(other.id), vm.uiState.value.pagesForSection.map { it.id })

        vm.setSearchQuery("")
        val childBlkId = child.blocks.first().id
        vm.setActiveBlockId(childBlkId)
        vm.dispatch(WorkspaceAction.ToggleSubpageCollapse(parent.id))
        assertEquals(parent.id, vm.uiState.value.selectedPageId)
        assertNull(vm.uiState.value.activeBlockId)
    }

    @Test
    fun unlinkRemovesLinkCleanlyAndNonParagraphDoesNotFormatLastParagraph() {
        val linkedSpans = listOf(RichTextSpan(0, 4, RichSpanKind.LINK, "https://overbay.app"))
        val unlinked = RichSpanEngine.toggleSpanInList(
            textLength = 10,
            spans = linkedSpans,
            selStart = 0,
            selEnd = 4,
            kind = RichSpanKind.LINK,
            url = null
        )
        assertTrue(unlinked.isEmpty(), "Unlinking must not leave a zombie LINK(url=null) span")

        val repo = NoteRepository(storage = RegressionMemoryStorage())
        val vm = WorkspaceViewModel(repository = repo, coroutineDispatcher = Dispatchers.Unconfined)
        val sec = vm.uiState.value.activeSection!!
        val page = repo.createPage(sec.id, "Guard Test")
        val heading = DocumentBlock.Heading("h-1", "Title", level = 2)
        val para = DocumentBlock.Paragraph("p-last", "Leave me plain")
        repo.updatePageBlocks(page.id, listOf(heading, para))
        vm.selectPage(page.id)

        vm.setActiveBlockId(heading.id)
        vm.dispatch(WorkspaceAction.ToggleSelectionSpan(RichSpanKind.BOLD))
        val afterHeadingBold = vm.uiState.value.activePage!!.blocks[1] as DocumentBlock.Paragraph
        assertFalse(afterHeadingBold.isBold)
        assertTrue(afterHeadingBold.spans.isEmpty())

        vm.setActiveBlockId(null)
        vm.dispatch(WorkspaceAction.ToggleSelectionSpan(RichSpanKind.ITALIC))
        val afterNullBold = vm.uiState.value.activePage!!.blocks[1] as DocumentBlock.Paragraph
        assertFalse(afterNullBold.isItalic)
        assertTrue(afterNullBold.spans.isEmpty())
    }

    @Test
    fun surrogatePairSpanAdjustmentAndTurkishCaseFoldingExcerptAreSafe() {
        val oldText = "\uD83D\uDE01\uD83D\uDE00" // 😁😀
        val newText = "\uD83D\uDE00" // 😀
        val spans = listOf(RichTextSpan(2, 4, RichSpanKind.BOLD))
        val adjusted = RichSpanEngine.adjustSpansAfterEdit(oldText, newText, spans)
        assertEquals(listOf(RichTextSpan(0, 2, RichSpanKind.BOLD)), adjusted)

        val turkishPage = NotePage(
            id = "tr-1",
            sectionId = "sec-1",
            title = "Turkish",
            blocks = listOf(DocumentBlock.Paragraph("p1", "İ".repeat(60) + "target word")),
            updatedAtEpochMs = 1L
        )
        val excerpt = PageSnippetExtractor.extractExcerpt(turkishPage, "target")
        assertNotNull(excerpt)
        assertTrue(excerpt.contains("target"))
    }

    @Test
    fun emptyHeadingBackspacePreservesBlankLineAndRaggedTableCellSaves() {
        var tok = 1L
        val res = EditorInputController.backspaceAtBlockStart(
            blocks = listOf(
                DocumentBlock.Paragraph("p1", "Before"),
                DocumentBlock.Heading("h1", "", level = 2),
                DocumentBlock.Paragraph("p2", "After")
            ),
            blockId = "h1",
            nextToken = { tok++ }
        )
        val merged = res.blocks.single() as DocumentBlock.Paragraph
        assertEquals("Before\n\nAfter", merged.text)
        assertEquals(7, res.focusRequest?.cursorOffset)

        val table = DocumentBlock.Table("t1", headers = listOf("A", "B", "C"), rows = listOf(listOf("only-a")))
        val updated = BlockMutationEngine.updateTableCell(listOf(table), "t1", rowIndex = 0, colIndex = 2, text = "val-c")
        val row = (updated.single() as DocumentBlock.Table).rows.single()
        assertEquals(listOf("only-a", "", "val-c"), row)
    }

    @Test
    fun markdownCodecHandlesNestedStarsParenthesizedUrlsDynamicFencesChecklistTitlesAndEffectiveSpans() {
        val page = NotePage(
            id = "md-reg",
            sectionId = "sec-1",
            title = "Codec Regressions",
            blocks = listOf(
                DocumentBlock.Paragraph(
                    id = "p-bold",
                    text = "HelloWorld",
                    isBold = true,
                    spans = listOf(RichTextSpan(0, 5, RichSpanKind.BOLD))
                ),
                DocumentBlock.Paragraph(
                    id = "p-mix",
                    text = "HelloWorld",
                    spans = listOf(
                        RichTextSpan(0, 10, RichSpanKind.ITALIC),
                        RichTextSpan(5, 10, RichSpanKind.BOLD)
                    )
                ),
                DocumentBlock.Paragraph(
                    id = "p-link",
                    text = "Kotlin",
                    spans = listOf(RichTextSpan(0, 6, RichSpanKind.LINK, "https://en.wikipedia.org/wiki/Kotlin_(programming_language)"))
                ),
                DocumentBlock.Checklist(
                    id = "c1",
                    title = "Quick Tour",
                    items = listOf(ChecklistItem("i1", "Check item", false))
                ),
                DocumentBlock.CodeSnippet(
                    id = "code1",
                    language = "markdown",
                    code = "```kotlin\nval x = 1\n```"
                )
            )
        )

        val boldEff = (page.blocks[0] as DocumentBlock.Paragraph).effectiveSpans()
        assertEquals(1, boldEff.count { it.kind == RichSpanKind.BOLD })

        val md = MarkdownCodec.exportPageToMarkdown(page)
        var seq = 1
        val imported = MarkdownCodec.importMarkdownToPage(md, "sec-1", { "$it-${seq++}" })

        val importedLink = imported.blocks.filterIsInstance<DocumentBlock.Paragraph>()
            .flatMap { it.spans }
            .first { it.kind == RichSpanKind.LINK }
        assertEquals("https://en.wikipedia.org/wiki/Kotlin_(programming_language)", importedLink.url)

        val importedChecklist = imported.blocks.filterIsInstance<DocumentBlock.Checklist>().single()
        assertEquals("Quick Tour", importedChecklist.title)

        val importedCode = imported.blocks.filterIsInstance<DocumentBlock.CodeSnippet>().single()
        assertEquals("```kotlin\nval x = 1\n```", importedCode.code)
    }

    @Test
    fun inkCodecSanitizesNonFiniteAndPrecisionEraserSplitsTwoPointStroke() {
        val packed = InkPointCodec.encode(
            listOf(
                InkPoint(Float.NaN, Float.POSITIVE_INFINITY, Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)
            )
        )
        val decoded = InkPointCodec.decode(packed)
        assertEquals(1, decoded.size)
        assertTrue(decoded.single().x.isFinite() && decoded.single().y.isFinite())

        val stroke = InkStroke(
            id = "s1",
            tool = InkToolId.PEN,
            color = InkColorToken.AUTO_INK,
            widthDp = 2f,
            packedPoints = InkPointCodec.encode(
                listOf(InkPoint(0.1f, 50f), InkPoint(0.9f, 50f))
            )
        )
        var idSeq = 1
        val remaining = InkEraserEngine.applyEraser(
            strokes = listOf(stroke),
            eraserPoints = listOf(InkPoint(0.5f, 40f), InkPoint(0.5f, 60f)),
            eraserRadiusDp = 12f,
            contentWidthDp = 400f,
            mode = InkEraserMode.PRECISION,
            nextStrokeId = { "piece-${idSeq++}" }
        )
        assertEquals(2, remaining.size, "Precision eraser must split 2-point stroke into 2 surviving halves")
        assertTrue(remaining.all { it.decodePoints().size >= 2 })
    }

    @Test
    fun deletingAnchoredBlockPrunesOrphanedAnnotationsAndClearsFullScreenDrawing() {
        val repo = NoteRepository(storage = RegressionMemoryStorage())
        val vm = WorkspaceViewModel(repository = repo, coroutineDispatcher = Dispatchers.Unconfined)
        val sec = vm.uiState.value.activeSection!!
        val page = repo.createPage(sec.id, "Annotation Orphan Test")
        val p1 = DocumentBlock.Paragraph("p-anchor", "Anchored text")
        val draw = DocumentBlock.Drawing("d-1", heightDp = 200f)
        val stroke = InkStroke(
            id = "ann-1",
            tool = InkToolId.PEN,
            color = InkColorToken.AUTO_INK,
            widthDp = 2f,
            anchorBlockId = p1.id,
            packedPoints = InkPointCodec.encode(listOf(InkPoint(0.2f, 10f), InkPoint(0.4f, 12f)))
        )
        repo.updatePageContent(page.id, listOf(p1, draw), listOf(stroke))
        vm.selectPage(page.id)
        vm.dispatch(WorkspaceAction.OpenFullScreenDrawing(draw.id))
        assertEquals(draw.id, vm.uiState.value.inkState.fullScreenDrawingBlockId)

        vm.deleteBlock(p1.id)
        assertTrue(vm.uiState.value.activePage!!.annotations.isEmpty())

        vm.deleteBlock(draw.id)
        assertNull(vm.uiState.value.inkState.fullScreenDrawingBlockId)
        assertNull(vm.uiState.value.inkState.activeDrawingBlockId)
    }

    @Test
    fun syncControllerReleasesQueueOnThrowAndHonorsDisableWhileQueued() = runBlocking {
        val storage = RegressionMemoryStorage(
            loadResult = SnapshotLoadResult.Found(SampleWorkspaceFactory.createStarterSnapshot())
        )
        var callCount = 0
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val provider = object : SyncProvider {
            override val endpointUrl: String = "https://test.overbay.app/api/v1/sync"
            override suspend fun pullSnapshot(): Result<WorkspaceSnapshot> =
                Result.success(SampleWorkspaceFactory.createStarterSnapshot())
            override suspend fun pushSnapshot(snapshot: WorkspaceSnapshot): Result<WorkspaceSnapshot> {
                callCount++
                when (callCount) {
                    1 -> throw IllegalStateException("Unexpected sync crash")
                    2 -> return Result.success(snapshot)
                    3 -> {
                        started.complete(Unit)
                        gate.await()
                        return Result.success(snapshot)
                    }
                    else -> return Result.success(snapshot)
                }
            }
        }
        val repo = NoteRepository(storage = storage, syncProvider = provider, allowAutoHttpSync = false)
        val statuses = mutableListOf<SyncStatus>()
        val handler = CoroutineExceptionHandler { _, _ -> }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + handler)
        try {
            val controller = WorkspaceSyncController(
                repository = repo,
                scope = scope,
                onStatusChange = { statuses.add(it) },
                onSettingsSaved = { _, _ -> }
            )

            // 1) Exception out of run() must still release syncRunning in finally.
            controller.triggerManualSync()
            assertEquals(1, callCount)
            controller.triggerManualSync()
            assertEquals(2, callCount)
            assertEquals(SyncStatus.SYNCED, statuses.last())

            // 2) Disabling remote sync while another sync is queued must end at LOCAL_READY, not SYNCED.
            controller.triggerManualSync()
            started.await()
            controller.triggerManualSync() // sets syncQueued = true
            controller.saveSettingsAndSync("https://test.overbay.app/api/v1/sync", useRemoteHttp = false, authToken = "", autoSync = false)
            gate.complete(Unit)
            assertEquals(3, callCount, "Queued stale sync must not execute after disabling remote sync")
            assertEquals(SyncStatus.LOCAL_READY, statuses.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun titleAndSearchFocusTrackNonBlockFocusIndependently() {
        val repo = NoteRepository(storage = RegressionMemoryStorage())
        val vm = WorkspaceViewModel(repository = repo, coroutineDispatcher = Dispatchers.Unconfined)
        val blockId = vm.uiState.value.activePage!!.blocks.first().id

        vm.setActiveBlockId(blockId)
        assertFalse(vm.uiState.value.isNonBlockTextFocused)

        vm.dispatch(WorkspaceAction.SetTitleFocused(true))
        assertTrue(vm.uiState.value.isTitleFocused)
        assertTrue(vm.uiState.value.isNonBlockTextFocused)
        assertNull(vm.uiState.value.activeBlockId)

        vm.dispatch(WorkspaceAction.SetSearchFocused(true))
        assertTrue(vm.uiState.value.isSearchFocused)
        assertTrue(vm.uiState.value.isNonBlockTextFocused)

        vm.dispatch(WorkspaceAction.SetSearchFocused(false))
        assertFalse(vm.uiState.value.isSearchFocused)
        assertTrue(vm.uiState.value.isTitleFocused)
        assertTrue(vm.uiState.value.isNonBlockTextFocused)

        vm.dispatch(WorkspaceAction.SetTitleFocused(false))
        assertFalse(vm.uiState.value.isNonBlockTextFocused)
    }
}
