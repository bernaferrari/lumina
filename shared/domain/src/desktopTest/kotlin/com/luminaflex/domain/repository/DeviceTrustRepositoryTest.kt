package com.luminaflex.domain.repository

import com.luminaflex.domain.model.DeviceTrustPermission
import com.luminaflex.domain.model.DeviceTrustRecord
import com.luminaflex.domain.model.DeviceTrustStatus
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceTrustRepositoryTest {
    @Test
    fun revokingOneDeviceLeavesHostIdentityAndOtherDeviceActive() = runBlocking {
        val storage = MemoryTrustStorage()
        val repository = FileDeviceTrustRepository(storage, nowEpochMs = { 100L })
        repository.enroll(record("phone-a"), "credential-a")
        repository.enroll(record("phone-b"), "credential-b")

        val revoked = repository.revoke("host-1", "phone-a")

        assertEquals(DeviceTrustStatus.REVOKED, revoked.status)
        assertEquals("host-1", revoked.hostId)
        assertNull(repository.credentialForDevice("host-1", "phone-a"))
        assertEquals("credential-b", repository.credentialForDevice("host-1", "phone-b"))
        assertEquals("host-1", repository.get("host-1", "phone-b")?.hostId)

        repository.delete("host-1", "phone-a")
        assertEquals(1, repository.list("host-1").size)
    }

    @Test
    fun rotationInvalidatesOldCredentialAndIncrementsVersion() = runBlocking {
        val repository = FileDeviceTrustRepository(MemoryTrustStorage(), nowEpochMs = { 100L })
        repository.enroll(record("phone-a"), "old-credential")

        val rotated = repository.rotate("host-1", "phone-a", "new-credential")

        assertEquals(2L, rotated.credentialVersion)
        assertNull(repository.credentialForDevice("host-1", "missing"))
        assertEquals("new-credential", repository.credentialForDevice("host-1", "phone-a"))
        assertTrue(repository.credentialForDevice("host-1", "phone-a") != "old-credential")
    }

    @Test
    fun validRecoveryDocumentReplacesCorruptPrimaryAfterInterruptedWrite() = runBlocking {
        val storage = MemoryTrustStorage()
        val writer = FileDeviceTrustRepository(storage, nowEpochMs = { 100L })
        writer.enroll(record("phone-a"), "credential-a")
        val committed = storage.primary

        storage.primary = "{not-json"
        storage.recovery = committed

        val recovered = FileDeviceTrustRepository(storage, nowEpochMs = { 200L })

        assertEquals("credential-a", recovered.credentialForDevice("host-1", "phone-a"))
        assertEquals(committed, storage.primary)
        assertNull(storage.recovery)
    }

    private fun record(deviceId: String) = DeviceTrustRecord(
        hostId = "host-1",
        deviceId = deviceId,
        displayName = deviceId,
        permissions = setOf(DeviceTrustPermission.VIEW, DeviceTrustPermission.INPUT),
        createdAtEpochMs = 0L,
        updatedAtEpochMs = 0L,
    )
}

private class MemoryTrustStorage : DeviceTrustStorage {
    var primary: String? = null
    var recovery: String? = null

    override suspend fun read(): String? = primary

    override suspend fun readRecovery(): String? = recovery

    override suspend fun writeAtomic(content: String) {
        recovery = content
        primary = recovery
        recovery = null
    }
}
