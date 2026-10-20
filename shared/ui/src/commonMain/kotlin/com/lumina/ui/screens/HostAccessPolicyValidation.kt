package com.lumina.ui.screens

import com.lumina.ui.res.*
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText

internal object HostAccessPolicyValidation {
    fun error(value: String): UiText? {
        val ranges = value.split(',').map(String::trim).filter(String::isNotEmpty)
        val invalid = ranges.firstOrNull { !isCidr(it) } ?: return null
        return uiText(Res.string.aui_cidr_invalid, invalid)
    }

    private fun isCidr(value: String): Boolean {
        if (value.count { it == '/' } != 1) return false
        val address = value.substringBefore('/')
        val prefix = value.substringAfter('/').toIntOrNull() ?: return false
        return if (':' in address) {
            prefix in 0..128 && isIpv6(address)
        } else {
            prefix in 0..32 && isIpv4(address)
        }
    }

    private fun isIpv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 &&
            parts.all { part ->
                part.isNotEmpty() &&
                    part.length <= 3 &&
                    part.all(Char::isDigit) &&
                    (part.toIntOrNull()?.let { it in 0..255 } == true)
            }
    }

    private fun isIpv6(value: String): Boolean {
        if (value.isEmpty() || value.count { it == ':' } < 2 || value.countOccurrences("::") > 1) return false
        val compressed = "::" in value
        val parts = value.split(':')
        val populated = parts.filter(String::isNotEmpty)
        if ((!compressed && populated.size != 8) || (compressed && populated.size >= 8)) return false
        return populated.all { part -> part.length in 1..4 && part.all { it.isLuminaHexDigit() } }
    }

    private fun String.countOccurrences(needle: String): Int {
        var count = 0
        var cursor = 0
        while (true) {
            val next = indexOf(needle, cursor)
            if (next < 0) return count
            count++
            cursor = next + needle.length
        }
    }

    private fun Char.isLuminaHexDigit(): Boolean = isDigit() || lowercaseChar() in 'a'..'f'
}
