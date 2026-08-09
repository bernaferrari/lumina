package com.luminaflex.ui.platform

import android.content.Context
import com.luminaflex.domain.platform.initConfigStorageContext
import com.luminaflex.domain.platform.initDatabaseContext

fun initLuminaConfigStorage(context: Context) {
    initConfigStorageContext(context)
    initDatabaseContext(context)
}
