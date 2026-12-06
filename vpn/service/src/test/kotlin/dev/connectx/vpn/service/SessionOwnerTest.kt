package dev.connectx.vpn.service

import org.junit.Assert.*
import org.junit.Test

class SessionOwnerTest {
    @Test
    fun onlyOneOwnerMayAcquireAndStaleReleaseCannotAffectIt() {
        val gate = SessionOwner<Any>()
        val first = Any()
        val second = Any()
        assertTrue(gate.acquire(first))
        assertTrue(gate.acquire(first))
        assertFalse(gate.acquire(second))
        gate.release(second)
        assertTrue(gate.owns(first))
        gate.release(first)
        assertTrue(gate.acquire(second))
        gate.release(first, failedCleanup = true)
        assertTrue(gate.owns(second))
    }

    @Test
    fun failedCleanupQuarantinesProcessUntilRestart() {
        val gate = SessionOwner<Any>()
        val first = Any()
        assertTrue(gate.acquire(first))
        gate.release(first, failedCleanup = true)
        assertFalse(gate.acquire(first))
        assertFalse(gate.acquire(Any()))
    }
}
