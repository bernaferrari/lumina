package com.luminaflex.domain.connectivity

import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ResolvedEndpoint

interface HostEndpointResolver {
    suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint>
}
