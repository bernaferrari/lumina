package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.pairing.PairingImportCoordinator
import com.lumina.engine.access.PendingComputerAccess
import com.lumina.engine.access.askComputerAccess
import com.lumina.engine.access.pairingLink
import com.lumina.engine.platform.thisDeviceName
import com.lumina.ui.components.home.formatFingerprint
import com.lumina.ui.viewmodel.AccessAskUi
import com.lumina.ui.viewmodel.SessionSideEffect
import kotlinx.coroutines.CancellationException
import org.koin.mp.KoinPlatform

/**
 * "Ask to connect": the computer's person sees this device's name and its security code,
 * and allows or declines. Allowing pairs the device exactly like scanning its code.
 */
internal class SessionAccessAsk(private val host: SessionHost, private val connect: (hostId: String) -> Unit) {
    /** Where to ask, for the computer that turned out not to be paired. */
    var accessAddress: String? = null
    private var pendingAccess: PendingComputerAccess? = null

    /** True when the unpaired computer can be asked from here. */
    val canAsk: Boolean get() = accessAddress != null

    fun ask() = host.intent {
        val address = accessAddress ?: return@intent
        val hostName = state.connection.hostDisplayName.ifBlank { "the computer" }
        reduce {
            state.copy(
                connection = state.connection.copy(
                    accessAsk = AccessAskUi(hostName = hostName),
                ),
            )
        }
        val pending = try {
            askComputerAccess(address, thisDeviceName())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reduce {
                state.copy(
                    connection = state.connection.copy(
                        accessAsk = AccessAskUi(hostName, error = error.message ?: "Couldn’t reach $hostName."),
                    ),
                )
            }
            return@intent
        }
        pendingAccess = pending
        reduce {
            state.copy(
                connection = state.connection.copy(
                    accessAsk = state.connection.accessAsk?.copy(code = formatFingerprint(pending.fingerprintHex)),
                ),
            )
        }
        val answer = try {
            pending.answer()
        } catch (cancelled: CancellationException) {
            pending.cancel()
            throw cancelled
        } catch (error: Exception) {
            if (pendingAccess === pending) {
                reduce {
                    state.copy(
                        connection = state.connection.copy(
                            accessAsk = state.connection.accessAsk?.copy(error = error.message ?: "No answer from $hostName."),
                        ),
                    )
                }
            }
            return@intent
        } finally {
            if (pendingAccess === pending) pendingAccess = null
        }
        if (state.connection.accessAsk == null) return@intent
        val link = answer.pairingLink()
        if (!answer.granted || link == null) {
            reduce {
                state.copy(
                    connection = state.connection.copy(
                        accessAsk = state.connection.accessAsk?.copy(
                            error = answer.message ?: "Not allowed on $hostName.",
                            declined = true,
                        ),
                    ),
                )
            }
            return@intent
        }
        val pairing = KoinPlatform.getKoin().get<PairingImportCoordinator>()
        pairing.importPairing(link).fold(
            onSuccess = { paired ->
                accessAddress = null
                reduce {
                    state.copy(
                        connection = state.connection.copy(
                            accessAsk = null,
                            errorMessage = null,
                        ),
                    )
                }
                postSideEffect(SessionSideEffect.ShowToast("$hostName let you in"))
                connect(paired.id)
            },
            onFailure = { error ->
                reduce {
                    state.copy(
                        connection = state.connection.copy(
                            accessAsk = state.connection.accessAsk?.copy(
                                error =
                                error.message ?: "Allowed, but this device couldn’t save the pairing.",
                            ),
                        ),
                    )
                }
            },
        )
    }

    /** Withdraws the question; the computer's prompt goes away. */
    fun cancel() = host.intent {
        pendingAccess?.cancel()
        pendingAccess = null
        reduce {
            state.copy(
                connection = state.connection.copy(
                    accessAsk = null,
                ),
            )
        }
    }
}
