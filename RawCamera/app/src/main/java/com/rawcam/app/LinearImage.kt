package com.rawcam.app

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Картинка в линейном RGB (float, 0..1 и выше для запаса по светам).
 * baselineEv - «базовая экспозиция» из DNG (как её применяет Lightroom).
 */
class LinearImage(val width: Int, val height: Int, val data: FloatArray, val baselineEv: Float, val isRaw: Boolean) {

    /** Почти максимум (99.97%) самого яркого канала - для мягкого «плеча» светов. */
    val whitePoint: Float by lazy {
        val n = width * height
        val step = max(1, n / 100_000)
        val s = FloatArray(n / step + 1)
        var k = 0
        var i = 0
        while (i < n) {
            val j = i * 3
            s[k++] = max(data[j], max(data[j + 1], data[j + 2]))
            i += step
        }
        val a = s.copyOf(k)
        a.sort()
        max(1f, a[min(k - 1, (k * 0.9997).toInt())])
    }

    companion object {
        private val SRGB_TO_LIN = FloatArray(256) { i ->
            val v = i / 255f
            if (v <= 0.04045f) v / 12.92f else ((v + 0.055) / 1.055).pow(2.4).toFloat()
        }

        /** Загрузка; maxSide - уменьшить для быстрого превью (null - полное разрешение). */
        fun load(resolver: ContentResolver, uri: Uri, mime: String?, maxSide: Int?): LinearImage {
            if (mime == CameraController.MIME_DNG || mime == "image/dng") {
                try {
                    loadLinearDng(resolver, uri, maxSide)?.let { return it }
                } catch (_: Exception) {
                }
            }
            return loadDecoded(resolver, uri, maxSide)
        }

        /** Обычные форматы (и «настоящие» DNG с матрицей Байера) - через системный декодер. */
        private fun loadDecoded(resolver: ContentResolver, uri: Uri, maxSide: Int?): LinearImage {
            val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                if (maxSide != null) {
                    val s = max(info.size.width, info.size.height)
                    if (s > maxSide) {
                        val k = maxSide.toFloat() / s
                        d.setTargetSize(max(1, (info.size.width * k).toInt()), max(1, (info.size.height * k).toInt()))
                    }
                }
            }
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            bmp.recycle()
            val out = FloatArray(w * h * 3)
            for (i in px.indices) {
                val c = px[i]
                out[i * 3] = SRGB_TO_LIN[(c shr 16) and 0xFF]
                out[i * 3 + 1] = SRGB_TO_LIN[(c shr 8) and 0xFF]
                out[i * 3 + 2] = SRGB_TO_LIN[c and 0xFF]
            }
            return LinearImage(w, h, out, 0f, false)
        }

        /** Наш DNG (LinearRaw, 16 бит, 3 канала, без сжатия) - читаем напрямую, без потерь. */
        private fun loadLinearDng(resolver: ContentResolver, uri: Uri, maxSide: Int?): LinearImage? {
            val pfd = resolver.openFileDescriptor(uri, "r") ?: return null
            pfd.use {
                FileInputStream(it.fileDescriptor).channel.use { ch ->
                    val head = read(ch, 0, 8)
                    val order = if (head.get(0) == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
                    head.order(order)
                    if (head.getShort(2).toInt() != 42) return null
                    val ifd = head.getInt(4).toLong()
                    val cnt = read(ch, ifd, 2).order(order).short.toInt() and 0xFFFF
                    val e = read(ch, ifd + 2, cnt * 12).order(order)
                    var w = 0; var h = 0; var photometric = 0; var spp = 0; var bps = 0; var comp = 1
                    var stripOffset = -1L; var orientation = 1; var baseline = 0f
                    for (i in 0 until cnt) {
                        val p = i * 12
                        val tag = e.getShort(p).toInt() and 0xFFFF
                        val type = e.getShort(p + 2).toInt() and 0xFFFF
                        val count = e.getInt(p + 4)
                        fun value(): Long = when (type) {
                            3 -> (e.getShort(p + 8).toInt() and 0xFFFF).toLong()
                            else -> e.getInt(p + 8).toLong() and 0xFFFFFFFFL
                        }
                        when (tag) {
                            256 -> w = value().toInt()
                            257 -> h = value().toInt()
                            258 -> bps = if (count == 1) value().toInt() else read(ch, value(), 2).order(order).short.toInt()
                            259 -> comp = value().toInt()
                            262 -> photometric = value().toInt()
                            273 -> stripOffset = if (count == 1) value() else read(ch, value(), 4).order(order).int.toLong()
                            274 -> orientation = value().toInt()
                            277 -> spp = value().toInt()
                            50730 -> {
                                val r = read(ch, value(), 8).order(order)
                                val num = r.int; val den = r.int
                                if (den != 0) baseline = num.toFloat() / den
                            }
                        }
                    }
                    if (photometric != 34892 || spp != 3 || bps != 16 || comp != 1 || stripOffset < 0 || w <= 0 || h <= 0) return null

                    // Уменьшение: берём каждую k-ю строку, по горизонтали усредняем k пикселей.
                    val k = if (maxSide == null) 1 else max(1, ceil(max(w, h).toFloat() / maxSide).toInt())
                    val ow = w / k
                    val oh = h / k
                    val out = FloatArray(ow * oh * 3)
                    val rowBytes = w * 6
                    val buf = ByteBuffer.allocate(rowBytes).order(order)
                    for (oy in 0 until oh) {
                        buf.clear()
                        var pos = stripOffset + (oy * k).toLong() * rowBytes
                        while (buf.hasRemaining()) {
                            val r = ch.read(buf, pos)
                            if (r <= 0) break
                            pos += r
                        }
                        buf.flip()
                        val sh = buf.asShortBuffer()
                        for (ox in 0 until ow) {
                            var r = 0f; var g = 0f; var b = 0f
                            for (j in 0 until k) {
                                val idx = (ox * k + j) * 3
                                r += (sh.get(idx).toInt() and 0xFFFF)
                                g += (sh.get(idx + 1).toInt() and 0xFFFF)
                                b += (sh.get(idx + 2).toInt() and 0xFFFF)
                            }
                            val s = 1f / (65535f * k)
                            val o = (oy * ow + ox) * 3
                            out[o] = r * s; out[o + 1] = g * s; out[o + 2] = b * s
                        }
                    }
                    val img = LinearImage(ow, oh, out, baseline, true)
                    return rotate(img, orientation)
                }
            }
        }

        private fun read(ch: FileChannel, pos: Long, len: Int): ByteBuffer {
            val b = ByteBuffer.allocate(len)
            var p = pos
            while (b.hasRemaining()) {
                val r = ch.read(b, p)
                if (r <= 0) break
                p += r
            }
            b.flip()
            return b
        }

        /** Старые DNG с флагом поворота (6, 3, 8) - поворачиваем данные. */
        private fun rotate(img: LinearImage, orientation: Int): LinearImage {
            val deg = when (orientation) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
            if (deg == 0) return img
            val w = img.width; val h = img.height
            val rot = deg == 90 || deg == 270
            val ow = if (rot) h else w
            val oh = if (rot) w else h
            val out = FloatArray(img.data.size)
            for (oy in 0 until oh) for (ox in 0 until ow) {
                val x: Int; val y: Int
                when (deg) {
                    90 -> { x = oy; y = h - 1 - ox }
                    180 -> { x = w - 1 - ox; y = h - 1 - oy }
                    else -> { x = w - 1 - oy; y = ox }
                }
                val s = (y * w + x) * 3
                val d = (oy * ow + ox) * 3
                out[d] = img.data[s]; out[d + 1] = img.data[s + 1]; out[d + 2] = img.data[s + 2]
            }
            return LinearImage(ow, oh, out, img.baselineEv, img.isRaw)
        }

        /** Маленькая картинка для сетки галереи. */
        fun thumbnail(resolver: ContentResolver, uri: Uri, mime: String?, side: Int): Bitmap? {
            if (mime != CameraController.MIME_DNG) {
                try {
                    return resolver.loadThumbnail(uri, android.util.Size(side, side), null)
                } catch (_: Exception) {
                }
            }
            return try {
                val img = load(resolver, uri, mime, side * 2)
                Developer(img).renderBitmap(Developer.Params())
            } catch (_: Exception) {
                null
            }
        }
    }
}
