package com.rezvani.mesh.radio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiIngressBudgetTest {
    @Test
    fun rejectsInvalidSizesAndBoundsFrameCount() {
        var time = 0L
        val budget = WifiIngressBudget { time }
        assertFalse(budget.admit(0))
        assertFalse(budget.admit(65536))
        repeat(64) { assertTrue(budget.admit(1)) }
        assertFalse(budget.admit(1))
        time += 1_000_000_000L
        assertTrue(budget.admit(1))
    }

    @Test
    fun boundsBytesAndResetsAfterWindow() {
        var time = 0L
        val budget = WifiIngressBudget { time }
        repeat(16) { assertTrue(budget.admit(65535)) }
        assertFalse(budget.admit(17))
        assertTrue(budget.admit(16))
        time += 1_000_000_000L
        assertTrue(budget.admit(65535))
    }
}
