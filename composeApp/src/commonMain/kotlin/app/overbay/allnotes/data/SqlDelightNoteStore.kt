package app.overbay.allnotes.data

import app.overbay.allnotes.db.AllNotesDatabase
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Local-first SQLite storage adapter implementing [NoteStorageBackend] via SQLDelight.
 *
 * Persists the OneNote hierarchy (Notebooks, Sections, Pages) and polymorphic document blocks
 * with zero network latency, ensuring local storage is the single source of truth.
 */
class SqlDelightNoteStore(
    private val database: AllNotesDatabase
) : NoteStorageBackend {

    override var storageErrorHandler: ((String) -> Unit)? = null

    private val queries = database.allNotesQueries
    private val corruptLock = Any()
    private val corruptRawPayloads = LinkedHashMap<String, Pair<String?, String?>>()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    /**
     * Loads the complete workspace snapshot from the local SQLite database.
     * Reconstructs the hierarchy (Notebooks -> Sections -> Pages) and deserializes polymorphic blocks.
     * Returns null if the database is uninitialized (fresh install), prompting starter data creation.
     */
    override fun loadSnapshot(): WorkspaceSnapshot? {
        val meta = queries.getWorkspaceMeta().executeAsOneOrNull()
        val dbNotebooks = queries.selectAllNotebooks().executeAsList()

        // If meta is missing and notebooks are empty, database is fresh/uninitialized
        if (meta == null && dbNotebooks.isEmpty()) {
            return null
        }

        val notebooks = dbNotebooks.map { row ->
            Notebook(
                id = row.id,
                title = row.title,
                subtitle = row.subtitle,
                accent = parseAccent(row.accent),
                sortOrder = row.sort_order.toInt(),
                updatedAtEpochMs = row.updated_at_epoch_ms
            )
        }

        val sections = queries.selectAllSections().executeAsList().map { row ->
            NoteSection(
                id = row.id,
                notebookId = row.notebook_id,
                title = row.title,
                accent = parseAccent(row.accent),
                sortOrder = row.sort_order.toInt(),
                updatedAtEpochMs = row.updated_at_epoch_ms,
                isPinned = row.is_pinned != 0L
            )
        }

        val pages = try {
            queries.selectAllPages().executeAsList().map { row ->
                NotePage(
                    id = row.id,
                    sectionId = row.section_id,
                    parentPageId = row.parent_page_id,
                    title = row.title,
                    blocks = parseBlocks(row.id, row.blocks_json),
                    annotations = parseAnnotations(row.id, row.annotations_json),
                    isPinned = row.is_pinned != 0L,
                    updatedAtEpochMs = row.updated_at_epoch_ms
                )
            }
        } catch (_: Exception) {
            loadAllPagesChunked()
        }

        val tombstones = queries.selectAllDeletedEntities().executeAsList().mapNotNull { row ->
            val kind = runCatching { EntityKind.valueOf(row.kind) }.getOrNull() ?: return@mapNotNull null
            DeletedEntity(
                id = row.id,
                kind = kind,
                deletedAtEpochMs = row.deleted_at_epoch_ms
            )
        }

        return WorkspaceSnapshot(
            notebooks = notebooks,
            sections = sections,
            pages = pages,
            revision = meta?.revision ?: 1L,
            tombstones = tombstones
        )
    }

    /**
     * Atomically persists the complete workspace snapshot within a single database transaction
     * via differential upserts so surviving entities never trigger ON DELETE CASCADE / SET NULL.
     */
    override fun saveSnapshot(snapshot: WorkspaceSnapshot) {
        database.transaction {
            val targetNotebookIds = snapshot.notebooks.mapTo(HashSet(snapshot.notebooks.size)) { it.id }
            val targetSectionIds = snapshot.sections.mapTo(HashSet(snapshot.sections.size)) { it.id }
            val targetPageIds = snapshot.pages.mapTo(HashSet(snapshot.pages.size)) { it.id }
            val targetTombstoneKeys = snapshot.tombstones.mapTo(HashSet(snapshot.tombstones.size)) { it.id to it.kind.name }

            // Delete only removed entities (children first to respect foreign keys cleanly)
            for (existingId in queries.selectPageIds().executeAsList()) {
                if (existingId !in targetPageIds) {
                    queries.deletePage(existingId)
                    platformSynchronized(corruptLock) { corruptRawPayloads.remove(existingId) }
                }
            }
            for (existingId in queries.selectSectionIds().executeAsList()) {
                if (existingId !in targetSectionIds) queries.deleteSection(existingId)
            }
            for (existingId in queries.selectNotebookIds().executeAsList()) {
                if (existingId !in targetNotebookIds) queries.deleteNotebook(existingId)
            }
            for (row in queries.selectDeletedEntityKeys().executeAsList()) {
                if ((row.id to row.kind) !in targetTombstoneKeys) {
                    queries.deleteTombstone(id = row.id, kind = row.kind)
                }
            }

            // Upsert notebooks
            for (notebook in snapshot.notebooks) {
                queries.insertNotebook(
                    id = notebook.id,
                    title = notebook.title,
                    subtitle = notebook.subtitle,
                    accent = notebook.accent.name,
                    sortOrder = notebook.sortOrder.toLong(),
                    updatedAtEpochMs = notebook.updatedAtEpochMs
                )
            }

            // Upsert sections
            for (section in snapshot.sections) {
                queries.insertSection(
                    id = section.id,
                    notebookId = section.notebookId,
                    title = section.title,
                    accent = section.accent.name,
                    sortOrder = section.sortOrder.toLong(),
                    updatedAtEpochMs = section.updatedAtEpochMs,
                    isPinned = if (section.isPinned) 1L else 0L
                )
            }

            // Upsert pages in two passes so out-of-order subpages never trip FK checks
            for (page in snapshot.pages) {
                val (blocksJson, annotationsJson) = encodePagePayloads(page)
                queries.insertPage(
                    id = page.id,
                    sectionId = page.sectionId,
                    parentPageId = null,
                    title = page.title,
                    blocksJson = blocksJson,
                    annotationsJson = annotationsJson,
                    isPinned = if (page.isPinned) 1L else 0L,
                    updatedAtEpochMs = page.updatedAtEpochMs
                )
            }
            for (page in snapshot.pages) {
                if (page.parentPageId != null) {
                    queries.updatePageParent(
                        parentPageId = page.parentPageId,
                        updatedAtEpochMs = page.updatedAtEpochMs,
                        id = page.id
                    )
                }
            }

            // Upsert deletion tombstones
            for (tombstone in snapshot.tombstones) {
                queries.upsertDeletedEntity(
                    id = tombstone.id,
                    kind = tombstone.kind.name,
                    deletedAtEpochMs = tombstone.deletedAtEpochMs
                )
            }

            // Update workspace revision metadata
            queries.updateMetaRevision(
                revision = snapshot.revision,
                updatedAtEpochMs = snapshot.pages.maxOfOrNull { it.updatedAtEpochMs } ?: 0L
            )
        }
    }

    override fun savePage(page: NotePage, revision: Long) {
        database.transaction {
            savePage(page)
            queries.deleteTombstone(id = page.id, kind = EntityKind.PAGE.name)
            queries.updateMetaRevision(
                revision = revision,
                updatedAtEpochMs = page.updatedAtEpochMs
            )
        }
    }

    override fun deletePage(pageId: String, revision: Long, deletedAtEpochMs: Long) {
        database.transaction {
            queries.deletePage(pageId)
            platformSynchronized(corruptLock) { corruptRawPayloads.remove(pageId) }
            if (deletedAtEpochMs > 0L) {
                queries.upsertDeletedEntity(
                    id = pageId,
                    kind = EntityKind.PAGE.name,
                    deletedAtEpochMs = deletedAtEpochMs
                )
            }
            queries.updateMetaRevision(
                revision = revision,
                updatedAtEpochMs = deletedAtEpochMs
            )
        }
    }

    override fun loadPreferences(): WorkspacePreferences {
        val raw = queries.getWorkspacePreferences().executeAsOneOrNull() ?: return WorkspacePreferences()
        return runCatching { json.decodeFromString<WorkspacePreferences>(raw) }
            .getOrDefault(WorkspacePreferences())
    }

    /**
     * Loads preferences and performs the one-time migration enabling remote/auto-sync defaults
     * for pre-existing local databases created before [WorkspacePreferences.syncDefaultsMigrated].
     */
    fun loadPreferencesWithSyncMigration(): WorkspacePreferences {
        val loaded = loadPreferences()
        if (loaded.syncDefaultsMigrated) return loaded
        return loaded.copy(
            useRemoteHttpSync = true,
            autoSyncOnEdit = true,
            syncDefaultsMigrated = true
        ).also(::savePreferences)
    }

    override fun savePreferences(preferences: WorkspacePreferences) {
        queries.upsertWorkspacePreferences(prefsJson = json.encodeToString(preferences))
    }

    /**
     * Directly inserts or updates a single page without rewriting the whole workspace.
     */
    fun savePage(page: NotePage) {
        val (blocksJson, annotationsJson) = encodePagePayloads(page)
        queries.insertPage(
            id = page.id,
            sectionId = page.sectionId,
            parentPageId = page.parentPageId,
            title = page.title,
            blocksJson = blocksJson,
            annotationsJson = annotationsJson,
            isPinned = if (page.isPinned) 1L else 0L,
            updatedAtEpochMs = page.updatedAtEpochMs
        )
    }

    /**
     * Retrieves a single page by ID, deserializing its document blocks.
     */
    fun getPage(pageId: String): NotePage? {
        return try {
            val row = queries.selectPageById(pageId).executeAsOneOrNull() ?: return null
            NotePage(
                id = row.id,
                sectionId = row.section_id,
                parentPageId = row.parent_page_id,
                title = row.title,
                blocks = parseBlocks(row.id, row.blocks_json),
                annotations = parseAnnotations(row.id, row.annotations_json),
                isPinned = row.is_pinned != 0L,
                updatedAtEpochMs = row.updated_at_epoch_ms
            )
        } catch (_: Exception) {
            val summary = queries.selectPageSummaryById(pageId).executeAsOneOrNull() ?: return null
            val blocksJson = readColumnChunked(summary.blocks_len) { startPos, chunkLen ->
                queries.selectPageBlocksChunk(startPos.toString(), chunkLen.toString(), summary.id).executeAsOneOrNull().orEmpty()
            }
            val annotationsJson = readColumnChunked(summary.annotations_len) { startPos, chunkLen ->
                queries.selectPageAnnotationsChunk(startPos.toString(), chunkLen.toString(), summary.id).executeAsOneOrNull().orEmpty()
            }
            NotePage(
                id = summary.id,
                sectionId = summary.section_id,
                parentPageId = summary.parent_page_id,
                title = summary.title,
                blocks = parseBlocks(summary.id, blocksJson),
                annotations = parseAnnotations(summary.id, annotationsJson),
                isPinned = summary.is_pinned != 0L,
                updatedAtEpochMs = summary.updated_at_epoch_ms
            )
        }
    }

    /**
     * Deletes a single page by ID.
     */
    fun deletePage(pageId: String) {
        queries.deletePage(pageId)
        platformSynchronized(corruptLock) { corruptRawPayloads.remove(pageId) }
    }

    /**
     * Retrieves pages matching a text search query across title and decoded block contents.
     */
    fun searchPages(query: String): List<NotePage> {
        val escaped = query
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        val lowerQuery = query.lowercase()
        val rows = try {
            queries.searchPages(escaped).executeAsList().map { row ->
                NotePage(
                    id = row.id,
                    sectionId = row.section_id,
                    parentPageId = row.parent_page_id,
                    title = row.title,
                    blocks = parseBlocks(row.id, row.blocks_json),
                    annotations = parseAnnotations(row.id, row.annotations_json),
                    isPinned = row.is_pinned != 0L,
                    updatedAtEpochMs = row.updated_at_epoch_ms
                )
            }
        } catch (_: Exception) {
            loadAllPagesChunked()
        }
        return rows.filter { page ->
            page.title.lowercase().contains(lowerQuery) ||
                page.blocks.any { blockMatchesQuery(it, lowerQuery) }
        }
    }

    private fun loadAllPagesChunked(): List<NotePage> =
        queries.selectAllPageSummaries().executeAsList().map { summary ->
            val blocksJson = readColumnChunked(summary.blocks_len) { startPos, chunkLen ->
                queries.selectPageBlocksChunk(startPos.toString(), chunkLen.toString(), summary.id).executeAsOneOrNull().orEmpty()
            }
            val annotationsJson = readColumnChunked(summary.annotations_len) { startPos, chunkLen ->
                queries.selectPageAnnotationsChunk(startPos.toString(), chunkLen.toString(), summary.id).executeAsOneOrNull().orEmpty()
            }
            NotePage(
                id = summary.id,
                sectionId = summary.section_id,
                parentPageId = summary.parent_page_id,
                title = summary.title,
                blocks = parseBlocks(summary.id, blocksJson),
                annotations = parseAnnotations(summary.id, annotationsJson),
                isPinned = summary.is_pinned != 0L,
                updatedAtEpochMs = summary.updated_at_epoch_ms
            )
        }

    private fun readColumnChunked(
        totalLength: Long?,
        readChunk: (startPos: Long, chunkLen: Long) -> String
    ): String {
        val len = totalLength ?: 0L
        if (len <= 0L) return ""
        val sb = StringBuilder(len.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        var pos = 1L
        while (pos <= len) {
            val chunk = readChunk(pos, SQL_CHUNK_SIZE)
            if (chunk.isEmpty()) break
            sb.append(chunk)
            pos += SQL_CHUNK_SIZE
        }
        return sb.toString()
    }

    private fun encodePagePayloads(page: NotePage): Pair<String, String> {
        val quarantined = platformSynchronized(corruptLock) { corruptRawPayloads[page.id] }
        val blocksJson = if (page.blocks.isEmpty() && quarantined?.first != null) {
            quarantined.first!!
        } else {
            json.encodeToString(page.blocks)
        }
        val annotationsJson = if (page.annotations.isEmpty() && quarantined?.second != null) {
            quarantined.second!!
        } else {
            json.encodeToString(page.annotations)
        }
        if (quarantined != null) {
            val nextBlocks = if (page.blocks.isNotEmpty()) null else quarantined.first
            val nextAnn = if (page.annotations.isNotEmpty()) null else quarantined.second
            platformSynchronized(corruptLock) {
                if (nextBlocks == null && nextAnn == null) corruptRawPayloads.remove(page.id)
                else corruptRawPayloads[page.id] = nextBlocks to nextAnn
            }
        }
        return blocksJson to annotationsJson
    }

    private fun blockMatchesQuery(block: DocumentBlock, lowerQuery: String): Boolean = when (block) {
        is DocumentBlock.Heading -> block.text.lowercase().contains(lowerQuery)
        is DocumentBlock.Paragraph -> block.text.lowercase().contains(lowerQuery)
        is DocumentBlock.Checklist -> block.title.lowercase().contains(lowerQuery) ||
            block.items.any { it.text.lowercase().contains(lowerQuery) }
        is DocumentBlock.BulletList -> block.items.any { it.lowercase().contains(lowerQuery) }
        is DocumentBlock.Table -> block.headers.any { it.lowercase().contains(lowerQuery) } ||
            block.rows.any { row -> row.any { it.lowercase().contains(lowerQuery) } }
        is DocumentBlock.Callout -> block.title.lowercase().contains(lowerQuery) ||
            block.text.lowercase().contains(lowerQuery)
        is DocumentBlock.CodeSnippet -> block.code.lowercase().contains(lowerQuery) ||
            block.language.lowercase().contains(lowerQuery)
        is DocumentBlock.Divider -> false
        is DocumentBlock.Attachment -> block.caption.lowercase().contains(lowerQuery) ||
            block.fileName.lowercase().contains(lowerQuery)
        is DocumentBlock.Drawing -> block.caption.lowercase().contains(lowerQuery)
    }

    private fun parseAccent(accentStr: String): SectionAccentKey {
        return runCatching { SectionAccentKey.valueOf(accentStr) }.getOrDefault(SectionAccentKey.INDIGO)
    }

    private fun parseBlocks(pageId: String, blocksJson: String): List<DocumentBlock> {
        return try {
            json.decodeFromString<List<DocumentBlock>>(blocksJson).also {
                platformSynchronized(corruptLock) {
                    val existing = corruptRawPayloads[pageId]
                    if (existing != null) {
                        if (existing.second == null) corruptRawPayloads.remove(pageId)
                        else corruptRawPayloads[pageId] = null to existing.second
                    }
                }
            }
        } catch (e: Exception) {
            println("AllNotes SQLite: Failed to decode document blocks for $pageId: ${e.message}")
            platformSynchronized(corruptLock) {
                val existing = corruptRawPayloads[pageId]
                corruptRawPayloads[pageId] = blocksJson to existing?.second
            }
            storageErrorHandler?.invoke(CORRUPT_PAYLOAD_ERROR)
            emptyList()
        }
    }

    private fun parseAnnotations(pageId: String, annotationsJson: String): List<InkStroke> {
        if (annotationsJson.isBlank() || annotationsJson == "[]") return emptyList()
        return try {
            json.decodeFromString<List<InkStroke>>(annotationsJson).also {
                platformSynchronized(corruptLock) {
                    val existing = corruptRawPayloads[pageId]
                    if (existing != null) {
                        if (existing.first == null) corruptRawPayloads.remove(pageId)
                        else corruptRawPayloads[pageId] = existing.first to null
                    }
                }
            }
        } catch (e: Exception) {
            println("AllNotes SQLite: Failed to decode page annotations for $pageId: ${e.message}")
            platformSynchronized(corruptLock) {
                val existing = corruptRawPayloads[pageId]
                corruptRawPayloads[pageId] = existing?.first to annotationsJson
            }
            storageErrorHandler?.invoke(CORRUPT_PAYLOAD_ERROR)
            emptyList()
        }
    }

    companion object {
        private const val SQL_CHUNK_SIZE = 524_288L
        private const val CORRUPT_PAYLOAD_ERROR =
            "Some content on a note could not be decoded; raw data preserved in local storage."
    }
}
