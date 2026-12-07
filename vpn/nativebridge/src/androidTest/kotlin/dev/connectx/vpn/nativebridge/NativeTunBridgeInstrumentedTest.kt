package dev.connectx.vpn.nativebridge

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeTunBridgeInstrumentedTest {
    @Test
    fun nativeLibraryLoadsAndJniFailuresRemainControlled() {
        assertTrue(
            NativeTunBridge.loadError() ?: "native bridge did not load",
            NativeTunBridge.isAvailable(),
        )

        repeat(2) {
            val report = NativeTunBridge.runtimeSmokeTest().getOrThrow()
            assertFalse(NativeTunBridge.hasSession())
            assertEquals(null, NativeTunBridge.terminalError())

            assertTrue(
                report.version,
                report.version.startsWith("connectx-go-bridge/0.4.0-alpha.2"),
            )
            assertTrue(
                report.version,
                report.version.contains(
                    "8dda19e8e4613e014f0b12f3e624fdff5e5f23b3",
                ),
            )
            assertEquals(
                NativeTunBridge.CODE_INVALID_INPUT,
                report.invalidStartCode,
            )
            assertTrue(
                report.invalidStartError,
                report.invalidStartError.contains("invalid TUN file descriptor"),
            )
            assertEquals(NativeTunBridge.CODE_OK, report.stopCode)
            assertFalse(report.runningAfterStop)
            assertFalse(NativeTunBridge.isRunning())
        }
    }

    @Test
    fun terminalWorkerFailureThroughJniKeepsOwnershipUntilStop() {
        val pair = ParcelFileDescriptor.createSocketPair()
        val session = NativeTunSession()
        try {
            session.start(pair[0], 1500, "127.0.0.1", 1080, "test", "test")
            assertTrue(NativeTunBridge.hasSession())
            pair[1].close()
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (NativeTunBridge.terminalError() == null && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(25)
            }
            assertTrue(NativeTunBridge.terminalError().orEmpty().startsWith("TUN_READ"))
            assertFalse(NativeTunBridge.isRunning())
            assertTrue(NativeTunBridge.hasSession())
            session.close()
            assertFalse(NativeTunBridge.hasSession())
            assertEquals(null, NativeTunBridge.terminalError())
        } finally {
            runCatching { session.close() }
            runCatching { pair[0].close() }
            runCatching { pair[1].close() }
        }
    }
}
