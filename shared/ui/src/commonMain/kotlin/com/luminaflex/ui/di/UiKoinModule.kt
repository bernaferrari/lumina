package com.luminaflex.ui.di

import com.luminaflex.connectivity.di.ConnectivityKoinModule
import com.luminaflex.domain.di.DomainKoinModule
import com.luminaflex.domain.di.LUMINA_KOIN_CONFIG
import com.luminaflex.engine.di.EngineKoinModule
import com.luminaflex.eventlog.di.EventLogKoinModule
import com.luminaflex.plugins.di.PluginsKoinModule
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
@ComponentScan("com.luminaflex.ui")
@Configuration(LUMINA_KOIN_CONFIG)
class UiKoinModule
