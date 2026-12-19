package com.rezvani.mesh.radio

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * Per-connection logical packet FIFO. Acceptance is local only, never a peer
 * receipt. One background worker owns each complete packet until all writes
 * finish; no producer can publish a subset of a packet.
 */
class BlePacketSender(
    private val gatt: BluetoothGatt,
    private val negotiatedMtu: Int = 23,
    private val onLinkFailure: () -> Unit = { try { gatt.disconnect() } catch (_: Exception) {} }
) {
    private val lock = Object()
    private val queue = BleWriteQueue()
    private val backpressure = LinkBackpressure()
    private var rate: Long? = null
    private var nextMessageId = 0
    private var closed = false
    private var draining = false
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var awaitingWrite = false
    private var lastWriteSucceeded: Boolean? = null

    companion object {
        private const val TAG = "BlePacketSender"
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 200L
        private const val WRITE_TIMEOUT_MS = 3000L
    }

    internal fun queuedBytes(): Int = synchronized(lock) { queue.bytes }
    internal fun load(): QueueLoad = synchronized(lock) {
        QueueLoad(queue.bytes, queue.size, BLE_MAX_QUEUE_BYTES, BLE_MAX_QUEUE_PACKETS, rate,
            queue.completedPackets, queue.completedBytes)
    }
    internal fun pressure(power: Int, memory: MemoryPressure): LinkPressure =
        backpressure.update(LinkKind.BLE, load(), power, memory)

    fun setCharacteristic(characteristic: BluetoothGattCharacteristic?) {
        synchronized(lock) {
            if (closed) return
            writeCharacteristic = characteristic
            startWorkerLocked()
        }
    }

    fun send(data: ByteArray): Boolean = synchronized(lock) {
        if (closed || !queue.offer(data, negotiatedMtu)) {
            Log.w(TAG, "Packet rejected: closed=$closed size=${data.size} queue=${queue.size}/$BLE_MAX_QUEUE_PACKETS bytes=${queue.bytes}/$BLE_MAX_QUEUE_BYTES")
            return@synchronized false
        }
        startWorkerLocked()
        !closed
    }

    /** Ignore completions from different GATT sessions or characteristics. */
    fun onWriteComplete(source: BluetoothGatt, characteristic: BluetoothGattCharacteristic?, success: Boolean) {
        synchronized(lock) {
            if (closed || source !== gatt || characteristic?.uuid != writeCharacteristic?.uuid ||
                !awaitingWrite || lastWriteSucceeded != null) return
            lastWriteSucceeded = success
            lock.notifyAll()
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            queue.clear()
            awaitingWrite = false
            lock.notifyAll()
        }
    }

    /** Caller holds lock; claiming and releasing ownership use the same lock. */
    private fun startWorkerLocked() {
        if (closed || draining || writeCharacteristic == null || queue.peek() == null) return
        draining = true
        try {
            Thread({ drainQueue() }, "Rezvan-BLE-write").start()
        } catch (e: Exception) {
            Log.e(TAG, "Could not start BLE worker", e)
            draining = false
            close()
            // No write is outstanding, but this sender cannot service the link.
            onLinkFailure()
        }
    }

    private fun drainQueue() {
        var linkFailed = false
        try {
            while (true) {
                val packet = synchronized(lock) {
                    if (closed || writeCharacteristic == null) null else queue.peek()
                } ?: return
                val start = SystemClock.elapsedRealtime()
                val writes = if (packet.size <= BleFragmenter.maxWriteBytes(negotiatedMtu)) {
                    listOf(packet)
                } else {
                    val id = nextMessageId
                    nextMessageId = (nextMessageId + 1) and 0xFFFF
                    BleFragmenter.fragment(packet, negotiatedMtu, id)
                }
                // Stop the entire packet on the first terminal write failure.
                // A timeout has ambiguous completion; do not retry on this GATT.
                if (writes.isEmpty() || !writes.all { transmit(it) }) {
                    linkFailed = true
                    return
                }
                synchronized(lock) {
                    if (closed) return
                    queue.poll()
                    val sample = packet.size.toLong() * 1000 / (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
                    rate = rate?.let { (it * 3 + sample) / 4 } ?: sample
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "BLE worker failed", e)
            linkFailed = true
        } finally {
            val disconnect = synchronized(lock) {
                val failed = linkFailed && !closed
                if (failed) {
                    Log.w(TAG, "Closing failed BLE link; discarding ${queue.size} locally queued packet(s)")
                    close()
                }
                draining = false
                // Handles producer/worker exit races and characteristic readiness.
                startWorkerLocked()
                failed
            }
            if (disconnect) {
                onLinkFailure()
            }
        }
    }

    private fun transmit(write: ByteArray): Boolean {
        for (attempt in 1..MAX_ATTEMPTS) {
            val started = synchronized(lock) {
                if (closed) return false
                val characteristic = writeCharacteristic ?: return false
                lastWriteSucceeded = null
                awaitingWrite = true
                val accepted = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeCharacteristic(characteristic, write,
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        run {
                            characteristic.value = write
                            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            gatt.writeCharacteristic(characteristic)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "GATT write threw", e)
                    // An exception may leave the operation in an unknown state.
                    awaitingWrite = false
                    return false
                }
                if (!accepted) awaitingWrite = false
                accepted
            }

            if (started) {
                val outcome = synchronized(lock) {
                    val deadline = SystemClock.elapsedRealtime() + WRITE_TIMEOUT_MS
                    while (!closed && lastWriteSucceeded == null) {
                        val remaining = deadline - SystemClock.elapsedRealtime()
                        if (remaining <= 0) break
                        lock.wait(remaining)
                    }
                    awaitingWrite = false
                    if (closed) return false
                    lastWriteSucceeded
                }
                if (outcome == true) return true
                if (outcome == null) {
                    Log.w(TAG, "GATT write timed out; refusing ambiguous retry")
                    return false
                }
            }
            // Only a definitive refusal/failure can be retried on this link.
            if (attempt < MAX_ATTEMPTS) Thread.sleep(RETRY_DELAY_MS)
        }
        return false
    }
}
