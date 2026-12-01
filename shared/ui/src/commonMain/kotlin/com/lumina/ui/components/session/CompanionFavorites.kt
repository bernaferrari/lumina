package com.lumina.ui.components.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.CompanionFavoriteSource
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.res.*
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
            if (selected) com.lumina.ui.components.home.OmarchyHomeIcons.Star else com.lumina.ui.components.home.OmarchyHomeIcons.Star,
            contentDescription = stringResource(
                if (selected) Res.string.companion_favorite_remove_cd else Res.string.companion_favorite_add_cd,
                favorite.label,
            ),
            tint = MaterialTheme.colorScheme.primary,
        )
    }
}
