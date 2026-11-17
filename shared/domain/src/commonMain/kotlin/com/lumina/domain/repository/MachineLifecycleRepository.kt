package com.lumina.domain.repository

import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.RemoteHost

/**
 * Transactional machine lifecycle operations spanning the profile, host, and credential
 * stores. Implementations apply each operation atomically: every row commits or none does.
 */
interface MachineLifecycleRepository {
    /**
     * Saves the profile, the host row, and the vault credentials in one transaction.
     * A null [host] or password skips that piece; nothing is cleared by omission.
     */
    suspend fun saveMachineAtomic(
        profile: ConnectionProfile,
        host: RemoteHost? = null,
        vncPassword: String? = null,
        sshPassword: String? = null,
        rdpPassword: String? = null,
    )

    /**
     * Deletes every profile pointing at [hostId] (by `host_id` or by profile `id`), the
     * host row, and all credential rows owned by the machine — including the namespaced
     * SSH and Sunshine rows.
     */
    suspend fun deleteMachineCascade(hostId: String)

    /**
     * Single-pass profile lookup: matches `host_id` first, then the profile `id`
     * (machine stores accept either form).
     */
    suspend fun profileForHostId(hostId: String): ConnectionProfile?
}
