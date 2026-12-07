package dev.connectx.app.connectivity

import java.io.ByteArrayOutputStream
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Layer TLS over the already-connected pinned socket; never resolve host again. */
internal fun createVerifiedTlsSocket(
    raw: Socket,
    host: String,
    factory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
): SSLSocket {
    val socket = factory.createSocket(raw, host, 443, true) as SSLSocket
    try {
        socket.sslParameters = socket.sslParameters.apply {
            endpointIdentificationAlgorithm = "HTTPS"
            serverNames = listOf(SNIHostName(host))
        }
        return socket
    } catch (error: Exception) {
        runCatching { socket.close() }
        throw error
    }
}

internal fun writeHeadAndReadStatus(socket: SSLSocket, host: String): Int {
    val request = "HEAD / HTTP/1.1\r\nHost: $host\r\nUser-Agent: ConnectX-Diagnostics\r\nConnection: close\r\n\r\n"
    socket.getOutputStream().apply {
        write(request.toByteArray(Charsets.US_ASCII))
        flush()
    }
    val input = socket.getInputStream()
    val line = ByteArrayOutputStream()
    // Read only the bounded status line, no headers/body, no redirects.
    repeat(512) {
        val byte = input.read()
        if (byte == -1) throw ProbeException(ProbeFailure.HTTP_INVALID)
        if (byte == 13) {
            if (input.read() != 10) throw ProbeException(ProbeFailure.HTTP_INVALID)
            return parseHttpStatus(line.toString(Charsets.US_ASCII.name()))
        }
        if (byte !in 32..126) throw ProbeException(ProbeFailure.HTTP_INVALID)
        line.write(byte)
    }
    throw ProbeException(ProbeFailure.HTTP_INVALID)
}
