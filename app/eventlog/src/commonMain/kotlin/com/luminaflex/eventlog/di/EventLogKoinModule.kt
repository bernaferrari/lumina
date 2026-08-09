package com.luminaflex.eventlog.di

import com.luminaflex.domain.di.DomainKoinModule
import com.luminaflex.domain.di.LUMINA_KOIN_CONFIG
import com.luminaflex.plugins.di.PluginsKoinModule
import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Configuration
import org.koin.core.annotation.Module

@Module(includes = [DomainKoinModule::class, PluginsKoinModule::class])
@ComponentScan("com.luminaflex.eventlog")
@Configuration(LUMINA_KOIN_CONFIG)
class EventLogKoinModule
