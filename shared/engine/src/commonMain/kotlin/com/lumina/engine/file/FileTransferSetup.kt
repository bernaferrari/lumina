package com.lumina.engine.file

import com.lumina.engine.platform.resolveIncomingDirectory
import com.lumina.engine.rust.RustEngineBridge

/** Configures the Rust control-channel file bridge (parallel to the video stream). */
fun RustEngineBridge.configureFileTransfer() {
    setIncomingDirectory(resolveIncomingDirectory())
}
