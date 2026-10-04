package com.lumina.desktop

import java.nio.file.Path
import java.security.MessageDigest

/** Isolated JVM entry point for the production invitation IPC process tests. */
object DesktopInvitationProcessProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val directory = Path.of(args[0])
        val instance = DesktopInvitationInstance.launch(directory, args.drop(1).toTypedArray()) { invitation ->
            val digest = invitation?.let {
                MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { byte -> "%02x".format(byte) }
            }
            println(if (digest == null) "FOCUS" else "LINK:$digest")
        }
        if (instance == null) {
            println("FORWARDED")
            return
        }
        instance.use {
            println("READY")
            System.out.flush()
            readlnOrNull()
        }
        println("CLOSED")
    }
}
