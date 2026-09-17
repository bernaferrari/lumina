package com.luminaflex.ui.platform

import kotlin.random.Random

actual fun sunshineGeneratePairingPin(): String = Random.nextInt(1_000, 10_000).toString()
