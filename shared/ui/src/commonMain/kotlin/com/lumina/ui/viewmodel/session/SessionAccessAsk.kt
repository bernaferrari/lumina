package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.pairing.PairingImportCoordinator
import com.lumina.engine.access.PendingComputerAccess
import com.lumina.engine.access.askComputerAccess
import com.lumina.engine.access.pairingLink
import com.lumina.engine.platform.thisDeviceName
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_allowed_but_this_device_couldn_t
import com.lumina.ui.res.msg_couldn_t_reach
import com.lumina.ui.res.msg_let_you_in
import com.lumina.ui.res.msg_no_answer_from
import com.lumina.ui.res.msg_not_allowed_on
import com.lumina.ui.res.msg_the_computer
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.AccessAskUi
import com.lumina.ui.viewmodel.SessionSideEffect
import kotlinx.coroutines.CancellationException
import org.koin.mp.KoinPlatform

/**
 * "Ask to connect": the computer's person sees this device's name and a six-digit security
 * code both sides derive for this request, then declines or picks what to allow. Allowing
 * pairs the device exactly like scanning its code.
 */
internal class SessionAccessAsk(private val host: SessionHost, private val connect: (hostId: String) -> Unit) {
    /** Where to ask, for the computer that turned out not to be paired. */
    var accessAddress: String? = null
    private var pendingAccess: PendingComputerAccess? = null

    /** True when the unpaired computer can be asked from here. */
    val canAsk: Boolean get() = accessAddress != null

    fun ask() = host.intent {
        val address = accessAddress ?: return@intent
        val hostName: UiText = state.connection.hostDisplayName.takeIf { it.isNotBlank() }?.let(::verbatim)
            ?: uiText(Res.string.msg_the_computer)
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
                        accessAsk = AccessAskUi(
                            hostName,
                            error =
                            error.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_reach, hostName),
                        ),
                    ),
                )
            }
            return@intent
        }
        pendingAccess = pending
        reduce {
            state.copy(
                connection = state.connection.copy(
                    accessAsk = state.connection.accessAsk?.copy(code = pending.securityCode),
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
                            accessAsk = state.connection.accessAsk?.copy(
                                error =
                                error.message?.let(::verbatim) ?: uiText(Res.string.msg_no_answer_from, hostName),
                            ),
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
                            error = answer.message?.let(::verbatim) ?: uiText(Res.string.msg_not_allowed_on, hostName),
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
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_let_you_in, hostName)))
                connect(paired.id)
            },
            onFailure = { error ->
                reduce {
                    state.copy(
                        connection = state.connection.copy(
                            accessAsk = state.connection.accessAsk?.copy(
                                error =
                                error.message?.let(::verbatim) ?: uiText(Res.string.msg_allowed_but_this_device_couldn_t),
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
