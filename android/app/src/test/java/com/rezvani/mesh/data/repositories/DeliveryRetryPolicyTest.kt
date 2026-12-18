package com.rezvani.mesh.data.repositories

import org.junit.Assert.assertEquals
import org.junit.Test

class DeliveryRetryPolicyTest {
    @Test
    fun backoffIsBoundedEvenAfterPersistedCounterOverflow() {
        assertEquals(30_000L, DeliveryRetryPolicy.backoffMs(0))
        assertEquals(60_000L, DeliveryRetryPolicy.backoffMs(1))
        assertEquals(300_000L, DeliveryRetryPolicy.backoffMs(4))
        assertEquals(300_000L, DeliveryRetryPolicy.backoffMs(Int.MAX_VALUE))
        assertEquals(30_000L, DeliveryRetryPolicy.backoffMs(-1))
    }
}
