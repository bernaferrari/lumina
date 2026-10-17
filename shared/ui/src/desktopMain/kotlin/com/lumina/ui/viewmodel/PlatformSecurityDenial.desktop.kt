package com.lumina.ui.viewmodel

internal actual fun Throwable.isPlatformSecurityDenial(): Boolean = this is SecurityException
