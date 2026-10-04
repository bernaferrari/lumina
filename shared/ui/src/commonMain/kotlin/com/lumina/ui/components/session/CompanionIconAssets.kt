package com.lumina.ui.components.session

import androidx.compose.runtime.*
import com.lumina.engine.protocol.DesktopCompanionAsset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal typealias CompanionIconLoader = suspend (List<String>) -> Result<List<DesktopCompanionAsset>>

/** Only mounted rows request assets. Navigation cancels obsolete batches;
 * decorative loading never changes layout or the availability of actions. */
@Composable
internal fun rememberCompanionIconAssets(
    visible: List<DesktopCompanionAsset>,
    loader: CompanionIconLoader?,
): Map<String, DesktopCompanionAsset> {
    val wanted = visible.filter { it.dataBase64.isEmpty() && it.hash != null }.distinctBy { it.hash }
    var loaded by remember(loader) { mutableStateOf<Map<String, DesktopCompanionAsset>>(emptyMap()) }
    LaunchedEffect(wanted, loader) {
        val hashes = wanted.mapNotNull { it.hash }.toSet()
        loaded = loaded.filterKeys { it in hashes }
        if (loader == null) return@LaunchedEffect
        for (chunk in wanted.filter { it.hash !in loaded }.chunked(8)) {
            val result = loader(chunk.mapNotNull { it.hash }).getOrElse {
                if (it is CancellationException) throw it
                emptyList()
            }
            currentCoroutineContext().ensureActive()
            loaded = loaded + result.filter { it.hash in hashes }.associateBy { requireNotNull(it.hash) }
        }
    }
    return loaded
}

/** Preserve the row's glyph tint and source metadata when aliases share pixels. */
internal fun resolveCompanionIcon(reference: DesktopCompanionAsset?, loaded: Map<String, DesktopCompanionAsset>): DesktopCompanionAsset? {
    if (reference == null || reference.dataBase64.isNotEmpty()) return reference
    val hash = reference.hash ?: return reference
    val asset = loaded[hash] ?: return reference
    if (asset.width != reference.width || asset.height != reference.height) return reference
    return reference.copy(dataBase64 = asset.dataBase64)
}
