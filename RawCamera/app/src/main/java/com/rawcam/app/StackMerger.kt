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
import kotlin.math.cos
import kotlin.math.sin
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
 * - выравнивание: сдвиг + поворот с субпиксельной точностью (фазовая корреляция), билинейная интерполяция;
 * - смазанные кадры отбрасываются (отбор по резкости);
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

    private val acc = prebuilt ?: FloatArray(n * 3)
    private var wsum: FloatArray? = if (prebuilt == null) FloatArray(n) else null

    private var refY: ByteArray? = null
    private var refSharp = 0f
    private var lastT = Transform.ZERO

    var frames = 0
        private set
    var blurry = 0
        private set
    var unaligned = 0
        private set
    var lastTransform = Transform.ZERO
        private set
    var lastExposure = 1f
        private set

    private val threads = max(2, min(8, Runtime.getRuntime().availableProcessors()))
    private val pool: ExecutorService = Executors.newFixedThreadPool(threads) { r ->
        Thread(r, "stack-merge").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }
    private val aligner = Aligner(width, height, pool, threads)

    /** Перевод 8-битного значения (в гамме) в линейное 0..1. */
    private val lin = FloatArray(256) { i ->
        val v = i / 255f
        if (gamma22) v.toDouble().pow(2.2).toFloat()
        else if (v <= 0.04045f) v / 12.92f else ((v + 0.055) / 1.055).pow(2.4).toFloat()
    }

    // ---------- Добавление кадра ----------

    /** true - кадр добавлен; false - отброшен (смазан или не выровнялся). */
    fun add(frame: Frame): Boolean {
        require(frame.width == width && frame.height == height) { "размер кадра изменился" }
        if (refY == null) {
            refY = frame.y
            refSharp = aligner.sharpness(frame.y)
            aligner.initRef(frame.y)
            accumulate(frame, Transform.ZERO, 1f, isRef = true)
            frames++
            return true
        }
        val t = aligner.estimate(frame.y, lastT)
        if (t == null) {
            unaligned++
            return false
        }
        val e = relativeExposure(frame.y, t)
        // Кадр той же экспозиции, но заметно мягче опорного - дрогнула рука, не берём.
        if (e in 0.7f..1.4f && aligner.sharpness(frame.y) < refSharp * 0.6f) {
            blurry++
            return false
        }
        lastT = t
        lastTransform = t
        lastExposure = e
        accumulate(frame, t, e, isRef = false)
        frames++
        return true
    }

    /** Для проверки без камеры. */
    fun addFrame(y: ByteArray, u: ByteArray, v: ByteArray) = add(Frame(width, height, y, u, v))

    /** Итоговое значение пикселя (после finish). */
    fun pixel(x: Int, y: Int): FloatArray {
        val k = (y * width + x) * 3
        return floatArrayOf(acc[k], acc[k + 1], acc[k + 2])
    }

    // ---------- Относительная экспозиция ----------

    /** Во сколько раз кадр светлее опорного (по хорошо экспонированным пикселям). */
    private fun relativeExposure(fy: ByteArray, t: Transform): Float {
        val ry = refY ?: return 1f
        val ratios = FloatArray(60_000)
        var k = 0
        val step = max(1, Math.sqrt(n / 50_000.0).toInt())
        val cs = cos(t.angle); val sn = sin(t.angle)
        val cx = width / 2f; val cy = height / 2f
        var y = 0
        while (y < height && k < ratios.size) {
            var x = 0
            while (x < width && k < ratios.size) {
                val qx = x - cx; val qy = y - cy
                val sx = (cs * qx - sn * qy + cx + t.tx).roundToInt()
                val sy = (sn * qx + cs * qy + cy + t.ty).roundToInt()
                if (sx in 0 until width && sy in 0 until height) {
                    val r = ry[y * width + x].toInt() and 0xFF
                    val f = fy[sy * width + sx].toInt() and 0xFF
                    if (r in 25..230 && f in 25..230) ratios[k++] = lin[f] / lin[r]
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

    private fun accumulate(f: Frame, t: Transform, e: Float, isRef: Boolean) {
        val invE = 1f / e
        val clipW = 1e-4f * invE * invE * invE
        val ws = wsum!!
        val ry = refY!!
        val fy = f.y; val fu = f.u; val fv = f.v
        val lin = lin
        val acc = acc
        val cs = cos(t.angle); val sn = sin(t.angle)
        val cx = width / 2f; val cy = height / 2f
        parallelRows(height) { y0, y1 ->
            for (y in y0 until y1) {
                val ry0 = y - cy
                var sx = -sn * ry0 + cx + t.tx - cs * cx
                var sy = cs * ry0 + cy + t.ty - sn * cx
                val rowOut = y * width
                for (x in 0 until width) {
                    val px = sx; val py = sy
                    sx += cs; sy += sn
                    if (px < 0f || py < 0f || px >= width - 1 || py >= height - 1) continue
                    val ix = px.toInt(); val iy = py.toInt()
                    val ax = px - ix; val ay = py - iy
                    val k0 = iy * width + ix
                    // Яркость - билинейно, цветность - по ближайшему (она в 2 раза меньше).
                    val yv = ((fy[k0].toInt() and 0xFF) * (1 - ax) + (fy[k0 + 1].toInt() and 0xFF) * ax) * (1 - ay) +
                        ((fy[k0 + width].toInt() and 0xFF) * (1 - ax) + (fy[k0 + width + 1].toInt() and 0xFF) * ax) * ay
                    val ci = min((py + 0.5f).toInt() shr 1, ch - 1) * cw + min((px + 0.5f).toInt() shr 1, cw - 1)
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
                            val lf = lin[clamp8(yv)] * invE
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

    // ---------- «Проявка» ----------

    /**
     * Готовый JPEG. Экспозиция и тоновая кривая - как у камеры (опорный кадр),
     * пересветы, спасённые тёмными кадрами, мягко «укладываются» под белую точку,
     * яркие цвета в светах слегка обесцвечиваются (как на плёнке), лёгкая резкость.
     */
    fun render(white: Float, rotation: Int, sharpen: Float = 0.35f, gainLog2: Float = 0f): Bitmap {
        val gain = 2.0.pow(gainLog2.toDouble()).toFloat()
        val whiteG = white * gain
        val enc = ByteArray(4097) { i ->
            val v = i / 4096f
            val s = if (gamma22) v.toDouble().pow(1 / 2.2).toFloat()
            else if (v <= 0.0031308f) v * 12.92f else (1.055f * v.toDouble().pow(1 / 2.4).toFloat() - 0.055f)
            (s * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
        }
        val rot = rotation == 90 || rotation == 270
        val outW = if (rot) height else width
        val outH = if (rot) width else height
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val hdr = whiteG > 1.02f
        val w2 = whiteG * whiteG
        fun lum(x: Int, y: Int): Float {
            val k = (y * width + x) * 3
            return 0.2126f * acc[k] + 0.7152f * acc[k + 1] + 0.0722f * acc[k + 2]
        }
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
                    var r = acc[k]; var g = acc[k + 1]; var b = acc[k + 2]
                    val l = 0.2126f * r + 0.7152f * g + 0.0722f * b + 1e-6f
                    var f = gain
                    // Резкость: усиливаем отличие от соседей (по яркости).
                    if (sharpen > 0f && x in 1 until width - 1 && y in 1 until height - 1) {
                        val avg = (lum(x - 1, y) + lum(x + 1, y) + lum(x, y - 1) + lum(x, y + 1)) * 0.25f
                        f *= max(0.5f, 1f + sharpen * (l - avg) / (l + 0.01f))
                    }
                    // Света выше 1 (спасённые) - мягкое «плечо» до белой точки.
                    if (hdr) {
                        val ll = l * f
                        f *= (1f + ll / w2) / (1f + ll)
                    }
                    r *= f; g *= f; b *= f
                    // Если канал всё равно выше 1 - тянем цвет к нейтральному, а не обрезаем (без «кислотных» оттенков).
                    val mx = max(r, max(g, b))
                    if (mx > 1f) {
                        val ln = 0.2126f * r + 0.7152f * g + 0.0722f * b
                        val t = ((mx - 1f) / mx).coerceIn(0f, 1f)
                        r += (ln - r) * t; g += (ln - g) * t; b += (ln - b) * t
                    }
                    val ri = enc[(r.coerceIn(0f, 1f) * 4096f).toInt()].toInt() and 0xFF
                    val gi = enc[(g.coerceIn(0f, 1f) * 4096f).toInt()].toInt() and 0xFF
                    val bi = enc[(b.coerceIn(0f, 1f) * 4096f).toInt()].toInt() and 0xFF
                    row[ox] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                }
                synchronized(bmp) { bmp.setPixels(row, 0, outW, 0, oy, outW, 1) }
            }
        }
        return bmp
    }

    /** 16-битный линейный DNG (LinearRaw) - Lightroom открывает его как RAW. */
    /**
     * 16-битный линейный DNG (LinearRaw) - Lightroom открывает его как RAW.
     * Пиксели записываются уже повёрнутыми (флаг поворота = «как есть»):
     * Галерея Samsung флаг поворота в DNG не учитывает.
     */
    fun writeDng(out: OutputStream, white: Float, orientation: Int, make: String, model: String, extraEv: Float = 0f) {
        val baseline = ln(white.toDouble()) / ln(2.0) + extraEv
        val rot = orientation == 90 || orientation == 270
        val outW = if (rot) height else width
        val outH = if (rot) width else height
        val scale = 65535f / white
        LinearDng.write(BufferedOutputStream(out, 1 shl 20), outW, outH, 0, baseline, make, model) { oy, row ->
            var o = 0
            for (ox in 0 until outW) {
                val x: Int
                val y: Int
                when (orientation) {
                    90 -> { x = oy; y = height - 1 - ox }
                    180 -> { x = width - 1 - ox; y = height - 1 - oy }
                    270 -> { x = width - 1 - oy; y = ox }
                    else -> { x = ox; y = oy }
                }
                var k = (y * width + x) * 3
                for (c in 0 until 3) {
                    val v = (acc[k++] * scale + 0.5f).toInt().coerceIn(0, 65535)
                    row[o++] = (v and 0xFF).toByte()
                    row[o++] = (v shr 8).toByte()
                }
            }
        }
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
