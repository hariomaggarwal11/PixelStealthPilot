package com.pixelstealth.pilot.proxy

import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class LocalProxyBridge(
    val tabIndex: Int,
    private val upstreamHost: String,
    private val upstreamPort: Int,
    private val protocol: ProxyProtocol,
    private val upstreamUser: String,
    private val upstreamPass: String,
    private val onProxyError: ((target: String, error: String) -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private val lastErrorLogMs = AtomicLong(0L)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    val localPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start(preferredPort: Int = 0): Int {
        if (running.getAndSet(true)) return localPort
        val ss = runCatching {
            ServerSocket(preferredPort, 64, InetAddress.getByName("127.0.0.1"))
        }.getOrElse {
            ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        }
        serverSocket = ss
        acceptJob = scope.launch {
            while (isActive && running.get()) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                launch { handleClient(client) }
            }
        }
        return ss.localPort
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        scope.cancel()
    }

    private fun reportProxyError(target: String, err: Throwable) {
        val now = System.currentTimeMillis()
        val prev = lastErrorLogMs.get()
        if (now - prev >= 1200L && lastErrorLogMs.compareAndSet(prev, now)) {
            val detail = "${err.javaClass.simpleName}: ${err.message ?: "unknown"}"
            runCatching { onProxyError?.invoke(target, detail) }
        }
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        var targetLabel = "unknown"
        try {
            client.soTimeout = 25_000
            client.tcpNoDelay = true
            val clientIn = BufferedInputStream(client.getInputStream(), 16384)
            val clientOut = client.getOutputStream()

            val headerBytes = readHttpHeaderBlock(clientIn) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return
            val requestLine = lines[0]
            val parts = requestLine.split(" ")
            if (parts.size < 3) return
            val method = parts[0].uppercase()
            val target = parts[1]
            val version = parts[2]
            targetLabel = "$method $target"

            if (method == "CONNECT") {
                val hostPort = parseHostPort(target, 443) ?: return
                upstream = openUpstreamTunnel(hostPort.first, hostPort.second)
                clientOut.write("$version 200 Connection Established\r\nProxy-Agent: PixelStealth\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
                relayBidirectional(client, clientIn, clientOut, upstream)
            } else {
                val uri = runCatching { URI(target) }.getOrNull()
                val destHost = uri?.host ?: extractHostHeader(lines) ?: return
                val destPort = if (uri != null && uri.port > 0) uri.port else 80

                if (protocol == ProxyProtocol.HTTP) {
                    upstream = connectSocket(upstreamHost, upstreamPort)
                    val upOut = upstream.getOutputStream()
                    val upIn = upstream.getInputStream()
                    val rebuilt = injectProxyAuth(lines)
                    upOut.write(rebuilt)
                    upOut.flush()
                    relayBidirectional(client, clientIn, clientOut, upstream, upIn)
                } else {
                    upstream = openSocks5Tunnel(destHost, destPort)
                    val upOut = upstream.getOutputStream()
                    val upIn = upstream.getInputStream()
                    val relativePath = buildRelativePath(uri, target)
                    val rebuilt = buildString {
                        append(method).append(' ').append(relativePath).append(' ').append(version).append("\r\n")
                        for (i in 1 until lines.size) {
                            val l = lines[i]
                            if (l.isEmpty()) continue
                            val lower = l.lowercase()
                            if (lower.startsWith("proxy-connection:") || lower.startsWith("proxy-authorization:")) continue
                            append(l).append("\r\n")
                        }
                        append("Connection: close\r\n\r\n")
                    }.toByteArray(Charsets.ISO_8859_1)
                    upOut.write(rebuilt)
                    upOut.flush()
                    relayBidirectional(client, clientIn, clientOut, upstream, upIn)
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                reportProxyError(targetLabel, t)
            }
            runCatching {
                client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".toByteArray())
            }
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    private fun openUpstreamTunnel(destHost: String, destPort: Int): Socket {
        return when (protocol) {
            ProxyProtocol.HTTP -> openHttpConnectTunnel(destHost, destPort)
            ProxyProtocol.SOCKS5 -> openSocks5Tunnel(destHost, destPort)
        }
    }

    private fun openHttpConnectTunnel(destHost: String, destPort: Int): Socket {
        val up = connectSocket(upstreamHost, upstreamPort)
        val out = up.getOutputStream()
        val input = up.getInputStream()
        val authHeader = buildBasicAuthHeader()
        val req = buildString {
            append("CONNECT ").append(destHost).append(':').append(destPort).append(" HTTP/1.1\r\n")
            append("Host: ").append(destHost).append(':').append(destPort).append("\r\n")
            if (authHeader != null) {
                append("Proxy-Authorization: ").append(authHeader).append("\r\n")
            }
            append("Proxy-Connection: keep-alive\r\n\r\n")
        }
        out.write(req.toByteArray(Charsets.ISO_8859_1))
        out.flush()

        val respBytes = readHttpHeaderBlock(input)
            ?: throw IllegalStateException("Upstream proxy closed during CONNECT")
        val statusLine = String(respBytes, Charsets.ISO_8859_1).lineSequence().firstOrNull().orEmpty()
        if (!statusLine.contains(" 200")) {
            up.close()
            throw IllegalStateException("Evomi CONNECT rejected: $statusLine")
        }
        return up
    }

    private fun openSocks5Tunnel(destHost: String, destPort: Int): Socket {
        val up = connectSocket(upstreamHost, upstreamPort)
        val out = up.getOutputStream()
        val input = up.getInputStream()

        val hasAuth = upstreamUser.isNotEmpty() || upstreamPass.isNotEmpty()
        if (hasAuth) {
            out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            out.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        out.flush()

        val greeting = readExact(input, 2)
        if (greeting[0] != 0x05.toByte()) throw IllegalStateException("Invalid SOCKS5 version")
        when (greeting[1].toInt() and 0xFF) {
            0x00 -> Unit
            0x02 -> {
                val uBytes = upstreamUser.toByteArray(Charsets.UTF_8)
                val pBytes = upstreamPass.toByteArray(Charsets.UTF_8)
                val authBuf = ByteArrayOutputStream()
                authBuf.write(0x01)
                authBuf.write(uBytes.size)
                authBuf.write(uBytes)
                authBuf.write(pBytes.size)
                authBuf.write(pBytes)
                out.write(authBuf.toByteArray())
                out.flush()
                val authResp = readExact(input, 2)
                if (authResp[1] != 0x00.toByte()) {
                    up.close()
                    throw IllegalStateException("Evomi SOCKS5 auth failed")
                }
            }
            else -> {
                up.close()
                throw IllegalStateException("Unsupported SOCKS5 auth method: ${greeting[1]}")
            }
        }

        val hostBytes = destHost.toByteArray(Charsets.ISO_8859_1)
        val reqBuf = ByteArrayOutputStream()
        reqBuf.write(0x05)
        reqBuf.write(0x01)
        reqBuf.write(0x00)
        reqBuf.write(0x03)
        reqBuf.write(hostBytes.size)
        reqBuf.write(hostBytes)
        reqBuf.write((destPort shr 8) and 0xFF)
        reqBuf.write(destPort and 0xFF)
        out.write(reqBuf.toByteArray())
        out.flush()

        val repHead = readExact(input, 4)
        if (repHead[1] != 0x00.toByte()) {
            up.close()
            throw IllegalStateException("SOCKS5 CONNECT error code: ${repHead[1]}")
        }
        when (repHead[3].toInt() and 0xFF) {
            0x01 -> readExact(input, 4 + 2)
            0x03 -> {
                val len = readExact(input, 1)[0].toInt() and 0xFF
                readExact(input, len + 2)
            }
            0x04 -> readExact(input, 16 + 2)
            else -> throw IllegalStateException("Unknown SOCKS5 ATYP")
        }
        return up
    }

    private fun connectSocket(host: String, port: Int): Socket {
        val sock = Socket()
        sock.tcpNoDelay = true
        sock.soTimeout = 25_000
        sock.connect(InetSocketAddress(host, port), 15_000)
        return sock
    }

    private fun relayBidirectional(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        upstream: Socket,
        upstreamInOverride: InputStream? = null
    ) {
        val upIn = upstreamInOverride ?: upstream.getInputStream()
        val upOut = upstream.getOutputStream()

        val t1 = Thread {
            pipeStream(clientIn, upOut)
            runCatching { upstream.shutdownOutput() }
        }
        val t2 = Thread {
            pipeStream(upIn, clientOut)
            runCatching { client.shutdownOutput() }
        }
        t1.start()
        t2.start()
        runCatching { t1.join() }
        runCatching { t2.join() }
    }

    private fun pipeStream(src: InputStream, dst: OutputStream) {
        val buf = ByteArray(16384)
        try {
            while (true) {
                val n = src.read(buf)
                if (n <= 0) break
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: Throwable) {
        }
    }

    private fun buildBasicAuthHeader(): String? {
        if (upstreamUser.isEmpty() && upstreamPass.isEmpty()) return null
        val token = Base64.encodeToString("$upstreamUser:$upstreamPass".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "Basic $token"
    }

    private fun injectProxyAuth(lines: List<String>): ByteArray {
        val auth = buildBasicAuthHeader()
        val sb = StringBuilder()
        sb.append(lines[0]).append("\r\n")
        for (i in 1 until lines.size) {
            val l = lines[i]
            if (l.isEmpty()) continue
            if (l.lowercase().startsWith("proxy-authorization:")) continue
            sb.append(l).append("\r\n")
        }
        if (auth != null) {
            sb.append("Proxy-Authorization: ").append(auth).append("\r\n")
        }
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private fun readHttpHeaderBlock(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        while (out.size() < 65536) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toByteArray()
            out.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) return out.toByteArray()
        }
        return out.toByteArray()
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val r = input.read(buf, off, count - off)
            if (r == -1) throw IllegalStateException("Unexpected EOF from proxy")
            off += r
        }
        return buf
    }

    private fun parseHostPort(target: String, defaultPort: Int): Pair<String, Int>? {
        val idx = target.lastIndexOf(':')
        return if (idx > 0 && idx < target.length - 1) {
            val host = target.substring(0, idx).trim('[', ']')
            val port = target.substring(idx + 1).toIntOrNull() ?: defaultPort
            host to port
        } else {
            target.trim('[', ']') to defaultPort
        }
    }

    private fun extractHostHeader(lines: List<String>): String? {
        for (l in lines) {
            if (l.lowercase().startsWith("host:")) {
                return l.substring(5).trim().substringBefore(':')
            }
        }
        return null
    }

    private fun buildRelativePath(uri: URI?, fallback: String): String {
        if (uri == null) return fallback
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        val query = uri.rawQuery
        return if (query.isNullOrEmpty()) path else "$path?$query"
    }
}
