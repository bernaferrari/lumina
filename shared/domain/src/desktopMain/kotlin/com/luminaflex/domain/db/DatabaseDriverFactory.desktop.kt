package com.luminaflex.domain.db

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.luminaflex.domain.platform.resolveConfigFilePath
import java.io.File

actual class DatabaseDriverFactory {
    actual fun createDriver(): SqlDriver {
        val dbPath = File(File(resolveConfigFilePath()).parentFile, "lumina.db").absolutePath
        val driver = JdbcSqliteDriver("jdbc:sqlite:$dbPath")
        LuminaDatabase.Schema.create(driver)
        return driver
    }
}
