package app.overbay.allnotes

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.overbay.allnotes.data.DatabaseDriverFactory
import app.overbay.allnotes.data.SqlDelightNoteStore
import app.overbay.allnotes.db.AllNotesDatabase
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.model.NotePage
import app.overbay.allnotes.model.NoteSection
import app.overbay.allnotes.model.Notebook
import app.overbay.allnotes.model.SectionAccentKey
import app.overbay.allnotes.model.WorkspaceSnapshot
import java.nio.file.Files
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopDatabaseMigrationTest {

    @Test
    fun legacyV2DatabaseWithZeroUserVersionRunsSecondMigrationAndReachesLatestSchema() {
        val tempDir = Files.createTempDirectory("allnotes_v2_migration_test")
        val dbFile = tempDir.resolve("legacy_v2.db").toFile()
        var driver: SqlDriver? = null
        try {
            // Build a legacy v2 database (user_version = 0, has deleted_entity & workspace_preferences,
            // missing 2.sqm indexes, 3.sqm note_section.is_pinned, and 4.sqm note_page.annotations_json).
            val props = Properties().apply { put("foreign_keys", "on") }
            JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}", props).use { seedDriver ->
                seedDriver.execute(
                    null,
                    """
                    CREATE TABLE notebook (
                        id TEXT PRIMARY KEY NOT NULL,
                        title TEXT NOT NULL,
                        subtitle TEXT NOT NULL DEFAULT '',
                        accent TEXT NOT NULL,
                        sort_order INTEGER NOT NULL DEFAULT 0,
                        updated_at_epoch_ms INTEGER NOT NULL DEFAULT 0
                    );
                    """.trimIndent(),
                    0
                )
                seedDriver.execute(
                    null,
                    """
                    CREATE TABLE note_section (
                        id TEXT PRIMARY KEY NOT NULL,
                        notebook_id TEXT NOT NULL,
                        title TEXT NOT NULL,
                        accent TEXT NOT NULL,
                        sort_order INTEGER NOT NULL DEFAULT 0,
                        updated_at_epoch_ms INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY (notebook_id) REFERENCES notebook(id) ON DELETE CASCADE
                    );
                    """.trimIndent(),
                    0
                )
                seedDriver.execute(
                    null,
                    """
                    CREATE TABLE note_page (
                        id TEXT PRIMARY KEY NOT NULL,
                        section_id TEXT NOT NULL,
                        parent_page_id TEXT,
                        title TEXT NOT NULL,
                        blocks_json TEXT NOT NULL,
                        is_pinned INTEGER NOT NULL DEFAULT 0,
                        updated_at_epoch_ms INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY (section_id) REFERENCES note_section(id) ON DELETE CASCADE,
                        FOREIGN KEY (parent_page_id) REFERENCES note_page(id) ON DELETE SET NULL
                    );
                    """.trimIndent(),
                    0
                )
                seedDriver.execute(
                    null,
                    """
                    CREATE TABLE workspace_meta (
                        id INTEGER PRIMARY KEY NOT NULL DEFAULT 1,
                        revision INTEGER NOT NULL DEFAULT 1,
                        updated_at_epoch_ms INTEGER NOT NULL DEFAULT 0
                    );
                    """.trimIndent(),
                    0
                )
                seedDriver.execute(
                    null,
                    """
                    CREATE TABLE deleted_entity (
                        id TEXT NOT NULL,
                        kind TEXT NOT NULL,
                        deleted_at_epoch_ms INTEGER NOT NULL,
                        PRIMARY KEY (id, kind)
                    );
                    """.trimIndent(),
                    0
                )
                seedDriver.execute(
                    null,
                    """
                    CREATE TABLE workspace_preferences (
                        id INTEGER PRIMARY KEY NOT NULL DEFAULT 1,
                        prefs_json TEXT NOT NULL
                    );
                    """.trimIndent(),
                    0
                )
                seedDriver.execute(null, "PRAGMA user_version = 0;", 0)
            }

            driver = DatabaseDriverFactory(dbFile).createDriver()
            val userVersion = driver.executeQuery(
                identifier = null,
                sql = "PRAGMA user_version;",
                mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
                parameters = 0
            ).value
            assertEquals(AllNotesDatabase.Schema.version, userVersion)

            assertTrue(indexExists(driver, "idx_note_page_section_sort"), "2.sqm index idx_note_page_section_sort must exist")
            assertTrue(indexExists(driver, "idx_deleted_entity_ts"), "2.sqm index idx_deleted_entity_ts must exist")
            assertTrue(indexExists(driver, "idx_note_section_sort"), "3.sqm index idx_note_section_sort must exist")

            val store = SqlDelightNoteStore(AllNotesDatabase(driver))
            val snap = WorkspaceSnapshot(
                notebooks = listOf(Notebook("nb1", "Work", "", SectionAccentKey.INDIGO, 0, 1L)),
                sections = listOf(NoteSection("sec1", "nb1", "General", SectionAccentKey.EMERALD, 0, 1L)),
                pages = listOf(NotePage("p1", "sec1", title = "Migrated", blocks = listOf(DocumentBlock.Paragraph("b1", "Hello")), updatedAtEpochMs = 1L)),
                revision = 1L
            )
            store.saveSnapshot(snap)
            assertEquals("Migrated", store.loadSnapshot()?.pages?.single()?.title)
        } finally {
            driver?.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun freshDatabaseFileCreatesSchemaSetsUserVersionAndPersistsSnapshot() {
        val tempDir = Files.createTempDirectory("allnotes_fresh_db_test")
        val dbFile = tempDir.resolve("fresh.db").toFile()
        var driver: SqlDriver? = null
        try {
            driver = DatabaseDriverFactory(dbFile).createDriver()
            val userVersion = driver.executeQuery(
                identifier = null,
                sql = "PRAGMA user_version;",
                mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
                parameters = 0
            ).value
            assertEquals(AllNotesDatabase.Schema.version, userVersion)

            val store = SqlDelightNoteStore(AllNotesDatabase(driver))
            val snap = WorkspaceSnapshot(
                notebooks = listOf(Notebook("nb1", "Fresh", "", SectionAccentKey.INDIGO, 0, 1L)),
                sections = listOf(NoteSection("sec1", "nb1", "General", SectionAccentKey.EMERALD, 0, 1L)),
                pages = listOf(NotePage("p1", "sec1", title = "First Page", blocks = listOf(DocumentBlock.Paragraph("b1", "Body")), updatedAtEpochMs = 1L)),
                revision = 1L
            )
            store.saveSnapshot(snap)
            assertEquals("First Page", store.loadSnapshot()?.pages?.single()?.title)
        } finally {
            driver?.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun indexExists(driver: SqlDriver, indexName: String): Boolean = driver.executeQuery(
        identifier = null,
        sql = "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = '$indexName' LIMIT 1;",
        mapper = { cursor -> QueryResult.Value(cursor.next().value) },
        parameters = 0
    ).value
}
