package dev.connectx.vpn.relay

import org.junit.Assert.*
import org.junit.Test

class TcpFlowActivityTest {
    @Test
    fun eitherDirectionKeepsSharedIdleDeadlineAlive() {
        val activity = TcpFlowActivity(100)
        activity.beginWrite(1, 150)
        activity.progress(160)
        activity.endWrite(1)
        assertNull(activity.expired(209, 50, 20))
        assertEquals(TcpFlowEnd.IDLE, activity.expired(210, 50, 20))
    }

    @Test
    fun oneBlockedWriterExpiresEvenWhileOppositeDirectionProgresses() {
        val activity = TcpFlowActivity(100)
        activity.beginWrite(0, 110)
        activity.beginWrite(1, 135)
        activity.progress(138)
        activity.endWrite(1)
        assertNull(activity.expired(139, 50, 30))
        assertEquals(TcpFlowEnd.WRITE_STALLED, activity.expired(140, 50, 30))
        activity.endWrite(0)
        assertNull(activity.expired(140, 50, 30))
    }

    @Test
    fun olderTimestampCannotMoveProgressBackwards() {
        val activity = TcpFlowActivity(100)
        activity.progress(170)
        activity.progress(120)
        assertNull(activity.expired(200, 50, 50))
        assertEquals(TcpFlowEnd.IDLE, activity.expired(220, 50, 50))
    }
}
