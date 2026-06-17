package com.luminaflex.domain.di

import com.luminaflex.domain.platform.resolveConfigFilePath
import com.luminaflex.domain.repository.ConfigStorage
import com.luminaflex.domain.repository.FileConfigStorage
import org.koin.core.annotation.Single

@Single(binds = [ConfigStorage::class])
fun provideFileConfigStorage(): FileConfigStorage =
    FileConfigStorage(resolveConfigFilePath())