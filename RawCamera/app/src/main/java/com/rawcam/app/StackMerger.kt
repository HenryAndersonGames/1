package com.rawcam.app

import android.graphics.Bitmap
import android.media.Image
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * «Программный RAW»: складывает серию YUV-кадров (с одной или разной экспозицией)
 * в одно линейное изображение с плавающей точкой.
 *
 * - выравнивание кадров (сдвиг) методом медианных битовых карт - не зависит от экспозиции;
 * - относительная экспозиция каждого кадра считается по самим пикселям;
 * - веса: пересвеченные пиксели не учитываются, более светлые кадры дают чище тени;
 * - подавление «призраков»: то, что сдвинулось относительно опорного кадра, не смешивается.
 */
class StackMerger(
    val width: Int,
    val height: Int,
    private val deghost: Boolean,
    private val gamma22: Boolean,
) {
    private val n = width * height
    private val cw = width / 2
    private val ch = height / 2

    /** Сумма взвешенной линейной яркости RGB, после finish() - итоговые значения. */
    private val acc = FloatArray(n * 3)
    private val wsum = FloatArray(n)

    private val refY = ByteArray(n)
    private var refPyramid: List<Level>? = null
    private var hasRef = false

    // Буферы текущего кадра
    private val fy = ByteArray(n)
    private val fu = ByteArray(cw * ch)
    private val fv = ByteArray(cw * ch)

    var frames = 0
        private set

    private val threads = max(2, min(8, Runtime.getRuntime().availableProcessors()))
    private val pool: ExecutorService = Executors.newFixedThreadPool(threads)

    /** Перевод 8-битного значения (в гамме) в линейное 0..1. */
    private val lin = FloatArray(256) { i ->
        val v = i / 255f
        if (gamma22) v.toDouble().pow(2.2).toFloat()
        else if (v <= 0.04045f) v / 12.92f else ((v + 0.055) / 1.055).pow(2.4).toFloat()
    }

    private class Level(val w: Int, val h: Int, val data: ByteArray, val median: Int)

    // ---------- Добавление кадра ----------

    fun addFrame(image: Image) {
        copyPlanes(image)
        addCurrent()
    }

    /** Для проверки без камеры: кадр из готовых плоскостей Y, U, V. */
    fun addFrame(y: ByteArray, u: ByteArray, v: ByteArray) {
        System.arraycopy(y, 0, fy, 0, n)
        System.arraycopy(u, 0, fu, 0, fu.size)
        System.arraycopy(v, 0, fv, 0, fv.size)
        addCurrent()
    }

    /** Последний найденный сдвиг (для отладки). */
    var lastShift = 0 to 0
        private set
    var lastExposure = 1f
        private set

    /** Итоговое значение пикселя (после finish). */
    fun pixel(x: Int, y: Int): FloatArray {
        val k = (y * width + x) * 3
        return floatArrayOf(acc[k], acc[k + 1], acc[k + 2])
    }

    private fun addCurrent() {
        if (!hasRef) {
            System.arraycopy(fy, 0, refY, 0, n)
            refPyramid = buildPyramid(refY)
            accumulate(0, 0, 1f, isRef = true)
            hasRef = true
        } else {
            val (dx, dy) = align(buildPyramid(fy))
            val e = relativeExposure(dx, dy)
            lastShift = dx to dy
            lastExposure = e
            accumulate(dx, dy, e, isRef = false)
        }
        frames++
    }

    private fun copyPlanes(image: Image) {
        val planes = image.planes
        val yp = planes[0]
        copyPlane(yp.buffer, yp.rowStride, yp.pixelStride, width, height, fy)
        copyPlane(planes[1].buffer, planes[1].rowStride, planes[1].pixelStride, cw, ch, fu)
        copyPlane(planes[2].buffer, planes[2].rowStride, planes[2].pixelStride, cw, ch, fv)
    }

    private fun copyPlane(buf: ByteBuffer, rowStride: Int, pixelStride: Int, w: Int, h: Int, out: ByteArray) {
        val b = buf.duplicate()
        if (pixelStride == 1) {
            for (y in 0 until h) {
                b.position(y * rowStride)
                b.get(out, y * w, w)
            }
        } else {
            val rowLen = (w - 1) * pixelStride + 1
            val row = ByteArray(rowLen)
            for (y in 0 until h) {
                val start = y * rowStride
                val len = min(rowLen, b.limit() - start)
                b.position(start)
                b.get(row, 0, len)
                val o = y * w
                var x = 0
                while (x < w) {
                    val i = x * pixelStride
                    out[o + x] = if (i < len) row[i] else row[len - 1]
                    x++
                }
            }
        }
    }

    // ---------- Выравнивание (медианные битовые карты) ----------

    private fun buildPyramid(y: ByteArray): List<Level> {
        val levels = ArrayList<Level>()
        var w = width
        var h = height
        var src = y
        // Уровень 0 - полное разрешение, дальше уменьшение в 2 раза.
        levels.add(Level(w, h, src, median(src)))
        while (min(w, h) > 64) {
            val nw = w / 2
            val nh = h / 2
            val dst = ByteArray(nw * nh)
            for (yy in 0 until nh) {
                val r0 = (yy * 2) * w
                val r1 = r0 + w
                val o = yy * nw
                for (xx in 0 until nw) {
                    val x2 = xx * 2
                    val s = (src[r0 + x2].toInt() and 0xFF) + (src[r0 + x2 + 1].toInt() and 0xFF) +
                        (src[r1 + x2].toInt() and 0xFF) + (src[r1 + x2 + 1].toInt() and 0xFF)
                    dst[o + xx] = (s shr 2).toByte()
                }
            }
            levels.add(Level(nw, nh, dst, median(dst)))
            src = dst
            w = nw
            h = nh
        }
        return levels
    }

    private fun median(a: ByteArray): Int {
        val hist = IntArray(256)
        val step = max(1, a.size / 200_000)
        var cnt = 0
        var i = 0
        while (i < a.size) { hist[a[i].toInt() and 0xFF]++; cnt++; i += step }
        var s = 0
        for (v in 0 until 256) { s += hist[v]; if (s >= cnt / 2) return v }
        return 128
    }

    /** Возвращает сдвиг кадра относительно опорного: пиксель (x,y) опорного = (x+dx, y+dy) кадра. */
    private fun align(pyr: List<Level>): Pair<Int, Int> {
        val ref = refPyramid ?: return 0 to 0
        var dx = 0
        var dy = 0
        for (li in pyr.indices.reversed()) {
            if (li < pyr.size - 1) { dx *= 2; dy *= 2 }
            val a = ref[li]
            val b = pyr[li]
            // На полном разрешении считаем только по центральной области - этого хватает.
            val crop = li == 0
            var best = Long.MAX_VALUE
            var bx = dx
            var by = dy
            for (oy in -1..1) for (ox in -1..1) {
                val c = xorCount(a, b, dx + ox, dy + oy, crop)
                if (c < best) { best = c; bx = dx + ox; by = dy + oy }
            }
            dx = bx
            dy = by
        }
        val limit = min(width, height) / 4
        return dx.coerceIn(-limit, limit) to dy.coerceIn(-limit, limit)
    }

    private fun xorCount(a: Level, b: Level, dx: Int, dy: Int, crop: Boolean): Long {
        val w = a.w
        val h = a.h
        var x0 = max(0, -dx)
        var x1 = min(w, w - dx)
        var y0 = max(0, -dy)
        var y1 = min(h, h - dy)
        var step = 1
        if (crop) {
            val cx = w / 2
            val cy = h / 2
            x0 = max(x0, cx - 640); x1 = min(x1, cx + 640)
            y0 = max(y0, cy - 640); y1 = min(y1, cy + 640)
        } else if (w * h > 1_500_000) {
            step = 2
        }
        if (x1 <= x0 || y1 <= y0) return Long.MAX_VALUE
        val ma = a.median
        val mb = b.median
        var count = 0L
        var total = 0L
        var y = y0
        while (y < y1) {
            val ra = y * w
            val rb = (y + dy) * w + dx
            var x = x0
            while (x < x1) {
                val va = a.data[ra + x].toInt() and 0xFF
                val vb = b.data[rb + x].toInt() and 0xFF
                if (abs(va - ma) > 4 && abs(vb - mb) > 4) {
                    total++
                    if ((va > ma) != (vb > mb)) count++
                }
                x += step
            }
            y += step
        }
        if (total < 1000) return Long.MAX_VALUE
        return count * 1_000_000L / total
    }

    // ---------- Относительная экспозиция ----------

    /** Во сколько раз кадр светлее опорного (по линейной яркости хорошо экспонированных пикселей). */
    private fun relativeExposure(dx: Int, dy: Int): Float {
        val ratios = FloatArray(60_000)
        var k = 0
        val step = max(1, (n / 50_000.0).let { Math.sqrt(it) }.toInt())
        var y = max(0, -dy)
        val yEnd = min(height, height - dy)
        val xStart = max(0, -dx)
        val xEnd = min(width, width - dx)
        while (y < yEnd && k < ratios.size) {
            var x = xStart
            while (x < xEnd && k < ratios.size) {
                val r = refY[y * width + x].toInt() and 0xFF
                val f = fy[(y + dy) * width + x + dx].toInt() and 0xFF
                if (r in 25..230 && f in 25..230) {
                    ratios[k++] = lin[f] / lin[r]
                }
                x += step
            }
            y += step
        }
        if (k < 500) return 1f
        val sorted = ratios.copyOf(k)
        sorted.sort()
        return sorted[k / 2]
    }

    // ---------- Сложение ----------

    private fun accumulate(dx: Int, dy: Int, e: Float, isRef: Boolean) {
        val tasks = ArrayList<Callable<Unit>>()
        val chunk = (height + threads - 1) / threads
        for (t in 0 until threads) {
            val ys = t * chunk
            val ye = min(height, ys + chunk)
            if (ys >= ye) continue
            tasks.add(Callable { accumulateRows(ys, ye, dx, dy, e, isRef) })
        }
        pool.invokeAll(tasks).forEach { it.get() }
    }

    private fun accumulateRows(y0: Int, y1: Int, dx: Int, dy: Int, e: Float, isRef: Boolean) {
        val invE = 1f / e
        val clipW = 1e-4f * invE * invE * invE // пересвет: почти не учитываем, самый тёмный кадр «побеждает»
        for (y in y0 until y1) {
            val sy = y + dy
            if (sy < 0 || sy >= height) continue
            val cy = min(sy / 2, ch - 1)
            val rowOut = y * width
            val rowIn = sy * width
            val xs = max(0, -dx)
            val xe = min(width, width - dx)
            for (x in xs until xe) {
                val sx = x + dx
                val yv = (fy[rowIn + sx].toInt() and 0xFF).toFloat()
                val ci = cy * cw + min(sx / 2, cw - 1)
                val u = (fu[ci].toInt() and 0xFF) - 128f
                val v = (fv[ci].toInt() and 0xFF) - 128f
                val r8 = clamp8(yv + 1.402f * v)
                val g8 = clamp8(yv - 0.344136f * u - 0.714136f * v)
                val b8 = clamp8(yv + 1.772f * u)
                val m = max(r8, max(g8, b8))

                var w = when {
                    m >= 250 -> clipW
                    m > 235 -> (250 - m) / 15f * e
                    else -> min(1f, (m + 4) / 40f) * e
                }
                val o = rowOut + x
                if (!isRef && deghost && m < 250) {
                    val ry = refY[o].toInt() and 0xFF
                    if (ry < 245) {
                        val lf = lin[yv.toInt()] * invE
                        val lr = lin[ry]
                        val d = abs(lf - lr) / (lf + lr + 0.02f)
                        if (d > 0.08f) w *= max(0f, 1f - (d - 0.08f) / 0.12f)
                    }
                }
                if (w <= 0f) continue
                val k = o * 3
                acc[k] += w * lin[r8] * invE
                acc[k + 1] += w * lin[g8] * invE
                acc[k + 2] += w * lin[b8] * invE
                wsum[o] += w
            }
        }
    }

    private fun clamp8(v: Float): Int = when {
        v <= 0f -> 0
        v >= 255f -> 255
        else -> (v + 0.5f).toInt()
    }

    // ---------- Итог ----------

    /** Нормирует сумму. Возвращает «белую точку» - максимальную яркость относительно опорного кадра. */
    fun finish(): Float {
        for (i in 0 until n) {
            val w = wsum[i]
            val k = i * 3
            if (w > 0f) {
                val inv = 1f / w
                acc[k] *= inv; acc[k + 1] *= inv; acc[k + 2] *= inv
            }
        }
        pool.shutdown()
        // 99.97-й перцентиль максимального канала, но не меньше 1.
        val step = max(1, n / 200_000)
        val sample = FloatArray(n / step + 1)
        var k = 0
        var i = 0
        while (i < n) {
            val j = i * 3
            sample[k++] = max(acc[j], max(acc[j + 1], acc[j + 2]))
            i += step
        }
        val s = sample.copyOf(k)
        s.sort()
        return max(1f, s[min(k - 1, (k * 0.9997).toInt())])
    }

    /** 16-битный линейный DNG (LinearRaw) - Lightroom открывает его как RAW. */
    fun writeDng(out: OutputStream, white: Float, orientation: Int, make: String, model: String) {
        val baseline = ln(white.toDouble()) / ln(2.0)
        LinearDng.write(BufferedOutputStream(out, 1 shl 20), width, height, orientation, baseline, make, model) { y, row ->
            val scale = 65535f / white
            var k = y * width * 3
            var o = 0
            for (x in 0 until width * 3) {
                val v = (acc[k++] * scale + 0.5f).toInt().coerceIn(0, 65535)
                row[o++] = (v and 0xFF).toByte()
                row[o++] = (v shr 8).toByte()
            }
        }
    }

    /** JPEG-просмотр: мягкое сжатие светов (если есть HDR-запас) + sRGB-гамма, с поворотом. */
    fun toBitmap(white: Float, rotation: Int): Bitmap {
        val enc = ByteArray(4097) { i ->
            val v = i / 4096f
            val s = if (v <= 0.0031308f) v * 12.92f else (1.055f * v.toDouble().pow(1 / 2.4).toFloat() - 0.055f)
            (s * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
        }
        val hdr = white > 1.05f
        val w2 = white * white
        val outW = if (rotation == 90 || rotation == 270) height else width
        val outH = if (rotation == 90 || rotation == 270) width else height
        val px = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val k = (y * width + x) * 3
                var r = acc[k]; var g = acc[k + 1]; var b = acc[k + 2]
                if (hdr) {
                    val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    if (l > 0f) {
                        val f = (1f + l / w2) / (1f + l)
                        r *= f; g *= f; b *= f
                    }
                }
                val ri = enc[(r.coerceIn(0f, 1f) * 4096f).toInt()].toInt() and 0xFF
                val gi = enc[(g.coerceIn(0f, 1f) * 4096f).toInt()].toInt() and 0xFF
                val bi = enc[(b.coerceIn(0f, 1f) * 4096f).toInt()].toInt() and 0xFF
                val (ox, oy) = when (rotation) {
                    90 -> (height - 1 - y) to x
                    180 -> (width - 1 - x) to (height - 1 - y)
                    270 -> y to (width - 1 - x)
                    else -> x to y
                }
                px[oy * outW + ox] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
        }
        return Bitmap.createBitmap(px, outW, outH, Bitmap.Config.ARGB_8888)
    }

    fun release() {
        pool.shutdownNow()
    }
}

/** Минимальный писатель DNG для линейных RGB-данных (16 бит, без сжатия). */
object LinearDng {

    private const val SHORT = 3
    private const val LONG = 4
    private const val ASCII = 2
    private const val BYTE = 1
    private const val RATIONAL = 5
    private const val SRATIONAL = 10

    private class Entry(val tag: Int, val type: Int, val count: Int, val data: ByteArray)

    fun write(
        out: OutputStream,
        w: Int,
        h: Int,
        orientationDeg: Int,
        baselineExposure: Double,
        make: String,
        model: String,
        rowProvider: (y: Int, row: ByteArray) -> Unit,
    ) {
        val orientation = when (orientationDeg) { 90 -> 6; 180 -> 3; 270 -> 8; else -> 1 }
        val entries = ArrayList<Entry>()
        fun shorts(tag: Int, vararg v: Int) = entries.add(Entry(tag, SHORT, v.size, le(v.size * 2) { b -> v.forEach { b.putShort(it.toShort()) } }))
        fun longs(tag: Int, vararg v: Int) = entries.add(Entry(tag, LONG, v.size, le(v.size * 4) { b -> v.forEach { b.putInt(it) } }))
        fun ascii(tag: Int, s: String) { val a = (s + "\u0000").toByteArray(Charsets.US_ASCII); entries.add(Entry(tag, ASCII, a.size, a)) }
        fun bytes(tag: Int, vararg v: Int) = entries.add(Entry(tag, BYTE, v.size, ByteArray(v.size) { v[it].toByte() }))
        fun srats(tag: Int, vararg v: Double) = entries.add(Entry(tag, SRATIONAL, v.size, le(v.size * 8) { b -> v.forEach { b.putInt((it * 10000).roundToInt()); b.putInt(10000) } }))
        fun rats(tag: Int, vararg v: Double) = entries.add(Entry(tag, RATIONAL, v.size, le(v.size * 8) { b -> v.forEach { b.putInt((it * 10000).roundToInt()); b.putInt(10000) } }))

        val dataSize = w * h * 6
        longs(254, 0)
        longs(256, w)
        longs(257, h)
        shorts(258, 16, 16, 16)
        shorts(259, 1)
        shorts(262, 34892) // LinearRaw
        ascii(271, make)
        ascii(272, model)
        longs(273, 0) // StripOffsets - заполним ниже
        shorts(274, orientation)
        shorts(277, 3)
        longs(278, h)
        longs(279, dataSize)
        shorts(284, 1)
        ascii(305, "RawCamera stacked RAW")
        bytes(50706, 1, 4, 0, 0)
        bytes(50707, 1, 1, 0, 0)
        ascii(50708, "$make $model (stack)")
        longs(50717, 65535, 65535, 65535)
        // XYZ (D65) -> линейный sRGB
        srats(50721, 3.2406, -1.5372, -0.4986, -0.9689, 1.8758, 0.0415, 0.0557, -0.2040, 1.0570)
        rats(50728, 1.0, 1.0, 1.0)
        srats(50730, baselineExposure)
        shorts(50778, 21) // D65
        entries.sortBy { it.tag }

        val ifdOffset = 8
        val ifdSize = 2 + entries.size * 12 + 4
        var extra = ifdOffset + ifdSize
        val extraOffsets = IntArray(entries.size)
        for ((i, e) in entries.withIndex()) {
            if (e.data.size > 4) {
                extraOffsets[i] = extra
                extra += (e.data.size + 1) and 1.inv()
            }
        }
        val dataOffset = extra
        val stripIdx = entries.indexOfFirst { it.tag == 273 }
        entries[stripIdx] = Entry(273, LONG, 1, le(4) { it.putInt(dataOffset) })

        val head = le(dataOffset) { b ->
            b.put('I'.code.toByte()); b.put('I'.code.toByte()); b.putShort(42); b.putInt(ifdOffset)
            b.putShort(entries.size.toShort())
            for ((i, e) in entries.withIndex()) {
                b.putShort(e.tag.toShort()); b.putShort(e.type.toShort()); b.putInt(e.count)
                if (e.data.size <= 4) {
                    b.put(e.data); repeat(4 - e.data.size) { b.put(0) }
                } else {
                    b.putInt(extraOffsets[i])
                }
            }
            b.putInt(0)
            for ((i, e) in entries.withIndex()) {
                if (e.data.size > 4) {
                    b.position(extraOffsets[i])
                    b.put(e.data)
                }
            }
        }
        out.write(head)
        val row = ByteArray(w * 6)
        for (y in 0 until h) {
            rowProvider(y, row)
            out.write(row)
        }
        out.flush()
    }

    private fun le(size: Int, fill: (ByteBuffer) -> Unit): ByteArray {
        val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        fill(b)
        return b.array()
    }
}
