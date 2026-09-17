package com.luminaflex.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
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
    CompanionSection("Pinned")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        favorites.distinctBy { it.key }.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { favorite ->
                    val action = resolveFavoriteAction(favorite, snapshot)
                    Surface(
                        modifier = Modifier.weight(1f),
                        color = Color.Transparent,
                        contentColor = foreground,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        shape = RectangleShape,
                    ) {
                        Column {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (action == null) "UNAVAILABLE" else "ACTION",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.weight(1f).padding(start = 12.dp),
                                    color = foreground.copy(alpha = 0.75f),
                                )
                                FavoriteToggle(favorite, favorites, onToggle)
                            }
                            Column(
                                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                                    .clickable(enabled = enabled && action != null, role = Role.Button) { action?.let(onInvoke) }
                                    .padding(start = 12.dp, end = 12.dp, bottom = 14.dp),
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text(
                                    favorite.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!enabled && action != null) Text("Controls paused", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}
