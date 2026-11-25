package com.lumina.ui.viewmodel.home

import com.lumina.domain.repository.ConfigRepository
import com.lumina.ui.relay.RelayDevicePresence
import com.lumina.ui.relay.RelayRegistrationOwner
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_add_a_connection_server_in_settings_3
import com.lumina.ui.res.msg_couldn_t_create_an_invitation_link
import com.lumina.ui.res.msg_couldn_t_import_pairing
import com.lumina.ui.res.msg_couldn_t_rotate_password
import com.lumina.ui.res.msg_invalid_pairing_link
import com.lumina.ui.res.msg_invitation_links_need_a_connection_server
import com.lumina.ui.res.msg_password_rotated_but_not_saved_open
import com.lumina.ui.res.msg_password_rotated_but_not_saved_re
import com.lumina.ui.res.msg_this_invitation_didn_t_work_ask
import com.lumina.ui.res.msg_this_invitation_has_no_access_code
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.HomeSideEffect
import com.lumina.ui.viewmodel.HomeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.orbitmvi.orbit.OrbitContainerHost

/** Sharing this device and accepting someone else's: invitation links, pairing imports and the relay password. */
internal class HomeSharingActions(
    private val host: OrbitContainerHost<HomeState, HomeState, HomeSideEffect>,
    private val configRepository: ConfigRepository,
    private val homeConnect: HomeConnectCoordinator,
    private val relay: HomeRelayDeps,
    private val connectToRelayWithSupportCode: (code: String) -> Unit,
    private val connectToRelayDevice: (deviceId: String, password: String) -> Unit,
    private val connectToHost: (hostId: String) -> Unit,
    private val saveHost: (hostId: String) -> Unit = {},
) {
    private class PairingRequest(val id: Long, val raw: String, val saveOnly: Boolean) {
        var committing = false
    }

    private val pairingGate = Mutex()
    private var nextPairingId = 0L
    private var pendingPairing: PairingRequest? = null
    private val invitationGate = Mutex()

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
        return try {
            relay.relayPresence.withRegistration {
                val config = configRepository.getConfig().connectivity
                val owner = RelayRegistrationOwner(config)
                val relayUrl = config.relayUrl?.takeIf { it.isNotBlank() }
                val deviceId = config.relayDeviceId?.takeIf { it.isNotBlank() }
                val password = config.relayDevicePassword?.takeIf { it.isNotBlank() }
                if (relayUrl == null || deviceId == null || password == null || !owner.sameAuthority(config)) {
                    host.intent { postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_add_a_connection_server_in_settings_3))) }
                    return@withRegistration null
                }
                val newPassword = relay.relayDeviceRegistry.rotatePassword(relayUrl, deviceId, password)
                if (persistRotatedPassword(owner, newPassword)) return@withRegistration newPassword
                if (owner.ownsRegistration(configRepository.getConfig().connectivity)) {
                    host.intent {
                        reduce { state.copy(relayError = uiText(Res.string.msg_password_rotated_but_not_saved_re)) }
                        postSideEffect(
                            HomeSideEffect.ShowMessage(uiText(Res.string.msg_password_rotated_but_not_saved_open)),
                        )
                    }
                }
                null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            host.intent {
                postSideEffect(
                    HomeSideEffect.ShowMessage(
                        e.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_rotate_password),
                    ),
                )
            }
            null
        }
    }

    /**
     * The relay invalidated the old password the moment it answered the rotate, so
     * the new one must be durable before [rotateHostPassword] returns. Retries the
     * persist a bounded number of times; false means the credential is lost and the
     * device must re-register.
     */
    private suspend fun persistRotatedPassword(owner: RelayRegistrationOwner, newPassword: String): Boolean {
        repeat(ROTATION_PERSIST_ATTEMPTS) { attempt ->
            try {
                configRepository.updateConfig { current ->
                    if (!owner.ownsRegistration(current.connectivity)) return@updateConfig current
                    current.copy(
                        connectivity = current.connectivity.copy(relayDevicePassword = newPassword),
                    )
                }
                val current = configRepository.getConfig().connectivity
                return owner.ownsHeartbeat(current) && current.relayDevicePassword == newPassword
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
        val result = relay.relayDeviceRegistry.createInvitation()
        result.fold(
            onSuccess = { invitation ->
                val url = relay.generateInvitation(invitation)
                val webUrl = relay.generateInvitation.webUrl(invitation)
                reduce {
                    state.copy(
                        invitationUrl = url,
                        invitationWebUrl = webUrl,
                        isGeneratingInvitation = false,
                    )
                }
                if (url == null) {
                    postSideEffect(
                        HomeSideEffect.ShowMessage(uiText(Res.string.msg_invitation_links_need_a_connection_server)),
                    )
                }
            },
            onFailure = { error ->
                reduce { state.copy(isGeneratingInvitation = false, invitationDialogVisible = false) }
                // Internal registry reasons ("not registered", "missing token") mean nothing to
                // a person; they all come down to the connection server.
                postSideEffect(
                    HomeSideEffect.ShowMessage(
                        uiText(Res.string.msg_couldn_t_create_an_invitation_link),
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
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_this_invitation_has_no_access_code)))
            return@intent
        }
        if (!invitationGate.tryLock()) return@intent
        try {
            val pairedHost = try {
                homeConnect.preparePairedInvitation(homeConnect.applyInvitation(invitation))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IllegalArgumentException) {
                val message = error.message?.let(::verbatim) ?: uiText(Res.string.msg_this_invitation_didn_t_work_ask)
                postSideEffect(HomeSideEffect.ShowMessage(message))
                return@intent
            } catch (_: Exception) {
                postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_this_invitation_didn_t_work_ask)))
                return@intent
            }
            reduce { if (state.pendingInvitation == invitation) state.copy(pendingInvitation = null) else state }
            if (pairedHost != null) {
                connectToHost(pairedHost)
                return@intent
            }
            if (!supportCode.isNullOrBlank()) {
                connectToRelayWithSupportCode(supportCode)
            } else {
                connectToRelayDevice(invitation.deviceId, invitation.password.orEmpty())
            }
        } finally {
            invitationGate.unlock()
        }
    }

    fun clearPendingInvitation() = host.intent {
        reduce { state.copy(pendingInvitation = null) }
    }

    /** [saveOnly]: Saved computers' Add, where confirming saves the computer instead of opening it. */
    fun previewPairing(raw: String, saveOnly: Boolean = false) = host.intent {
        val request = pairingGate.withLock {
            PairingRequest(++nextPairingId, raw, saveOnly).also { created ->
                pendingPairing = created
                reduce {
                    state.copy(
                        pairingRequestId = created.id,
                        pairingPreview = null,
                        pairingError = null,
                        pairingBusy = true,
                        pairingSaveOnly = saveOnly,
                    )
                }
            }
        }
        val result = relay.pairingImport.previewPairing(request.raw)
        pairingGate.withLock {
            if (pendingPairing !== request) return@withLock
            result.fold(
                onSuccess = { preview -> reduce { state.copy(pairingPreview = preview, pairingBusy = false) } },
                onFailure = { error ->
                    val message = error.message?.let(::verbatim) ?: uiText(Res.string.msg_invalid_pairing_link)
                    reduce { state.copy(pairingError = message, pairingBusy = false) }
                    postSideEffect(HomeSideEffect.ShowMessage(message))
                },
            )
        }
    }

    fun confirmPairing(requestId: Long) = host.intent {
        val request = pairingGate.withLock {
            val pending = pendingPairing?.takeIf { it.id == requestId && !it.committing } ?: return@withLock null
            if (state.pairingPreview == null) return@withLock null
            pending.committing = true
            reduce { state.copy(pairingBusy = true, pairingError = null) }
            pending
        } ?: return@intent
        val result = relay.pairingImport.importPairing(request.raw)
        pairingGate.withLock {
            if (pendingPairing !== request) {
                if (request.saveOnly) result.getOrNull()?.let { saveHost(it.id) }
                return@withLock
            }
            result.fold(
                onSuccess = { host ->
                    pendingPairing = null
                    reduce { state.copy(pairingRequestId = null, pairingPreview = null, pairingBusy = false, pairingSaveOnly = false) }
                    if (request.saveOnly) saveHost(host.id) else connectToHost(host.id)
                },
                onFailure = { error ->
                    request.committing = false
                    reduce {
                        state.copy(
                            pairingError = error.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_import_pairing),
                            pairingBusy = false,
                        )
                    }
                },
            )
        }
    }

    fun dismissPairing(requestId: Long?) = host.intent {
        pairingGate.withLock {
            if (pendingPairing?.id != requestId) return@withLock
            pendingPairing = null
            reduce {
                state.copy(
                    pairingRequestId = null,
                    pairingPreview = null,
                    pairingError = null,
                    pairingBusy = false,
                    pairingSaveOnly = false,
                )
            }
        }
    }
}

private const val ROTATION_PERSIST_ATTEMPTS = 3

private const val ROTATION_PERSIST_RETRY_DELAY_MS = 250L
