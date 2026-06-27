package com.luminaflex.domain.usecase

import com.luminaflex.domain.model.SessionInvitation
import org.koin.core.annotation.Factory

/**
 * Turns a [SessionInvitation] into a shareable link. The invitation itself
 * (device id, password, relay url, support code) is produced by the relay layer
 * (`RelayDeviceRegistry.createInvitation`); this use case is the pure,
 * side-effect-free last step so it stays in `domain` with no connectivity
 * dependency and is trivially unit-testable.
 */
@Factory
class GenerateInvitationUseCase {

    /** App deep link: `lumina://connect?deviceId=…&password=…&relay=…&code=…`. */
    operator fun invoke(invitation: SessionInvitation): String? =
        InvitationLinks.buildDeepLink(invitation)

    /** Web fallback served by the relay: `https://relay.example.com/#deviceId=…`. */
    fun webUrl(invitation: SessionInvitation): String? =
        InvitationLinks.buildWebUrl(invitation)
}
