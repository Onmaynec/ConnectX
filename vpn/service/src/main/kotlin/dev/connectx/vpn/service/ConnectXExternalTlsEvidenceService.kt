package dev.connectx.vpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.connectx.strategy.api.ApplicationProtocol
import dev.connectx.strategy.api.ExternalTlsEvidenceTarget
import dev.connectx.strategy.api.HostnameValidationResult
import dev.connectx.strategy.api.NetworkProtocol
import dev.connectx.strategy.api.StrategyContext
import dev.connectx.strategy.api.StrategyEvaluationPolicy
import dev.connectx.strategy.api.StrategyEvaluationReport
import dev.connectx.strategy.api.StrategyFeatureGate
import dev.connectx.strategy.api.StrategyHealthEvaluator
import dev.connectx.strategy.api.StrategyHealthSample
import dev.connectx.strategy.api.StrategyPlan
import dev.connectx.strategy.api.StrategySampleFailure
import dev.connectx.strategy.api.StrategyScope
import dev.connectx.strategy.api.StrategySessionGate
import dev.connectx.strategy.api.StrategySessionGateState
import dev.connectx.strategy.api.TargetResolutionResult
import dev.connectx.strategy.api.TlsClientHelloCreationResult
import dev.connectx.strategy.api.TlsClientHelloFactory
import dev.connectx.strategy.api.TlsClientHelloSplitStrategy
import dev.connectx.strategy.api.TlsRecordKind
import dev.connectx.strategy.api.TlsRecordPrefixClassifier
import dev.connectx.strategy.api.TlsRecordPrefixResult
import dev.connectx.strategy.api.TransportProtocol
import dev.connectx.vpn.api.TunnelContract
import dev.connectx.vpn.nativebridge.NativeTunBridge
import dev.connectx.vpn.nativebridge.NativeTunSession
import dev.connectx.vpn.relay.DirectTcpRelay
import dev.connectx.vpn.relay.RelayStats
import dev.connectx.vpn.relay.RelayTarget
import dev.connectx.vpn.relay.ExactRelayTargetOverride
import dev.connectx.vpn.relay.SocketProtector
import dev.connectx.vpn.relay.Socks5Credentials
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.math.max

/**
 * Manual one-host TLS evidence probe for a restricted network.
 *
 * Only an exact TEST-NET socket enters the local TUN. The authenticated relay
 * rewrites that endpoint to one pinned destination and protects the outbound
 * socket through [VpnService.protect]. Production resolves one public IPv4
 * exactly once and always uses TCP/443. A debuggable APK may instead use an
 * explicit loopback responder for deterministic Android instrumentation.
 *
 * The service sends one locally generated ClientHello per phase and reads only
 * a five-byte TLS record header. It never sends HTTP or decrypts HTTPS content.
 */
class ConnectXExternalTlsEvidenceService : CoordinatedVpnService() {
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tunnelDescriptor: ParcelFileDescriptor? = null
    private var relay: DirectTcpRelay? = null
    private var relayCredentials: Socks5Credentials? = null
    private var nativeSession: NativeTunSession? = null

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var generation: Long = 0L

    @Volatile
    private var gateGeneration: Long? = null

    private var evidenceEpoch: Long = 0L
    private var evidenceThread: Thread? = null
    private var nativeVersion: String? = null
    private var evidenceFdBefore: Int? = null
    private var evidenceFdKindsBefore: String? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    private var requestSessionId: Long = 0L

    override fun handleCommand(intent: Intent?) {
        val requestedId = intent?.getLongExtra(TunnelContract.EXTRA_SESSION_ID, 0L) ?: 0L
        if (intent?.action == TunnelContract.ACTION_STOP) {
            if (requestedId != 0L && requestSessionId != 0L && requestedId != requestSessionId) {
                return
            }
            if (requestSessionId == 0L) requestSessionId = requestedId
        } else {
            requestSessionId = requestedId
        }
        when (intent?.action) {
            TunnelContract.ACTION_STOP -> stopEvidenceAndService()
            TunnelContract.ACTION_START, null -> startEvidence(
                EvidenceRequest(
                    rawHostname = intent
                        ?.getStringExtra(TunnelContract.EXTRA_EVIDENCE_HOSTNAME)
                        .orEmpty(),
                    testResolvedIpv4 = intent?.getStringExtra(
                        TunnelContract.EXTRA_EVIDENCE_TEST_RESOLVED_IPV4,
                    ),
                    testLoopbackPort = intent
                        ?.takeIf {
                            it.hasExtra(TunnelContract.EXTRA_EVIDENCE_TEST_LOOPBACK_PORT)
                        }
                        ?.getIntExtra(
                            TunnelContract.EXTRA_EVIDENCE_TEST_LOOPBACK_PORT,
                            -1,
                        ),
                ),
            )
        }
        return
    }

    override fun showStartingNotification(intent: Intent?) {
        promoteToForeground(intent?.getLongExtra(TunnelContract.EXTRA_SESSION_ID, 0L) ?: 0L)
    }

    override fun rejectCommand(intent: Intent?, message: String) {
        if (intent != null) requestSessionId = intent.getLongExtra(TunnelContract.EXTRA_SESSION_ID, 0L)
        publishStatus(status = TunnelContract.STATUS_ERROR, error = message)
    }

    override fun stopSession(reason: String?) = stopEvidenceAndService(reason)

    override fun destroySession() {
        closeResources()
    }

    override fun ownsNativeSession(): Boolean = nativeSession != null

    private fun startEvidence(request: EvidenceRequest) {
        if (hasActiveResources()) {
            if (gateGeneration != null) enterCooldownAfterFailure()
            val cleanupError = closeResources()
            if (cleanupError != null) {
                publishStatus(status = TunnelContract.STATUS_ERROR, error = "Не удалось остановить предыдущую сессию")
                finishLifecycle()
                return
            }
        }

        evidenceEpoch = PROCESS_EPOCH.incrementAndGet()
        val evidenceGeneration = generation + 1L
        generation = evidenceGeneration
        val thread = Thread(
            {
                val outcome = runCatching {
                    executeEvidence(
                        expectedGeneration = evidenceGeneration,
                        request = request,
                    )
                }
                enqueueSession {
                    completeEvidence(evidenceGeneration, outcome)
                }
            },
            "connectx-external-tls-evidence",
        ).apply { isDaemon = true }
        evidenceThread = thread
        thread.start()
    }

    private fun executeEvidence(
        expectedGeneration: Long,
        request: EvidenceRequest,
    ): ExternalTlsEvidenceResult {
        checkGeneration(expectedGeneration)

        val normalizedHostname = when (
            val validation = ExternalTlsEvidenceTarget.validateHostname(request.rawHostname)
        ) {
            is HostnameValidationResult.Valid -> validation.normalizedHostname
            is HostnameValidationResult.Rejected -> throw EvidenceInputException(
                "Hostname отклонён политикой безопасности: ${validation.reason.name}",
            )
        }
        val destination = resolveDestination(
            normalizedHostname = normalizedHostname,
            request = request,
        )
        val payload = when (
            val creation = TlsClientHelloFactory.create(normalizedHostname)
        ) {
            is TlsClientHelloCreationResult.Created -> creation.payload
            is TlsClientHelloCreationResult.Rejected -> throw EvidenceInputException(
                "TLS ClientHello не создан: ${creation.reason.name}",
            )
        }

        val strategy = TlsClientHelloSplitStrategy()
        val plan = strategy.plan(
            payload = payload,
            context = StrategyContext(
                transport = TransportProtocol.TCP,
                network = NetworkProtocol.IPV4,
                application = ApplicationProtocol.TLS,
                scope = StrategyScope.LAB_ONLY,
            ),
            featureGate = StrategyFeatureGate(
                globallyEnabled = true,
                enabledStrategies = setOf(strategy.descriptor.id),
            ),
        )
        check(plan is StrategyPlan.Segmented) {
            "Strategy planner отказался от локально созданного ClientHello: $plan"
        }
        check(payload.contentEquals(plan.reconstruct())) {
            "Strategy planner изменил reconstructed ClientHello"
        }

        synchronized(this) {
            checkGeneration(expectedGeneration)
            val preparedVersion = prepareNativeRuntime()
            nativeVersion = preparedVersion
            val fdBaseline = if (processFdLifecycleWarmed) currentFdSnapshot() else null
            evidenceFdBefore = fdBaseline?.total
            evidenceFdKindsBefore = fdBaseline?.summary()

            checkGeneration(expectedGeneration)
            beginSessionGate(expectedGeneration)
            val relayPort = startExactRelay(destination.relayTarget)
            checkSessionAccess()
            val tunnel = establishTestTunnel()
            tunnelDescriptor = tunnel
            checkSessionAccess()
            val version = startNativeSession(
                tunnel = tunnel,
                relayPort = relayPort,
            )
            nativeVersion = version

            checkSessionAccess()
            publishStatus(
                status = TunnelContract.STATUS_STARTED,
                nativeVersion = version,
                target = destination.displayTarget,
            )
        }

        Thread.sleep(ROUTE_SETTLE_MILLIS)
        checkEvidenceActive(expectedGeneration)

        val baseline = runPhaseSeries(
            expectedGeneration = expectedGeneration,
            payload = payload,
            segments = listOf(payload),
            writeGapMillis = 0L,
        )
        val strategyPhase = runPhaseSeries(
            expectedGeneration = expectedGeneration,
            payload = payload,
            segments = plan.segments,
            writeGapMillis = STRATEGY_WRITE_GAP_MILLIS,
        )
        val recovery = runPhaseSeries(
            expectedGeneration = expectedGeneration,
            payload = payload,
            segments = listOf(payload),
            writeGapMillis = 0L,
        )

        checkEvidenceActive(expectedGeneration)
        val report = StrategyHealthEvaluator(EVALUATION_POLICY).evaluate(
            strategyId = strategy.descriptor.id,
            baselineSamples = baseline.samples,
            strategySamples = strategyPhase.samples,
            recoverySamples = recovery.samples,
        )
        val gate = synchronized(this) {
            checkEvidenceActive(expectedGeneration)
            synchronized(GATE_LOCK) {
                processGate = processGate.complete(
                    report = report,
                    nowElapsedMillis = SystemClock.elapsedRealtime(),
                    policy = EVALUATION_POLICY,
                )
                processGate
            }.also { gateGeneration = null }
        }

        return ExternalTlsEvidenceResult(
            target = destination.displayTarget,
            report = report,
            gate = gate,
            segments = plan.segments.size,
            splitOffset = plan.splitOffset,
            baseline = baseline,
            strategy = strategyPhase,
            recovery = recovery,
        )
    }

    private fun resolveDestination(
        normalizedHostname: String,
        request: EvidenceRequest,
    ): EvidenceDestination {
        val testIpv4 = request.testResolvedIpv4
        val testPort = request.testLoopbackPort
        val hasTestOverride = testIpv4 != null || testPort != null
        if (hasTestOverride) {
            if (!isApplicationDebuggable()) {
                throw EvidenceInputException("Test-only evidence override запрещён в release APK")
            }
            if (testIpv4.isNullOrBlank() || testPort !in 1..65535) {
                throw EvidenceInputException("Test-only evidence override неполный")
            }
            val displayTarget = when (
                val result = ExternalTlsEvidenceTarget.bindResolvedIpv4Literal(
                    normalizedHostname = normalizedHostname,
                    ipv4Literal = testIpv4,
                )
            ) {
                is TargetResolutionResult.Valid -> result.target
                is TargetResolutionResult.Rejected -> throw EvidenceInputException(
                    "Test target отклонён политикой безопасности: ${result.reason.name}",
                )
            }
            return EvidenceDestination(
                displayTarget = displayTarget,
                relayTarget = RelayTarget(RELAY_HOST, testPort),
            )
        }

        val resolvedAddresses = try {
            InetAddress.getAllByName(normalizedHostname).toList()
        } catch (_: UnknownHostException) {
            throw EvidenceInputException("DNS не вернул адрес для указанного hostname")
        } catch (_: SecurityException) {
            throw EvidenceInputException("Системная DNS-проверка запрещена")
        }
        val displayTarget = when (
            val resolution = ExternalTlsEvidenceTarget.bindResolvedAddresses(
                normalizedHostname = normalizedHostname,
                addresses = resolvedAddresses,
            )
        ) {
            is TargetResolutionResult.Valid -> resolution.target
            is TargetResolutionResult.Rejected -> throw EvidenceInputException(
                "Resolved target отклонён политикой безопасности: ${resolution.reason.name}",
            )
        }
        return EvidenceDestination(
            displayTarget = displayTarget,
            relayTarget = RelayTarget(
                host = displayTarget.ipv4Address,
                port = displayTarget.port,
            ),
        )
    }

    private fun beginSessionGate(expectedGeneration: Long) {
        val now = SystemClock.elapsedRealtime()
        synchronized(GATE_LOCK) {
            processGate = processGate.begin(now)
        }
        gateGeneration = expectedGeneration
    }

    private fun startExactRelay(destination: RelayTarget): Int {
        val credentials = Socks5Credentials.random()
        val targetResolver = ExactRelayTargetOverride(
            source = RelayTarget(EVIDENCE_TEST_HOST, EVIDENCE_TEST_PORT),
            destination = destination,
        )
        val localRelay = DirectTcpRelay(
            socketProtector = SocketProtector { socket -> protect(socket) },
            credentials = credentials,
            targetResolver = targetResolver,
        )
        val relayPort = localRelay.start()
        check(relayPort in 1..65535) {
            "Локальный SOCKS5 relay не открыл порт"
        }
        relay = localRelay
        relayCredentials = credentials
        return relayPort
    }

    private fun establishTestTunnel(): ParcelFileDescriptor = Builder()
        .setSession("ConnectX TLS evidence")
        .setMtu(DEFAULT_MTU)
        .addAddress(LOCAL_TUN_ADDRESS, LOCAL_TUN_PREFIX)
        .addRoute(TunnelContract.TEST_ROUTE, TunnelContract.TEST_ROUTE_PREFIX)
        .setBlocking(false)
        .establish()
        ?: error("Android не создал локальный TUN-интерфейс")

    private fun prepareNativeRuntime(): String {
        check(NativeTunBridge.isAvailable()) {
            NativeTunBridge.loadError()
                ?: "Native bridge недоступен для ABI этого устройства"
        }
        return NativeTunBridge.version().getOrElse { error ->
            throw IllegalStateException("JNI version self-check завершился ошибкой", error)
        }
    }

    private fun startNativeSession(
        tunnel: ParcelFileDescriptor,
        relayPort: Int,
    ): String {
        val version = checkNotNull(nativeVersion) {
            "Native runtime не подготовлен до FD baseline"
        }
        val credentials = checkNotNull(relayCredentials) {
            "Relay credentials отсутствуют во время запуска native bridge"
        }
        val session = NativeTunSession()
        try {
            session.start(
                tunnel = tunnel,
                mtu = DEFAULT_MTU,
                relayHost = RELAY_HOST,
                relayPort = relayPort,
                relayUsername = credentials.username,
                relayPassword = credentials.password,
            )
            check(NativeTunBridge.isRunning()) {
                NativeTunBridge.lastError().ifBlank {
                    "Native bridge не подтвердил состояние running"
                }
            }
            nativeSession = session
        } catch (error: Throwable) {
            runCatching { session.close() }
            throw error
        }
        return version
    }

    private fun runPhaseSeries(
        expectedGeneration: Long,
        payload: ByteArray,
        segments: List<ByteArray>,
        writeGapMillis: Long,
    ): EvidencePhaseOutcome {
        val attempts = List(SAMPLES_PER_PHASE) {
            runSinglePhase(
                expectedGeneration = expectedGeneration,
                payload = payload,
                segments = segments,
                writeGapMillis = writeGapMillis,
            )
        }
        val successfulLatencies = attempts.mapNotNull { it.latencyMillis }.sorted()
        val recordKinds = attempts.mapNotNull { it.recordKind }.distinct()
        return EvidencePhaseOutcome(
            samples = attempts.flatMap { it.samples },
            latencyMillis = median(successfulLatencies),
            uploadedBytes = attempts.sumOf { it.uploadedBytes },
            downloadedBytes = attempts.sumOf { it.downloadedBytes },
            relayConnections = attempts.sumOf { it.relayConnections },
            recordKind = recordKinds.singleOrNull(),
            error = attempts.firstNotNullOfOrNull { it.error },
        )
    }

    private fun runSinglePhase(
        expectedGeneration: Long,
        payload: ByteArray,
        segments: List<ByteArray>,
        writeGapMillis: Long,
    ): EvidencePhaseOutcome {
        checkEvidenceActive(expectedGeneration)
        return try {
            val exchange = executeExchange(
                expectedGeneration = expectedGeneration,
                payload = payload,
                segments = segments,
                writeGapMillis = writeGapMillis,
            )
            EvidencePhaseOutcome(
                samples = listOf(StrategyHealthSample.Success(exchange.latencyMillis)),
                latencyMillis = exchange.latencyMillis,
                uploadedBytes = exchange.uploadedBytes,
                downloadedBytes = exchange.downloadedBytes,
                relayConnections = exchange.relayConnections,
                recordKind = exchange.recordKind,
            )
        } catch (error: Throwable) {
            EvidencePhaseOutcome(
                samples = listOf(StrategyHealthSample.Failure(classifyFailure(error))),
                error = safePhaseError(error),
            )
        }
    }

    private fun median(values: List<Long>): Long? {
        if (values.isEmpty()) return null
        val middle = values.size / 2
        return if (values.size % 2 == 1) {
            values[middle]
        } else {
            values[middle - 1] + ((values[middle] - values[middle - 1]) / 2L)
        }
    }

    private fun executeExchange(
        expectedGeneration: Long,
        payload: ByteArray,
        segments: List<ByteArray>,
        writeGapMillis: Long,
    ): EvidenceExchangeResult {
        require(segments.isNotEmpty()) { "Evidence exchange requires at least one segment" }
        require(segments.none { it.isEmpty() }) {
            "Evidence exchange segments must not be empty"
        }
        val reconstructed = ByteArray(segments.sumOf(ByteArray::size))
        var offset = 0
        segments.forEach { segment ->
            segment.copyInto(reconstructed, destinationOffset = offset)
            offset += segment.size
        }
        check(payload.contentEquals(reconstructed)) {
            "Evidence exchange segments changed ClientHello"
        }
        checkEvidenceActive(expectedGeneration)

        val localRelay = checkNotNull(relay) {
            "SOCKS5 relay отсутствует во время evidence phase"
        }
        val before = localRelay.stats()
        val socket = synchronized(this) {
            checkEvidenceActive(expectedGeneration)
            Socket().also { activeSocket = it }
        }
        val startedAt = SystemClock.elapsedRealtimeNanos()
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = PHASE_TIMEOUT_MILLIS
            socket.connect(
                InetSocketAddress(EVIDENCE_TEST_HOST, EVIDENCE_TEST_PORT),
                PHASE_TIMEOUT_MILLIS,
            )
            val output = socket.getOutputStream()
            segments.forEachIndexed { index, segment ->
                checkEvidenceActive(expectedGeneration)
                output.write(segment)
                output.flush()
                if (writeGapMillis > 0L && index + 1 < segments.size) {
                    Thread.sleep(writeGapMillis)
                }
            }

            val header = ByteArray(TlsRecordPrefixClassifier.HEADER_BYTES)
            DataInputStream(socket.getInputStream()).readFully(header)
            checkEvidenceActive(expectedGeneration)
            val classification = TlsRecordPrefixClassifier.classify(header)
            val accepted = classification as? TlsRecordPrefixResult.Accepted
                ?: throw InvalidTlsPrefixException(
                    "Target вернул недопустимый TLS record header: " +
                        (classification as TlsRecordPrefixResult.Rejected).reason.name,
                )

            val after = awaitRelayStats(
                expectedGeneration = expectedGeneration,
                before = before,
                uploadedBytes = payload.size.toLong(),
                downloadedBytes = header.size.toLong(),
            )
            return EvidenceExchangeResult(
                latencyMillis = elapsedMillisSince(startedAt),
                uploadedBytes = after.uploadedBytes - before.uploadedBytes,
                downloadedBytes = after.downloadedBytes - before.downloadedBytes,
                relayConnections = after.acceptedConnections - before.acceptedConnections,
                recordKind = accepted.kind,
            )
        } finally {
            synchronized(this) { if (activeSocket === socket) activeSocket = null }
            runCatching { socket.close() }
        }
    }

    private fun awaitRelayStats(
        expectedGeneration: Long,
        before: RelayStats,
        uploadedBytes: Long,
        downloadedBytes: Long,
    ): RelayStats {
        val localRelay = checkNotNull(relay) {
            "SOCKS5 relay отсутствует во время evidence phase"
        }
        val deadline = SystemClock.elapsedRealtime() + STATS_TIMEOUT_MILLIS
        var stats = localRelay.stats()
        while (
            (
                stats.acceptedConnections < before.acceptedConnections + 1L ||
                    stats.uploadedBytes < before.uploadedBytes + uploadedBytes ||
                    stats.downloadedBytes < before.downloadedBytes + downloadedBytes
                ) &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            checkEvidenceActive(expectedGeneration)
            Thread.sleep(STATS_POLL_MILLIS)
            stats = localRelay.stats()
        }
        checkEvidenceActive(expectedGeneration)
        check(stats.acceptedConnections >= before.acceptedConnections + 1L) {
            "Relay не подтвердил отдельное evidence соединение"
        }
        check(stats.uploadedBytes >= before.uploadedBytes + uploadedBytes) {
            "Relay не подтвердил отправленный ClientHello"
        }
        check(stats.downloadedBytes >= before.downloadedBytes + downloadedBytes) {
            "Relay не подтвердил TLS record header"
        }
        return stats
    }

    private fun checkGeneration(expectedGeneration: Long) {
        checkSessionAccess()
        check(expectedGeneration == generation) {
            "External TLS evidence была отменена"
        }
    }

    private fun checkEvidenceActive(expectedGeneration: Long) {
        checkGeneration(expectedGeneration)
        check(NativeTunBridge.isRunning()) {
            "Native bridge остановился во время external TLS evidence"
        }
    }

    private fun classifyFailure(error: Throwable): StrategySampleFailure = when (error) {
        is InvalidTlsPrefixException -> StrategySampleFailure.PAYLOAD_MISMATCH
        is SocketTimeoutException -> StrategySampleFailure.TIMEOUT
        is IOException -> StrategySampleFailure.CONNECTION_FAILED
        is IllegalArgumentException -> StrategySampleFailure.STRATEGY_REFUSED
        is InterruptedException -> StrategySampleFailure.CANCELLED
        is IllegalStateException -> {
            if (error.message?.contains("отменена") == true) {
                StrategySampleFailure.CANCELLED
            } else {
                StrategySampleFailure.INTERNAL_ERROR
            }
        }
        else -> StrategySampleFailure.INTERNAL_ERROR
    }

    private fun safePhaseError(error: Throwable): String = when (error) {
        is SocketTimeoutException -> "TIMEOUT"
        is InvalidTlsPrefixException -> "INVALID_TLS_PREFIX"
        is IOException -> "CONNECTION_FAILED"
        is InterruptedException -> "CANCELLED"
        else -> error::class.java.simpleName
    }

    @Synchronized
    private fun completeEvidence(
        evidenceGeneration: Long,
        outcome: Result<ExternalTlsEvidenceResult>,
    ) {
        if (evidenceGeneration != generation) return

        val completedVersion = nativeVersion
        val completedRequestId = requestSessionId
        val completedEpoch = evidenceEpoch
        val completedFdBefore = evidenceFdBefore
        val completedFdKindsBefore = evidenceFdKindsBefore
        val shouldCooldown = gateGeneration == evidenceGeneration
        val cleanupError = closeResources()
        val result = outcome.getOrNull()
        if (result != null && cleanupError == null && reserveDelayedCompletion()) {
            val statusContext = applicationContext
            finishLifecycle()
            mainHandler.postDelayed(
                {
                    if (PROCESS_EPOCH.get() != completedEpoch) return@postDelayed
                    awaitStablePostTeardownFdSnapshot(
                        epoch = completedEpoch,
                        previous = null,
                        attemptsRemaining = POST_TEARDOWN_FD_MAX_ATTEMPTS,
                    ) { completedFdSnapshotAfter ->
                        if (PROCESS_EPOCH.get() != completedEpoch) return@awaitStablePostTeardownFdSnapshot
                        val completedFdAfter = completedFdSnapshotAfter?.total
                        Log.i(
                            FD_LOG_TAG,
                            "generation=$evidenceGeneration warmed=$processFdLifecycleWarmed " +
                                "before=${completedFdKindsBefore ?: "UNKNOWN"} " +
                                "after=${completedFdSnapshotAfter?.summary() ?: "UNKNOWN"}",
                        )
                        if (completedFdAfter != null) {
                            processFdLifecycleWarmed = true
                        }
                        publishStatus(
                            status = TunnelContract.STATUS_EXTERNAL_TLS_EVIDENCE_COMPLETED,
                            nativeVersion = completedVersion,
                            target = result.target,
                            result = result,
                            fdBefore = completedFdBefore,
                            fdAfter = completedFdAfter,
                            context = statusContext,
                            sessionId = completedRequestId,
                        )
                    }
                },
                POST_TEARDOWN_FD_POLL_MILLIS,
            )
            return
        }

        if (shouldCooldown) enterCooldownAfterFailure()
        gateGeneration = null
        val primary = outcome.exceptionOrNull()
            ?: IllegalStateException(
                "External TLS evidence завершена, но ресурсы закрылись с ошибкой",
            )
        publishStatus(
            status = TunnelContract.STATUS_ERROR,
            nativeVersion = completedVersion,
            error = buildFailureMessage(primary, cleanupError),
        )
        finishLifecycle()
    }

    private fun stopEvidenceAndService(reason: String? = null) {
        PROCESS_EPOCH.compareAndSet(evidenceEpoch, evidenceEpoch + 1L)
        if (gateGeneration != null) enterCooldownAfterFailure()
        gateGeneration = null
        val cleanupError = closeResources()
        if (cleanupError == null && reason == null) {
            publishStatus(status = TunnelContract.STATUS_STOPPED)
        } else {
            publishStatus(
                status = TunnelContract.STATUS_ERROR,
                error = listOfNotNull(reason, cleanupError?.let { "Ресурсы остановлены с ошибкой: ${it.message ?: it::class.java.simpleName}" }).joinToString("; "),
            )
        }
        finishLifecycle()
    }

    private fun enterCooldownAfterFailure() {
        val now = SystemClock.elapsedRealtime()
        synchronized(GATE_LOCK) {
            processGate = when (processGate.state) {
                StrategySessionGateState.EVALUATING ->
                    processGate.abort(now, EVALUATION_POLICY)
                StrategySessionGateState.LAB_APPROVED ->
                    processGate
                        .resetApprovedSession()
                        .begin(now)
                        .abort(now, EVALUATION_POLICY)
                StrategySessionGateState.READY -> processGate
                StrategySessionGateState.COOLDOWN,
                StrategySessionGateState.DISABLED,
                -> processGate
            }
        }
    }

    private fun closeResources(): Throwable? {
        val terminalError = if (nativeSession != null) {
            runCatching { NativeTunBridge.terminalError() }.getOrNull()
                ?.let { IllegalStateException(it) }
        } else null
        var firstError: Throwable? = null
        generation += 1L

        val socket = activeSocket
        activeSocket = null
        runCatching { socket?.close() }
            .onFailure { error -> firstError = error }

        val thread = evidenceThread
        evidenceThread = null
        runCatching { thread?.interrupt() }
            .onFailure { error -> if (firstError == null) firstError = error }

        val session = nativeSession
        nativeSession = null
        runCatching { session?.close() }
            .onFailure { error -> if (firstError == null) firstError = error }

        val descriptor = tunnelDescriptor
        tunnelDescriptor = null
        runCatching { descriptor?.close() }
            .onFailure { error -> if (firstError == null) firstError = error }

        val localRelay = relay
        relay = null
        runCatching { localRelay?.close() }
            .onFailure { error -> if (firstError == null) firstError = error }

        relayCredentials = null
        nativeVersion = null
        evidenceFdBefore = null
        evidenceFdKindsBefore = null
        return recordCleanup(firstError) ?: terminalError
    }

    private fun awaitStablePostTeardownFdSnapshot(
        epoch: Long,
        previous: FdSnapshot?,
        attemptsRemaining: Int,
        completion: (FdSnapshot?) -> Unit,
    ) {
        if (PROCESS_EPOCH.get() != epoch) return
        val current = currentFdSnapshot()
        if (attemptsRemaining <= 1 || (current != null && current == previous)) {
            completion(current)
            return
        }
        mainHandler.postDelayed(
            {
                awaitStablePostTeardownFdSnapshot(
                    epoch = epoch,
                    previous = current,
                    attemptsRemaining = attemptsRemaining - 1,
                    completion = completion,
                )
            },
            POST_TEARDOWN_FD_POLL_MILLIS,
        )
    }

    private fun currentFdSnapshot(): FdSnapshot? = runCatching {
        val directory = File("/proc/self/fd")
        val entries = directory.listFiles() ?: return@runCatching null
        var sockets = 0
        var pipes = 0
        var anonInodes = 0
        var devices = 0
        var files = 0
        var other = 0
        entries.forEach { entry ->
            val target = runCatching { Os.readlink(entry.absolutePath) }.getOrNull()
            when {
                target == null -> other += 1
                target.startsWith("socket:") -> sockets += 1
                target.startsWith("pipe:") -> pipes += 1
                target.startsWith("anon_inode:") -> anonInodes += 1
                target.startsWith("/dev/") -> devices += 1
                target.startsWith("/") -> files += 1
                else -> other += 1
            }
        }
        FdSnapshot(
            total = entries.size,
            sockets = sockets,
            pipes = pipes,
            anonInodes = anonInodes,
            devices = devices,
            files = files,
            other = other,
        )
    }.getOrNull()

    private fun hasActiveResources(): Boolean =
        evidenceThread != null ||
            tunnelDescriptor != null ||
            relay != null ||
            nativeSession != null ||
            activeSocket != null

    private fun publishStatus(
        status: String,
        error: String? = null,
        nativeVersion: String? = null,
        target: ExternalTlsEvidenceTarget? = null,
        result: ExternalTlsEvidenceResult? = null,
        fdBefore: Int? = null,
        fdAfter: Int? = null,
        context: Context = this,
        sessionId: Long = requestSessionId,
    ) {
        val intent = Intent(TunnelContract.ACTION_STATUS).apply {
            setPackage(context.packageName)
            putExtra(TunnelContract.EXTRA_STATUS, status)
            putExtra(TunnelContract.EXTRA_SESSION_ID, sessionId)
            putExtra(
                TunnelContract.EXTRA_ENGINE_MODE,
                TunnelContract.MODE_NATIVE_EXTERNAL_TLS_EVIDENCE,
            )
            putExtra(TunnelContract.EXTRA_NATIVE_ABI, currentAbi())
            nativeVersion?.let { putExtra(TunnelContract.EXTRA_NATIVE_VERSION, it) }
            error?.let { putExtra(TunnelContract.EXTRA_ERROR, it) }
            fdBefore?.let { putExtra(TunnelContract.EXTRA_EVIDENCE_FD_BEFORE, it) }
            fdAfter?.let { putExtra(TunnelContract.EXTRA_EVIDENCE_FD_AFTER, it) }
            if (fdBefore != null && fdAfter != null) {
                putExtra(TunnelContract.EXTRA_EVIDENCE_FD_DELTA, fdAfter - fdBefore)
            }
            target?.let { evidenceTarget ->
                putExtra(TunnelContract.EXTRA_EVIDENCE_HOSTNAME, evidenceTarget.hostname)
                putExtra(
                    TunnelContract.EXTRA_EVIDENCE_RESOLVED_IPV4,
                    evidenceTarget.ipv4Address,
                )
                putExtra(TunnelContract.EXTRA_EVIDENCE_TARGET_PORT, evidenceTarget.port)
            }
            result?.let { evidence ->
                val report = evidence.report
                putExtra(TunnelContract.EXTRA_STRATEGY_ID, report.strategyId.value)
                putExtra(TunnelContract.EXTRA_STRATEGY_SEGMENTS, evidence.segments)
                putExtra(TunnelContract.EXTRA_STRATEGY_SPLIT_OFFSET, evidence.splitOffset)
                putExtra(TunnelContract.EXTRA_STRATEGY_DECISION, report.decision.name)
                putExtra(TunnelContract.EXTRA_STRATEGY_REASON, report.reason.name)
                putExtra(
                    TunnelContract.EXTRA_STRATEGY_BASELINE_LATENCY_MILLIS,
                    evidence.baseline.latencyMillis ?: -1L,
                )
                putExtra(
                    TunnelContract.EXTRA_STRATEGY_LATENCY_MILLIS,
                    evidence.strategy.latencyMillis ?: -1L,
                )
                putExtra(
                    TunnelContract.EXTRA_STRATEGY_RECOVERY_LATENCY_MILLIS,
                    evidence.recovery.latencyMillis ?: -1L,
                )
                putExtra(
                    TunnelContract.EXTRA_STRATEGY_LATENCY_DELTA_MILLIS,
                    report.latencyDeltaMillis ?: Long.MIN_VALUE,
                )
                putExtra(
                    TunnelContract.EXTRA_STRATEGY_ALLOWED_LATENCY_MILLIS,
                    report.allowedStrategyLatencyMillis ?: -1L,
                )
                putExtra(
                    TunnelContract.EXTRA_STRATEGY_BASELINE_FAILURE,
                    evidence.baseline.failureName,
                )
                putExtra(
                    TunnelContract.EXTRA_STRATEGY_PHASE_FAILURE,
                    evidence.strategy.failureName,
                )
                putExtra(
                    TunnelContract.EXTRA_STRATEGY_RECOVERY_FAILURE,
                    evidence.recovery.failureName,
                )
                putExtra(
                    TunnelContract.EXTRA_EVIDENCE_BASELINE_SUCCESSES,
                    evidence.baseline.successes,
                )
                putExtra(
                    TunnelContract.EXTRA_EVIDENCE_BASELINE_FAILURES,
                    evidence.baseline.failures,
                )
                putExtra(
                    TunnelContract.EXTRA_EVIDENCE_STRATEGY_SUCCESSES,
                    evidence.strategy.successes,
                )
                putExtra(
                    TunnelContract.EXTRA_EVIDENCE_STRATEGY_FAILURES,
                    evidence.strategy.failures,
                )
                putExtra(
                    TunnelContract.EXTRA_EVIDENCE_RECOVERY_SUCCESSES,
                    evidence.recovery.successes,
                )
                putExtra(
                    TunnelContract.EXTRA_EVIDENCE_RECOVERY_FAILURES,
                    evidence.recovery.failures,
                )
                putExtra(
                    TunnelContract.EXTRA_EVIDENCE_BASELINE_RECORD_KIND,
                    evidence.baseline.recordKind?.name,
                )
                putExtra(
                    TunnelContract.EXTRA_EVIDENCE_STRATEGY_RECORD_KIND,
                    evidence.strategy.recordKind?.name,
                )
                putExtra(
                    TunnelContract.EXTRA_EVIDENCE_RECOVERY_RECORD_KIND,
                    evidence.recovery.recordKind?.name,
                )
                putExtra(
                    TunnelContract.EXTRA_PROBE_UPLOADED_BYTES,
                    evidence.totalUploadedBytes,
                )
                putExtra(
                    TunnelContract.EXTRA_PROBE_DOWNLOADED_BYTES,
                    evidence.totalDownloadedBytes,
                )
                putExtra(
                    TunnelContract.EXTRA_PROBE_RELAY_CONNECTIONS,
                    evidence.totalRelayConnections,
                )
                putExtra(
                    TunnelContract.EXTRA_STRATEGY_GATE_STATE,
                    evidence.gate.state.name,
                )
                putExtra(
                    TunnelContract.EXTRA_STRATEGY_COOLDOWN_UNTIL_MILLIS,
                    evidence.gate.cooldownUntilElapsedMillis ?: -1L,
                )
            }
        }
        // A delayed report has already claimed completion for its old epoch.
        if (status == TunnelContract.STATUS_EXTERNAL_TLS_EVIDENCE_COMPLETED) {
            context.sendBroadcast(intent)
        } else {
            sendSessionStatus(intent)
        }
    }

    private fun promoteToForeground(sessionId: Long) {
        val notification = buildNotification(sessionId)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(sessionId: Long): Notification {
        val stopIntent = Intent(this, ConnectXExternalTlsEvidenceService::class.java).apply {
            action = TunnelContract.ACTION_STOP
            putExtra(TunnelContract.EXTRA_SESSION_ID, sessionId)
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("ConnectX")
            .setContentText("Внешняя TLS-проверка · один host · TCP/443")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Выключить", stopPendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "TLS Evidence Lab ConnectX",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Ручная проверка одного публичного TLS hostname через TEST-NET TUN"
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun isApplicationDebuggable(): Boolean =
        applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    private fun elapsedMillisSince(startedAtNanos: Long): Long = max(
        1L,
        (SystemClock.elapsedRealtimeNanos() - startedAtNanos) / NANOS_PER_MILLISECOND,
    )

    private fun buildFailureMessage(primary: Throwable, cleanup: Throwable?): String {
        val primaryMessage = primary.message ?: primary::class.java.simpleName
        return if (cleanup == null) {
            primaryMessage
        } else {
            "$primaryMessage; ошибка очистки: ${cleanup.message ?: cleanup::class.java.simpleName}"
        }
    }

    private fun currentAbi(): String = Build.SUPPORTED_ABIS.firstOrNull() ?: Build.CPU_ABI

    private data class FdSnapshot(
        val total: Int,
        val sockets: Int,
        val pipes: Int,
        val anonInodes: Int,
        val devices: Int,
        val files: Int,
        val other: Int,
    ) {
        fun summary(): String =
            "total=$total,socket=$sockets,pipe=$pipes,anon=$anonInodes," +
                "device=$devices,file=$files,other=$other"
    }

    private data class EvidenceRequest(
        val rawHostname: String,
        val testResolvedIpv4: String?,
        val testLoopbackPort: Int?,
    )

    private data class EvidenceDestination(
        val displayTarget: ExternalTlsEvidenceTarget,
        val relayTarget: RelayTarget,
    )

    private data class EvidenceExchangeResult(
        val latencyMillis: Long,
        val uploadedBytes: Long,
        val downloadedBytes: Long,
        val relayConnections: Long,
        val recordKind: TlsRecordKind,
    )

    private data class EvidencePhaseOutcome(
        val samples: List<StrategyHealthSample>,
        val latencyMillis: Long? = null,
        val uploadedBytes: Long = 0L,
        val downloadedBytes: Long = 0L,
        val relayConnections: Long = 0L,
        val recordKind: TlsRecordKind? = null,
        val error: String? = null,
    ) {
        val successes: Int
            get() = samples.count { it is StrategyHealthSample.Success }
        val failures: Int
            get() = samples.count { it is StrategyHealthSample.Failure }
        val failureName: String?
            get() = samples
                .filterIsInstance<StrategyHealthSample.Failure>()
                .groupingBy { it.reason }
                .eachCount()
                .maxByOrNull { it.value }
                ?.key
                ?.name
    }

    private data class ExternalTlsEvidenceResult(
        val target: ExternalTlsEvidenceTarget,
        val report: StrategyEvaluationReport,
        val gate: StrategySessionGate,
        val segments: Int,
        val splitOffset: Int,
        val baseline: EvidencePhaseOutcome,
        val strategy: EvidencePhaseOutcome,
        val recovery: EvidencePhaseOutcome,
    ) {
        val totalUploadedBytes: Long
            get() = baseline.uploadedBytes + strategy.uploadedBytes + recovery.uploadedBytes
        val totalDownloadedBytes: Long
            get() = baseline.downloadedBytes + strategy.downloadedBytes + recovery.downloadedBytes
        val totalRelayConnections: Long
            get() = baseline.relayConnections + strategy.relayConnections + recovery.relayConnections
    }

    private class EvidenceInputException(message: String) : IOException(message)
    private class InvalidTlsPrefixException(message: String) : IOException(message)

    private companion object {
        val GATE_LOCK = Any()
        val PROCESS_EPOCH = java.util.concurrent.atomic.AtomicLong(0L)

        @Volatile
        var processGate = StrategySessionGate()

        @Volatile
        var processFdLifecycleWarmed = false

        val EVALUATION_POLICY = StrategyEvaluationPolicy(
            requiredSuccessesPerPhase = 2,
            maxFailuresPerPhase = 1,
            maxLatencyRegressionPercent = 50,
            maxAbsoluteLatencyRegressionMillis = 250L,
            cooldownMillis = 60_000L,
            allowRestrictedBaseline = true,
        )

        const val NOTIFICATION_CHANNEL_ID = "connectx_external_tls_evidence"
        const val NOTIFICATION_ID = 1007
        const val STOP_REQUEST_CODE = 1008
        const val DEFAULT_MTU = 1500
        const val LOCAL_TUN_ADDRESS = "10.222.0.2"
        const val LOCAL_TUN_PREFIX = 32
        const val RELAY_HOST = "127.0.0.1"
        const val EVIDENCE_TEST_HOST = "192.0.2.1"
        const val EVIDENCE_TEST_PORT = 18_445
        const val SAMPLES_PER_PHASE = 3
        const val FD_LOG_TAG = "ConnectX-FD"
        const val POST_TEARDOWN_FD_POLL_MILLIS = 100L
        const val POST_TEARDOWN_FD_MAX_ATTEMPTS = 8
        const val PHASE_TIMEOUT_MILLIS = 6_000
        const val ROUTE_SETTLE_MILLIS = 300L
        const val STRATEGY_WRITE_GAP_MILLIS = 25L
        const val STATS_TIMEOUT_MILLIS = 1_500L
        const val STATS_POLL_MILLIS = 10L
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
