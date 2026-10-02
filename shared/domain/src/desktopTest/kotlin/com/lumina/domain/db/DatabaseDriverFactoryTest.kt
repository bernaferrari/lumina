package com.lumina.domain.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.io.path.deleteIfExists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class DatabaseDriverFactoryTest {
    @Test
    fun firstLaunchCreatesItsApplicationDirectoryBeforeOpeningTheDatabase() {
        val home = Files.createTempDirectory("lumina-database-first-launch")
        val config = home.resolve(".lumina/config.json").toFile()
        try {
            createDesktopDatabaseDriverAt(config).close()
            assertEquals(true, home.resolve(".lumina/lumina.db").toFile().isFile)
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun existingDatabaseCanBeOpenedAgain() {
        val path = Files.createTempFile("lumina-database-restart", ".db")
        path.deleteIfExists()
        val url = "jdbc:sqlite:${path.toAbsolutePath()}"

        createDesktopDatabaseDriver(url).close()
        createDesktopDatabaseDriver(url).close()

        path.deleteIfExists()
    }

    @Test
    fun unversionedExistingSchemaIsAdopted() {
        val path = Files.createTempFile("lumina-database-unversioned", ".db")
        path.deleteIfExists()
        val url = "jdbc:sqlite:${path.toAbsolutePath()}"
        val oldDriver = JdbcSqliteDriver(url)
        LuminaDatabase.Schema.create(oldDriver)
        oldDriver.close()

        createDesktopDatabaseDriver(url).close()

        path.deleteIfExists()
    }

    @Test
    fun unrelatedPartialSchemaIsNotAdopted() {
        val path = Files.createTempFile("lumina-database-unrelated", ".db")
        path.deleteIfExists()
        val url = "jdbc:sqlite:${path.toAbsolutePath()}"
        DriverManager.getConnection(url).use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE connection_profile(id INTEGER)") }
        }

        assertFails { createDesktopDatabaseDriver(url).close() }
        DriverManager.getConnection(url).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA user_version").use { rows ->
                    rows.next()
                    assertEquals(0L, rows.getLong(1))
                }
            }
        }

        path.deleteIfExists()
    }
}
