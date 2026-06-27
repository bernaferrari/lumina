@file:Suppress("unused")

package com.luminaflex.plugins

/**
 * Future isolation boundary for untrusted plugins — NOT YET IMPLEMENTED.
 *
 * The only robust way to run third-party plugin code without granting it the
 * host's full process privileges is to load it in a **separate OS process**
 * (or a WASM runtime) and expose host functionality over a narrow, audited IPC
 * channel. Once that host exists, dynamic plugins should be routed through it
 * instead of [JvmDynamicPluginLoader].
 *
 * **In-process classloading is not a sandbox.** Today's hardening (signature
 * verification + capability-gated [PluginApi] facade + explicit user grants)
 * controls *admission* and *host-API access*, but a signed, trusted plugin that
 * runs in-process still executes with the host's privileges. Genuine untrusted
 * isolation is the job of [ProcessPluginLoader] / [WasmPluginLoader].
 *
 * Implementations must:
 *  - run plugin code outside the host process address space,
 *  - expose only a capability-checked [PluginApi] over IPC (no raw host handles),
 *  - enforce per-plugin resource limits (CPU, memory, network egress).
 */
interface ProcessPluginLoader : PluginLoader {
    // Future: spawn an isolated worker process and proxy PluginApi over IPC
    // with a per-plugin capability budget. No implementation yet.
}

/**
 * Future isolation boundary for untrusted plugins — NOT YET IMPLEMENTED.
 *
 * Same intent as [ProcessPluginLoader] but via a sandboxed WASM runtime with a
 * capability-based host-import table (WASI + LuminaFlex capabilities). WASM
 * gives memory/type safety and a real attack surface boundary without a full
 * OS process per plugin.
 */
interface WasmPluginLoader : PluginLoader {
    // Future: instantiate plugins as sandboxed WASM modules whose only access
    // to the host is through a granted import table. No implementation yet.
}
