package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.ViewerSettings
import com.lumina.domain.model.moveCompanionFavorite
import com.lumina.domain.model.setCompanionDeckLayout
import com.lumina.domain.model.toggleCompanionFavorite
import com.lumina.domain.repository.ConfigRepository
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import org.orbitmvi.orbit.OrbitContainerHost

/** Persists deck preferences for the current computer through the config transaction boundary. */
internal class SessionDeckPreferences(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    private val config: ConfigRepository,
) {
    fun toggleFavorite(favorite: CompanionFavorite) = update("Couldn’t save favorites. Try again.") { viewer, id ->
        viewer.toggleCompanionFavorite(id, favorite)
    }

    fun moveFavorite(key: String, delta: Int) = update("Couldn’t reorder the deck. Try again.") { viewer, id ->
        viewer.moveCompanionFavorite(id, key, delta)
    }

    fun setLayout(layout: CompanionDeckLayout) = update("Couldn’t save the deck layout. Try again.") { viewer, id ->
        viewer.setCompanionDeckLayout(id, layout)
    }

    private fun update(failure: String, transform: (ViewerSettings, String) -> ViewerSettings) = host.intent {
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
