package com.lumina.engine.security

import android.content.Context

/** Process-wide [CredentialRecoveryNotice] stored beside the wrapped credential key. */
object CredentialRecovery {
    @Volatile
    private var instance: CredentialRecoveryNotice? = null

    fun notice(context: Context): CredentialRecoveryNotice =
        instance ?: synchronized(this) {
            instance ?: CredentialRecoveryNotice.inDirectory(context.applicationContext.filesDir).also { instance = it }
        }
}
