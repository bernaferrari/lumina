package com.lumina.android

import android.app.Application
import com.lumina.engine.platform.initPlatformContext
import com.lumina.eventlog.initEventLogContext
import com.lumina.ui.di.startLuminaKoin
import com.lumina.ui.platform.initClipboardContext
import com.lumina.ui.platform.initHostPreviewContext
import com.lumina.ui.platform.initLuminaConfigStorage
import org.koin.android.ext.koin.androidContext

open class LuminaApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        initPlatformContext(this)
        initEventLogContext(this)
        initLuminaConfigStorage(this)
        initClipboardContext(this)
        initHostPreviewContext(this)
        startLuminaKoin { androidContext(this@LuminaApplication) }
    }
}
