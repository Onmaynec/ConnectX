package dev.connectx.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.connectx.vpn.api.TunnelContract
import dev.connectx.vpn.nativebridge.NativeTunBridge
import dev.connectx.vpn.service.ConnectXTunnelService
import java.io.FileInputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TransportNetworkInstrumentedTest {
    @Test
    fun wifiLossStopsNativeSessionAndManualRestartWorksAfterRecovery() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        @Suppress("DEPRECATION")
        fun hasEligibleWifi(): Boolean = connectivity.allNetworks.any { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@any false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        }
        // Some emulator images expose only Ethernet. Do not silently call that
        // a real Wi-Fi transition; the pure guard tests still run on every CI.
        assumeTrue("No eligible Wi-Fi network; physical transition remains pending", hasEligibleWifi())
        val statuses = LinkedBlockingQueue<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                intent?.let { statuses.offer(Intent(it)) }
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(TunnelContract.ACTION_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED)

        fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use {
            FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText() }
        }

        fun command(action: String, id: Long) = Intent(context, ConnectXTunnelService::class.java).apply {
            this.action = action
            putExtra(TunnelContract.EXTRA_SESSION_ID, id)
            putExtra(TunnelContract.EXTRA_ENGINE_MODE, TunnelContract.MODE_NATIVE_SELF_TEST)
        }
        fun await(id: Long, expected: String): Intent {
            val deadline = SystemClock.elapsedRealtime() + 30_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                val status = statuses.poll(250, TimeUnit.MILLISECONDS) ?: continue
                if (status.getLongExtra(TunnelContract.EXTRA_SESSION_ID, 0) != id) continue
                when (status.getStringExtra(TunnelContract.EXTRA_STATUS)) {
                    expected -> return status
                    TunnelContract.STATUS_ERROR -> fail("Session $id: ${status.getStringExtra(TunnelContract.EXTRA_ERROR)}")
                }
            }
            error("Missing $expected for session $id")
        }
        fun awaitWifi(expected: Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 30_000L
            while (hasEligibleWifi() != expected && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(100)
            }
            assertEquals("Wi-Fi state did not recover", expected, hasEligibleWifi())
        }

        var wifiDisabled = false
        var lastId = 0L
        try {
            shell("appops set ${context.packageName} ACTIVATE_VPN allow")
            assertNull(VpnService.prepare(context))
            lastId = 401L
            ContextCompat.startForegroundService(context, command(TunnelContract.ACTION_START, lastId))
            await(lastId, TunnelContract.STATUS_STARTED)
            assertTrue(NativeTunBridge.hasSession())

            wifiDisabled = true
            shell("svc wifi disable")
            awaitWifi(false)
            val terminal = await(lastId, TunnelContract.STATUS_ERROR)
            assertTrue(terminal.getStringExtra(TunnelContract.EXTRA_ERROR).orEmpty().contains("Изменилась доступность сетей"))
            assertFalse(NativeTunBridge.hasSession())

            shell("svc wifi enable")
            awaitWifi(true)
            wifiDisabled = false
            // The returned network must not revive the old session.
            Thread.sleep(1_000)
            assertFalse(NativeTunBridge.hasSession())

            lastId = 402L
            ContextCompat.startForegroundService(context, command(TunnelContract.ACTION_START, lastId))
            await(lastId, TunnelContract.STATUS_STARTED)
            assertTrue(NativeTunBridge.hasSession())
            context.startService(command(TunnelContract.ACTION_STOP, lastId))
            await(lastId, TunnelContract.STATUS_STOPPED)
            assertFalse(NativeTunBridge.hasSession())
        } finally {
            if (wifiDisabled) {
                shell("svc wifi enable")
                runCatching { awaitWifi(true) }
            }
            if (lastId != 0L) runCatching { context.startService(command(TunnelContract.ACTION_STOP, lastId)) }
            runCatching { context.unregisterReceiver(receiver) }
            shell("appops set ${context.packageName} ACTIVATE_VPN default")
        }
    }
}
