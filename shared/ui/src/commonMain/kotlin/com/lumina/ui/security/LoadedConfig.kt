package com.lumina.ui.security

import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** Protected navigation may observe settings only after the persisted app-lock policy has loaded. */
internal fun ConfigRepository.loadedConfiguration(): Flow<LuminaConfig> = flow {
    emit(getConfig())
    emitAll(observeConfig())
}
