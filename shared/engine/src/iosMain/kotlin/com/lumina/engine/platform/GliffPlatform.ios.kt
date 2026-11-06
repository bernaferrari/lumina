package com.lumina.engine.platform

import com.lumina.domain.model.GliffProfile

actual object GliffPlatform {
    actual fun probe(host: String, port: Int): GliffHostKey = error("Gliff is not available on iOS yet")
    actual fun open(profile: GliffProfile, password: String, width: Int, height: Int): GliffNativeConnection =
        error("Gliff is not available on iOS yet")
}
