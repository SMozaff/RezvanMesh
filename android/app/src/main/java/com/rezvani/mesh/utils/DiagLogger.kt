package com.rezvani.mesh.utils

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.*

object DiagLogger {

    enum class Level { VERBOSE, INFO, WARN, ERROR }

    data class DiagEntry(
        val timestamp: Long,
        val sessionId: String,
        val tag: String,
        val level: Level,
        val message: String
    ) {
        fun formatted(): String {
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(timestamp))
            return "$ts [$sessionId] [$tag/${level.name}] $message"
        }
    }

    // Full UUID rather than an 8-character prefix. The prefix was a deliberate
    // width trade-off for reading logs, but it reduces the space to 32^8 (~1.1e12)
    // and the id is the thing that ties entries from one process run together
    // across several diag files, so a collision silently merges two sessions'
    // logs. A UUID makes that impossible, and log files are machine-read anyway.
    private val sessionId = UUID.randomUUID().toString()
    private var appContext: Context? = null

    private val _entries = MutableStateFlow<List<DiagEntry>>(emptyList())
    val entries: StateFlow<List<DiagEntry>> = _entries.asStateFlow()

    // Background writer
    private val droppedWrites = java.util.concurrent.atomic.AtomicLong()
    private val writeChannel = Channel<DiagEntry>(capacity = 1024)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var logFile: File? = null

    private const val MAX_LOG_BYTES = 1_048_576L
    private var initialized = false

    /** Store bounded diagnostics in app-private storage. */
    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext

        val dir = File(context.filesDir, "diag")
        if (!dir.exists() && !dir.mkdirs()) return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val current = File(dir, "diag_${stamp}_$sessionId.txt")
        logFile = current
        dir.listFiles()?.filter { it.isFile && it != current }
            ?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }

        scope.launch {
            try {
                current.writeText("===== SESSION $sessionId START =====\n")
            } catch (_: IOException) {}
            for (entry in writeChannel) {
                try {
                    if (current.length() >= MAX_LOG_BYTES) {
                        current.writeText("===== Earlier diagnostics rotated =====\n")
                    }
                    current.appendText("${entry.formatted()}\n")
                } catch (_: IOException) {}
            }
        }
    }

    /** Primary logging method. Non‑blocking. */
    fun log(context: Context, tag: String, level: Level, msg: String) {
        val entry = DiagEntry(
            System.currentTimeMillis(), sessionId, tag.take(32), level,
            DiagnosticRedactor.redact(msg)
        )
        synchronized(this) { _entries.value = (_entries.value + entry).takeLast(2000) }
        if (writeChannel.trySend(entry).isFailure) droppedWrites.incrementAndGet()
    }

    /** Convenience overload for backward compatibility. */
    fun log(context: Context, msg: String) {
        log(context, "MAIN", Level.INFO, msg)
    }

    /** Log an error with optional throwable stack trace. */
    fun err(context: Context, tag: String, msg: String, t: Throwable? = null) {
        // Exception messages and stack traces can contain peer addresses and paths.
        val full = if (t != null) "$msg (${t.javaClass.simpleName})" else msg
        log(context, tag, Level.ERROR, full)
    }

    /** Static shortcuts – require init() to have been called. */
    fun ble(msg: String) {
        appContext?.let { log(it, "BLE", Level.INFO, msg) }
    }

    fun ble(msg: String, vararg fields: Pair<String, String>) {
        appContext?.let {
            val full = if (fields.isEmpty()) msg
                       else "$msg ${fields.joinToString(" ") { (k, v) -> "$k=$v" }}"
            log(it, "BLE", Level.INFO, full)
        }
    }

    fun rust(msg: String) {
        appContext?.let { log(it, "RUST", Level.INFO, msg) }
    }

    fun err(tag: String, msg: String, t: Throwable? = null) {
        appContext?.let { err(it, tag, msg, t) }
    }

    fun snapshotCounters(): Map<String, Long> {
        val entries = _entries.value
        return mapOf(
            "buffered" to entries.size.toLong(),
            "warnings" to entries.count { it.level == Level.WARN }.toLong(),
            "errors" to entries.count { it.level == Level.ERROR }.toLong(),
            "writer_dropped" to droppedWrites.get()
        )
    }

    /** Returns the current log file path. */
    fun currentLogFile(): File? = logFile

    /** Returns full session log as a string. */
    fun dumpCurrentSession(): String {
        return logFile?.takeIf { it.exists() }?.readText() ?: "(no log file)"
    }

    /**
     * Export the current log into MediaStore Downloads as a *single* shareable file.
     * Call this from a "Share Diagnostics" button – never from hot paths.
     */
    fun exportToDownloads(context: Context): android.net.Uri? {
        val source = logFile ?: return null
        if (!source.exists()) return null

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,
                "rezvan_${source.nameWithoutExtension}.txt")
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = context.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
        ) ?: return null

        return try {
            context.contentResolver.openOutputStream(uri)?.use { os ->
                source.inputStream().use { it.copyTo(os) }
            }
            uri
        } catch (t: Throwable) {
            context.contentResolver.delete(uri, null, null)
            null
        }
    }
}