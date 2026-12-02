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
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Копия YUV-кадра в памяти: камера освобождает буфер сразу, обработка идёт позже. */
class Frame(val width: Int, val height: Int, val y: ByteArray, val u: ByteArray, val v: ByteArray) {

    /** Доля пересвеченных и очень тёмных пикселей (по яркости Y). */
    fun stats(): FloatArray {
        var clip = 0
        var dark = 0
        var cnt = 0
        var i = 0
        val step = max(1, y.size / 300_000)
        while (i < y.size) {
            val v = y[i].toInt() and 0xFF
            if (v >= 250) clip++
            if (v < 20) dark++
            cnt++
            i += step
        }
        return floatArrayOf(clip / cnt.toFloat(), dark / cnt.toFloat())
    }

    companion object {
        fun bytesFor(w: Int, h: Int): Long = w.toLong() * h + 2L * (w / 2) * (h / 2)

        fun from(image: Image): Frame {
            val w = image.width
            val h = image.height
            val cw = w / 2
            val ch = h / 2
            val y = ByteArray(w * h)
            val u = ByteArray(cw * ch)
            val v = ByteArray(cw * ch)
            val p = image.planes
            copyPlane(p[0].buffer, p[0].rowStride, p[0].pixelStride, w, h, y)
            copyPlane(p[1].buffer, p[1].rowStride, p[1].pixelStride, cw, ch, u)
            copyPlane(p[2].buffer, p[2].rowStride, p[2].pixelStride, cw, ch, v)
            return Frame(w, h, y, u, v)
        }

        private fun copyPlane(buf: ByteBuffer, rowStride: Int, pixelStride: Int, w: Int, h: Int, out: ByteArray) {
            val b = buf.duplicate()
            if (pixelStride == 1) {
                for (yy in 0 until h) {
                    b.position(yy * rowStride)
                    b.get(out, yy * w, min(w, b.limit() - yy * rowStride))
                }
                return
            }
            val rowLen = (w - 1) * pixelStride + 1
            val row = ByteArray(rowLen)
            for (yy in 0 until h) {
                val start = yy * rowStride
                val len = min(rowLen, b.limit() - start)
                if (len <= 0) break
                b.position(start)
                b.get(row, 0, len)
                val o = yy * w
                var x = 0
                var i = 0
                while (x < w && i < len) {
                    out[o + x] = row[i]
                    x++
                    i += pixelStride
                }
            }
        }
    }
}

/**
 * «Программный RAW»: складывает серию кадров (с одной или разной экспозицией)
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
    /** Готовое линейное RGB (например, из длинной выдержки) - тогда только «проявка». */
    prebuilt: FloatArray? = null,
) {
    private val n = width * height
    private val cw = width / 2
    private val ch = height / 2

    /** Взвешенная сумма линейного RGB, после finish() - итоговые значения. */
    private val acc = prebuilt ?: FloatArray(n * 3)
    private var wsum: FloatArray? = if (prebuilt == null) FloatArray(n) else null

    private var refY: ByteArray? = null
    private var refPyramid: List<Level>? = null

    // Текущий кадр
    private var fy = ByteArray(0)
    private var fu = ByteArray(0)
    private var fv = ByteArray(0)

    var frames = 0
        private set
    var lastShift = 0 to 0
        private set
    var lastExposure = 1f
        private set

    private val threads = max(2, min(8, Runtime.getRuntime().availableProcessors()))
    private val pool: ExecutorService = Executors.newFixedThreadPool(threads) { r ->
        Thread(r, "stack-merge").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }

    /** Перевод 8-битного значения (в гамме) в линейное 0..1. */
    private val lin = FloatArray(256) { i ->
        val v = i / 255f
        if (gamma22) v.toDouble().pow(2.2).toFloat()
        else if (v <= 0.04045f) v / 12.92f else ((v + 0.055) / 1.055).pow(2.4).toFloat()
    }

    private class Level(val w: Int, val h: Int, val data: ByteArray, val median: Int)

    // ---------- Добавление кадра ----------

    fun add(frame: Frame) {
        require(frame.width == width && frame.height == height) { "размер кадра изменился" }
        fy = frame.y
        fu = frame.u
        fv = frame.v
        if (refY == null) {
            refY = frame.y
            refPyramid = buildPyramid(frame.y)
            accumulate(0, 0, 1f, isRef = true)
        } else {
            val (dx, dy) = align(buildPyramid(frame.y))
            val e = relativeExposure(dx, dy)
            lastShift = dx to dy
            lastExposure = e
            accumulate(dx, dy, e, isRef = false)
        }
        frames++
    }

    /** Для проверки без камеры. */
    fun addFrame(y: ByteArray, u: ByteArray, v: ByteArray) = add(Frame(width, height, y, u, v))

    /** Итоговое значение пикселя (после finish). */
    fun pixel(x: Int, y: Int): FloatArray {
        val k = (y * width + x) * 3
        return floatArrayOf(acc[k], acc[k + 1], acc[k + 2])
    }

    // ---------- Выравнивание (медианные битовые карты) ----------

    private fun buildPyramid(y: ByteArray): List<Level> {
        val levels = ArrayList<Level>()
        var w = width
        var h = height
        var src = y
        levels.add(Level(w, h, src, median(src)))
        while (min(w, h) > 64) {
            val nw = w / 2
            val nh = h / 2
            val dst = ByteArray(nw * nh)
            val s = src
            val sw = w
            parallelRows(nh) { y0, y1 ->
                for (yy in y0 until y1) {
                    val r0 = (yy * 2) * sw
                    val r1 = r0 + sw
                    val o = yy * nw
                    for (xx in 0 until nw) {
                        val x2 = xx * 2
                        val sum = (s[r0 + x2].toInt() and 0xFF) + (s[r0 + x2 + 1].toInt() and 0xFF) +
                            (s[r1 + x2].toInt() and 0xFF) + (s[r1 + x2 + 1].toInt() and 0xFF)
                        dst[o + xx] = (sum shr 2).toByte()
                    }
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

    private fun align(pyr: List<Level>): Pair<Int, Int> {
        val ref = refPyramid ?: return 0 to 0
        var dx = 0
        var dy = 0
        for (li in pyr.indices.reversed()) {
            if (li < pyr.size - 1) { dx *= 2; dy *= 2 }
            val a = ref[li]
            val b = pyr[li]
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
            x0 = max(x0, cx - 512); x1 = min(x1, cx + 512)
            y0 = max(y0, cy - 512); y1 = min(y1, cy + 512)
        } else if (w * h > 1_000_000) {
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

    private fun relativeExposure(dx: Int, dy: Int): Float {
        val ry = refY ?: return 1f
        val ratios = FloatArray(60_000)
        var k = 0
        val step = max(1, Math.sqrt(n / 50_000.0).toInt())
        var y = max(0, -dy)
        val yEnd = min(height, height - dy)
        val xStart = max(0, -dx)
        val xEnd = min(width, width - dx)
        while (y < yEnd && k < ratios.size) {
            var x = xStart
            while (x < xEnd && k < ratios.size) {
                val r = ry[y * width + x].toInt() and 0xFF
                val f = fy[(y + dy) * width + x + dx].toInt() and 0xFF
                if (r in 25..230 && f in 25..230) ratios[k++] = lin[f] / lin[r]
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

    private fun parallelRows(rows: Int, body: (Int, Int) -> Unit) {
        val chunk = (rows + threads * 4 - 1) / (threads * 4)
        val tasks = ArrayList<Callable<Unit>>()
        var s = 0
        while (s < rows) {
            val a = s
            val b = min(rows, s + chunk)
            tasks.add(Callable { body(a, b) })
            s = b
        }
        pool.invokeAll(tasks).forEach { it.get() }
    }

    private fun accumulate(dx: Int, dy: Int, e: Float, isRef: Boolean) {
        parallelRows(height) { y0, y1 -> accumulateRows(y0, y1, dx, dy, e, isRef) }
    }

    private fun accumulateRows(y0: Int, y1: Int, dx: Int, dy: Int, e: Float, isRef: Boolean) {
        val invE = 1f / e
        val clipW = 1e-4f * invE * invE * invE
        val ws = wsum!!
        val ry = refY!!
        val fy = fy
        val fu = fu
        val fv = fv
        val lin = lin
        val acc = acc
        for (y in y0 until y1) {
            val sy = y + dy
            if (sy < 0 || sy >= height) continue
            val cRow = min(sy shr 1, ch - 1) * cw
            val rowOut = y * width
            val rowIn = sy * width
            val xs = max(0, -dx)
            val xe = min(width, width - dx)
            for (x in xs until xe) {
                val sx = x + dx
                val yi = fy[rowIn + sx].toInt() and 0xFF
                val yv = yi.toFloat()
                val ci = cRow + min(sx shr 1, cw - 1)
                val u = (fu[ci].toInt() and 0xFF) - 128f
                val v = (fv[ci].toInt() and 0xFF) - 128f
                val r8 = clamp8(yv + 1.402f * v)
                val g8 = clamp8(yv - 0.344136f * u - 0.714136f * v)
                val b8 = clamp8(yv + 1.772f * u)
                val m = max(r8, max(g8, b8))

                var w = if (m >= 250) clipW
                else if (m > 235) (250 - m) / 15f * e
                else min(1f, (m + 4) / 40f) * e
                val o = rowOut + x
                if (!isRef && deghost && m < 250) {
                    val rv = ry[o].toInt() and 0xFF
                    if (rv < 245) {
                        val lf = lin[yi] * invE
                        val lr = lin[rv]
                        val d = abs(lf - lr) / (lf + lr + 0.02f)
                        if (d > 0.08f) w *= max(0f, 1f - (d - 0.08f) / 0.12f)
                    }
                }
                if (w <= 0f) continue
                val k = o * 3
                acc[k] += w * lin[r8] * invE
                acc[k + 1] += w * lin[g8] * invE
                acc[k + 2] += w * lin[b8] * invE
                ws[o] += w
            }
        }
    }

    private fun clamp8(v: Float): Int = if (v <= 0f) 0 else if (v >= 255f) 255 else (v + 0.5f).toInt()

    // ---------- Итог ----------

    /** Нормирует сумму. Возвращает «белую точку» - максимум яркости относительно опорного кадра. */
    fun finish(): Float {
        val ws = wsum!!
        parallelRows(height) { y0, y1 ->
            for (i in y0 * width until y1 * width) {
                val w = ws[i]
                if (w > 0f) {
                    val inv = 1f / w
                    val k = i * 3
                    acc[k] *= inv; acc[k + 1] *= inv; acc[k + 2] *= inv
                }
            }
        }
        wsum = null
        refY = null
        refPyramid = null
        fy = ByteArray(0); fu = ByteArray(0); fv = ByteArray(0)
        return whitePoint()
    }

    /** 99.97-й перцентиль максимального канала, но не меньше 1. */
    fun whitePoint(): Float {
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

    // ---------- Автоэкспозиция и локальное тонирование ----------

    /** Параметры «проявки», рассчитанные по всему снимку. */
    class Look(val gainLog2: Float, val compression: Float, val midLog2: Float, val grid: FloatArray, val gw: Int, val gh: Int, val block: Int)

    /**
     * Анализ снимка как у фотоаппарата: средняя яркость -> экспозиция,
     * динамический диапазон -> насколько сжать света и вытянуть тени.
     */
    fun analyze(night: Boolean): Look {
        val block = max(8, min(width, height) / 160)
        val gw = (width + block - 1) / block
        val gh = (height + block - 1) / block
        val grid = FloatArray(gw * gh)
        // log2 средней яркости в каждом блоке
        parallelRows(gh) { g0, g1 ->
            for (gy in g0 until g1) for (gx in 0 until gw) {
                var sum = 0.0
                var c = 0
                val ys = gy * block
                val xs = gx * block
                var y = ys
                while (y < min(height, ys + block)) {
                    var x = xs
                    while (x < min(width, xs + block)) {
                        val k = (y * width + x) * 3
                        val l = 0.2126f * acc[k] + 0.7152f * acc[k + 1] + 0.0722f * acc[k + 2]
                        sum += l
                        c++
                        x += 3
                    }
                    y += 3
                }
                grid[gy * gw + gx] = log2((sum / max(1, c)).toFloat() + 1e-4f)
            }
        }
        val sorted = grid.copyOf()
        sorted.sort()
        val pLow = sorted[(sorted.size * 0.02).toInt()]
        val pHigh = sorted[min(sorted.size - 1, (sorted.size * 0.995).toInt())]
        val mid = sorted[sorted.size / 2] * 0.5f + grid.average().toFloat() * 0.5f

        // Экспозиция: средние тона -> 18% серого (ночью темнее, чтобы ночь осталась ночью).
        val target = if (night) log2(0.09f) else log2(0.18f)
        val gain = (target - mid).coerceIn(-2.5f, 3.5f)
        // Сжатие диапазона: всё, что шире ~7 ступеней, плавно сжимаем.
        val range = max(1f, pHigh - pLow)
        val compression = (7f / range).coerceIn(0.45f, 1f)

        val blurred = boxBlur(boxBlur(grid, gw, gh, max(2, gw / 20)), gw, gh, max(2, gw / 20))
        return Look(gain, compression, mid, blurred, gw, gh, block)
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var c = 0
            for (k in max(0, x - r)..min(w - 1, x + r)) { s += src[y * w + k]; c++ }
            tmp[y * w + x] = s / c
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var c = 0
            for (k in max(0, y - r)..min(h - 1, y + r)) { s += tmp[k * w + x]; c++ }
            out[y * w + x] = s / c
        }
        return out
    }

    private fun log2(v: Float): Float = (ln(v.toDouble()) / LN2).toFloat()

    /** Готовый к показу JPEG: экспозиция, сжатие светов, вытягивание теней, sRGB, поворот. */
    fun render(look: Look, rotation: Int): Bitmap {
        val enc = ByteArray(4097) { i ->
            val v = i / 4096f
            val s = if (v <= 0.0031308f) v * 12.92f else (1.055f * v.toDouble().pow(1 / 2.4).toFloat() - 0.055f)
            (s * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
        }
        val rot = rotation == 90 || rotation == 270
        val outW = if (rot) height else width
        val outH = if (rot) width else height
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val g = look.grid
        val gw = look.gw
        val gh = look.gh
        val c = look.compression
        val mid = look.midLog2
        val gain = look.gainLog2
        // Обходим строки ВЫХОДНОГО изображения, чтобы писать в Bitmap построчно.
        parallelRows(outH) { o0, o1 ->
            val row = IntArray(outW)
            for (oy in o0 until o1) {
                for (ox in 0 until outW) {
                    val x: Int
                    val y: Int
                    when (rotation) {
                        90 -> { x = oy; y = height - 1 - ox }
                        180 -> { x = width - 1 - ox; y = height - 1 - oy }
                        270 -> { x = width - 1 - oy; y = ox }
                        else -> { x = ox; y = oy }
                    }
                    val k = (y * width + x) * 3
                    val r = acc[k]; val gg = acc[k + 1]; val b = acc[k + 2]
                    val l = 0.2126f * r + 0.7152f * gg + 0.0722f * b + 1e-5f
                    // Базовый слой (размытая яркость) - билинейно из сетки.
                    val fx = (x.toFloat() / look.block - 0.5f).coerceIn(0f, (gw - 1).toFloat())
                    val fy = (y.toFloat() / look.block - 0.5f).coerceIn(0f, (gh - 1).toFloat())
                    val ix = fx.toInt(); val iy = fy.toInt()
                    val ax = fx - ix; val ay = fy - iy
                    val ix1 = min(ix + 1, gw - 1); val iy1 = min(iy + 1, gh - 1)
                    val base = (g[iy * gw + ix] * (1 - ax) + g[iy * gw + ix1] * ax) * (1 - ay) +
                        (g[iy1 * gw + ix] * (1 - ax) + g[iy1 * gw + ix1] * ax) * ay
                    // Сжимаем только крупные перепады яркости, мелкие детали остаются.
                    val logL = log2(l)
                    val newLog = mid + (base - mid) * c + (logL - base) + gain
                    var lo = exp(newLog * LN2F)
                    // Мягкое «плечо» для светов, как у плёнки.
                    lo = lo * (1f + lo / 6f) / (1f + lo) * 1.2f
                    val f = lo / l
                    val ri = enc[(r * f).coerceIn(0f, 1f).times(4096f).toInt()].toInt() and 0xFF
                    val gi = enc[(gg * f).coerceIn(0f, 1f).times(4096f).toInt()].toInt() and 0xFF
                    val bi = enc[(b * f).coerceIn(0f, 1f).times(4096f).toInt()].toInt() and 0xFF
                    row[ox] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                }
                synchronized(bmp) { bmp.setPixels(row, 0, outW, 0, oy, outW, 1) }
            }
        }
        return bmp
    }

    /** 16-битный линейный DNG (LinearRaw) - Lightroom открывает его как RAW. */
    fun writeDng(out: OutputStream, white: Float, extraExposureLog2: Float, orientation: Int, make: String, model: String) {
        val baseline = ln(white.toDouble()) / ln(2.0) + extraExposureLog2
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

    fun release() {
        pool.shutdownNow()
    }

    companion object {
        private val LN2 = ln(2.0)
        private val LN2F = ln(2.0).toFloat()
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
