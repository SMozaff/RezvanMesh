package com.rezvani.mesh.radio

import java.io.IOException
import java.net.ProtocolException
import java.net.Socket
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** One bounded, duplex connection, with mutually proved mesh identities.
 * Proof authenticates the link hint, not contact trust or application delivery.
 * Every packet continues through Rust's signature/ratchet/receipt checks. */
internal class WifiMeshLink(
    val socket: Socket,
    private val client: Boolean,
    private val watchdog: ScheduledExecutorService,
    private val proof: (ByteArray) -> ByteArray?,
    private val verify: (ByteArray, ByteArray) -> ByteArray?,
    private val onReady: (WifiMeshLink, String) -> Boolean,
    private val onPacket: (ByteArray) -> Unit,
    private val onClosed: (WifiMeshLink) -> Unit
) {
    private val lock = Object()
    private val queue = ArrayDeque<ByteArray>()
    private var bytes = 0
    @Volatile private var closed = false
    @Volatile var nodeHex: String? = null
        private set
    @Volatile private var rate: Long? = null
    @Volatile var setupMillis: Long? = null
        private set
    val isReady: Boolean get() = !closed && nodeHex != null
    val queuedBytes: Int get() = synchronized(lock) { bytes }
    val throughput: Long? get() = rate

    fun start() {
        Thread({ readLoop() }, "Rezvan-Wifi-read").apply { isDaemon = true; start() }
    }

    private fun readLoop() {
        try {
            val setupStart = System.nanoTime()
            socket.tcpNoDelay = true
            val deadline = watchdog.schedule({ close() }, 10, TimeUnit.SECONDS)
            val peer: ByteArray
            try {
                val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
                val budget = WifiIngressBudget()
                val hello = byteArrayOf(0x52, 0x5a, 0x57, 0x01) + nonce
                writeFrame(hello)
                val remote = WifiFrames.read(socket, budget)
                if (remote.size != hello.size || !remote.copyOfRange(0, 4).contentEquals(hello.copyOfRange(0, 4))) {
                    throw ProtocolException("Incompatible Wi-Fi link")
                }
                val remoteNonce = remote.copyOfRange(4, 36)
                val clientNonce = if (client) nonce else remoteNonce
                val serverNonce = if (client) remoteNonce else nonce
                val role: Byte = if (client) 0 else 1
                val localProof = proof(byteArrayOf(role) + clientNonce + serverNonce)
                    ?: throw ProtocolException("Local identity unavailable")
                if (localProof.size != 96) throw ProtocolException("Invalid local link proof")
                writeFrame(localProof)
                val remoteProof = WifiFrames.read(socket, budget)
                if (remoteProof.size != 96) throw ProtocolException("Invalid peer link proof")
                peer = verify(byteArrayOf((1 - role).toByte()) + clientNonce + serverNonce, remoteProof)
                    ?: throw ProtocolException("Wi-Fi link authentication failed")
            } finally {
                deadline.cancel(false)
            }
            if (peer.size != 8 || closed) return
            val hex = peer.joinToString("") { "%02x".format(it) }
            setupMillis = (System.nanoTime() - setupStart) / 1_000_000L
            nodeHex = hex
            if (!onReady(this, hex) || closed) return
            Thread({ writeLoop() }, "Rezvan-Wifi-write").apply { isDaemon = true; start() }
            val budget = WifiIngressBudget()
            while (!closed) {
                val frame = WifiFrames.read(socket, budget)
                // No BLE advertisements on authenticated TCP links.
                if (frame.size < 34) throw ProtocolException("Invalid mesh frame")
                // Signed relay envelopes have the immediate hop as originator.
                // Legacy unsigned forwarding without a hop proof is not supported here.
                if (!frame.copyOfRange(3, 11).contentEquals(peer)) continue
                onPacket(frame)
            }
        } catch (_: Exception) {
            // Timeout, malformed handshake, disconnect, or exhausted budget.
        } finally {
            close()
            onClosed(this)
        }
    }

    /** Includes the in-flight packet in capacity until write completion. */
    fun offer(packet: ByteArray): Boolean = synchronized(lock) {
        val urgent = isEmergencyPacket(packet)
        if (!urgent && (queue.size >= MAX_PACKETS - 4 || packet.size > MAX_BYTES - bytes - 4096)) return@synchronized false
        if (urgent && queue.count(::isEmergencyPacket) >= 4) return@synchronized false
        if (!isReady || packet.size !in 34..MAX_PACKET ||
            queue.size >= MAX_PACKETS || packet.size > MAX_BYTES - bytes) return@synchronized false
        if (urgent && queue.isNotEmpty()) {
            val head = queue.removeFirst()
            queue.addFirst(packet.copyOf())
            queue.addFirst(head)
        } else queue.addLast(packet.copyOf())
        bytes += packet.size
        lock.notifyAll()
        true
    }

    private fun writeLoop() {
        try {
            var windowStart = System.nanoTime()
            var windowPackets = 0
            var windowBytes = 0
            while (true) {
                val packet = synchronized(lock) {
                    while (!closed && queue.isEmpty()) lock.wait()
                    if (closed) return
                    queue.first
                }
                // Half the receiver budget per local one-second window, so
                // two adjacent windows still fit the receive cap.
                while (!closed) {
                    val elapsed = System.nanoTime() - windowStart
                    if (elapsed >= 1_000_000_000L) {
                        windowStart = System.nanoTime()
                        windowPackets = 0
                        windowBytes = 0
                    }
                    if (windowPackets < 32 && packet.size <= 524288 - windowBytes) break
                    Thread.sleep(((1_000_000_000L - elapsed) / 1_000_000L).coerceIn(1, 1000))
                }
                if (closed) return
                windowPackets++
                windowBytes += packet.size
                val start = System.nanoTime()
                // Socket SO_TIMEOUT applies only to reads; close the socket to
                // interrupt a blocked write. Do not retry an ambiguous write.
                val deadline = watchdog.schedule({ close() }, 10, TimeUnit.SECONDS)
                try { writeFrame(packet) } finally { deadline.cancel(false) }
                val elapsed = (System.nanoTime() - start).coerceAtLeast(1_000_000L)
                val sample = packet.size.toLong() * 1_000_000_000L / elapsed
                rate = rate?.let { (it * 3 + sample) / 4 } ?: sample
                synchronized(lock) {
                    if (closed) return
                    queue.removeFirst()
                    bytes -= packet.size
                }
            }
        } catch (_: Exception) {
            close()
        }
    }

    private fun writeFrame(data: ByteArray) {
        if (data.size !in 1..MAX_PACKET) throw ProtocolException("Invalid frame size")
        val out = socket.getOutputStream()
        out.write(byteArrayOf((data.size ushr 8).toByte(), data.size.toByte()))
        out.write(data)
        out.flush()
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            queue.clear()
            bytes = 0
            lock.notifyAll()
        }
        try { socket.close() } catch (_: IOException) {}
    }

    companion object {
        const val MAX_PACKET = 65535
        private const val MAX_PACKETS = 64
        private const val MAX_BYTES = 512 * 1024
    }
}
