package com.lumina.ui.navigation

import androidx.navigation3.runtime.NavKey
import androidx.savedstate.serialization.SavedStateConfiguration
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlin.random.Random

@Serializable
data object LuminaHomeRoute : NavKey

/** Identifies this app process; session routes admitted here carry it. */
internal object SessionRouteAdmission {
    val process: Long = Random.nextLong()
}

/**
 * A remote session. Only the launch gate (credential preflight included) creates one,
 * stamping it with the admitting process, and the stamp is always saved with the back
 * stack. After process death the restored route carries an old stamp, so it is sent
 * back through the gate instead of opening the session directly.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class LuminaSessionRoute(
    val hostId: String,
    val companionMode: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    val admittedBy: Long = SessionRouteAdmission.process,
) : NavKey {
    /** False for a route restored into a new process: it never passed this process's gate. */
    val admittedInThisProcess: Boolean get() = admittedBy == SessionRouteAdmission.process
}

/** Session routes in [stack] that this process never admitted (restored after process death). */
internal fun unadmittedSessionRoutes(stack: List<NavKey>): List<LuminaSessionRoute> =
    stack.filterIsInstance<LuminaSessionRoute>().filterNot { it.admittedInThisProcess }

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
