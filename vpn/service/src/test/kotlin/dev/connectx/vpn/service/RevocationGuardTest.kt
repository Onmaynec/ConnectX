package dev.connectx.vpn.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class RevocationGuardTest {
    @Test fun revokeDuringStartupWinsEvenWhileTheResourceOwnerIsBusy() {
        val guard = RevocationGuard()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<Boolean> {
                guard.begin()
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                guard.begin()
                check(guard.isRevoked())
                check(!guard.reserveCompletion())
                guard.finish()
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val ticket = checkNotNull(guard.revoke())
            assertTrue(guard.pending(ticket))
            assertNull(guard.revoke())
            release.countDown()
            assertTrue(result.get(5, TimeUnit.SECONDS))
            assertFalse(guard.finish())
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun delayedCleanupCannotRevokeANewOwner() {
        val guard = RevocationGuard()
        assertNull(guard.revoke())
        guard.begin()
        val old = checkNotNull(guard.revoke())
        assertTrue(guard.finish())
        guard.begin()
        assertFalse(guard.pending(old))
        assertFalse(guard.isRevoked())
        val fresh = checkNotNull(guard.revoke())
        assertFalse(guard.pending(old))
        assertTrue(guard.pending(fresh))
        assertTrue(guard.finish())
    }

    @Test fun successfulTeardownCannotBeReclassifiedByALateCallback() {
        val guard = RevocationGuard()
        guard.begin()
        assertTrue(guard.reserveCompletion())
        assertFalse(guard.reserveCompletion())
        assertNull(guard.revoke())
        assertFalse(guard.finish())
    }
}
