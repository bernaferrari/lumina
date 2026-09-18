package com.luminaflex.connectivity.registry

import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.Platform
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class HostRegistryPresenceTest {
    @Test fun cachedEndpointsAreNotCurrentPresence() = runBlocking {
        val registry = HostRegistry()
        for ((id, path) in listOf("nearby" to ConnectivityPath.MDNS, "old" to ConnectivityPath.MDNS, "saved" to ConnectivityPath.PRECONNECT)) {
            registry.upsert(RegisteredHost(id, id, "192.168.1.10", 4433, Platform.LINUX, path))
        }
        val current = registry.toRemoteHosts(setOf("nearby", "saved"))
        assertEquals(setOf("nearby", "saved"), current.map { it.id }.toSet())
        assertTrue(current.single { it.id == "nearby" }.online)
        assertFalse(current.single { it.id == "saved" }.online)
        assertNotNull(registry.get("old"), "Cached addresses remain available for manual connection")
        assertTrue(registry.toRemoteHosts(emptySet()).isEmpty())
    }
}
