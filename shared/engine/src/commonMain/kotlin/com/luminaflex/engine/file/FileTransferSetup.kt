package com.luminaflex.engine.file

import com.luminaflex.engine.platform.resolveIncomingDirectory
import com.luminaflex.engine.rust.RustEngineBridge

/** Configures the Rust control-channel file bridge (parallel to the video stream). */
fun RustEngineBridge.configureFileTransfer() {
    setIncomingDirectory(resolveIncomingDirectory())
}
