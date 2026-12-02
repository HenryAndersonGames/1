package com.rawcam.app

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Длинная выдержка с рук: поток коротких кадров складывается «на лету».
 *
 * Выравнивание - фазовая корреляция (через БПФ): надёжно работает и днём, и ночью по точечным огням.
 * Сначала грубо по уменьшенному кадру, потом точно по 5 участкам -> сдвиг + поворот.
 * Кадр, который не удалось уверенно выровнять, пропускается (иначе изображение «двоится»).
 */
class LongExposure(val width: Int, val height: Int, private val gamma22: Boolean, centerOnly: Boolean = false) {

    private val n = width * height
    private val cw = width / 2
    private val ch = height / 2

    private val accY = FloatArray(n)
    private val cntY = ShortArray(n)
    private val accU = FloatArray(cw * ch)
    private val accV = FloatArray(cw * ch)
    private val cntC = ShortArray(cw * ch)

    var frames = 0
        private set
    var skipped = 0
        private set
    var blurry = 0
        private set
    var lastTransform = Transform.ZERO
        private set

    private var maxShift = 0f
    private var maxAngle = 0f

    private val threads = max(2, min(8, Runtime.getRuntime().availableProcessors()))
    private val pool: ExecutorService = Executors.newFixedThreadPool(threads) { r ->
        Thread(r, "long-exp").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }

    private val lin = FloatArray(256) { i ->
        val v = i / 255f
        if (gamma22) v.toDouble().pow(2.2).toFloat()
        else if (v <= 0.04045f) v / 12.92f else ((v + 0.055) / 1.055).pow(2.4).toFloat()
    }

    private val aligner = Aligner(width, height, pool, threads, centerOnly)
    private var hasRef = false
    private var bestSharp = 0f

    // ---------- Добавление ----------

    /** true - кадр добавлен, false - пропущен (смазан или не удалось уверенно выровнять). */
    fun add(frame: Frame): Boolean {
        require(frame.width == width && frame.height == height)
        // Отбор резких кадров: смазанные (дрогнула рука) не добавляем.
        val sharp = aligner.sharpness(frame.y)
        if (hasRef && frames >= 3 && sharp < bestSharp * 0.65f) {
            blurry++
            return false
        }
        if (!hasRef) {
            aligner.initRef(frame.y)
            hasRef = true
            bestSharp = sharp
            lastTransform = Transform.ZERO
            accumulate(frame, lastTransform)
            frames++
            return true
        }
        val t = aligner.estimate(frame.y, lastTransform)
        if (t == null) {
            skipped++
            return false
        }
        bestSharp = max(bestSharp, sharp)
        lastTransform = t
        maxShift = max(maxShift, max(abs(t.tx), abs(t.ty)))
        maxAngle = max(maxAngle, abs(t.angle))
        accumulate(frame, t)
        frames++
        return true
    }

    // ---------- Накопление ----------

    private fun parallel(rows: Int, body: (Int, Int) -> Unit) {
        val chunk = (rows + threads * 4 - 1) / (threads * 4)
        val tasks = ArrayList<Callable<Unit>>()
        var s = 0
        while (s < rows) { val a = s; val b = min(rows, s + chunk); tasks.add(Callable { body(a, b) }); s = b }
        pool.invokeAll(tasks).forEach { it.get() }
    }

    private fun accumulate(f: Frame, t: Transform) {
        val cs = cos(t.angle); val sn = sin(t.angle)
        val cx = width / 2f; val cy = height / 2f
        val fy = f.y
        parallel(height) { a, b ->
            for (y in a until b) {
                val ry = y - cy
                var sx = -sn * ry + cx + t.tx - cs * cx
                var sy = cs * ry + cy + t.ty - sn * cx
                val o = y * width
                for (x in 0 until width) {
                    // Билинейная интерполяция - без «ступенек» при субпиксельных сдвигах.
                    if (sx >= 0f && sy >= 0f && sx < width - 1 && sy < height - 1) {
                        val ix = sx.toInt(); val iy = sy.toInt()
                        val ax = sx - ix; val ay = sy - iy
                        val k = iy * width + ix
                        val v = (lin[fy[k].toInt() and 0xFF] * (1 - ax) + lin[fy[k + 1].toInt() and 0xFF] * ax) * (1 - ay) +
                            (lin[fy[k + width].toInt() and 0xFF] * (1 - ax) + lin[fy[k + width + 1].toInt() and 0xFF] * ax) * ay
                        accY[o + x] += v
                        cntY[o + x]++
                    }
                    sx += cs; sy += sn
                }
            }
        }
        val fu = f.u; val fv = f.v
        val ccx = cw / 2f; val ccy = ch / 2f
        val ttx = t.tx / 2f; val tty = t.ty / 2f
        parallel(ch) { a, b ->
            for (y in a until b) {
                val ry = y - ccy
                var sx = -sn * ry + ccx + ttx - cs * ccx
                var sy = cs * ry + ccy + tty - sn * ccx
                val o = y * cw
                for (x in 0 until cw) {
                    val ix = (sx + 0.5f).toInt(); val iy = (sy + 0.5f).toInt()
                    if (sx >= -0.5f && sy >= -0.5f && ix < cw && iy < ch) {
                        val k = iy * cw + ix
                        accU[o + x] += (fu[k].toInt() and 0xFF)
                        accV[o + x] += (fv[k].toInt() and 0xFF)
                        cntC[o + x]++
                    }
                    sx += cs; sy += sn
                }
            }
        }
    }

    // ---------- Результат ----------

    fun cropRect(): IntArray {
        val diag = sqrt((width * width + height * height).toFloat()) / 2
        val m = (maxShift + maxAngle * diag + 4).toInt()
        val mx = min(m, width * 20 / 100) and 1.inv()
        val my = min(m, height * 20 / 100) and 1.inv()
        return intArrayOf(mx, my, (width - mx) and 1.inv(), (height - my) and 1.inv())
    }

    /** Обрезанное линейное RGB для «проявки» (StackMerger). Возвращает (данные, ширина, высота). */
    fun toLinear(): Triple<FloatArray, Int, Int> {
        val c = cropRect()
        val w = c[2] - c[0]; val h = c[3] - c[1]
        val out = FloatArray(w * h * 3)
        // Линейное <-> гамма через таблицы с интерполяцией.
        val encN = 4096
        val enc = FloatArray(encN + 1) { i ->
            val v = i / encN.toFloat()
            val s = if (gamma22) v.toDouble().pow(1 / 2.2).toFloat()
            else if (v <= 0.0031308f) v * 12.92f else (1.055f * v.toDouble().pow(1 / 2.4).toFloat() - 0.055f)
            s * 255f
        }
        val dec = FloatArray(encN + 1) { i ->
            val v = i / encN.toFloat()
            if (gamma22) v.toDouble().pow(2.2).toFloat()
            else if (v <= 0.04045f) v / 12.92f else ((v + 0.055) / 1.055).pow(2.4).toFloat()
        }
        fun lut(t: FloatArray, v: Float): Float {
            val f = v.coerceIn(0f, 1f) * encN
            val i = min(f.toInt(), encN - 1)
            val a = f - i
            return t[i] * (1 - a) + t[i + 1] * a
        }
        parallel(h) { a, b ->
            for (yy in a until b) {
                val y = yy + c[1]
                for (xx in 0 until w) {
                    val x = xx + c[0]
                    val o = y * width + x
                    val cnt = cntY[o].toInt()
                    val yl = if (cnt > 0) accY[o] / cnt else 0f
                    val yv = lut(enc, yl)
                    val co = min(y shr 1, ch - 1) * cw + min(x shr 1, cw - 1)
                    val cc = cntC[co].toInt()
                    val u = if (cc > 0) accU[co] / cc - 128f else 0f
                    val v = if (cc > 0) accV[co] / cc - 128f else 0f
                    val k = (yy * w + xx) * 3
                    out[k] = lut(dec, (yv + 1.402f * v) / 255f)
                    out[k + 1] = lut(dec, (yv - 0.344136f * u - 0.714136f * v) / 255f)
                    out[k + 2] = lut(dec, (yv + 1.772f * u) / 255f)
                }
            }
        }
        return Triple(out, w, h)
    }

    fun release() {
        pool.shutdownNow()
    }

}

/** Двумерное БПФ размера n x n (n - степень двойки). */
class Fft2(val n: Int) {
    private val logN = Integer.numberOfTrailingZeros(n)
    private val cosT = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n / 2) { sin(2 * PI * it / n).toFloat() }
    private val rev = IntArray(n) { Integer.reverse(it) ushr (32 - logN) }
    val hann = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / (n - 1))).toFloat() }

    /** Гауссов низкочастотный вес в частотной области (σ = n/10). */
    val lowpass = FloatArray(n * n) { k ->
        var fx = k % n; var fy = k / n
        if (fx > n / 2) fx -= n
        if (fy > n / 2) fy -= n
        val s = n / 10.0
        Math.exp(-(fx * fx + fy * fy) / (2 * s * s)).toFloat()
    }

    init { require(n > 1 && n and (n - 1) == 0) }

    private fun fft1(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var start = 0
            while (start < n) {
                var k = 0
                for (j in start until start + half) {
                    val wr = cosT[k]
                    val wi = if (inverse) sinT[k] else -sinT[k]
                    val l = j + half
                    val tr = re[l] * wr - im[l] * wi
                    val ti = re[l] * wi + im[l] * wr
                    re[l] = re[j] - tr; im[l] = im[j] - ti
                    re[j] += tr; im[j] += ti
                    k += step
                }
                start += size
            }
            size *= 2
        }
    }

    fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val r = FloatArray(n)
        val i = FloatArray(n)
        for (y in 0 until n) {
            System.arraycopy(re, y * n, r, 0, n); System.arraycopy(im, y * n, i, 0, n)
            fft1(r, i, inverse)
            System.arraycopy(r, 0, re, y * n, n); System.arraycopy(i, 0, im, y * n, n)
        }
        for (x in 0 until n) {
            for (y in 0 until n) { r[y] = re[y * n + x]; i[y] = im[y * n + x] }
            fft1(r, i, inverse)
            for (y in 0 until n) { re[y * n + x] = r[y]; im[y * n + x] = i[y] }
        }
        if (inverse) {
            val s = 1f / (n * n)
            for (k in re.indices) { re[k] *= s; im[k] *= s }
        }
    }
}
