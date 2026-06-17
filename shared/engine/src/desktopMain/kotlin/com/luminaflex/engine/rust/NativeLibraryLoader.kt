package com.luminaflex.engine.rust

import java.io.File
import java.nio.file.Path
import java.nio.file.Paths

object NativeLibraryLoader {
    fun ensureLoaded(projectRoot: Path? = null) {
        val root = projectRoot ?: findProjectRoot()
        val libPath = root.resolve("rust/target/release/liblumina_ffi.dylib")
        val debugPath = root.resolve("rust/target/debug/liblumina_ffi.dylib")
        val resolved = when {
            libPath.toFile().exists() -> libPath.parent.toAbsolutePath().toString()
            debugPath.toFile().exists() -> debugPath.parent.toAbsolutePath().toString()
            else -> null
        }
        resolved?.let { path ->
            System.setProperty("jna.library.path", path)
            System.setProperty("uniffi.component.lumina_ffi.libraryOverride", "lumina_ffi")
        }
    }

    private fun findProjectRoot(): Path {
        var current = Paths.get(System.getProperty("user.dir")).toAbsolutePath()
        repeat(6) {
            if (current.resolve("rust/Cargo.toml").toFile().exists()) {
                return current
            }
            current = current.parent ?: return Paths.get(System.getProperty("user.dir"))
        }
        return Paths.get(System.getProperty("user.dir"))
    }
}