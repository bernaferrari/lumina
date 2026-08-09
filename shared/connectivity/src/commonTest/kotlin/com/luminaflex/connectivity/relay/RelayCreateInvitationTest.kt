package com.luminaflex.connectivity.relay

import com.luminaflex.domain.model.ConnectivitySettings
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.repository.ConfigRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RelayCreateInvitationTest {
    @Test
    fun failsWhenRelayUrlMissing() = runBlocking {
        val registry =
            KtorRelayDeviceRegistry(
                config(LuminaConfig(connectivity = ConnectivitySettings(relayDeviceId = "123456789"))),
            )
        val result = registry.createInvitation()
        assertTrue(result.isFailure)
    }

    @Test
    fun failsWhenDeviceNotRegistered() = runBlocking {
        val registry =
            KtorRelayDeviceRegistry(
                config(
                    LuminaConfig(
                        connectivity = ConnectivitySettings(relayUrl = "https://relay.example.com"),
                    ),
                ),
            )
        val result = registry.createInvitation()
        assertTrue(result.isFailure)
    }

    @Test
    fun failsWhenTokenMissing() = runBlocking {
        val registry =
            KtorRelayDeviceRegistry(
                config(
                    LuminaConfig(
                        connectivity =
                        ConnectivitySettings(
                            relayUrl = "https://relay.example.com",
                            relayDeviceId = "123456789",
                        ),
                    ),
                ),
            )
        val result = registry.createInvitation()
        assertTrue(result.isFailure)
        // deviceId alone (no token) must not produce a usable invitation.
        assertFalse(result.isSuccess)
    }

    private fun config(base: LuminaConfig): ConfigRepository = FakeConfigRepository(base)
}

private class FakeConfigRepository(private val initial: LuminaConfig) : ConfigRepository {
    private val flow = MutableStateFlow(initial)

    override fun observeConfig(): Flow<LuminaConfig> = flow

    override suspend fun getConfig(): LuminaConfig = flow.value

    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        flow.value = transform(flow.value)
    }

    override suspend fun loadFromYaml(yaml: String): LuminaConfig = flow.value

    override suspend fun exportToYaml(): String = ""
}
