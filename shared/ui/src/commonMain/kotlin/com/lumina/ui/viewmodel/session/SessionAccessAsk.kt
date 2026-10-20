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
import com.lumina.ui.viewmodel.SessionFramePublicationLock
import com.lumina.ui.viewmodel.SessionSideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import org.koin.mp.KoinPlatform

/**
 * "Ask to connect": the computer's person sees this device's name and a six-digit security
 * code both sides derive for this request, then declines or picks what to allow. Allowing
 * pairs the device exactly like scanning its code.
 */
internal class SessionAccessAsk(
    private val host: SessionHost,
    private val requestAccess: suspend (String, String) -> PendingComputerAccess = ::askComputerAccess,
    private val deviceName: () -> String = ::thisDeviceName,
    private val importPairing: suspend (String) -> Result<String> = { link ->
        KoinPlatform.getKoin().get<PairingImportCoordinator>().importPairing(link).map { it.id }
    },
    private val connect: (hostId: String) -> Unit,
) {
    /** Where to ask, for the computer that turned out not to be paired. */
    var accessAddress: String? = null
    private class Request {
        val pending = MutableStateFlow<PendingComputerAccess?>(null)
        val importing = MutableStateFlow<Job?>(null)

        fun cancel() {
            // Native answer completion can close its handle just before this
            // retirement observes it; withdrawal remains best-effort and safe.
            runCatching { pending.value?.cancel() }
            importing.value?.cancel()
        }
    }

    private val activeRequest = MutableStateFlow<Request?>(null)
    private val publicationLock = SessionFramePublicationLock()

    /** True when the unpaired computer can be asked from here. */
    val canAsk: Boolean get() = accessAddress != null

    fun ask(): Job {
        // Reserve before enqueueing: Cancel can retire even an ask that is still
        // reaching the computer or has not entered its Orbit intent yet.
        val request = Request()
        publicationLock.withLock { activeRequest.getAndUpdate { request } }?.cancel()
        return host.intent {
            fun ownsRequest() = activeRequest.value === request
            if (!ownsRequest()) return@intent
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
                requestAccess(address, deviceName())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!ownsRequest()) return@intent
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
            request.pending.value = pending
            if (!ownsRequest()) {
                // The network call may complete after Cancel. Withdraw its prompt
                // immediately rather than adopting it as a replacement request.
                pending.cancel()
                return@intent
            }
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
                if (ownsRequest()) {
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
                request.pending.value = null
            }
            if (!ownsRequest() || state.connection.accessAsk == null) return@intent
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
            request.importing.value = currentCoroutineContext()[Job]
            if (!ownsRequest()) return@intent
            importPairing(link).fold(
                onSuccess = { paired ->
                    if (!ownsRequest()) return@fold
                    reduce {
                        if (!ownsRequest()) {
                            state
                        } else {
                            state.copy(
                                connection = state.connection.copy(
                                    accessAsk = null,
                                    errorMessage = null,
                                ),
                            )
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (!ownsRequest()) return@fold
                    postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_let_you_in, hostName)))
                    currentCoroutineContext().ensureActive()
                    // Only the final in-memory dispatch is locked. Retire and
                    // replacement cannot cross the last check, and self-connect
                    // may retire this request without cancelling its own intent.
                    publicationLock.withLock {
                        if (ownsRequest()) {
                            request.importing.value = null
                            accessAddress = null
                            try {
                                connect(paired)
                            } finally {
                                activeRequest.compareAndSet(request, null)
                            }
                        }
                    }
                },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    if (!ownsRequest()) return@fold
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
    }

    /** Retire synchronously before navigation or teardown cancels the intent tree. */
    fun retire() {
        publicationLock.withLock { activeRequest.getAndUpdate { null } }?.cancel()
    }

    /** Withdraws the question; the computer's prompt goes away. */
    fun cancel(): Job {
        retire()
        return host.intent {
            if (activeRequest.value != null) return@intent
            reduce {
                state.copy(
                    connection = state.connection.copy(
                        accessAsk = null,
                    ),
                )
            }
        }
    }
}
