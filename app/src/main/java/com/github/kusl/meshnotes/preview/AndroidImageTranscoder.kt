package com.github.kusl.meshnotes.preview

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import com.github.kusl.meshnotes.core.ImageException
import com.github.kusl.meshnotes.core.ImageTranscoder
import com.github.kusl.meshnotes.core.PreviewImage
import com.github.kusl.meshnotes.core.Thumbnail
import java.io.ByteArrayOutputStream

/**
 * Turns a downloaded image into a small WebP thumbnail with the platform codecs: bounds first,
 * a refusal for anything absurdly large, subsampled decoding so a big photo never fills memory,
 * then ~[targetWidth] px wide at falling quality until it fits [targetBytes]. The original is
 * never kept.
 */
class AndroidImageTranscoder(
    private val targetWidth: Int = 400,
    private val targetBytes: Int = 30 * 1024,
) : ImageTranscoder {

    override fun transcode(source: ByteArray): Thumbnail {
        val (width, height) = bounds(source) ?: throw ImageException("Not a decodable image")
        if (width > MAX_SOURCE_SIDE || height > MAX_SOURCE_SIDE || width.toLong() * height > MAX_SOURCE_PIXELS) {
            throw ImageException("Image is $width x $height, over the limit")
        }
        var sample = 1
        while (width / (sample * 2) >= targetWidth) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(source, 0, source.size, options) ?: throw ImageException("Not a decodable image")
        var current = fit(decoded, targetWidth)
        if (current !== decoded) decoded.recycle()
        try {
            var best: Thumbnail? = null
            for (step in 0 until SHRINK_STEPS) {
                for (quality in QUALITIES) {
                    val bytes = encode(current, quality)
                    if (best == null || bytes.size < best.webp.size) best = Thumbnail(bytes, current.width, current.height)
                    if (bytes.size <= targetBytes) return Thumbnail(bytes, current.width, current.height)
                }
                if (current.width <= MIN_WIDTH) break
                val smaller = fit(current, (current.width * 3 / 4).coerceAtLeast(MIN_WIDTH))
                if (smaller !== current) current.recycle()
                current = smaller
            }
            val result = best ?: throw ImageException("WebP encoding failed")
            if (result.webp.size > PreviewImage.MAX_BYTES) throw ImageException("The thumbnail is still ${result.webp.size} bytes")
            return result
        } finally {
            current.recycle()
        }
    }

    override fun isDecodable(bytes: ByteArray): Boolean {
        val (w, h) = bounds(bytes) ?: return false
        return w <= PreviewImage.MAX_SIDE && h <= PreviewImage.MAX_SIDE
    }

    private fun bounds(bytes: ByteArray): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return if (options.outWidth > 0 && options.outHeight > 0) options.outWidth to options.outHeight else null
    }

    /** [width] wide at most, and never taller than [MAX_THUMB_HEIGHT] (the top is kept). */
    private fun fit(bitmap: Bitmap, width: Int): Bitmap {
        val scaled = if (bitmap.width > width) {
            Bitmap.createScaledBitmap(bitmap, width, (bitmap.height.toLong() * width / bitmap.width).toInt().coerceAtLeast(1), true)
        } else {
            bitmap
        }
        if (scaled.height <= MAX_THUMB_HEIGHT) return scaled
        val cropped = Bitmap.createBitmap(scaled, 0, 0, scaled.width, MAX_THUMB_HEIGHT)
        if (scaled !== bitmap && cropped !== scaled) scaled.recycle()
        return cropped
    }

    private fun encode(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else legacyWebp()
        if (!bitmap.compress(format, quality, out)) throw ImageException("WebP encoding failed")
        return out.toByteArray()
    }

    // WEBP is deprecated from API 30 in favour of WEBP_LOSSY, which doesn't exist on 26-29.
    @Suppress("DEPRECATION")
    private fun legacyWebp() = Bitmap.CompressFormat.WEBP

    private companion object {
        const val MAX_SOURCE_SIDE = 8_192
        const val MAX_SOURCE_PIXELS = 40_000_000L
        const val MAX_THUMB_HEIGHT = 800
        const val MIN_WIDTH = 160
        const val SHRINK_STEPS = 3
        val QUALITIES = intArrayOf(80, 70, 60, 50, 40, 30)
    }
}
