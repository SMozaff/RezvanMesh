package com.rezvani.mesh.data.repositories

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.ByteArrayOutputStream

/** Decode only bounded image dimensions; export a new JPEG without source metadata. */
object ImagePreparation {
    private const val MAX_SOURCE_EDGE = 32768
    private const val DECODE_EDGE = 1600
    private const val MAX_SOURCE_BYTES = 8 * 1024 * 1024

    /** Decode a thumbnail only from an integrity-verified compressed JPEG. */
    fun thumbnail(bytes: ByteArray): Bitmap {
        require(bytes.size in 3..MultipartTransfer.MAX_BYTES)
        require(bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte()) { "Not a JPEG image" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outMimeType == "image/jpeg" &&
            bounds.outWidth in 1..DECODE_EDGE * 2 && bounds.outHeight in 1..DECODE_EDGE * 2) {
            "Unsupported thumbnail dimensions"
        }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 256) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: error("Cannot decode thumbnail")
        if (bitmap.width !in 1..512 || bitmap.height !in 1..512) {
            bitmap.recycle()
            error("Thumbnail exceeds decode bounds")
        }
        return bitmap
    }

    fun compress(resolver: ContentResolver, uri: Uri): ByteArray {
        // Read once to avoid a document provider changing the input between
        // the bounds probe and actual decode.
        val source = resolver.openInputStream(uri)?.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                require(n > 0 && out.size() + n <= MAX_SOURCE_BYTES) { "Image source exceeds 8 MiB" }
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        } ?: error("Cannot read image")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(source, 0, source.size, bounds)
        require(bounds.outWidth in 1..MAX_SOURCE_EDGE && bounds.outHeight in 1..MAX_SOURCE_EDGE) { "Unsupported image dimensions" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > DECODE_EDGE) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bitmap = BitmapFactory.decodeByteArray(source, 0, source.size, options)
            ?: error("Cannot decode image")
        try {
            require(bitmap.width <= DECODE_EDGE * 2 && bitmap.height <= DECODE_EDGE * 2) { "Decoded image is too large" }
            repeat(4) {
                for (quality in listOf(85, 70, 55, 40)) {
                    val out = ByteArrayOutputStream()
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) { "Image encoding failed" }
                    if (out.size() <= MultipartTransfer.MAX_BYTES) {
                        val bytes = out.toByteArray()
                        require(bytes.isNotEmpty())
                        return bytes
                    }
                }
                val next = Bitmap.createScaledBitmap(bitmap, (bitmap.width / 2).coerceAtLeast(1),
                    (bitmap.height / 2).coerceAtLeast(1), true)
                if (next !== bitmap) {
                    bitmap.recycle()
                    bitmap = next
                }
            }
            error("Image cannot be compressed within transfer capacity")
        } finally {
            bitmap.recycle()
        }
    }
}
