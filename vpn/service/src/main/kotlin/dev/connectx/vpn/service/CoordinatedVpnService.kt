package dev.connectx.vpn.service

import android.content.Intent
import android.net.ConnectivityManager
import android.net.VpnService
import android.util.Log
import dev.connectx.vpn.api.TunnelContract
import dev.connectx.vpn.nativebridge.NativeTunBridge
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

private object VpnLifecycleCoordinator {
    val executor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "connectx-vpn-lifecycle").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
    }
    val owner = SessionOwner<CoordinatedVpnService>()
}

/**
 * Android callbacks enqueue work without taking the service/resource monitor.
 * startForeground is immediate; all resource transitions, terminal results and
 * cleanup are serialized off the Looper. The old instance cannot stop a newer
 * start ID. A failed cleanup quarantines the coordinator until process restart.
 */
abstract class CoordinatedVpnService : VpnService() {
    private val consent = RevocationGuard()
    @Volatile private var destroyed = false
    @Volatile private var latestStartId = 0
    private var commandStartId = 0
    private var cleanupFailed = false
    private var healthCheckScheduled = false
    private var networkMonitor: UnderlyingNetworkMonitor? = null

    protected abstract fun showStartingNotification(intent: Intent?)
    protected abstract fun handleCommand(intent: Intent?)
    protected abstract fun rejectCommand(intent: Intent?, message: String)
    protected abstract fun stopSession(reason: String? = null)
    protected abstract fun destroySession()
    protected abstract fun ownsNativeSession(): Boolean

    final override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val request = intent?.let { Intent(it) }
        val action = request?.action
        val starting = action == null || action == TunnelContract.ACTION_START
        // Android requires foreground promotion promptly, even if an old
        // session is still draining on the lifecycle worker.
        if (starting) showStartingNotification(request)
        enqueueSession {
            // Drain the previous generation using its own Android start ID.
            if (starting && consent.isRevoked() && VpnLifecycleCoordinator.owner.owns(this)) {
                stopSession(TunnelContract.REVOKED_MESSAGE)
            }
            commandStartId = startId
            if (starting) {
                val owner = VpnLifecycleCoordinator.owner
                val orphanNative = !owner.owns(this) && NativeTunBridge.isAvailable() &&
                    runCatching { NativeTunBridge.hasSession() }.getOrDefault(true)
                if (cleanupFailed || orphanNative || !owner.acquire(this)) {
                    rejectCommand(request, "Другая VPN-сессия активна или очистка не завершена")
                    finishLifecycle()
                    return@enqueueSession
                }
                consent.begin()
                if (networkMonitor == null) {
                    try {
                        val connectivity = checkNotNull(getSystemService(ConnectivityManager::class.java))
                        val monitor = UnderlyingNetworkMonitor(connectivity, ::enqueueSession) {
                            if (VpnLifecycleCoordinator.owner.owns(this)) {
                                stopSession("Изменилась доступность сетей или маршрут. Запустите сессию заново.")
                            }
                        }
                        networkMonitor = monitor
                        monitor.start()
                    } catch (error: Exception) {
                        Log.e("ConnectXLifecycle", "Cannot monitor networks: ${error.javaClass.simpleName}")
                        rejectCommand(request, "Не удалось начать наблюдение за состоянием сети")
                        finishLifecycle()
                        return@enqueueSession
                    }
                }
            }
            handleCommand(request)
            if (VpnLifecycleCoordinator.owner.owns(this)) {
                scheduleHealthCheck()
            } else if (!starting) {
                // In particular, consume a stale stop that arrived immediately
                // after a terminal result without stopping a newer start ID.
                finishLifecycle()
            }
        }
        return START_NOT_STICKY
    }

    final override fun onRevoke() {
        // Binder never waits for the worker performing establish() or JNI setup.
        val ticket = consent.revoke() ?: return
        enqueueSession {
            if (consent.pending(ticket) && VpnLifecycleCoordinator.owner.owns(this)) {
                stopSession(TunnelContract.REVOKED_MESSAGE)
            }
        }
    }

    protected fun checkSessionAccess() {
        check(!destroyed && !consent.isRevoked()) { TunnelContract.REVOKED_MESSAGE }
    }

    protected fun reserveDelayedCompletion(): Boolean = consent.reserveCompletion()

    /** All terminal paths compete with Binder revocation at one point after cleanup. */
    protected fun sendSessionStatus(intent: Intent) {
        if (intent.getStringExtra(TunnelContract.EXTRA_STATUS) == TunnelContract.STATUS_STARTED) {
            if (!consent.isRevoked() && !destroyed) sendBroadcast(intent)
            return
        }
        if (!consent.finish()) {
            sendBroadcast(intent)
            return
        }
        // Never attach result data from an interrupted session.
        val message = if (cleanupFailed) {
            "Разрешение VPN отозвано. Не удалось завершить очистку. Перезапустите ConnectX."
        } else TunnelContract.REVOKED_MESSAGE
        sendBroadcast(Intent(TunnelContract.ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra(TunnelContract.EXTRA_SESSION_ID, intent.getLongExtra(TunnelContract.EXTRA_SESSION_ID, 0L))
            putExtra(TunnelContract.EXTRA_ENGINE_MODE, intent.getStringExtra(TunnelContract.EXTRA_ENGINE_MODE))
            putExtra(TunnelContract.EXTRA_STATUS, TunnelContract.STATUS_REVOKED)
            putExtra(TunnelContract.EXTRA_ERROR, message)
        })
    }

    final override fun onDestroy() {
        destroyed = true
        stopForeground(STOP_FOREGROUND_REMOVE)
        VpnLifecycleCoordinator.executor.execute {
            synchronized(this) {
                val owner = VpnLifecycleCoordinator.owner
                val unexpected = owner.owns(this)
                try {
                    closeNetworkMonitor()
                    destroySession()
                    if (unexpected) rejectCommand(null, "VPN-сервис завершён системой")
                } finally {
                    consent.finish()
                    owner.release(this, cleanupFailed)
                }
            }
        }
        super.onDestroy()
    }

    protected fun enqueueSession(action: () -> Unit) {
        VpnLifecycleCoordinator.executor.execute {
            synchronized(this) {
                if (!destroyed) {
                    try {
                        action()
                    } catch (error: Exception) {
                        // Do not strand ownership on an unexpected setup failure.
                        Log.e("ConnectXLifecycle", "Lifecycle command failed: ${error.javaClass.simpleName}")
                        cleanupFailed = true
                        try {
                            destroySession()
                        } finally {
                            rejectCommand(null, "Ошибка жизненного цикла VPN")
                            finishLifecycle()
                        }
                    }
                }
            }
        }
    }

    protected fun recordCleanup(error: Throwable?): Throwable? {
        if (error != null) cleanupFailed = true
        return error
    }

    protected fun isCurrentCommand(): Boolean = commandStartId == latestStartId

    /** Call only from the serialized worker, after resources have been closed. */
    protected fun finishLifecycle() {
        consent.finish()
        closeNetworkMonitor()
        VpnLifecycleCoordinator.owner.release(this, cleanupFailed)
        // stopSelfResult refuses a stale completion if Android has delivered a
        // newer onStartCommand. onDestroy removes the foreground notification.
        if (commandStartId != 0) stopSelfResult(commandStartId) else stopSelf()
    }

    private fun closeNetworkMonitor() {
        val monitor = networkMonitor
        networkMonitor = null
        runCatching { monitor?.close() }.onFailure { error ->
            Log.e("ConnectXLifecycle", "Network callback cleanup failed: ${error.javaClass.simpleName}")
            recordCleanup(error)
        }
    }

    private fun scheduleHealthCheck() {
        if (healthCheckScheduled) return
        healthCheckScheduled = true
        VpnLifecycleCoordinator.executor.schedule({
            synchronized(this) {
                healthCheckScheduled = false
                if (destroyed || !VpnLifecycleCoordinator.owner.owns(this)) return@synchronized
                val failed = ownsNativeSession() &&
                    runCatching { NativeTunBridge.terminalError() != null }.getOrDefault(true)
                if (failed) {
                    stopSession()
                } else {
                    scheduleHealthCheck()
                }
            }
        }, 200, TimeUnit.MILLISECONDS)
    }
}
