package com.luminaflex.engine.host

import android.content.Context
import android.content.Intent
import android.provider.Settings

fun isRemoteControlAccessibilityEnabled(context: Context): Boolean {
    val enabled =
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
    val expected = "${context.packageName}/${AndroidRemoteInputInjector::class.java.canonicalName}"
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}

fun openAccessibilitySettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        },
    )
}
