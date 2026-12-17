package com.rezvani.mesh.radio

import java.util.concurrent.ArrayBlockingQueue

/** Existing bounded fragment queue, shared with the baseline characterization. */
internal const val BLE_MAX_QUEUE_DEPTH = 128

/**
 * Existing enqueue/rollback logic extracted without changing behavior.
 * The current operation is not atomic against a concurrent consumer.
 * Phase 01 must address that separately; this seam tests the idle queue only.
 */
internal fun offerBleWrites(queue: ArrayBlockingQueue<ByteArray>, writes: List<ByteArray>): Boolean {
    var enqueued = 0
    for (write in writes) {
        if (queue.offer(write)) {
            enqueued++
        } else {
            for (i in 0 until enqueued) queue.remove(writes[i])
            return false
        }
    }
    return true
}
