package com.luminaflex.domain.db

import app.cash.sqldelight.db.SqlDriver

expect class DatabaseDriverFactory() {
    fun createDriver(): SqlDriver
}

fun createLuminaDatabase(factory: DatabaseDriverFactory): LuminaDatabase =
    LuminaDatabase(factory.createDriver())