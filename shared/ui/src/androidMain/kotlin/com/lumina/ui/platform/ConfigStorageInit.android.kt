package com.lumina.ui.platform

import android.content.Context
import com.lumina.domain.platform.initConfigStorageContext
import com.lumina.domain.platform.initDatabaseContext

fun initLuminaConfigStorage(context: Context) {
    initConfigStorageContext(context)
    initDatabaseContext(context)
}
