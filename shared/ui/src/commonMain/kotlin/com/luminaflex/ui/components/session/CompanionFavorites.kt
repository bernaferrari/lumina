package com.luminaflex.ui.components.session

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.CompanionFavorite
import com.luminaflex.domain.model.CompanionFavoriteSource
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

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
            contentDescription = stringResource(
                if (selected) Res.string.companion_favorite_remove_cd else Res.string.companion_favorite_add_cd,
                favorite.label,
            ),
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
    CompanionSection(stringResource(Res.string.companion_favorites_title))
    Column {
        favorites.distinctBy { it.key }.forEach { favorite ->
            val action = resolveFavoriteAction(favorite, snapshot)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(
                    Modifier.weight(1f).heightIn(min = 52.dp)
                        .clickable(enabled = enabled && action != null, role = Role.Button) { action?.let(onInvoke) }
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(favorite.label, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (action == null) {
                        Text(stringResource(Res.string.companion_favorites_unavailable), style = MaterialTheme.typography.bodySmall)
                    }
                }
                FavoriteToggle(favorite, favorites, onToggle)
            }
            androidx.compose.material3.HorizontalDivider(color = foreground.copy(alpha = 0.1f))
        }
    }
}
