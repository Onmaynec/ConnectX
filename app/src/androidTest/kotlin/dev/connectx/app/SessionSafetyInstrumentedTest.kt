package dev.connectx.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.connectx.app.evidence.ExternalTlsEvidenceStatus
import dev.connectx.app.evidence.ExternalTlsEvidenceUiState
import dev.connectx.app.journal.JournalKind
import dev.connectx.vpn.api.TunnelContract
import dev.connectx.vpn.nativebridge.NativeTunBridge
import dev.connectx.vpn.relay.LoopbackTlsEvidenceServer
import dev.connectx.vpn.service.ConnectXExternalTlsEvidenceService
import dev.connectx.vpn.service.ConnectXTunnelService
import java.io.FileInputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
                UiSessionStore.pendingVpnRequest = PendingVpnRequest.EXTERNAL_TLS_EVIDENCE
                UiSessionStore.pendingEvidenceHostname = "example.org"
                UiSessionStore.externalEvidenceState.value = ExternalTlsEvidenceUiState(
                    status = ExternalTlsEvidenceStatus.RUNNING,
                    hostnameInput = "example.org",
                )
            }
            scenario.recreate()
            scenario.onActivity {
                assertEquals(activeId, UiSessionStore.identity.current)
                assertEquals(PendingVpnRequest.EXTERNAL_TLS_EVIDENCE, UiSessionStore.pendingVpnRequest)
                assertEquals("example.org", UiSessionStore.pendingEvidenceHostname)
                UiSessionStore.pendingVpnRequest = PendingVpnRequest.NONE
                UiSessionStore.pendingEvidenceHostname = null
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
            scenario.onActivity {
                UiSessionStore.journal.configure(true)
                UiSessionStore.journal.clear()
            }
            sendStopped(staleId)
            instrumentation.waitForIdleSync()
            // The UI identity must still select the current session.
            scenario.onActivity {
                assertEquals(activeId, UiSessionStore.identity.current)
                assertEquals(ExternalTlsEvidenceStatus.RUNNING, UiSessionStore.externalEvidenceState.value.status)
                assertTrue(UiSessionStore.journal.entries.isEmpty())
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
                assertEquals(listOf(JournalKind.STOPPED), UiSessionStore.journal.entries.map { it.kind })
                UiSessionStore.journal.configure(false)
                assertTrue(UiSessionStore.journal.entries.isEmpty())
                assertEquals(ExternalTlsEvidenceStatus.IDLE, UiSessionStore.externalEvidenceState.value.status)
            }
        }
    }

    @Test
    fun systemRevokeReleasesNativeSessionAndFreshConsentRestarts() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val statuses = LinkedBlockingQueue<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent) {
                if (intent.getLongExtra(TunnelContract.EXTRA_SESSION_ID, 0L) in 501L..502L) {
                    statuses.offer(Intent(intent))
                }
            }
        }
        fun permission(value: String) {
            instrumentation.uiAutomation.executeShellCommand(
                "appops set ${context.packageName} ACTIVATE_VPN $value",
            ).use {
                FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText() }
            }
        }
        fun command(action: String, id: Long) = Intent(context, ConnectXTunnelService::class.java).apply {
            this.action = action
            putExtra(TunnelContract.EXTRA_SESSION_ID, id)
            putExtra(TunnelContract.EXTRA_ENGINE_MODE, TunnelContract.MODE_NATIVE_SELF_TEST)
        }
        fun expect(id: Long, status: String): Intent {
            val result = statuses.poll(15, TimeUnit.SECONDS) ?: error("No $status for $id")
            assertEquals(id, result.getLongExtra(TunnelContract.EXTRA_SESSION_ID, 0L))
            assertEquals(status, result.getStringExtra(TunnelContract.EXTRA_STATUS))
            return result
        }
        fun start(id: Long) {
            permission("allow")
            assertNull(VpnService.prepare(context))
            ContextCompat.startForegroundService(context, command(TunnelContract.ACTION_START, id))
            expect(id, TunnelContract.STATUS_STARTED)
            assertTrue(NativeTunBridge.hasSession())
        }

        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(TunnelContract.ACTION_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        var activeId = 501L
        try {
            start(activeId)
            // Let Android bind the running VpnService before revoking its consent.
            instrumentation.waitForIdleSync()
            permission("ignore")
            assertNotNull(VpnService.prepare(context))
            val revoked = expect(activeId, TunnelContract.STATUS_REVOKED)
            assertEquals(TunnelContract.REVOKED_MESSAGE, revoked.getStringExtra(TunnelContract.EXTRA_ERROR))
            assertFalse(revoked.hasExtra(TunnelContract.EXTRA_PROBE_RELAY_CONNECTIONS))
            assertFalse(NativeTunBridge.hasSession())

            activeId = 502L
            start(activeId)
            context.startService(command(TunnelContract.ACTION_STOP, activeId))
            expect(activeId, TunnelContract.STATUS_STOPPED)
            assertFalse(NativeTunBridge.hasSession())
            assertNull(statuses.poll(500, TimeUnit.MILLISECONDS))
        } finally {
            if (NativeTunBridge.hasSession()) {
                runCatching { context.startService(command(TunnelContract.ACTION_STOP, activeId)) }
            }
            context.unregisterReceiver(receiver)
            permission("default")
        }
    }

    @Test
    fun immediateEvidenceStopAndFoundationRestartRejectStaleStop() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val statuses = LinkedBlockingQueue<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                intent?.let { statuses.offer(Intent(it)) }
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(TunnelContract.ACTION_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val responder = LoopbackTlsEvidenceServer()
        fun shell(command: String): String =
            instrumentation.uiAutomation.executeShellCommand(command).use {
                FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText() }
            }
        fun await(id: Long, expected: String): Intent {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (System.nanoTime() < deadline) {
                val status = statuses.poll(250, TimeUnit.MILLISECONDS) ?: continue
                if (status.getLongExtra(TunnelContract.EXTRA_SESSION_ID, 0L) != id) continue
                if (status.getStringExtra(TunnelContract.EXTRA_STATUS) == expected) return status
            }
            error("Expected $expected for session $id")
        }
        fun evidence(action: String, id: Long, port: Int) =
            Intent(context, ConnectXExternalTlsEvidenceService::class.java).apply {
                this.action = action
                putExtra(TunnelContract.EXTRA_SESSION_ID, id)
                putExtra(TunnelContract.EXTRA_EVIDENCE_HOSTNAME, "example.org")
                putExtra(TunnelContract.EXTRA_EVIDENCE_TEST_RESOLVED_IPV4, "93.184.216.34")
                putExtra(TunnelContract.EXTRA_EVIDENCE_TEST_LOOPBACK_PORT, port)
            }
        fun foundation(action: String, id: Long) =
            Intent(context, ConnectXTunnelService::class.java).apply {
                this.action = action
                putExtra(TunnelContract.EXTRA_SESSION_ID, id)
                putExtra(TunnelContract.EXTRA_ENGINE_MODE, TunnelContract.MODE_FOUNDATION)
            }

        try {
            val port = responder.start()
            shell("appops set ${context.packageName} ACTIVATE_VPN allow")
            assertNull(VpnService.prepare(context))
            ContextCompat.startForegroundService(context, evidence(TunnelContract.ACTION_START, 101L, port))
            context.startService(evidence(TunnelContract.ACTION_STOP, 101L, port))
            await(101L, TunnelContract.STATUS_STOPPED)
            assertFalse(NativeTunBridge.hasSession())

            ContextCompat.startForegroundService(context, foundation(TunnelContract.ACTION_START, 102L))
            await(102L, TunnelContract.STATUS_STARTED)
            // The coordinator rejects a different service while foundation owns the TUN.
            ContextCompat.startForegroundService(context, evidence(TunnelContract.ACTION_START, 103L, port))
            await(103L, TunnelContract.STATUS_ERROR)
            // A stop intent for an old ID must not stop the current session.
            context.startService(foundation(TunnelContract.ACTION_STOP, 101L))
            val late = statuses.poll(500, TimeUnit.MILLISECONDS)
            assertTrue(
                "unexpected late terminal status: $late",
                late == null || late.getStringExtra(TunnelContract.EXTRA_STATUS) == TunnelContract.STATUS_STARTED,
            )
            context.startService(foundation(TunnelContract.ACTION_STOP, 102L))
            await(102L, TunnelContract.STATUS_STOPPED)
            assertFalse(NativeTunBridge.hasSession())
        } finally {
            runCatching { context.startService(foundation(TunnelContract.ACTION_STOP, 102L)) }
            runCatching { context.startService(evidence(TunnelContract.ACTION_STOP, 101L, responder.port().coerceAtLeast(1))) }
            responder.close()
            runCatching { context.unregisterReceiver(receiver) }
            shell("appops set ${context.packageName} ACTIVATE_VPN default")
        }
    }
}
