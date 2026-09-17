package com.luminaflex.ui.platform

import java.security.SecureRandom

private val sunshinePinRandom = SecureRandom()

actual fun sunshineGeneratePairingPin(): String = sunshinePinRandom.nextInt(9_000).plus(1_000).toString()
