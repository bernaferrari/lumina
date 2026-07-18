package com.luminaflex.engine.rust

import java.io.File
import java.nio.file.Path
import java.nio.file.Paths

object NativeLibraryLoader {
    fun ensureLoaded(projectRoot: Path? = null) {
        val dir = resolveNativeLibDir(projectRoot) ?: return
        System.setProperty("jna.library.path", dir)
        System.setProperty("uniffi.component.lumina_ffi.libraryOverride", "lumina_ffi")
    }

    private fun resolveNativeLibDir(projectRoot: Path?): String? {
        val libNames = listOf(
            "liblumina_ffi.dylib",
            "liblumina_ffi.so",
            "lumina_ffi.dll",
        )

        // 1) Compose packaged resources (jpackage sets this).
        System.getProperty("compose.application.resources.dir")?.let { res ->
            val base = File(res)
            for (name in libNames) {
                val direct = File(base, name)
                if (direct.isFile) return base.absolutePath
                val nested = File(base, "bin/$name")
                if (nested.isFile) return nested.parentFile.absolutePath
            }
        }

        // 2) Dev tree: rust/target/{release,debug}
        val root = projectRoot ?: findProjectRoot()
        for (profile in listOf("release", "debug")) {
            for (name in libNames) {
                val path = root.resolve("rust/target/$profile/$name")
                if (path.toFile().isFile) {
                    return path.parent.toAbsolutePath().toString()
                }
            }
        }
        return null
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
