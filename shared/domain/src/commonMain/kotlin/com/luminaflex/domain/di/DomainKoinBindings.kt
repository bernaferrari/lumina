package com.luminaflex.domain.di

import com.luminaflex.domain.db.DatabaseDriverFactory
import com.luminaflex.domain.db.LuminaDatabase
import com.luminaflex.domain.db.createLuminaDatabase
import com.luminaflex.domain.platform.resolveConfigFilePath
import com.luminaflex.domain.platform.resolveDeviceTrustFilePath
import com.luminaflex.domain.repository.ConfigStorage
import com.luminaflex.domain.repository.DeviceTrustRepository
import com.luminaflex.domain.repository.DeviceTrustStorage
import com.luminaflex.domain.repository.FileDeviceTrustRepository
import com.luminaflex.domain.repository.FileDeviceTrustStorage
import com.luminaflex.domain.repository.FileConfigStorage
import com.luminaflex.domain.security.CredentialVault
import org.koin.core.annotation.Single

@Single(binds = [ConfigStorage::class])
fun provideFileConfigStorage(): FileConfigStorage = FileConfigStorage(resolveConfigFilePath())

@Single
fun provideDatabaseDriverFactory(): DatabaseDriverFactory = DatabaseDriverFactory()

@Single
fun provideLuminaDatabase(factory: DatabaseDriverFactory): LuminaDatabase = createLuminaDatabase(factory)

@Single
fun provideCredentialVault(database: LuminaDatabase): CredentialVault = CredentialVault(database)

@Single
fun provideDeviceTrustStorage(): DeviceTrustStorage = FileDeviceTrustStorage(resolveDeviceTrustFilePath())

@Single(binds = [DeviceTrustRepository::class])
fun provideDeviceTrustRepository(storage: DeviceTrustStorage): FileDeviceTrustRepository =
    FileDeviceTrustRepository(storage)
