package com.rezvani.mesh.radio

import java.io.EOFException
import java.net.ProtocolException
import java.net.Socket
import java.net.SocketTimeoutException

/** Per-connection fixed-window admission. Each instance belongs to one reader. */
internal class WifiIngressBudget(private val now: () -> Long = System::nanoTime) {
    private var start = now()
    private var frames = 0
    private var bytes = 0

    fun admit(size: Int): Boolean {
        if (size !in 1..65535) return false
        val current = now()
        if (current - start >= 1_000_000_000L) {
            start = current
            frames = 0
            bytes = 0
        }
        if (frames >= 64 || size > 1_048_576 - bytes) return false
        frames++
        bytes += size
        return true
    }
}

internal object WifiFrames {
    private const val IDLE_TIMEOUT_MS = 30_000
    private const val FRAME_TIMEOUT_NS = 10_000_000_000L

    /** Bound idle time and the total time spent receiving a partial frame. */
    fun read(socket: Socket, budget: WifiIngressBudget): ByteArray {
        socket.soTimeout = IDLE_TIMEOUT_MS
        val input = socket.getInputStream()
        val high = input.read()
        if (high < 0) throw EOFException()
        val deadline = System.nanoTime() + FRAME_TIMEOUT_NS

        fun readRemaining(target: ByteArray) {
            var offset = 0
            while (offset < target.size) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw SocketTimeoutException()
                socket.soTimeout = ((remaining + 999_999) / 1_000_000)
                    .coerceIn(1, IDLE_TIMEOUT_MS.toLong()).toInt()
                val count = input.read(target, offset, target.size - offset)
                if (count < 0) throw EOFException()
                offset += count
            }
        }

        val low = ByteArray(1)
        readRemaining(low)
        val size = (high shl 8) or (low[0].toInt() and 0xff)
        if (!budget.admit(size)) throw ProtocolException("Frame rejected")
        return ByteArray(size).also { readRemaining(it) }
    }
}
