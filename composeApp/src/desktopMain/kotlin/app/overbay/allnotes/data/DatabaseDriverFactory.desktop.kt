package app.overbay.allnotes.data

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.overbay.allnotes.db.AllNotesDatabase
import java.io.File
import java.util.Properties

/**
 * Windows Desktop / JVM implementation of [DatabaseDriverFactory].
 *
 * Uses [JdbcSqliteDriver] backed by Xerial SQLite JDBC (3.45.1.0+).
 * Natively supports both Windows x86_64 and Windows ARM64 without emulation.
 * Persists database to `%APPDATA%/AllNotes/allnotes.db` on Windows (or user.home/AllNotes on POSIX).
 */
actual class DatabaseDriverFactory(
    private val dbFile: File? = null
) {
    actual constructor() : this(null)

    actual fun createDriver(): SqlDriver {
        val file = dbFile ?: resolveStorageDatabaseFile()
        file.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
        }
        val isNewDatabase = !file.exists() || file.length() == 0L
        val properties = Properties().apply {
            put("foreign_keys", "on")
            put("journal_mode", "WAL")
            put("synchronous", "NORMAL")
            put("busy_timeout", "5000")
        }
        val driver = JdbcSqliteDriver(
            url = "jdbc:sqlite:${file.absolutePath}",
            properties = properties
        )

        if (isNewDatabase) {
            runInTransaction(driver) {
                AllNotesDatabase.Schema.create(driver)
                driver.execute(null, "PRAGMA user_version = ${AllNotesDatabase.Schema.version};", 0)
            }
        } else {
            val currentVersion = queryLong(driver, "PRAGMA user_version;")
            val effectiveVersion = if (currentVersion == 0L) {
                if (!tableExists(driver, "notebook")) {
                    runInTransaction(driver) {
                        AllNotesDatabase.Schema.create(driver)
                        driver.execute(null, "PRAGMA user_version = ${AllNotesDatabase.Schema.version};", 0)
                    }
                    AllNotesDatabase.Schema.version
                } else {
                    inferLegacySchemaVersion(driver)
                }
            } else {
                currentVersion
            }

            if (effectiveVersion < AllNotesDatabase.Schema.version) {
                runInTransaction(driver) {
                    AllNotesDatabase.Schema.migrate(driver, effectiveVersion, AllNotesDatabase.Schema.version)
                    driver.execute(null, "PRAGMA user_version = ${AllNotesDatabase.Schema.version};", 0)
                }
            } else if (currentVersion != effectiveVersion) {
                driver.execute(null, "PRAGMA user_version = $effectiveVersion;", 0)
            }
        }

        return driver
    }

    private fun runInTransaction(driver: SqlDriver, block: () -> Unit) {
        object : TransacterImpl(driver) {}.transaction {
            block()
        }
    }

    private fun queryLong(driver: SqlDriver, sql: String): Long = driver.executeQuery(
        identifier = null,
        sql = sql,
        mapper = { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L)
        },
        parameters = 0
    ).value

    private fun tableExists(driver: SqlDriver, tableName: String): Boolean = driver.executeQuery(
        identifier = null,
        sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '$tableName' LIMIT 1;",
        mapper = { cursor -> QueryResult.Value(cursor.next().value) },
        parameters = 0
    ).value

    private fun indexExists(driver: SqlDriver, indexName: String): Boolean = driver.executeQuery(
        identifier = null,
        sql = "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = '$indexName' LIMIT 1;",
        mapper = { cursor -> QueryResult.Value(cursor.next().value) },
        parameters = 0
    ).value

    private fun columnExists(driver: SqlDriver, tableName: String, columnName: String): Boolean =
        driver.executeQuery(
            identifier = null,
            sql = "PRAGMA table_info($tableName);",
            mapper = { cursor ->
                var found = false
                while (cursor.next().value) {
                    if (cursor.getString(1) == columnName) {
                        found = true
                        break
                    }
                }
                QueryResult.Value(found)
            },
            parameters = 0
        ).value

    private fun inferLegacySchemaVersion(driver: SqlDriver): Long = when {
        columnExists(driver, "note_page", "annotations_json") -> 5L
        columnExists(driver, "note_section", "is_pinned") -> 4L
        indexExists(driver, "idx_note_page_section_sort") && indexExists(driver, "idx_deleted_entity_ts") -> 3L
        tableExists(driver, "deleted_entity") && tableExists(driver, "workspace_preferences") -> 2L
        else -> 1L
    }

    companion object {
        const val DATABASE_NAME = "allnotes.db"

        fun resolveStorageDirectory(): File {
            val appData = System.getenv("APPDATA")
                ?: System.getProperty("user.home")
                ?: "."
            val dir = File(appData, "AllNotes")
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

        fun resolveStorageDatabaseFile(): File {
            return File(resolveStorageDirectory(), DATABASE_NAME)
        }
    }
}
