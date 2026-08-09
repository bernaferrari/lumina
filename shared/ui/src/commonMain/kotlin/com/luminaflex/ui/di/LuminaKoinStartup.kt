package com.luminaflex.ui.di

import org.koin.core.KoinApplication
import org.koin.core.context.startKoin

/**
 * Starts Koin with the FIR-generated graph from [UiKoinModule] / [LuminaKoinApplication].
 * Platform entry points may pass extra configuration (e.g. [org.koin.android.ext.koin.androidContext]).
 */
fun startLuminaKoin(appDeclaration: KoinApplication.() -> Unit = {}) {
    startKoin {
        modules(luminaRootModule())
        appDeclaration()
    }
}
