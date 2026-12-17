package com.rezvani.mesh.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticRedactorTest {
    @Test
    fun redactsCommonIdentifiers() {
        assertEquals(
            "[redacted-mac] [redacted-ip] [redacted-id] [redacted-id]",
            DiagnosticRedactor.redact(
                "aa:bb:cc:dd:ee:ff 192.168.1.2 01234567-89ab-cdef-0123-456789abcdef aabbccddeeff0011"
            )
        )
    }

    @Test
    fun boundsMessageLength() {
        assertEquals(2048, DiagnosticRedactor.redact("x".repeat(9000)).length)
    }
}
