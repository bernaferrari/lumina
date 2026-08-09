package com.luminaflex.plugins

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PluginRegistryTest {
    private fun registry(
        loader: PluginLoader = FakePluginLoader(),
        grant: PluginPermissionGrant = InMemoryPluginPermissionGrant(),
        verifier: PluginSignatureVerifier = AlwaysTrustedVerifier,
    ) = DefaultPluginRegistry(
        loader = loader,
        builtins = BuiltinPluginLoader(DefaultPluginEventBus()),
        signatureVerifier = verifier,
        permissionGrant = grant,
    )

    private fun dynamicBundle(id: String, permissions: List<PluginPermission>): ByteArray =
        manifestBundle(meta(id, permissions), byteArrayOf(1, 2, 3))

    // ---- Admission gate: deny-by-default for dynamic installs ------------

    @Test
    fun install_withoutUserConfirmation_isRefused() {
        runBlocking {
            val registry = registry()
            val result = registry.install("p", dynamicBundle("p", listOf(PluginPermission.NETWORK)))
            assertTrue(result.isFailure)
            assertFailsWith<PluginSecurityException> { result.getOrThrow() }
        }
    }

    @Test
    fun install_withSensitiveCapabilityNotGranted_isRefused() {
        runBlocking {
            val grant = InMemoryPluginPermissionGrant().apply { approve("p") } // confirmed, no perm grant
            val registry = registry(grant = grant)
            val result = registry.install("p", dynamicBundle("p", listOf(PluginPermission.NETWORK)))
            assertTrue(result.isFailure)
            val ex = assertFailsWith<PluginSecurityException> { result.getOrThrow() }
            assertTrue(ex.message!!.contains("NETWORK"))
        }
    }

    @Test
    fun install_confirmedAndGranted_succeeds() {
        runBlocking {
            val grant =
                InMemoryPluginPermissionGrant()
                    .apply { approve("p", setOf(PluginPermission.NETWORK)) }
            val loader = FakePluginLoader()
            val registry = registry(loader = loader, grant = grant)

            val metadata = registry.install("p", dynamicBundle("p", listOf(PluginPermission.NETWORK))).getOrThrow()
            assertEquals("p", metadata.id)
            assertTrue("p" in loader.loaded)
        }
    }

    @Test
    fun install_unsignedBundle_isRefusedByRegistry() {
        runBlocking {
            // Confirmed + granted, but the registry's verifier denies the signature.
            // The bundle must be refused here, before the (FakePluginLoader) executes it.
            val grant = InMemoryPluginPermissionGrant().apply { approve("p") }
            val loader = FakePluginLoader()
            val registry = registry(loader = loader, grant = grant, verifier = DenyAllSignatureVerifier)

            val result = registry.install("p", dynamicBundle("p", emptyList()))
            assertTrue(result.isFailure)
            assertFailsWith<PluginSecurityException> { result.getOrThrow() }
            assertTrue("p" !in loader.loaded) // loader never reached
        }
    }

    @Test
    fun builtins_bypassAdmissionGate() {
        runBlocking {
            // registerBuiltin requires no user confirmation/grants.
            val registry = registry()
            val metadata = registry.registerBuiltin(meta("builtin.metrics")).getOrThrow()
            assertEquals("builtin.metrics", metadata.id)
        }
    }

    @Test
    fun uninstall_revokesGrants() {
        runBlocking {
            val grant =
                InMemoryPluginPermissionGrant()
                    .apply { approve("p", setOf(PluginPermission.NETWORK)) }
            val registry = registry(grant = grant)
            registry.install("p", dynamicBundle("p", listOf(PluginPermission.NETWORK))).getOrThrow()
            assertTrue(grant.isInstallConfirmed("p"))

            registry.uninstall("p").getOrThrow()
            assertTrue(!grant.isInstallConfirmed("p"))
            assertTrue(!grant.isPermissionGranted("p", PluginPermission.NETWORK))
        }
    }

    // ---- Concurrency: mutable registry state stays consistent ------------

    @Test
    fun registry_isSafeUnderConcurrentMutation() {
        runBlocking {
            val registry = registry()
            val builtinIds = listOf("builtin.metrics", "builtin.collaboration", "builtin.ai_assist", "builtin.printing")
            builtinIds.forEach { registry.registerBuiltin(meta(it)).getOrThrow() }

            // Hammer enable/disable/uninstall/re-register/observe from many coroutines on the
            // multi-threaded Default dispatcher. runBlocking alone is single-threaded, so without
            // Dispatchers.Default this would not actually contend on the backing Map/Set. Without a
            // mutex the concurrent mutations corrupt state (ConcurrentModificationException); reaching
            // the assertions below is the core safety guarantee.
            coroutineScope {
                repeat(1_000) { i ->
                    launch(Dispatchers.Default) {
                        val id = builtinIds[i % builtinIds.size]
                        when (i % 5) {
                            0 -> registry.enable(id)
                            1 -> registry.disable(id)
                            2 -> {
                                registry.uninstall(id)
                                registry.registerBuiltin(meta(id))
                            }
                            3 -> registry.enable(id)
                            else -> registry.observePlugins() // concurrent read of shared state
                        }
                    }
                }
            }

            // The registry still responds cleanly after the storm and mutations stay consistent.
            builtinIds.forEach { registry.registerBuiltin(meta(it)) } // ensure all installed (idempotent)
            val published = registry.observePlugins().first()
            assertTrue(published.distinctBy { it.id }.size == published.size)
            builtinIds.forEach { assertTrue(registry.enable(it).isSuccess) }
        }
    }
}
