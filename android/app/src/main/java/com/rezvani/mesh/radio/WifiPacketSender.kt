package com.rezvani.mesh.radio

import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantLock

/**
 * Manages a TCP connection to a WiFi Direct peer and sends packets
 * with a 2-byte big-endian length prefix.
 */
class WifiPacketSender(private val ip: String, private val port: Int) {
    private var socket: Socket? = null
    private val lock = ReentrantLock()

    companion object {
        private const val TAG = "WifiPacketSender"
        private const val MAX_PACKET_SIZE = 65535
        private const val CONNECT_TIMEOUT_MS = 5_000
    }

    /**
     * Sends data to the peer.
     * @param data The payload to send.
     * @return true if the packet was successfully written.
     */
    fun send(data: ByteArray): Boolean {
        if (data.size > MAX_PACKET_SIZE) {
            Log.e(TAG, "Packet size ${data.size} exceeds maximum $MAX_PACKET_SIZE bytes")
            return false
        }

        lock.lock()
        try {
            ensureConnectedLocked()
            val out = socket!!.getOutputStream()
            // Prepend 2-byte big-endian length prefix (unsigned short)
            val lengthBytes = ByteBuffer.allocate(2).putShort(data.size.toShort()).array()
            out.write(lengthBytes)
            out.write(data)
            out.flush()
            return true
        } catch (e: IOException) {
            Log.w(TAG, "WiFi Direct send failed")
            closeSocketLocked()
            return false
        } finally {
            lock.unlock()
        }
    }

    private fun ensureConnectedLocked() {
        if (socket == null || socket!!.isClosed) {
            val candidate = Socket()
            try {
                candidate.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS)
                socket = candidate
            } catch (e: IOException) {
                try { candidate.close() } catch (_: IOException) {}
                throw e
            }
        }
    }

    private fun closeSocketLocked() {
        try {
            socket?.close()
        } catch (_: IOException) {
            // Ignore
        } finally {
            socket = null
        }
    }

    fun close() {
        lock.lock()
        try {
            closeSocketLocked()
        } finally {
            lock.unlock()
        }
    }
}
