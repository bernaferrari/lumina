package com.lumina.domain.db

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.domain.platform.resolveConfigFilePath
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.util.Properties

actual class DatabaseDriverFactory {
    actual fun createDriver(): SqlDriver = createDesktopDatabaseDriverAt(File(resolveConfigFilePath()))
}

internal fun createDesktopDatabaseDriverAt(configFile: File): SqlDriver {
    val directory = configFile.absoluteFile.parentFile
    val attributes = if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
        arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    } else {
        emptyArray()
    }
    Files.createDirectories(directory.toPath(), *attributes)
    val dbPath = File(directory, "lumina.db").absolutePath
    return createDesktopDatabaseDriver("jdbc:sqlite:$dbPath")
}

internal fun createDesktopDatabaseDriver(url: String): SqlDriver = JdbcSqliteDriver(
    url = url.also(::markUnversionedLuminaSchema),
    properties = Properties(),
    schema = LuminaDatabase.Schema,
)

/**
 * Builds before schema-aware JDBC initialization created the tables without setting
 * SQLite's user_version. Recognize that schema signature so SQLDelight adopts it
 * instead of trying to create the tables again. Unknown databases remain untouched.
 */
private fun markUnversionedLuminaSchema(url: String) {
    DriverManager.getConnection(url).use { connection ->
        val userVersion =
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA user_version").use { rows ->
                    if (rows.next()) rows.getLong(1) else 0L
                }
            }
        if (userVersion != 0L) return

        val expectedTables = setOf("connection_profile", "host_credential", "remote_host", "saved_host")
        val existingTables =
            connection.prepareStatement(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name IN (?, ?, ?, ?)",
            ).use { statement ->
                expectedTables.forEachIndexed { index, table -> statement.setString(index + 1, table) }
                statement.executeQuery().use { rows ->
                    buildSet {
                        while (rows.next()) add(rows.getString(1))
                    }
                }
            }
        val hasLuminaSchema = existingTables == expectedTables
        if (hasLuminaSchema) {
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA user_version = ${LuminaDatabase.Schema.version}")
            }
        }
    }
}
