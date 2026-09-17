package com.luminaflex.ui.navigation

import androidx.navigation3.runtime.NavKey
import androidx.savedstate.serialization.SavedStateConfiguration
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic

@Serializable
data object LuminaHomeRoute : NavKey

@Serializable
data class LuminaSessionRoute(val hostId: String, val companionMode: Boolean = false) : NavKey

@Serializable
data object LuminaAddressBookRoute : NavKey

@Serializable
data object LuminaSettingsRoute : NavKey

@Serializable
data class LuminaSettingsDetailRoute(val section: String) : NavKey

val luminaNavSavedStateConfig =
    SavedStateConfiguration {
        serializersModule =
            SerializersModule {
                polymorphic(NavKey::class) {
                    subclass(LuminaHomeRoute::class, LuminaHomeRoute.serializer())
                    subclass(LuminaAddressBookRoute::class, LuminaAddressBookRoute.serializer())
                    subclass(LuminaSettingsRoute::class, LuminaSettingsRoute.serializer())
                    subclass(LuminaSettingsDetailRoute::class, LuminaSettingsDetailRoute.serializer())
                    subclass(LuminaSessionRoute::class, LuminaSessionRoute.serializer())
                }
            }
    }
