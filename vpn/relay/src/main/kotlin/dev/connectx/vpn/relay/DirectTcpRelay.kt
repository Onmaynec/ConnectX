package dev.connectx.vpn.relay

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Authenticated local SOCKS5 endpoint that opens direct protected sockets.
 *
 * TCP CONNECT requires an explicit resolver. UDP ASSOCIATE is disabled unless both an
 * explicit [DatagramSocketProtector] and an allow-listed [UdpRelayTargetResolver]
 * are supplied by the caller.
 */
class DirectTcpRelay(
    private val socketProtector: SocketProtector,
    private val credentials: Socks5Credentials,
    private val targetResolver: RelayTargetResolver = RelayTargetResolver.DENY_ALL,
    private val datagramSocketProtector: DatagramSocketProtector? = null,
    private val udpTargetResolver: UdpRelayTargetResolver? = null,
    private val connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MILLIS,
    private val maxConcurrentConnections: Int = DEFAULT_MAX_CONNECTIONS,
    private val tcpIdleTimeoutMillis: Long = DEFAULT_TCP_IDLE_TIMEOUT_MILLIS,
    private val tcpWriteTimeoutMillis: Long = DEFAULT_TCP_WRITE_TIMEOUT_MILLIS,
    private val handshakeTimeoutMillis: Int = DEFAULT_HANDSHAKE_TIMEOUT_MILLIS,
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val connectionSlots = Semaphore(maxConcurrentConnections, true)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeDatagramSockets = ConcurrentHashMap.newKeySet<DatagramSocket>()
    private val activeWorkers = ConcurrentHashMap.newKeySet<Thread>()
    private val serverSocketReference = AtomicReference<ServerSocket?>(null)
    private val acceptThreadReference = AtomicReference<Thread?>(null)

    private val activeConnectionCount = AtomicLong(0)
    private val acceptedConnectionCount = AtomicLong(0)
    private val failedConnectionCount = AtomicLong(0)
    private val rejectedConnectionCount = AtomicLong(0)
    private val tcpIdleTimeoutCount = AtomicLong(0)
    private val tcpWriteTimeoutCount = AtomicLong(0)
    private val tcpIoFailureCount = AtomicLong(0)
    private val uploadedByteCount = AtomicLong(0)
    private val downloadedByteCount = AtomicLong(0)
    private val udpAssociationCount = AtomicLong(0)
    private val udpDatagramCount = AtomicLong(0)
    private val udpUploadedByteCount = AtomicLong(0)
    private val udpDownloadedByteCount = AtomicLong(0)

    @Volatile
    private var listeningPort: Int = 0

    init {
        require(maxConcurrentConnections in 1..256)
        require(connectTimeoutMillis in 1..120_000)
        require(tcpIdleTimeoutMillis in 1..3_600_000)
        require(tcpWriteTimeoutMillis in 1..300_000)
        require(handshakeTimeoutMillis in 1..120_000)
        require(
            (datagramSocketProtector == null) == (udpTargetResolver == null),
        ) {
            "UDP protector and target resolver must be supplied together"
        }
    }

    @Synchronized
    fun start(): Int {
        if (running.get()) return listeningPort

        check(activeWorkers.isEmpty()) {
            "Relay cannot restart while previous workers are still active"
        }

        val serverSocket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName(LOOPBACK_HOST), 0), maxConcurrentConnections)
        }

        serverSocketReference.set(serverSocket)
        listeningPort = serverSocket.localPort
        running.set(true)

        val acceptThread = daemonThread("connectx-relay-accept") {
            acceptLoop(serverSocket)
        }
        acceptThreadReference.set(acceptThread)
        acceptThread.start()

        return listeningPort
    }

    fun stats(): RelayStats = RelayStats(
        listeningPort = listeningPort,
        activeConnections = activeConnectionCount.get(),
        acceptedConnections = acceptedConnectionCount.get(),
        failedConnections = failedConnectionCount.get(),
        uploadedBytes = uploadedByteCount.get(),
        downloadedBytes = downloadedByteCount.get(),
        udpAssociations = udpAssociationCount.get(),
        udpDatagrams = udpDatagramCount.get(),
        udpUploadedBytes = udpUploadedByteCount.get(),
        udpDownloadedBytes = udpDownloadedByteCount.get(),
        rejectedConnections = rejectedConnectionCount.get(),
        tcpIdleTimeouts = tcpIdleTimeoutCount.get(),
        tcpWriteTimeouts = tcpWriteTimeoutCount.get(),
        tcpIoFailures = tcpIoFailureCount.get(),
    )

    internal fun activeWorkerCountForTest(): Int = activeWorkers.size

    override fun close() {
        stop()
    }

    @Synchronized
    fun stop() {
        val wasRunning = running.getAndSet(false)
        if (!wasRunning && activeWorkers.isEmpty()) return

        serverSocketReference.getAndSet(null).closeQuietly()
        activeSockets.toList().forEach { socket -> socket.closeQuietly() }
        activeDatagramSockets.toList().forEach { socket -> socket.closeQuietly() }

        acceptThreadReference.getAndSet(null)?.interrupt()
        awaitWorkerShutdown()

        activeSockets.clear()
        activeDatagramSockets.clear()
        listeningPort = 0
    }

    private fun awaitWorkerShutdown() {
        val currentThread = Thread.currentThread()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
            STOP_WORKERS_TIMEOUT_MILLIS,
        )

        while (System.nanoTime() < deadline) {
            val workers = activeWorkers.filter { worker -> worker !== currentThread }
            if (workers.isEmpty()) return

            workers.forEach { worker ->
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0L) return@forEach
                val joinMillis = TimeUnit.NANOSECONDS
                    .toMillis(remainingNanos)
                    .coerceAtLeast(1L)
                    .coerceAtMost(STOP_JOIN_SLICE_MILLIS)
                worker.join(joinMillis)
            }
        }

        val remainingWorkers = activeWorkers
            .filter { worker -> worker !== currentThread }
            .map(Thread::getName)
            .sorted()
        check(remainingWorkers.isEmpty()) {
            "Relay workers did not stop within ${STOP_WORKERS_TIMEOUT_MILLIS}ms: " +
                remainingWorkers.joinToString()
        }
    }

    private fun acceptLoop(serverSocket: ServerSocket) {
        while (running.get()) {
            val client = try {
                serverSocket.accept()
            } catch (error: SocketException) {
                if (running.get()) failedConnectionCount.incrementAndGet()
                break
            } catch (_: IOException) {
                failedConnectionCount.incrementAndGet()
                continue
            }

            if (!connectionSlots.tryAcquire()) {
                failedConnectionCount.incrementAndGet()
                rejectedConnectionCount.incrementAndGet()
                client.closeQuietly()
                continue
            }

            acceptedConnectionCount.incrementAndGet()
            activeConnectionCount.incrementAndGet()
            activeSockets += client
            if (!running.get()) {
                activeSockets -= client
                client.closeQuietly()
                activeConnectionCount.decrementAndGet()
                connectionSlots.release()
                break
            }

            daemonThread("connectx-relay-client") {
                try {
                    handleClient(client)
                } catch (_: IOException) {
                    if (running.get()) failedConnectionCount.incrementAndGet()
                } finally {
                    activeSockets -= client
                    client.closeQuietly()
                    activeConnectionCount.decrementAndGet()
                    connectionSlots.release()
                }
            }.start()
        }
    }

    private fun handleClient(client: Socket) {
        client.tcpNoDelay = true
        client.soTimeout = handshakeTimeoutMillis

        val handshake = HandshakeDeadlineInputStream(client, handshakeTimeoutMillis)
        val input = DataInputStream(handshake)
        val output = DataOutputStream(client.getOutputStream())
        var requestAccepted = false

        try {
            Socks5Protocol.authenticateClient(
                input = input,
                output = output,
                credentials = credentials,
            )
            val request = Socks5Protocol.readRequest(input)
            handshake.finish()
            requestAccepted = true

            when (request.command) {
                Socks5Protocol.COMMAND_CONNECT -> handleTcpConnect(
                    client = client,
                    output = output,
                    request = request,
                )

                Socks5Protocol.COMMAND_UDP_ASSOCIATE -> handleUdpAssociation(
                    client = client,
                    input = input,
                    output = output,
                )

                else -> throw UnsupportedCommandException(request.command)
            }
        } catch (error: UnsupportedCommandException) {
            failedConnectionCount.incrementAndGet()
            Socks5Protocol.writeReplySafely(
                output = output,
                replyCode = Socks5Protocol.REPLY_COMMAND_NOT_SUPPORTED,
            )
        } catch (error: UnsupportedAddressTypeException) {
            failedConnectionCount.incrementAndGet()
            Socks5Protocol.writeReplySafely(
                output = output,
                replyCode = Socks5Protocol.REPLY_ADDRESS_TYPE_NOT_SUPPORTED,
            )
        } catch (_: IOException) {
            failedConnectionCount.incrementAndGet()
            if (requestAccepted) {
                Socks5Protocol.writeReplySafely(
                    output = output,
                    replyCode = Socks5Protocol.REPLY_GENERAL_FAILURE,
                )
            }
        }
    }

    private fun handleTcpConnect(
        client: Socket,
        output: DataOutputStream,
        request: Socks5Request,
    ) {
        val target = try {
            targetResolver.resolve(request.host, request.port)
        } catch (error: RuntimeException) {
            throw IOException("Relay target resolver rejected the request", error)
        }

        val outbound = Socket()
        activeSockets += outbound
        try {
            if (!running.get()) throw IOException("Relay stopped")
            outbound.tcpNoDelay = true
            if (!socketProtector.protect(outbound)) {
                throw IOException("Android не защитил исходящий TCP socket от возврата в TUN")
            }

            if (!running.get()) throw IOException("Relay stopped")
            outbound.connect(
                InetSocketAddress(target.host, target.port),
                connectTimeoutMillis,
            )

            client.soTimeout = 0
            outbound.soTimeout = 0
            Socks5Protocol.writeReply(output, Socks5Protocol.REPLY_SUCCEEDED)
            relayBidirectionally(client, outbound)
        } finally {
            activeSockets -= outbound
            outbound.closeQuietly()
        }
    }

    private fun handleUdpAssociation(
        client: Socket,
        input: DataInputStream,
        output: DataOutputStream,
    ) {
        val protector = datagramSocketProtector
            ?: throw UnsupportedCommandException(Socks5Protocol.COMMAND_UDP_ASSOCIATE)
        val resolver = udpTargetResolver
            ?: throw UnsupportedCommandException(Socks5Protocol.COMMAND_UDP_ASSOCIATE)

        val associationSocket = DatagramSocket(null)
        val outboundSocket = try {
            DatagramSocket(null)
        } catch (error: Exception) {
            associationSocket.closeQuietly()
            throw error
        }
        activeDatagramSockets += associationSocket
        activeDatagramSockets += outboundSocket

        val controlClosed = AtomicBoolean(false)
        try {
            if (!running.get()) throw IOException("Relay stopped")
            associationSocket.reuseAddress = true
            associationSocket.bind(
                InetSocketAddress(InetAddress.getByName(LOOPBACK_HOST), 0),
            )
            associationSocket.soTimeout = UDP_ASSOCIATION_POLL_MILLIS

            outboundSocket.reuseAddress = true
            outboundSocket.bind(
                InetSocketAddress(InetAddress.getByName(LOOPBACK_HOST), 0),
            )
            if (!protector.protect(outboundSocket)) {
                throw IOException("Android не защитил исходящий UDP socket от возврата в TUN")
            }
            outboundSocket.soTimeout = UDP_OUTBOUND_TIMEOUT_MILLIS

            Socks5Protocol.writeReply(
                output = output,
                replyCode = Socks5Protocol.REPLY_SUCCEEDED,
                bindHost = LOOPBACK_HOST,
                bindPort = associationSocket.localPort,
            )
            client.soTimeout = 0
            udpAssociationCount.incrementAndGet()

            daemonThread("connectx-relay-udp-control") {
                try {
                    while (input.read() >= 0) {
                        // A UDP association has no further TCP payload.
                    }
                } catch (_: IOException) {
                    // Closing the control connection terminates the association.
                } finally {
                    controlClosed.set(true)
                    associationSocket.closeQuietly()
                    outboundSocket.closeQuietly()
                }
            }.start()

            relayUdpDatagrams(
                associationSocket = associationSocket,
                outboundSocket = outboundSocket,
                resolver = resolver,
                controlClosed = controlClosed,
            )
        } finally {
            activeDatagramSockets -= associationSocket
            activeDatagramSockets -= outboundSocket
            associationSocket.closeQuietly()
            outboundSocket.closeQuietly()
        }
    }

    private fun relayUdpDatagrams(
        associationSocket: DatagramSocket,
        outboundSocket: DatagramSocket,
        resolver: UdpRelayTargetResolver,
        controlClosed: AtomicBoolean,
    ) {
        val receiveBuffer = ByteArray(MAX_SOCKS_UDP_DATAGRAM_BYTES)
        val responseBuffer = ByteArray(MAX_UDP_PAYLOAD_BYTES)
        var clientEndpoint: InetSocketAddress? = null
        var logicalTarget: RelayTarget? = null
        var protectedTarget: RelayTarget? = null

        while (running.get() && !controlClosed.get()) {
            val packet = DatagramPacket(receiveBuffer, receiveBuffer.size)
            try {
                associationSocket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (error: SocketException) {
                if (running.get() && !controlClosed.get()) throw error else return
            }

            val source = packet.socketAddress as? InetSocketAddress ?: continue
            if (!source.address.isLoopbackAddress) continue
            if (clientEndpoint == null) {
                clientEndpoint = source
            } else if (clientEndpoint != source) {
                continue
            }

            val datagram = Socks5Protocol.decodeUdpDatagram(
                bytes = packet.data,
                length = packet.length,
            )
            val destination = try {
                resolver.resolve(datagram.target.host, datagram.target.port)
            } catch (error: RuntimeException) {
                throw IOException("UDP target resolver rejected the datagram", error)
            }

            if (logicalTarget == null) {
                logicalTarget = datagram.target
                protectedTarget = destination
                outboundSocket.connect(
                    InetSocketAddress(destination.host, destination.port),
                )
            } else if (logicalTarget != datagram.target || protectedTarget != destination) {
                throw IOException("UDP association attempted to change its exact target")
            }

            outboundSocket.send(
                DatagramPacket(datagram.payload, datagram.payload.size),
            )
            udpUploadedByteCount.addAndGet(datagram.payload.size.toLong())

            val response = DatagramPacket(responseBuffer, responseBuffer.size)
            outboundSocket.receive(response)
            val payload = response.data.copyOfRange(
                response.offset,
                response.offset + response.length,
            )
            val framed = Socks5Protocol.encodeUdpDatagram(
                target = datagram.target,
                payload = payload,
            )
            associationSocket.send(
                DatagramPacket(framed, framed.size, clientEndpoint),
            )
            udpDatagramCount.incrementAndGet()
            udpDownloadedByteCount.addAndGet(payload.size.toLong())
        }
    }

    private fun relayBidirectionally(
        client: Socket,
        outbound: Socket,
    ) {
        // There is no unbounded application queue: each direction copies one
        // fixed-size buffer and waits for its peer to accept it before reading more.
        val finished = CountDownLatch(2)
        val activity = TcpFlowActivity()
        val terminated = AtomicBoolean(false)

        fun abort(reason: TcpFlowEnd) {
            if (!terminated.compareAndSet(false, true)) return
            if (running.get()) {
                when (reason) {
                    TcpFlowEnd.IDLE -> tcpIdleTimeoutCount.incrementAndGet()
                    TcpFlowEnd.WRITE_STALLED -> tcpWriteTimeoutCount.incrementAndGet()
                    TcpFlowEnd.IO_FAILURE -> tcpIoFailureCount.incrementAndGet()
                }
                failedConnectionCount.incrementAndGet()
            }
            // Socket.close unblocks a blocking read or write in both directions.
            // A failed copy is not a new SOCKS request: never append a reply to
            // an already established byte stream.
            client.closeQuietly()
            outbound.closeQuietly()
        }

        fun launch(name: String, source: Socket, destination: Socket, direction: Int, counter: AtomicLong) {
            daemonThread(name) {
                try {
                    copyStream(source.getInputStream(), destination.getOutputStream(), counter, activity, direction)
                    // EOF is a normal half-close, not a reason to kill a
                    // response still travelling in the opposite direction.
                    destination.shutdownOutputQuietly()
                } catch (_: IOException) {
                    abort(TcpFlowEnd.IO_FAILURE)
                } finally {
                    finished.countDown()
                }
            }.start()
        }

        launch("connectx-relay-upload", client, outbound, 0, uploadedByteCount)
        launch("connectx-relay-download", outbound, client, 1, downloadedByteCount)

        val pollMillis = minOf(RELAY_WAIT_SLICE_MILLIS, tcpIdleTimeoutMillis, tcpWriteTimeoutMillis)
        while (running.get()) {
            if (finished.await(pollMillis, TimeUnit.MILLISECONDS)) return
            val reason = activity.expired(
                System.nanoTime(),
                TimeUnit.MILLISECONDS.toNanos(tcpIdleTimeoutMillis),
                TimeUnit.MILLISECONDS.toNanos(tcpWriteTimeoutMillis),
            )
            if (reason != null) {
                abort(reason)
                // Keep the connection slot until both copy workers have
                // exited. Closing sockets releases their blocking I/O.
            }
        }
        client.closeQuietly()
        outbound.closeQuietly()
        finished.await()
    }

    private fun copyStream(
        input: InputStream,
        output: OutputStream,
        byteCounter: AtomicLong,
        activity: TcpFlowActivity,
        direction: Int,
    ) {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        while (running.get()) {
            val read = input.read(buffer)
            if (read < 0) return
            if (read == 0) continue

            activity.beginWrite(direction, System.nanoTime())
            try {
                output.write(buffer, 0, read)
                output.flush()
                byteCounter.addAndGet(read.toLong())
                activity.progress(System.nanoTime())
            } finally {
                activity.endWrite(direction)
            }
        }
    }

    private fun daemonThread(
        name: String,
        block: () -> Unit,
    ): Thread {
        lateinit var worker: Thread
        worker = Thread(
            {
                try {
                    block()
                } finally {
                    activeWorkers -= Thread.currentThread()
                }
            },
            name,
        ).apply { isDaemon = true }
        activeWorkers += worker
        return worker
    }

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 10_000
        const val DEFAULT_MAX_CONNECTIONS = 32
        const val DEFAULT_TCP_IDLE_TIMEOUT_MILLIS = 60_000L
        const val DEFAULT_TCP_WRITE_TIMEOUT_MILLIS = 15_000L
        const val DEFAULT_HANDSHAKE_TIMEOUT_MILLIS = 10_000
        const val STOP_WORKERS_TIMEOUT_MILLIS = 5_000L
        const val STOP_JOIN_SLICE_MILLIS = 250L
        const val RELAY_WAIT_SLICE_MILLIS = 250L
        const val UDP_ASSOCIATION_POLL_MILLIS = 250
        const val UDP_OUTBOUND_TIMEOUT_MILLIS = 5_000
        const val MAX_SOCKS_UDP_DATAGRAM_BYTES = 65_535
        const val MAX_UDP_PAYLOAD_BYTES = 65_507
        const val COPY_BUFFER_SIZE = 32 * 1024
    }
}

private fun Socket?.closeQuietly() {
    try {
        this?.close()
    } catch (_: IOException) {
        // Shutdown is best-effort and idempotent.
    }
}

private fun DatagramSocket?.closeQuietly() {
    try {
        this?.close()
    } catch (_: RuntimeException) {
        // Shutdown is best-effort and idempotent.
    }
}

private fun Socket.shutdownOutputQuietly() {
    try {
        shutdownOutput()
    } catch (_: IOException) {
        // The peer may already have closed the socket.
    }
}

private fun ServerSocket?.closeQuietly() {
    try {
        this?.close()
    } catch (_: IOException) {
        // Shutdown is best-effort and idempotent.
    }
}

private fun Socks5Protocol.writeReplySafely(
    output: DataOutputStream,
    replyCode: Int,
) {
    try {
        writeReply(output, replyCode)
    } catch (_: IOException) {
        // The client may have disconnected before receiving the error reply.
    }
}
