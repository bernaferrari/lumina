package com.luminaflex.engine.sunshine

import kotlin.test.Test
import kotlin.test.assertEquals

class SunshineSessionDiagnosticsDesktopTest {
    @Test
    fun stableWireNamesAreAvailableOnDesktop() {
        assertEquals("route", SunshineSessionDiagnosticCategory.ROUTE.wireName)
        assertEquals("identity_invalid", SunshineSessionDiagnosticCode.IDENTITY_INVALID.wireName)
        assertEquals("repair_pairing", SunshineSessionRecoveryAction.REPAIR_PAIRING.wireName)
        assertEquals("reconnect_required", SunshineSessionRecoveryState.RECONNECT_REQUIRED.wireName)
        assertEquals("unsupported_capability", SunshineSessionDiagnosticCode.UNSUPPORTED_CAPABILITY.wireName)
        assertEquals("capability", SunshineSessionDiagnosticCategory.CAPABILITY.wireName)
    }
}
