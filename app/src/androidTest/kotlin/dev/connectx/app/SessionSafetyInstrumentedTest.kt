package dev.connectx.app

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.connectx.app.evidence.ExternalTlsEvidenceStatus
import dev.connectx.app.evidence.ExternalTlsEvidenceUiState
import dev.connectx.vpn.api.TunnelContract
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionSafetyInstrumentedTest {
    @Test
    fun recreationKeepsSessionAndRejectsLateStatus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        var staleId = 0L
        var activeId = 0L
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                staleId = UiSessionStore.identity.begin()
                activeId = UiSessionStore.identity.begin()
                UiSessionStore.externalEvidenceState.value = ExternalTlsEvidenceUiState(
                    status = ExternalTlsEvidenceStatus.RUNNING,
                    hostnameInput = "example.org",
                )
            }
            scenario.recreate()
            scenario.onActivity {
                assertEquals(activeId, UiSessionStore.identity.current)
                assertEquals("example.org", UiSessionStore.externalEvidenceState.value.hostnameInput)
                assertEquals(ExternalTlsEvidenceStatus.RUNNING, UiSessionStore.externalEvidenceState.value.status)
            }
            fun sendStopped(id: Long) {
                context.sendBroadcast(Intent(TunnelContract.ACTION_STATUS).apply {
                    setPackage(context.packageName)
                    putExtra(TunnelContract.EXTRA_SESSION_ID, id)
                    putExtra(TunnelContract.EXTRA_ENGINE_MODE, TunnelContract.MODE_NATIVE_EXTERNAL_TLS_EVIDENCE)
                    putExtra(TunnelContract.EXTRA_STATUS, TunnelContract.STATUS_STOPPED)
                })
            }
            sendStopped(staleId)
            instrumentation.waitForIdleSync()
            // The UI identity must still select the current session.
            scenario.onActivity {
                assertEquals(activeId, UiSessionStore.identity.current)
                assertEquals(ExternalTlsEvidenceStatus.RUNNING, UiSessionStore.externalEvidenceState.value.status)
            }
            sendStopped(activeId)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var finished = false
            while (!finished && System.nanoTime() < deadline) {
                scenario.onActivity {
                    finished = UiSessionStore.identity.current == 0L
                }
                if (!finished) Thread.sleep(25)
            }
            scenario.onActivity {
                assertEquals(0L, UiSessionStore.identity.current)
                assertEquals(ExternalTlsEvidenceStatus.IDLE, UiSessionStore.externalEvidenceState.value.status)
            }
        }
    }
}
