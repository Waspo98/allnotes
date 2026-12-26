package app.overbay.allnotes.ui.workspace

import app.overbay.allnotes.data.NoteRepository
import app.overbay.allnotes.data.currentEpochMillis
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.model.InkPointCodec
import app.overbay.allnotes.model.InkStroke
import app.overbay.allnotes.model.RichSpanKind
import app.overbay.allnotes.ui.editor.spans.FontColorOption
import app.overbay.allnotes.ui.editor.spans.RichSpanEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Coordinates block-level editing, rich-span toggling, block insertion, and undo/redo history
 * for [WorkspaceViewModel].
 */
internal class WorkspaceEditorCoordinator(
    private val repository: NoteRepository,
    private val uiState: MutableStateFlow<WorkspaceUiState>,
    private val nextBlockId: () -> String,
    private val nextFocusToken: () -> Long,
    private val syncState: () -> Unit,
    private val scheduleAutoSync: () -> Unit
) {
    private val undoRedo = UndoRedoController()

    fun canUndo(pageId: String?): Boolean = undoRedo.canUndo(pageId)
    fun canRedo(pageId: String?): Boolean = undoRedo.canRedo(pageId)
    fun clearPage(pageId: String) = undoRedo.clearPage(pageId)

    fun recordBeforeMutation(
        pageId: String,
        blocks: List<DocumentBlock>,
        annotations: List<InkStroke> = emptyList()
    ) {
        undoRedo.recordBeforeMutation(pageId, blocks, annotations)
    }

    fun focusOrAppendTrailingParagraph() {
        val page = uiState.value.activePage ?: return
        val last = page.blocks.lastOrNull()
        if (last is DocumentBlock.Paragraph) {
            val req = EditorFocusRequest(last.id, cursorOffset = last.text.length, requestToken = nextFocusToken())
            uiState.update { it.copy(activeBlockId = last.id, focusRequest = req) }
        } else {
            val newBlock = DocumentBlock.Paragraph(id = nextBlockId(), text = "")
            undoRedo.recordBeforeMutation(page.id, page.blocks, page.annotations)
            repository.appendBlock(page.id, newBlock)
            syncState()
            val req = EditorFocusRequest(newBlock.id, cursorOffset = 0, requestToken = nextFocusToken())
            uiState.update { it.copy(activeBlockId = newBlock.id, focusRequest = req) }
            scheduleAutoSync()
        }
    }

    fun performUndo() {
        val page = uiState.value.activePage ?: return
        val restored = undoRedo.undo(page.id, page.blocks, page.annotations) ?: return
        repository.updatePageContent(page.id, restored.blocks, restored.annotations, debounced = false)
        syncState()
        uiState.update { state ->
            val (s, e) = clampSelectionToBlocks(restored.blocks, state.activeBlockId, state.selectionStart, state.selectionEnd)
            state.copy(structureRevision = state.structureRevision + 1L, selectionStart = s, selectionEnd = e)
        }
        scheduleAutoSync()
    }

    fun performRedo() {
        val page = uiState.value.activePage ?: return
        val restored = undoRedo.redo(page.id, page.blocks, page.annotations) ?: return
        repository.updatePageContent(page.id, restored.blocks, restored.annotations, debounced = false)
        syncState()
        uiState.update { state ->
            val (s, e) = clampSelectionToBlocks(restored.blocks, state.activeBlockId, state.selectionStart, state.selectionEnd)
            state.copy(structureRevision = state.structureRevision + 1L, selectionStart = s, selectionEnd = e)
        }
        scheduleAutoSync()
    }

    private fun clampSelectionToBlocks(
        blocks: List<DocumentBlock>,
        activeBlockId: String?,
        rawStart: Int,
        rawEnd: Int
    ): Pair<Int, Int> {
        val block = activeBlockId?.let { id -> blocks.firstOrNull { it.id == id } } ?: return 0 to 0
        val maxLen = when (block) {
            is DocumentBlock.Paragraph -> block.text.length
            is DocumentBlock.Heading -> block.text.length
            is DocumentBlock.Callout -> block.text.length
            is DocumentBlock.CodeSnippet -> block.code.length
            else -> return 0 to 0
        }
        return rawStart.coerceIn(0, maxLen) to rawEnd.coerceIn(0, maxLen)
    }

    fun applyEditorResult(
        debounced: Boolean,
        updatedSelection: Pair<Int, Int>? = null,
        compute: (List<DocumentBlock>) -> EditorMutationResult
    ) {
        val pageId = uiState.value.activePage?.id ?: return
        var didMutate = false
        val res = repository.transformPageAtomically(
            pageId = pageId,
            debounced = { result -> debounced && !result.isStructuralConversion }
        ) { livePage ->
            val computed = compute(livePage.blocks)
            if (computed.blocks == livePage.blocks) {
                null to computed
            } else {
                val coalesce = debounced && !computed.isStructuralConversion
                undoRedo.recordBeforeMutation(
                    livePage.id, livePage.blocks, livePage.annotations, coalesce, computed.activeBlockId, currentEpochMillis()
                )
                val reconciledAnnotations = reconcileAnnotationsForBlocks(
                    newBlocks = computed.blocks,
                    annotations = livePage.annotations,
                    replacementBlockId = if (computed.isStructuralConversion) computed.activeBlockId else null
                )
                didMutate = true
                livePage.copy(blocks = computed.blocks, annotations = reconciledAnnotations) to computed
            }
        } ?: return

        if (!didMutate && res.focusRequest == null) {
            if (updatedSelection != null && !res.isStructuralConversion) {
                uiState.update {
                    it.copy(
                        activeBlockId = res.activeBlockId ?: it.activeBlockId,
                        selectionStart = minOf(updatedSelection.first, updatedSelection.second),
                        selectionEnd = maxOf(updatedSelection.first, updatedSelection.second)
                    )
                }
            }
            return
        }
        if (didMutate) {
            syncState()
            scheduleAutoSync()
        }
        uiState.update {
            val nextStructureRev = if (res.isStructuralConversion) it.structureRevision + 1L else it.structureRevision
            val nextActiveId = res.activeBlockId ?: it.activeBlockId
            val (selStart, selEnd) = when {
                updatedSelection != null && !res.isStructuralConversion -> {
                    minOf(updatedSelection.first, updatedSelection.second) to
                        maxOf(updatedSelection.first, updatedSelection.second)
                }
                else -> resolveSelectionAfterFocus(
                    blocks = res.blocks,
                    focusRequest = res.focusRequest,
                    fallbackStart = if (nextActiveId == it.activeBlockId) it.selectionStart else 0,
                    fallbackEnd = if (nextActiveId == it.activeBlockId) it.selectionEnd else 0
                )
            }
            it.copy(
                activeBlockId = nextActiveId,
                focusRequest = res.focusRequest ?: it.focusRequest,
                structureRevision = nextStructureRev,
                selectionStart = selStart,
                selectionEnd = selEnd
            )
        }
    }

    private fun resolveSelectionAfterFocus(
        blocks: List<DocumentBlock>,
        focusRequest: EditorFocusRequest?,
        fallbackStart: Int,
        fallbackEnd: Int
    ): Pair<Int, Int> {
        val targetPara = focusRequest?.let { req ->
            blocks.firstOrNull { b -> b.id == req.blockId } as? DocumentBlock.Paragraph
        }
        return if (focusRequest != null && targetPara != null) {
            val clamped = focusRequest.cursorOffset.coerceIn(0, targetPara.text.length)
            clamped to clamped
        } else {
            fallbackStart to fallbackEnd
        }
    }

    fun mutateActivePageBlocks(
        keepBlockActive: String? = null,
        debounced: Boolean = false,
        transform: (List<DocumentBlock>) -> List<DocumentBlock>
    ) {
        val pageId = uiState.value.activePage?.id ?: return
        val activeBefore = uiState.value.activeBlockId
        val didMutate = repository.transformPageAtomically(
            pageId = pageId,
            debounced = { debounced }
        ) { livePage ->
            val updatedBlocks = transform(livePage.blocks)
            if (updatedBlocks == livePage.blocks) {
                null to false
            } else {
                undoRedo.recordBeforeMutation(
                    livePage.id, livePage.blocks, livePage.annotations, debounced, keepBlockActive ?: activeBefore, currentEpochMillis()
                )
                val reconciledAnnotations = reconcileAnnotationsForBlocks(updatedBlocks, livePage.annotations)
                livePage.copy(blocks = updatedBlocks, annotations = reconciledAnnotations) to true
            }
        } ?: return
        if (!didMutate) return
        syncState()
        uiState.update {
            it.copy(
                activeBlockId = keepBlockActive ?: it.activeBlockId,
                structureRevision = if (!debounced) it.structureRevision + 1L else it.structureRevision,
                canUndo = undoRedo.canUndo(pageId),
                canRedo = undoRedo.canRedo(pageId)
            )
        }
        scheduleAutoSync()
    }

    fun toggleSelectionSpan(kind: RichSpanKind, url: String?, explicitBlockId: String?, explicitStart: Int?, explicitEnd: Int?) {
        val state = uiState.value
        val page = state.activePage ?: return
        val targetId = explicitBlockId ?: state.activeBlockId ?: return
        val paragraph = page.blocks.firstOrNull { it.id == targetId } as? DocumentBlock.Paragraph ?: return
        val s = explicitStart ?: if (state.activeBlockId == paragraph.id) state.selectionStart else 0
        val e = explicitEnd ?: if (state.activeBlockId == paragraph.id) state.selectionEnd else paragraph.text.length
        mutateActivePageBlocks(paragraph.id) { blocks ->
            blocks.map { if (it.id == paragraph.id && it is DocumentBlock.Paragraph) RichSpanEngine.toggleSelectionSpan(it, s, e, kind, url) else it }
        }
        uiState.update { it.copy(activeDialog = ActiveDialog.NONE) }
    }

    fun applyFontColor(option: FontColorOption, explicitBlockId: String?, explicitStart: Int?, explicitEnd: Int?) {
        val state = uiState.value
        val page = state.activePage ?: return
        val targetId = explicitBlockId ?: state.activeBlockId ?: return
        val paragraph = page.blocks.firstOrNull { it.id == targetId } as? DocumentBlock.Paragraph ?: return
        val s = explicitStart ?: if (state.activeBlockId == paragraph.id) state.selectionStart else 0
        val e = explicitEnd ?: if (state.activeBlockId == paragraph.id) state.selectionEnd else paragraph.text.length
        mutateActivePageBlocks(paragraph.id) { blocks ->
            blocks.map { if (it.id == paragraph.id && it is DocumentBlock.Paragraph) RichSpanEngine.applyFontColor(it, s, e, option) else it }
        }
        uiState.update { it.copy(mobileAccessoryMenu = MobileAccessoryMenu.NONE) }
    }

    fun shouldConvertSelectedParagraphLines(afterBlockId: String?): Boolean {
        val state = uiState.value
        val activePara = state.activeBlock as? DocumentBlock.Paragraph ?: return false
        if (afterBlockId != null && afterBlockId != activePara.id) return false
        return state.selectionStart != state.selectionEnd
    }

    fun insertBlock(block: DocumentBlock, afterBlockId: String? = null, focusInserted: Boolean = true) {
        val state = uiState.value
        val page = state.activePage ?: return
        if (afterBlockId != null && afterBlockId == state.activeBlockId) {
            val idx = page.blocks.indexOfFirst { it.id == afterBlockId }
            val activePara = page.blocks.getOrNull(idx) as? DocumentBlock.Paragraph
            if (activePara != null) {
                if (block is DocumentBlock.Paragraph) {
                    insertNewlineIntoParagraph(page.id, page.blocks, idx, activePara, state.selectionEnd)
                } else {
                    val res = ParagraphFlowEngine.insertBlockIntoParagraphAtCursor(
                        blocks = page.blocks,
                        paragraphIndex = idx,
                        newBlock = block,
                        cursorOffset = state.selectionEnd,
                        nextId = nextBlockId,
                        nextToken = nextFocusToken,
                        focusInserted = focusInserted
                    )
                    undoRedo.recordBeforeMutation(page.id, page.blocks, page.annotations)
                    repository.updatePageBlocks(page.id, res.blocks, debounced = false)
                    syncState()
                    uiState.update {
                        val (selStart, selEnd) = resolveSelectionAfterFocus(res.blocks, res.focusRequest, 0, 0)
                        it.copy(
                            activeBlockId = res.activeBlockId ?: block.id,
                            focusRequest = res.focusRequest ?: it.focusRequest,
                            selectionStart = selStart,
                            selectionEnd = selEnd,
                            structureRevision = it.structureRevision + 1L,
                            isBlockInsertSheetOpen = false,
                            mobileAccessoryMenu = MobileAccessoryMenu.NONE
                        )
                    }
                    scheduleAutoSync()
                }
                return
            }
        }

        undoRedo.recordBeforeMutation(page.id, page.blocks, page.annotations)
        if (afterBlockId == null) repository.appendBlock(page.id, block)
        else repository.updatePageBlocks(page.id, BlockMutationEngine.insertBlock(page.blocks, block, afterBlockId))
        syncState()
        val req = if (focusInserted) {
            val subIdx = if (block is DocumentBlock.Checklist || block is DocumentBlock.BulletList) 0 else -1
            EditorFocusRequest(block.id, subItemIndex = subIdx, cursorOffset = Int.MAX_VALUE, requestToken = nextFocusToken())
        } else null
        uiState.update {
            val latestBlocks = it.activePage?.blocks.orEmpty()
            val (selStart, selEnd) = resolveSelectionAfterFocus(latestBlocks, req, 0, 0)
            it.copy(
                activeBlockId = block.id,
                focusRequest = req ?: it.focusRequest,
                selectionStart = selStart,
                selectionEnd = selEnd,
                structureRevision = it.structureRevision + 1L,
                isBlockInsertSheetOpen = false,
                mobileAccessoryMenu = MobileAccessoryMenu.NONE
            )
        }
        scheduleAutoSync()
    }

    fun deleteBlock(blockId: String) {
        val page = uiState.value.activePage ?: return
        val idx = page.blocks.indexOfFirst { it.id == blockId }
        if (idx < 0) return
        undoRedo.recordBeforeMutation(page.id, page.blocks, page.annotations)
        val updated = ParagraphFlowEngine.coalesceAcrossRemovedIndex(page.blocks, idx)
        val updatedAnnotations = reconcileAnnotationsForBlocks(updated, page.annotations)
        if (updatedAnnotations !== page.annotations) {
            repository.updatePageContent(page.id, updated, updatedAnnotations)
        } else {
            repository.updatePageBlocks(page.id, updated)
        }
        syncState()
        uiState.update {
            val clearedActive = it.activeBlockId == blockId || updated.none { b -> b.id == it.activeBlockId }
            it.copy(
                activeBlockId = if (clearedActive) null else it.activeBlockId,
                selectionStart = if (clearedActive) 0 else it.selectionStart,
                selectionEnd = if (clearedActive) 0 else it.selectionEnd,
                mobileAccessoryMenu = if (clearedActive) MobileAccessoryMenu.NONE else it.mobileAccessoryMenu,
                structureRevision = it.structureRevision + 1L,
                statusBannerMessage = "Block removed",
                statusBannerActionLabel = "Undo",
                statusBannerAction = WorkspaceAction.Undo
            )
        }
        scheduleAutoSync()
    }

    private fun reconcileAnnotationsForBlocks(
        newBlocks: List<DocumentBlock>,
        annotations: List<InkStroke>,
        replacementBlockId: String? = null
    ): List<InkStroke> {
        if (annotations.isEmpty()) return annotations
        val survivingIds = newBlocks.mapTo(HashSet(newBlocks.size)) { it.id }
        val validReplacement = replacementBlockId?.takeIf { it in survivingIds }
        var changed = false
        val out = ArrayList<InkStroke>(annotations.size)
        for (stroke in annotations) {
            val anchorId = stroke.anchorBlockId
            if (anchorId == null || anchorId == InkPointCodec.PAGE_HEADER_ANCHOR_ID || anchorId in survivingIds) {
                out.add(stroke)
            } else if (validReplacement != null) {
                out.add(stroke.copy(anchorBlockId = validReplacement))
                changed = true
            } else {
                changed = true
            }
        }
        return if (changed) out else annotations
    }

    private fun insertNewlineIntoParagraph(
        pageId: String,
        blocks: List<DocumentBlock>,
        idx: Int,
        activePara: DocumentBlock.Paragraph,
        selectionEnd: Int
    ) {
        if (activePara.text.isEmpty()) {
            val req = EditorFocusRequest(activePara.id, cursorOffset = 0, requestToken = nextFocusToken())
            uiState.update {
                it.copy(
                    activeBlockId = activePara.id,
                    focusRequest = req,
                    isBlockInsertSheetOpen = false
                )
            }
            return
        }
        val caret = selectionEnd.coerceIn(0, activePara.text.length)
        val nextText = activePara.text.substring(0, caret) + "\n" + activePara.text.substring(caret)
        val nextCaret = caret + 1
        val updatedPara = activePara.copy(
            text = nextText,
            spans = RichSpanEngine.adjustSpansAfterEdit(activePara.text, nextText, activePara.spans)
        )
        val updatedBlocks = blocks.toMutableList().apply { this[idx] = updatedPara }
        val currentAnnotations = uiState.value.activePage?.annotations.orEmpty()
        undoRedo.recordBeforeMutation(pageId, blocks, currentAnnotations)
        repository.updatePageBlocks(pageId, updatedBlocks, debounced = false)
        syncState()
        val req = EditorFocusRequest(activePara.id, cursorOffset = nextCaret, requestToken = nextFocusToken())
        uiState.update {
            it.copy(
                activeBlockId = activePara.id,
                selectionStart = nextCaret,
                selectionEnd = nextCaret,
                focusRequest = req,
                structureRevision = it.structureRevision + 1L,
                isBlockInsertSheetOpen = false
            )
        }
        scheduleAutoSync()
    }

    fun toggleChecklistItem(blockId: String, itemId: String) {
        val page = uiState.value.activePage ?: return
        undoRedo.recordBeforeMutation(page.id, page.blocks, page.annotations)
        repository.toggleChecklistItem(page.id, blockId, itemId)
        syncState()
        scheduleAutoSync()
    }

    fun addChecklistItem(blockId: String, text: String) {
        val page = uiState.value.activePage ?: return
        if (text.trim().isEmpty()) return
        undoRedo.recordBeforeMutation(page.id, page.blocks, page.annotations)
        repository.addChecklistItem(page.id, blockId, text)
        syncState()
        scheduleAutoSync()
    }

    fun insertAttachmentBlock(
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        dataBase64: String,
        afterBlockId: String? = null,
        caption: String = ""
    ) {
        insertBlock(
            block = DocumentBlock.Attachment(
                id = nextBlockId(),
                fileName = fileName,
                mimeType = mimeType,
                sizeBytes = sizeBytes,
                caption = caption,
                dataBase64 = dataBase64
            ),
            afterBlockId = afterBlockId,
            focusInserted = false
        )
    }
}
