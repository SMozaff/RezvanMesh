package com.rezvani.mesh.audio

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import com.rezvani.mesh.data.repositories.MultipartTransfer
import java.io.File

/** Foreground-only capture; completed clips are queued by the caller explicitly. */
class DirectVoiceCapture(private val context: Context, private val onLimit: () -> Unit) {
    companion object {
        const val MAX_DURATION_MS = 30_000
        private val active = mutableSetOf<File>()
    }

    private var recorder: MediaRecorder? = null
    private var file: File? = null

    init {
        synchronized(active) {
            context.cacheDir.listFiles { candidate ->
                candidate.name.startsWith("rz-direct-voice-") && candidate.name.endsWith(".m4a")
            }?.filterNot { it in active }?.forEach { it.delete() }
        }
    }

    @Suppress("DEPRECATION")
    fun start() {
        discard()
        val target = synchronized(active) {
            File.createTempFile("rz-direct-voice-", ".m4a", context.cacheDir).also { active.add(it) }
        }
        file = target
        try {
            val capture = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
            recorder = capture
            capture.setAudioSource(MediaRecorder.AudioSource.MIC)
            capture.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            capture.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            capture.setAudioChannels(1)
            capture.setAudioSamplingRate(16000)
            capture.setAudioEncodingBitRate(32000)
            capture.setMaxDuration(MAX_DURATION_MS)
            capture.setMaxFileSize((MultipartTransfer.MAX_BYTES - 8192).toLong())
            capture.setOutputFile(target.absolutePath)
            capture.setOnInfoListener { source, what, _ ->
                if (source === recorder && (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                        what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED)) onLimit()
            }
            capture.prepare()
            capture.start()
        } catch (e: Exception) {
            discard()
            throw e
        }
    }

    fun finish(): Boolean {
        val capture = recorder ?: return false
        recorder = null
        val stopped = try {
            capture.stop()
            true
        } catch (_: RuntimeException) {
            false
        } finally {
            runCatching { capture.release() }
        }
        val valid = stopped && (file?.length() ?: 0L) in 1L..MultipartTransfer.MAX_BYTES.toLong()
        if (!valid) discard()
        return valid
    }

    fun draft(): File? = file?.takeIf { recorder == null && it.length() in 1L..MultipartTransfer.MAX_BYTES.toLong() }

    fun discard() {
        val capture = recorder
        recorder = null
        if (capture != null) {
            runCatching { capture.stop() }
            runCatching { capture.release() }
        }
        val target = file
        file = null
        if (target != null) synchronized(active) {
            target.delete()
            active.remove(target)
        }
    }
}
