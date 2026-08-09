package com.luminaflex.engine.di

import com.luminaflex.domain.di.DomainKoinModule
import com.luminaflex.domain.di.LUMINA_KOIN_CONFIG
import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Configuration
import org.koin.core.annotation.Module

@Module(includes = [DomainKoinModule::class])
@ComponentScan("com.luminaflex.engine")
@Configuration(LUMINA_KOIN_CONFIG)
class EngineKoinModule
