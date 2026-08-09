package com.luminaflex.domain.db

import android.content.Context
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.luminaflex.domain.platform.databaseContext

actual class DatabaseDriverFactory {
    actual fun createDriver(): SqlDriver {
        val context: Context =
            requireNotNull(databaseContext) {
                "Call initDatabaseContext() before using LuminaDatabase"
            }
        return AndroidSqliteDriver(LuminaDatabase.Schema, context, "lumina.db")
    }
}
