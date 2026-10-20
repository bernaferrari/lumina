package com.lumina.ui.text

/**
 * How a computer's name reads everywhere it is shown: Home, Saved computers, the connect
 * dialogs and the session header all go through here, so one computer never appears as
 * "Omarchy" in one place and "omarchy" in another.
 *
 * A name someone typed (anything with a capital letter or a space) is shown as saved.
 * A bare host name as the network reports it ("omarchy", "studio.local") gets its mDNS
 * suffix dropped and a leading capital. Addresses, IDs and links are left alone.
 */
fun computerDisplayName(raw: String): String {
    val name = raw.trim()
    if (name.isEmpty()) return name
    if (name.any { it.isWhitespace() || it.isUpperCase() }) return name
    if (looksLikeAddress(name)) return name
    val bare = MDNS_SUFFIXES.fold(name) { acc, suffix -> acc.removeSuffix(suffix) }.ifEmpty { name }
    if (!bare.first().isLetter()) return bare
    return bare.replaceFirstChar { it.uppercaseChar() }
}

private val MDNS_SUFFIXES = listOf(".local.", ".local", ".lan", ".home.arpa")

private fun looksLikeAddress(name: String): Boolean {
    if ("://" in name || ':' in name || '@' in name || '/' in name) return true
    // IPv4, or a Lumina ID typed as digits ("482 913 076" is caught by the space check above).
    if (name.all { it.isDigit() || it == '.' || it == '-' }) return true
    // A dotted name that isn't an mDNS one (myhost.example.com) is an address someone typed.
    val withoutMdns = MDNS_SUFFIXES.fold(name) { acc, suffix -> acc.removeSuffix(suffix) }
    return '.' in withoutMdns
}
