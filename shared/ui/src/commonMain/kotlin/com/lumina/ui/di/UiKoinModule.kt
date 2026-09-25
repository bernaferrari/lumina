package com.lumina.ui.di

import com.lumina.connectivity.di.ConnectivityKoinModule
import com.lumina.domain.di.DomainKoinModule
import com.lumina.domain.di.LUMINA_KOIN_CONFIG
import com.lumina.engine.di.EngineKoinModule
import com.lumina.eventlog.di.EventLogKoinModule
import com.lumina.plugins.di.PluginsKoinModule
import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Configuration
import org.koin.core.annotation.Module

@Module(
    includes = [
        DomainKoinModule::class,
        ConnectivityKoinModule::class,
        EngineKoinModule::class,
        PluginsKoinModule::class,
        EventLogKoinModule::class,
    ],
)
@ComponentScan("com.lumina.ui")
@Configuration(LUMINA_KOIN_CONFIG)
class UiKoinModule
