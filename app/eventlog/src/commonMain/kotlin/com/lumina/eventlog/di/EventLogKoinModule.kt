package com.lumina.eventlog.di

import com.lumina.domain.di.DomainKoinModule
import com.lumina.domain.di.LUMINA_KOIN_CONFIG
import com.lumina.plugins.di.PluginsKoinModule
import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Configuration
import org.koin.core.annotation.Module

@Module(includes = [DomainKoinModule::class, PluginsKoinModule::class])
@ComponentScan("com.lumina.eventlog")
@Configuration(LUMINA_KOIN_CONFIG)
class EventLogKoinModule
