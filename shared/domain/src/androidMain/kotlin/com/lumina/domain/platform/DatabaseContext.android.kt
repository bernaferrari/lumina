package com.lumina.domain.platform

import android.content.Context

var databaseContext: Context? = null

fun initDatabaseContext(context: Context) {
    databaseContext = context.applicationContext
}
