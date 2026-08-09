package com.luminaflex.domain.repository

interface ConfigStorage {
    suspend fun read(): String?

    suspend fun write(content: String)
}
