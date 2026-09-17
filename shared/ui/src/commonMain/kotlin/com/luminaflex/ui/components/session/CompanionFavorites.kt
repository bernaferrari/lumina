package com.luminaflex.ui.components.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.CompanionFavorite
import com.luminaflex.domain.model.CompanionFavoriteSource
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot

/** Resolve against the latest snapshot; a removed command must never remain executable. */
internal fun resolveFavoriteAction(favorite: CompanionFavorite, snapshot: DesktopCompanionSnapshot): DesktopCompanionAction? {
    if (!snapshot.supported) return null
    return when (favorite.source) {
        CompanionFavoriteSource.SHORTCUT -> snapshot.shortcuts.firstOrNull { it.id == favorite.id }
            ?.let { DesktopCompanionAction("shortcut", it.id) }
        CompanionFavoriteSource.MENU -> CompanionMenuIndex(snapshot.menu).action(favorite.id)
    }
}

@Composable
internal fun FavoriteToggle(favorite: CompanionFavorite, favorites: List<CompanionFavorite>, onToggle: (CompanionFavorite) -> Unit) {
    val selected = favorites.any { it.key == favorite.key }
    IconToggleButton(checked = selected, onCheckedChange = { onToggle(favorite) }, modifier = Modifier.size(48.dp)) {
        Icon(
            if (selected) Icons.Rounded.Star else Icons.Rounded.StarBorder,
            contentDescription = if (selected) "Remove ${favorite.label} from favorites" else "Favorite ${favorite.label}",
            tint = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
internal fun CompanionFavorites(
    favorites: List<CompanionFavorite>,
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    foreground: Color,
    onInvoke: (DesktopCompanionAction) -> Unit,
    onToggle: (CompanionFavorite) -> Unit,
) {
    if (favorites.isEmpty()) return
    Text("Favorites", style = MaterialTheme.typography.titleMedium)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(favorites.distinctBy { it.key }, key = { it.key }) { favorite ->
            val action = resolveFavoriteAction(favorite, snapshot)
            Surface(color = foreground.copy(alpha = 0.08f), contentColor = foreground, shape = MaterialTheme.shapes.large) {
                Row(Modifier.width(248.dp).heightIn(min = 88.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        Modifier.weight(1f).heightIn(min = 88.dp)
                            .clickable(enabled = enabled && action != null, role = Role.Button) { action?.let(onInvoke) }
                            .padding(start = 16.dp, top = 16.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(favorite.label, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(if (action == null) "Unavailable on this host" else if (!enabled) "Controls paused" else "Tap to run", style = MaterialTheme.typography.bodySmall, color = foreground.copy(alpha = 0.8f))
                    }
                    FavoriteToggle(favorite, favorites, onToggle)
                }
            }
        }
    }
}
