package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.ViewerSettings
import com.lumina.domain.model.moveCompanionFavorite
import com.lumina.domain.model.setCompanionDeckLayout
import com.lumina.domain.model.toggleCompanionFavorite
import com.lumina.domain.repository.ConfigRepository
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_couldn_t_reorder_the_deck_try
import com.lumina.ui.res.msg_couldn_t_save_favorites_try_again
import com.lumina.ui.res.msg_couldn_t_save_the_deck_layout
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import org.orbitmvi.orbit.OrbitContainerHost

/** Persists deck preferences for the current computer through the config transaction boundary. */
internal class SessionDeckPreferences(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    private val config: ConfigRepository,
) {
    fun toggleFavorite(favorite: CompanionFavorite) = update(uiText(Res.string.msg_couldn_t_save_favorites_try_again)) { viewer, id ->
        viewer.toggleCompanionFavorite(id, favorite)
    }

    fun moveFavorite(key: String, delta: Int) = update(uiText(Res.string.msg_couldn_t_reorder_the_deck_try)) { viewer, id ->
        viewer.moveCompanionFavorite(id, key, delta)
    }

    fun setLayout(layout: CompanionDeckLayout) = update(uiText(Res.string.msg_couldn_t_save_the_deck_layout)) { viewer, id ->
        viewer.setCompanionDeckLayout(id, layout)
    }

    private fun update(failure: UiText, transform: (ViewerSettings, String) -> ViewerSettings) = host.intent {
        val id = state.connection.hostId
        if (id.isBlank()) return@intent
        try {
            config.updateConfig { current -> current.copy(viewer = transform(current.viewer, id)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(SessionSideEffect.ShowToast(failure))
        }
    }
}
