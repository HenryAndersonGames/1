package com.rawcam.app

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Кадр = поворот на angle (рад) вокруг центра + сдвиг (tx, ty), в координатах кадра. */
class Transform(val tx: Float, val ty: Float, val angle: Float) {
    companion object { val ZERO = Transform(0f, 0f, 0f) }
}

/**
 * Выравнивание кадров фазовой корреляцией (через БПФ): надёжно и днём, и ночью по точечным огням.
 * Сначала грубо по уменьшенному кадру, потом точно по 5 участкам -> сдвиг + поворот, субпиксельно.
 * centerOnly - выравнивать только по центру (эффект размытия фона за счёт параллакса).
 */
class Aligner(
    private val width: Int,
    private val height: Int,
    private val pool: ExecutorService,
    private val threads: Int,
    private val centerOnly: Boolean = false,
) {
    // ---------- Опорный кадр ----------

    private val DS = 4                  // уменьшение для грубого поиска
    private val COARSE = 512            // окно грубого поиска (в уменьшенных пикселях)
    private val FINE = 256              // окно точного поиска (полное разрешение)
    private val fftC = Fft2(COARSE)
    private val fftF = Fft2(FINE)

    private var refSmall: ByteArray? = null
    private var smallW = 0
    private var smallH = 0
    private var refCoarseSpec: Pair<FloatArray, FloatArray>? = null
    private val refFineSpec = arrayOfNulls<Pair<FloatArray, FloatArray>>(5)
    private val pcx = IntArray(5)
    private val pcy = IntArray(5)

    private fun downscale(y: ByteArray): ByteArray {
        smallW = width / DS
        smallH = height / DS
        val out = ByteArray(smallW * smallH)
        parallel(smallH) { a, b ->
            for (sy in a until b) for (sx in 0 until smallW) {
                var sum = 0
                val y0 = sy * DS
                val x0 = sx * DS
                for (yy in y0 until y0 + DS) {
                    val r = yy * width
                    for (xx in x0 until x0 + DS) sum += y[r + xx].toInt() and 0xFF
                }
                out[sy * smallW + sx] = (sum / (DS * DS)).toByte()
            }
        }
        return out
    }

    fun initRef(y: ByteArray) {
        val small = downscale(y)
        refSmall = small
        val cs = min(COARSE, min(smallW, smallH))
        refCoarseSpec = spectrum(small, smallW, smallH, (smallW - cs) / 2, (smallH - cs) / 2, fftC)
        // 5 участков: 4 по углам (на 1/4 от краёв) и центр
        val xs = intArrayOf(width / 4, width * 3 / 4, width / 4, width * 3 / 4, width / 2)
        val ys = intArrayOf(height / 4, height / 4, height * 3 / 4, height * 3 / 4, height / 2)
        for (i in 0 until 5) {
            pcx[i] = xs[i]; pcy[i] = ys[i]
            refFineSpec[i] = spectrum(y, width, height, xs[i] - FINE / 2, ys[i] - FINE / 2, fftF)
        }
    }

    /** Окно n x n из картинки: минус среднее, окно Ханна, -> спектр. */
    private fun spectrum(img: ByteArray, w: Int, h: Int, x0: Int, y0: Int, fft: Fft2): Pair<FloatArray, FloatArray> {
        val sz = fft.n
        val re = FloatArray(sz * sz)
        val im = FloatArray(sz * sz)
        var sum = 0.0
        for (y in 0 until sz) {
            val yy = (y0 + y).coerceIn(0, h - 1)
            for (x in 0 until sz) {
                val xx = (x0 + x).coerceIn(0, w - 1)
                // корень сжимает яркие огни, чтобы они не забивали всё остальное
                val v = sqrt((img[yy * w + xx].toInt() and 0xFF).toFloat())
                re[y * sz + x] = v
                sum += v
            }
        }
        val mean = (sum / (sz * sz)).toFloat()
        for (y in 0 until sz) for (x in 0 until sz) {
            val k = y * sz + x
            re[k] = (re[k] - mean) * fft.hann[x] * fft.hann[y]
        }
        fft.transform(re, im, false)
        return re to im
    }

    /**
     * Фазовая корреляция: сдвиг (dx, dy) картинки B относительно A и уверенность
     * (во сколько раз пик выше «шумового фона» поверхности корреляции).
     * Высокие частоты приглушаются - в тёмных кадрах там один шум.
     */
    private fun phaseCorr(a: Pair<FloatArray, FloatArray>, b: Pair<FloatArray, FloatArray>, fft: Fft2): FloatArray {
        val sz = fft.n
        val re = FloatArray(sz * sz)
        val im = FloatArray(sz * sz)
        val ar = a.first; val ai = a.second; val br = b.first; val bi = b.second
        val lp = fft.lowpass
        for (k in 0 until sz * sz) {
            // conj(A) * B, нормированное, с низкочастотным весом
            val r = ar[k] * br[k] + ai[k] * bi[k]
            val i = ar[k] * bi[k] - ai[k] * br[k]
            val m = sqrt(r * r + i * i) + 1e-6f
            val wgt = lp[k] / m
            re[k] = r * wgt
            im[k] = i * wgt
        }
        fft.transform(re, im, true)
        var best = -Float.MAX_VALUE; var bx = 0; var by = 0
        for (k in 0 until sz * sz) if (re[k] > best) { best = re[k]; bx = k % sz; by = k / sz }
        // Фон: среднее и разброс вне окрестности пика
        var sum = 0.0; var sum2 = 0.0; var cnt = 0
        var k = 0
        while (k < sz * sz) {
            val x = k % sz; val y = k / sz
            var ddx = abs(x - bx); if (ddx > sz / 2) ddx = sz - ddx
            var ddy = abs(y - by); if (ddy > sz / 2) ddy = sz - ddy
            if (ddx > 6 || ddy > 6) { val v = re[k].toDouble(); sum += v; sum2 += v * v; cnt++ }
            k += 3
        }
        val mean = sum / cnt
        val std = sqrt(max(1e-12, sum2 / cnt - mean * mean))
        val psr = ((best - mean) / std).toFloat()

        fun at(x: Int, y: Int) = re[((y + sz) % sz) * sz + (x + sz) % sz]
        var fx = bx.toFloat(); var fy = by.toFloat()
        val l = at(bx - 1, by); val r = at(bx + 1, by)
        var d = l - 2 * best + r
        if (d < 0) fx += ((l - r) / (2 * d)).coerceIn(-0.5f, 0.5f)
        val u = at(bx, by - 1); val dn = at(bx, by + 1)
        d = u - 2 * best + dn
        if (d < 0) fy += ((u - dn) / (2 * d)).coerceIn(-0.5f, 0.5f)
        if (fx > sz / 2) fx -= sz
        if (fy > sz / 2) fy -= sz
        return floatArrayOf(fx, fy, psr)
    }

    /** Положение кадра относительно опорного; null - уверенно выровнять не удалось. */
    fun estimate(y: ByteArray, prev: Transform): Transform? {
        // 1. Грубо: уменьшенный кадр, центральное окно
        val small = downscale(y)
        val cs = min(COARSE, min(smallW, smallH))
        val spec = spectrum(small, smallW, smallH, (smallW - cs) / 2, (smallH - cs) / 2, fftC)
        val c = phaseCorr(refCoarseSpec!!, spec, fftC)
        val gx: Float
        val gy: Float
        if (c[2] >= PSR_OK) {
            gx = c[0] * DS; gy = c[1] * DS
        } else {
            // Не нашли - пробуем от положения прошлого кадра (рука движется плавно).
            gx = prev.tx; gy = prev.ty
        }

        // 2. Точно: 5 участков полного разрешения, с учётом прошлого поворота
        val cx = width / 2f; val cy = height / 2f
        val ca = cos(prev.angle); val sa = sin(prev.angle)
        val tasks = (0 until 5).map { i ->
            Callable {
                val qx = pcx[i] - cx; val qy = pcy[i] - cy
                val pdx = (ca * qx - sa * qy - qx + gx).toInt()
                val pdy = (sa * qx + ca * qy - qy + gy).toInt()
                val sp = spectrum(y, width, height, pcx[i] + pdx - FINE / 2, pcy[i] + pdy - FINE / 2, fftF)
                val r = phaseCorr(refFineSpec[i]!!, sp, fftF)
                floatArrayOf(pdx + r[0], pdy + r[1], r[2])
            }
        }
        val res = pool.invokeAll(tasks).map { it.get() }
        val valid = (0 until 5).filter { res[it][2] >= PSR_OK && (!centerOnly || it == 4) }.toMutableList()

        // 3. Подгонка: сдвиг + поворот; выбрасываем участок, который не согласуется с остальными.
        while (true) {
            if (valid.size >= 3) {
                val t = fit(valid, res, cx, cy)
                var worst = -1; var worstErr = 0f
                for (i in valid) {
                    val qx = pcx[i] - cx; val qy = pcy[i] - cy
                    val px = cos(t.angle) * qx - sin(t.angle) * qy - qx + t.tx
                    val py = sin(t.angle) * qx + cos(t.angle) * qy - qy + t.ty
                    val e = abs(px - res[i][0]) + abs(py - res[i][1])
                    if (e > worstErr) { worstErr = e; worst = i }
                }
                if (worstErr <= 3f) return t
                valid.remove(worst)
                continue
            }
            if (valid.size >= 1) {
                // Мало опорных участков: только сдвиг, поворот прежний. Участки должны согласоваться.
                var sx = 0f; var sy = 0f
                for (i in valid) {
                    val qx = pcx[i] - cx; val qy = pcy[i] - cy
                    sx += res[i][0] - (ca * qx - sa * qy - qx)
                    sy += res[i][1] - (sa * qx + ca * qy - qy)
                }
                val tx = sx / valid.size; val ty = sy / valid.size
                val consistent = valid.all { i ->
                    val qx = pcx[i] - cx; val qy = pcy[i] - cy
                    abs(ca * qx - sa * qy - qx + tx - res[i][0]) + abs(sa * qx + ca * qy - qy + ty - res[i][1]) <= 3f
                }
                if (consistent && (valid.size >= 2 || res[valid[0]][2] >= PSR_STRONG)) return Transform(tx, ty, prev.angle)
            }
            return null
        }
    }

    private fun fit(ids: List<Int>, res: List<FloatArray>, cx: Float, cy: Float): Transform {
        var mdx = 0f; var mdy = 0f; var mpx = 0f; var mpy = 0f
        for (i in ids) { mdx += res[i][0]; mdy += res[i][1]; mpx += pcx[i] - cx; mpy += pcy[i] - cy }
        val k = ids.size.toFloat()
        mdx /= k; mdy /= k; mpx /= k; mpy /= k
        var num = 0f; var den = 0f
        for (i in ids) {
            val qx = pcx[i] - cx - mpx; val qy = pcy[i] - cy - mpy
            val dx = res[i][0] - mdx; val dy = res[i][1] - mdy
            num += -qy * dx + qx * dy
            den += qx * qx + qy * qy
        }
        val a = if (den > 0f) (num / den).coerceIn(-0.06f, 0.06f) else 0f
        return Transform(mdx + a * mpy, mdy - a * mpx, a)
    }


    /** Резкость кадра (энергия градиентов в центре, нормированная на яркость). */
    fun sharpness(y: ByteArray): Float {
        val half = min(384, min(width, height) / 4)
        val cx = width / 2; val cy = height / 2
        var e = 0.0; var m = 0.0; var c = 0
        var yy = cy - half
        while (yy < cy + half) {
            var xx = cx - half
            while (xx < cx + half) {
                val o = yy * width + xx
                val v = y[o].toInt() and 0xFF
                val gx = (y[o + 1].toInt() and 0xFF) - v
                val gy = (y[o + width].toInt() and 0xFF) - v
                e += (gx * gx + gy * gy).toDouble(); m += v; c++
                xx += 2
            }
            yy += 2
        }
        val mean = m / c + 1
        return (e / c / (mean * mean)).toFloat()
    }

    private fun parallel(rows: Int, body: (Int, Int) -> Unit) {
        val chunk = (rows + threads * 4 - 1) / (threads * 4)
        val tasks = ArrayList<Callable<Unit>>()
        var s = 0
        while (s < rows) { val a = s; val b = min(rows, s + chunk); tasks.add(Callable { body(a, b) }); s = b }
        pool.invokeAll(tasks).forEach { it.get() }
    }

    companion object {
        /** Пик выше фона в столько «сигм» - совпадение уверенное. */
        private const val PSR_OK = 10f
        private const val PSR_STRONG = 16f
    }
}
