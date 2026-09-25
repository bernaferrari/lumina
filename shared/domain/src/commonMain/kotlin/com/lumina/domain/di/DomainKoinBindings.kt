package com.lumina.domain.di

import com.lumina.domain.db.DatabaseDriverFactory
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.db.createLuminaDatabase
import com.lumina.domain.platform.resolveConfigFilePath
import com.lumina.domain.platform.resolveDeviceTrustFilePath
import com.lumina.domain.repository.ConfigStorage
import com.lumina.domain.repository.DeviceTrustRepository
import com.lumina.domain.repository.DeviceTrustStorage
import com.lumina.domain.repository.FileDeviceTrustRepository
import com.lumina.domain.repository.FileDeviceTrustStorage
import com.lumina.domain.repository.FileConfigStorage
import com.lumina.domain.security.CredentialVault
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
