package com.luminaflex.domain.model

/** IPv6 literals need brackets to keep a saved machine's port unambiguous. */
internal fun formatMachineEndpoint(host: String, port: Int): String {
    val normalized = host.trim().removePrefix("[").removeSuffix("]")
    return if (':' in normalized) "[$normalized]:$port" else "$normalized:$port"
}
