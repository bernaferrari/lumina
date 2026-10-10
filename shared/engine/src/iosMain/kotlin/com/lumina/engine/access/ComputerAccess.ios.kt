package com.lumina.engine.access

/** The iOS bridge doesn't carry "Ask to connect" yet; the app offers the pairing code instead. */
actual suspend fun askComputerAccess(address: String, deviceName: String): PendingComputerAccess =
    throw IllegalStateException("Scan the pairing code on that computer to connect from iPhone.")
