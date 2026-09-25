package com.lumina.domain.connectivity

import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ResolvedEndpoint

interface HostEndpointResolver {
    suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint>
}
