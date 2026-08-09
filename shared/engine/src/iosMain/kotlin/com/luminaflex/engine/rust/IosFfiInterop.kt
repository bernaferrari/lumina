@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.luminaflex.engine.rust

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.Foundation.NSError

@OptIn(ExperimentalForeignApi::class)
internal object IosFfiInterop {
    fun runBool(label: String, block: (errorPtr: kotlinx.cinterop.CPointer<ObjCObjectVar<NSError?>>) -> Boolean) {
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            error.value = null
            if (!block(error.ptr)) {
                throw FfiException(
                    message = error.value?.localizedDescription ?: "$label failed",
                    code = error.value?.domain,
                )
            }
        }
    }

    fun <T> runResult(label: String, block: (errorPtr: kotlinx.cinterop.CPointer<ObjCObjectVar<NSError?>>) -> T?): T {
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            error.value = null
            val result = block(error.ptr)
            error.value?.let { nsError ->
                throw FfiException(
                    message = "$label: ${nsError.localizedDescription}",
                    code = nsError.domain,
                )
            }
            return result ?: throw FfiException("$label returned no result")
        }
    }

    fun <T> runOptional(label: String, block: (errorPtr: kotlinx.cinterop.CPointer<ObjCObjectVar<NSError?>>) -> T?): T? {
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            error.value = null
            val result = block(error.ptr)
            error.value?.let { nsError ->
                throw FfiException(
                    message = "$label: ${nsError.localizedDescription}",
                    code = nsError.domain,
                )
            }
            return result
        }
    }
}
