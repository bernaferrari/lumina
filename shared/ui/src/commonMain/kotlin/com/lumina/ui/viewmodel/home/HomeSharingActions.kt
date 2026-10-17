package com.lumina.ui.viewmodel.home

import com.lumina.connectivity.pairing.PairingImportCoordinator
import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.usecase.GenerateInvitationUseCase
import com.lumina.ui.relay.RelayDevicePresence
import com.lumina.ui.viewmodel.HomeSideEffect
import com.lumina.ui.viewmodel.HomeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.orbitmvi.orbit.OrbitContainerHost

/** Sharing this device and accepting someone else's: invitation links, pairing imports and the relay password. */
internal class HomeSharingActions(
    private val host: OrbitContainerHost<HomeState, HomeState, HomeSideEffect>,
    private val configRepository: ConfigRepository,
    private val homeConnect: HomeConnectCoordinator,
    private val relayDeviceRegistry: RelayDeviceRegistry,
    private val relayPresence: RelayDevicePresence,
    private val generateInvitation: GenerateInvitationUseCase,
    private val pairingImport: PairingImportCoordinator,
    private val connectToRelayWithSupportCode: (code: String) -> Unit,
    private val connectToRelayDevice: (deviceId: String, password: String) -> Unit,
    private val connectToHost: (hostId: String) -> Unit,
) {
    private var pendingPairingRaw: String? = null

    /**
     * Rotates this device's relay password via `?rotate_password=true`, persists
     * the new credential, and surfaces it once. The rotation runs under
     * [RelayDevicePresence]'s registration mutex so a concurrent register/refresh
     * cannot race the invalidated credential, and the new password is persisted
     * (with retries) before this returns — the server already invalidated the old
     * one, so losing the new one means re-registering. Returns the new plaintext
     * password, or null on failure (an error side effect is posted in that case).
     */
    suspend fun rotateHostPassword(): String? {
        val config = configRepository.getConfig()
        val relayUrl = config.connectivity.relayUrl?.takeIf { it.isNotBlank() }
        val deviceId = config.connectivity.relayDeviceId?.takeIf { it.isNotBlank() }
        val password = config.connectivity.relayDevicePassword?.takeIf { it.isNotBlank() }
        if (relayUrl == null || deviceId == null || password == null) {
            host.intent { postSideEffect(HomeSideEffect.ShowMessage("Add a connection server in Settings › Connections first.")) }
            return null
        }
        return try {
            val newPassword = relayPresence.withRegistration {
                relayDeviceRegistry.rotatePassword(relayUrl, deviceId, password)
            }
            if (!persistRotatedPassword(newPassword)) {
                host.intent {
                    reduce {
                        state.copy(
                            relayError = "password rotated but not saved — re-register required",
                        )
                    }
                    postSideEffect(
                        HomeSideEffect.ShowMessage(
                            "Password rotated but not saved — open Settings and re-register this device with the relay.",
                        ),
                    )
                }
                null
            } else {
                host.intent { reduce { state.copy(relayDevicePassword = newPassword) } }
                newPassword
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            host.intent { postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Couldn’t rotate password.")) }
            null
        }
    }

    /**
     * The relay invalidated the old password the moment it answered the rotate, so
     * the new one must be durable before [rotateHostPassword] returns. Retries the
     * persist a bounded number of times; false means the credential is lost and the
     * device must re-register.
     */
    private suspend fun persistRotatedPassword(newPassword: String): Boolean {
        repeat(ROTATION_PERSIST_ATTEMPTS) { attempt ->
            try {
                configRepository.updateConfig { current ->
                    current.copy(
                        connectivity = current.connectivity.copy(relayDevicePassword = newPassword),
                    )
                }
                return true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (attempt + 1 < ROTATION_PERSIST_ATTEMPTS) {
                    delay(ROTATION_PERSIST_RETRY_DELAY_MS)
                }
            }
        }
        return false
    }

    /** Opens the share-invitation dialog and generates a fresh deep link from this device's relay registration. */
    fun openInvitationDialog() = host.intent {
        reduce {
            state.copy(
                invitationDialogVisible = true,
                isGeneratingInvitation = true,
                invitationUrl = null,
                invitationWebUrl = null,
            )
        }
        val result = relayDeviceRegistry.createInvitation()
        result.fold(
            onSuccess = { invitation ->
                val url = generateInvitation(invitation)
                val webUrl = generateInvitation.webUrl(invitation)
                reduce {
                    state.copy(
                        invitationUrl = url,
                        invitationWebUrl = webUrl,
                        isGeneratingInvitation = false,
                    )
                }
                if (url == null) {
                    postSideEffect(
                        HomeSideEffect.ShowMessage("Invitation links need a connection server. Add one in Settings › Connections."),
                    )
                }
            },
            onFailure = { error ->
                reduce { state.copy(isGeneratingInvitation = false, invitationDialogVisible = false) }
                // Internal registry reasons ("not registered", "missing token") mean nothing to
                // a person; they all come down to the connection server.
                postSideEffect(
                    HomeSideEffect.ShowMessage(
                        "Couldn’t create an invitation link. Check the connection server in Settings › Connections.",
                    ),
                )
            },
        )
    }

    fun closeInvitationDialog() = host.intent {
        reduce { state.copy(invitationDialogVisible = false) }
    }

    /**
     * Consumes an inbound invitation deep link (`lumina://connect?…` or
     * `https://relay/#deviceId=…`): parses it and exposes
     * the invitation as [HomeState.pendingInvitation] so the connect form pre-fills.
     * Returns true when [raw] was a recognized invitation link.
     */
    fun consumeInvitationDeepLink(raw: String) = host.intent {
        val invitation = homeConnect.parseInvitationDeepLink(raw) ?: return@intent
        reduce { state.copy(pendingInvitation = invitation) }
    }

    fun acceptPendingInvitation() = host.intent {
        val invitation = state.pendingInvitation ?: return@intent
        val supportCode = invitation.supportCode
        if (supportCode.isNullOrBlank() && invitation.password.isNullOrBlank()) {
            postSideEffect(HomeSideEffect.ShowMessage("This invitation has no access code. Ask for a fresh link."))
            return@intent
        }
        val accepted = try {
            homeConnect.applyInvitation(invitation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(HomeSideEffect.ShowMessage("This invitation didn’t work. Ask for a new one."))
            return@intent
        }
        reduce { state.copy(pendingInvitation = null, relayUrl = accepted.relayUrl ?: state.relayUrl) }
        if (!supportCode.isNullOrBlank()) {
            connectToRelayWithSupportCode(supportCode)
        } else {
            connectToRelayDevice(invitation.deviceId, invitation.password.orEmpty())
        }
    }

    fun clearPendingInvitation() = host.intent {
        reduce { state.copy(pendingInvitation = null) }
    }

    fun previewPairing(raw: String) = host.intent {
        pendingPairingRaw = raw
        reduce { state.copy(pairingPreview = null, pairingError = null, pairingBusy = true) }
        pairingImport.previewPairing(raw).fold(
            onSuccess = { preview ->
                reduce { state.copy(pairingPreview = preview, pairingBusy = false) }
            },
            onFailure = { error ->
                val message = error.message ?: "Invalid pairing link"
                reduce { state.copy(pairingError = message, pairingBusy = false) }
                postSideEffect(HomeSideEffect.ShowMessage(message))
            },
        )
    }

    fun confirmPairing() = host.intent {
        val raw = pendingPairingRaw
        if (raw.isNullOrBlank() || state.pairingPreview == null) return@intent
        reduce { state.copy(pairingBusy = true, pairingError = null) }
        pairingImport.importPairing(raw).fold(
            onSuccess = { host ->
                pendingPairingRaw = null
                reduce { state.copy(pairingPreview = null, pairingBusy = false) }
                connectToHost(host.id)
            },
            onFailure = { error -> reduce { state.copy(pairingError = error.message ?: "Couldn’t import pairing", pairingBusy = false) } },
        )
    }

    fun dismissPairing() = host.intent {
        pendingPairingRaw = null
        reduce { state.copy(pairingPreview = null, pairingError = null, pairingBusy = false) }
    }
}

private const val ROTATION_PERSIST_ATTEMPTS = 3

private const val ROTATION_PERSIST_RETRY_DELAY_MS = 250L
