package com.luminaflex.connectivity.di

import com.luminaflex.domain.di.DomainKoinModule
import com.luminaflex.domain.di.LUMINA_KOIN_CONFIG
import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Configuration
import org.koin.core.annotation.Module

@Module(includes = [DomainKoinModule::class])
@ComponentScan("com.luminaflex.connectivity")
@Configuration(LUMINA_KOIN_CONFIG)
class ConnectivityKoinModule
