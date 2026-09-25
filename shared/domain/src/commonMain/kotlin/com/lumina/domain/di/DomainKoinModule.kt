package com.lumina.domain.di

import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Configuration
import org.koin.core.annotation.Module

@Module
@ComponentScan("com.lumina.domain")
@Configuration(LUMINA_KOIN_CONFIG)
class DomainKoinModule
