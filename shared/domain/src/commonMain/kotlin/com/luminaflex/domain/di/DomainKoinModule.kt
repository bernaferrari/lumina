package com.luminaflex.domain.di

import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Configuration
import org.koin.core.annotation.Module

@Module
@ComponentScan("com.luminaflex.domain")
@Configuration(LUMINA_KOIN_CONFIG)
class DomainKoinModule
