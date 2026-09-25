package com.lumina.connectivity.di

import com.lumina.domain.di.DomainKoinModule
import com.lumina.domain.di.LUMINA_KOIN_CONFIG
import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Configuration
import org.koin.core.annotation.Module

@Module(includes = [DomainKoinModule::class])
@ComponentScan("com.lumina.connectivity")
@Configuration(LUMINA_KOIN_CONFIG)
class ConnectivityKoinModule
