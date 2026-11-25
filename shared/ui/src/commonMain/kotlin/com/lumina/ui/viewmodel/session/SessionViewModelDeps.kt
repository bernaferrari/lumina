package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.ConnectivityManager
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.engine.protocol.ProtocolEngineFactory
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.eventlog.InteractionLogger
import com.lumina.plugins.SessionPluginCoordinator
import com.lumina.ui.platform.ReceivedFilesHistory
import org.koin.core.annotation.Factory

/** Per-session service coordinators owned by a single [com.lumina.ui.viewmodel.SessionViewModel] instance. */
@Factory
data class SessionServices(
    val connect: SessionConnectCoordinator,
    val media: SessionMediaServices,
    val input: SessionInputActions,
    val remoteIo: SessionRemoteIo,
)

/** Connectivity, transport engine, plugin, and native bridge collaborators for a session. */
@Factory
data class SessionEnvironment(
    val connectivity: ConnectivityManager,
    val engineFactory: ProtocolEngineFactory,
    val pluginCoordinator: SessionPluginCoordinator,
    val rustBridge: RustEngineBridge,
)

/** Configuration, credentials, audit logging, and download history collaborators for a session. */
@Factory
data class SessionPersistence(
    val configRepository: ConfigRepository,
    val credentialVault: CredentialVault,
    val interactionLogger: InteractionLogger,
    val receivedFilesHistory: ReceivedFilesHistory,
)
