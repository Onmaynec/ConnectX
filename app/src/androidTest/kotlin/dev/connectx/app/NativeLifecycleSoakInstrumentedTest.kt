package dev.connectx.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.connectx.vpn.api.TunnelContract
import dev.connectx.vpn.nativebridge.NativeTunBridge
import dev.connectx.vpn.service.ConnectXTunnelService
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeLifecycleSoakInstrumentedTest {
    @Test
    fun fiftyNativeTunSessionsStayWithinCumulativeFdBudget() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (InstrumentationRegistry.getArguments().getString("requireWifiOnly") == "true") {
            assertWifiOnly(context)
        }
        val statuses = LinkedBlockingQueue<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                intent?.let { statuses.offer(Intent(it)) }
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(TunnelContract.ACTION_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        fun shell(command: String): String =
            instrumentation.uiAutomation.executeShellCommand(command).use {
                FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText() }
            }
        fun command(action: String, id: Long) = Intent(context, ConnectXTunnelService::class.java).apply {
            this.action = action
            putExtra(TunnelContract.EXTRA_SESSION_ID, id)
            putExtra(TunnelContract.EXTRA_ENGINE_MODE, TunnelContract.MODE_NATIVE_SELF_TEST)
        }
        fun await(id: Long, expected: String) {
            val deadline = SystemClock.elapsedRealtime() + 30_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                val status = statuses.poll(250, TimeUnit.MILLISECONDS) ?: continue
                if (status.getLongExtra(TunnelContract.EXTRA_SESSION_ID, 0L) != id) continue
                val actual = status.getStringExtra(TunnelContract.EXTRA_STATUS)
                if (actual == TunnelContract.STATUS_ERROR) {
                    fail("Session $id: ${status.getStringExtra(TunnelContract.EXTRA_ERROR)}")
                }
                if (actual == expected) return
            }
            fail("Missing $expected for session $id")
        }
        fun count(path: String): Int = checkNotNull(File(path).list()).size
        fun stableFdCount(): Int {
            var previous = -1
            var latest = 0
            // Terminal broadcast follows resource cleanup, but framework FDs
            // can close in onDestroy. Require a short post-teardown settling period.
            Thread.sleep(200)
            repeat(10) {
                latest = count("/proc/self/fd")
                if (latest == previous) return latest
                previous = latest
                Thread.sleep(100)
            }
            return latest
        }
        val stopMillis = mutableListOf<Long>()
        val fdCounts = mutableListOf<Int>()
        val threadCounts = mutableListOf<Int>()
        var lastId = 0L
        try {
            shell("appops set ${context.packageName} ACTIVATE_VPN allow")
            assertNull(VpnService.prepare(context))
            val cpuStart = Process.getElapsedCpuTime()
            val elapsedStart = SystemClock.elapsedRealtime()
            val memoryStart = Debug.getPss()
            repeat(52) { index ->
                val id = 2000L + index
                lastId = id
                ContextCompat.startForegroundService(context, command(TunnelContract.ACTION_START, id))
                await(id, TunnelContract.STATUS_STARTED)
                assertTrue(NativeTunBridge.hasSession())
                val stopStart = SystemClock.elapsedRealtime()
                context.startService(command(TunnelContract.ACTION_STOP, id))
                // No native/relay shutdown should occupy the main Looper.
                val mainPulse = CountDownLatch(1)
                Handler(Looper.getMainLooper()).post { mainPulse.countDown() }
                assertTrue("Main Looper unresponsive during STOP", mainPulse.await(2, TimeUnit.SECONDS))
                await(id, TunnelContract.STATUS_STOPPED)
                val stopDuration = SystemClock.elapsedRealtime() - stopStart
                assertFalse(NativeTunBridge.hasSession())
                val fd = stableFdCount()
                if (index >= 1) {
                    fdCounts += fd
                    threadCounts += count("/proc/self/task")
                }
                if (index >= 2) stopMillis += stopDuration
            }
            assertEquals(50, stopMillis.size)
            val baseline = fdCounts.first()
            assertTrue("Cumulative FD drift: baseline=$baseline, peak=${fdCounts.maxOrNull()}",
                fdCounts.all { it - baseline <= 4 })
            val sorted = stopMillis.sorted()
            fun percentile(fraction: Double): Long = sorted[(ceil(sorted.size * fraction).toInt() - 1).coerceIn(sorted.indices)]
            Log.i("ConnectXLifecycleSoak",
                "cycles=50 warmup=2 fd_baseline=$baseline fd_final=${fdCounts.last()} " +
                    "fd_peak=${fdCounts.maxOrNull()} threads_baseline=${threadCounts.first()} " +
                    "threads_final=${threadCounts.last()} threads_peak=${threadCounts.maxOrNull()} " +
                    "stop_p95_ms=${percentile(0.95)} stop_p99_ms=${percentile(0.99)} " +
                    "cpu_ms=${Process.getElapsedCpuTime() - cpuStart} " +
                    "elapsed_ms=${SystemClock.elapsedRealtime() - elapsedStart} " +
                    "pss_start_kib=$memoryStart pss_final_kib=${Debug.getPss()} " +
                    "java_heap_bytes=${Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()}")
        } finally {
            if (lastId != 0L) runCatching { context.startService(command(TunnelContract.ACTION_STOP, lastId)) }
            runCatching { context.unregisterReceiver(receiver) }
            shell("appops set ${context.packageName} ACTIVATE_VPN default")
        }
    }

    // Precondition for the ephemeral CI fixture only. Never change a device's
    // radios from the test or treat a handover as a successful cycle.
    @Suppress("DEPRECATION")
    private fun assertWifiOnly(context: Context) {
        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val underlying = manager.allNetworks.mapNotNull(manager::getNetworkCapabilities).filter {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        assertTrue("CI requires a Wi-Fi network before the soak", underlying.isNotEmpty())
        assertTrue("Unexpected network during the Wi-Fi-only soak", underlying.all {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        })
    }
}
