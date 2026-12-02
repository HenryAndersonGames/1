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
class LongExposure(val width: Int, val height: Int, private val gamma22: Boolean) {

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
    var lastTransform = Transform(0f, 0f, 0f)
        private set

    private var maxShift = 0f
    private var maxAngle = 0f

    class Transform(val tx: Float, val ty: Float, val angle: Float)

    private val threads = max(2, min(8, Runtime.getRuntime().availableProcessors()))
    private val pool: ExecutorService = Executors.newFixedThreadPool(threads) { r ->
        Thread(r, "long-exp").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }

    private val lin = FloatArray(256) { i ->
        val v = i / 255f
        if (gamma22) v.toDouble().pow(2.2).toFloat()
        else if (v <= 0.04045f) v / 12.92f else ((v + 0.055) / 1.055).pow(2.4).toFloat()
    }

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

    // ---------- Добавление ----------

    /** true - кадр добавлен, false - пропущен (не удалось уверенно выровнять). */
    fun add(frame: Frame): Boolean {
        require(frame.width == width && frame.height == height)
        if (refSmall == null) {
            initRef(frame.y)
            lastTransform = Transform(0f, 0f, 0f)
            accumulate(frame, lastTransform)
            frames++
            return true
        }
        val t = estimate(frame.y)
        if (t == null) {
            skipped++
            return false
        }
        lastTransform = t
        maxShift = max(maxShift, max(abs(t.tx), abs(t.ty)))
        maxAngle = max(maxAngle, abs(t.angle))
        accumulate(frame, t)
        frames++
        return true
    }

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

    private fun initRef(y: ByteArray) {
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

    private fun estimate(y: ByteArray): Transform? {
        // 1. Грубо: уменьшенный кадр, центральное окно
        val small = downscale(y)
        val cs = min(COARSE, min(smallW, smallH))
        val spec = spectrum(small, smallW, smallH, (smallW - cs) / 2, (smallH - cs) / 2, fftC)
        val c = phaseCorr(refCoarseSpec!!, spec, fftC)
        val prev = lastTransform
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
        val valid = (0 until 5).filter { res[it][2] >= PSR_OK }.toMutableList()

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
                    val ix = (sx + 0.5f).toInt(); val iy = (sy + 0.5f).toInt()
                    if (sx >= -0.5f && sy >= -0.5f && ix < width && iy < height) {
                        accY[o + x] += lin[fy[iy * width + ix].toInt() and 0xFF]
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

    companion object {
        /** Пик выше фона в столько «сигм» - совпадение уверенное. */
        private const val PSR_OK = 10f
        private const val PSR_STRONG = 16f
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
