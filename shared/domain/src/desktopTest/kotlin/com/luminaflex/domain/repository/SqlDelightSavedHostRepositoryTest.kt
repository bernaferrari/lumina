package com.luminaflex.domain.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.luminaflex.domain.db.LuminaDatabase
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.SavedHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqlDelightSavedHostRepositoryTest {
    private lateinit var database: LuminaDatabase
    private lateinit var repository: SqlDelightSavedHostRepository

    @BeforeTest
    fun setUp() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        database = LuminaDatabase(driver)
        repository = SqlDelightSavedHostRepository(database)
    }

    @Test
    fun upsertThenGetByIdRoundTripsAllFields() = runBlocking {
        val host =
            SavedHost(
                id = "entry-1",
                hostId = "device-1",
                displayName = "Office Mac",
                platform = Platform.MACOS,
                lastConnected = "2026-06-27T10:00:00Z",
                notes = "Downstairs desk",
                colorHex = "#3B82F6",
                iconEmoji = "🖥️",
            )
        repository.upsert(host)

        assertEquals(host, repository.getById("entry-1"))
        assertEquals(host, repository.getByHostId("device-1"))
    }

    @Test
    fun getAllReturnsSortedByDisplayName() = runBlocking {
        repository.upsert(SavedHost(id = "z", hostId = "dz", displayName = "Zeta", platform = Platform.LINUX))
        repository.upsert(SavedHost(id = "a", hostId = "da", displayName = "Alpha", platform = Platform.WINDOWS))
        repository.upsert(SavedHost(id = "m", hostId = "dm", displayName = "Mid", platform = Platform.MACOS))

        assertEquals(listOf("Alpha", "Mid", "Zeta"), repository.getAll().map { it.displayName })
    }

    @Test
    fun upsertOnSameHostIdReplacesRowKeepingOneEntry() = runBlocking {
        repository.upsert(SavedHost(id = "entry-1", hostId = "device-1", displayName = "Old name", platform = Platform.MACOS))

        // Same hostId, new display name + notes → replace, not duplicate.
        repository.upsert(
            SavedHost(
                id = "entry-1",
                hostId = "device-1",
                displayName = "New name",
                platform = Platform.MACOS,
                notes = "renamed",
            ),
        )

        val all = repository.getAll()
        assertEquals(1, all.size)
        assertEquals("New name", all.single().displayName)
        assertEquals("renamed", all.single().notes)
    }

    @Test
    fun observeEmitsChangesAfterUpsert() = runBlocking {
        assertEquals(0, repository.observeSavedHosts().first().size)

        repository.upsert(SavedHost(id = "entry-1", hostId = "device-1", displayName = "Office", platform = Platform.MACOS))

        val snapshot = repository.observeSavedHosts().first()
        assertEquals(1, snapshot.size)
        assertEquals("device-1", snapshot.single().hostId)
    }

    @Test
    fun deleteByIdRemovesEntry() = runBlocking {
        repository.upsert(SavedHost(id = "entry-1", hostId = "device-1", displayName = "X", platform = Platform.WEB))
        repository.delete("entry-1")

        assertNull(repository.getById("entry-1"))
        assertTrue(repository.getAll().isEmpty())
    }

    @Test
    fun deleteByHostIdRemovesEntry() = runBlocking {
        repository.upsert(SavedHost(id = "entry-1", hostId = "device-1", displayName = "X", platform = Platform.WEB))
        repository.deleteByHostId("device-1")

        assertNull(repository.getByHostId("device-1"))
    }

    @Test
    fun getReturnsNullForMissingEntries() = runBlocking {
        assertNull(repository.getById("nope"))
        assertNull(repository.getByHostId("nope"))
    }

    @Test
    fun unknownPlatformFallsBackToWeb() = runBlocking {
        // Persist a row with an invalid platform directly, bypassing the repository mapper.
        database.savedHostsQueries.upsertSavedHost(
            id = "bad",
            host_id = "d-bad",
            display_name = "Bad platform",
            platform = "PLAN9",
            last_connected = null,
            notes = "",
            color_hex = null,
            icon_emoji = null,
            updated_at = "2026-06-27T00:00:00Z",
        )

        val fetched = repository.getByHostId("d-bad")
        assertEquals(Platform.WEB, fetched?.platform)
        assertNotEquals("PLAN9", fetched?.platform?.name)
    }
}
