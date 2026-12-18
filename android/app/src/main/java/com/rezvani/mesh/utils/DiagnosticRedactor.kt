package com.rezvani.mesh.utils

internal object DiagnosticRedactor {
    private val mac = Regex("(?i)\\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\\b")
    private val ipv4 = Regex("\\b(?:[0-9]{1,3}\\.){3}[0-9]{1,3}\\b")
    private val uuid = Regex("(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b")
    private val hex = Regex("(?i)\\b[0-9a-f]{16,}\\b")

    fun redact(message: String): String = message.take(8192)
        .replace(mac, "[redacted-mac]")
        .replace(ipv4, "[redacted-ip]")
        .replace(uuid, "[redacted-id]")
        .replace(hex, "[redacted-id]")
        .take(2048)
}
