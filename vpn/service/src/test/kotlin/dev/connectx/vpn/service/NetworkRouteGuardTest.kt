package dev.connectx.vpn.service

import org.junit.Assert.*
import org.junit.Test

class NetworkRouteGuardTest {
    @Test fun stableMembershipWithChangedDefaultRouteInvalidatesOnce() {
        val guard = NetworkRouteGuard(mapOf("wifi" to setOf("v4", "v6"), "lte" to setOf("v4")), "wifi")
        assertFalse(guard.routeChanged("wifi", setOf("v6", "v4")))
        assertTrue(guard.routeChanged("wifi", setOf("new-v4", "v6")))
        assertFalse(guard.defaultChanged("lte"))
    }

    @Test fun observableDefaultSwitchWithSameSetInvalidates() {
        val guard = NetworkRouteGuard(mapOf("wifi" to "a", "lte" to "b"), "wifi")
        assertFalse(guard.defaultChanged(null))
        assertFalse(guard.defaultChanged("wifi"))
        assertTrue(guard.defaultChanged("lte"))
        assertFalse(guard.defaultChanged("wifi"))
    }

    @Test fun missingInitialPropertiesAndHiddenDefaultEstablishBaseline() {
        val guard = NetworkRouteGuard<String, String>(emptyMap(), null)
        assertFalse(guard.routeChanged("wifi", "r1"))
        assertFalse(guard.defaultChanged(null))
        assertFalse(guard.defaultChanged("wifi"))
        assertTrue(guard.routeChanged("wifi", "r2"))
    }
}
