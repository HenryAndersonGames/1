package com.rawcam.app

import android.graphics.Bitmap
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Длинная выдержка с рук: поток коротких кадров складывается «на лету».
 * Каждый кадр выравнивается относительно первого (сдвиг + поворот), края потом обрезаются.
 * Кадры не хранятся - память не растёт, сколько бы ни длилась выдержка.
 */
class LongExposure(val width: Int, val height: Int, gamma22: Boolean) {

    private val n = width * height
    private val cw = width / 2
    private val ch = height / 2

    private val accY = FloatArray(n)
    private val cntY = ShortArray(n)
    private val accU = FloatArray(cw * ch)
    private val accV = FloatArray(cw * ch)
    private val cntC = ShortArray(cw * ch)

    private var refY: ByteArray? = null
    private var refPyr: List<Level>? = null

    var frames = 0
        private set
    var lastTransform = Transform(0f, 0f, 0f)
        private set

    /** Максимальные смещения за всю серию - по ним считаем обрезку. */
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
    private val gamma22 = gamma22

    /** Кадр = поворот на angle (рад) вокруг центра + сдвиг (tx, ty), в координатах кадра. */
    class Transform(val tx: Float, val ty: Float, val angle: Float)

    private class Level(val w: Int, val h: Int, val data: ByteArray, val median: Int)

    // ---------- Добавление ----------

    fun add(frame: Frame) {
        require(frame.width == width && frame.height == height)
        val t: Transform
        if (refY == null) {
            refY = frame.y
            refPyr = pyramid(frame.y)
            t = Transform(0f, 0f, 0f)
        } else {
            t = estimate(frame.y)
            maxShift = max(maxShift, max(abs(t.tx), abs(t.ty)))
            maxAngle = max(maxAngle, abs(t.angle))
        }
        lastTransform = t
        accumulate(frame, t)
        frames++
    }

    // ---------- Оценка движения ----------

    private fun estimate(y: ByteArray): Transform {
        val pyr = pyramid(y)
        var (gx, gy) = globalShift(refPyr!!, pyr)
        // Рука движется плавно: сравниваем с положением прошлого кадра и берём лучшее.
        if (pyr.size > 1) {
            val px0 = (lastTransform.tx / 2).toInt()
            val py0 = (lastTransform.ty / 2).toInt()
            val a = xor(refPyr!![1], pyr[1], gx / 2, gy / 2)
            var bestPrev = Long.MAX_VALUE
            var bx = px0; var by = py0
            for (oy in -2..2) for (ox in -2..2) {
                val c = xor(refPyr!![1], pyr[1], px0 + ox, py0 + oy)
                if (c < bestPrev) { bestPrev = c; bx = px0 + ox; by = py0 + oy }
            }
            if (bestPrev < a) { gx = bx * 2; gy = by * 2 }
        }
        // Уточняем сдвиг в 4 участках кадра -> получаем поворот.
        val rp = refPyr!!
        val px = intArrayOf(width / 4, width * 3 / 4, width / 4, width * 3 / 4)
        val py = intArrayOf(height / 4, height / 4, height * 3 / 4, height * 3 / 4)
        val tasks = (0 until 4).map { i -> Callable { patchShift(rp, pyr, px[i], py[i], gx, gy) } }
        val res = pool.invokeAll(tasks).map { it.get() }
        val cx = width / 2f
        val cy = height / 2f
        var sdx = 0f; var sdy = 0f; var num = 0f; var den = 0f; var k = 0
        val good = res.withIndex().filter { it.value != null }
        if (good.size < 3) return Transform(gx.toFloat(), gy.toFloat(), 0f)
        for ((i, r) in good) {
            sdx += r!!.first; sdy += r.second; k++
        }
        val mdx = sdx / k
        val mdy = sdy / k
        var mpx = 0f; var mpy = 0f
        for ((i, _) in good) { mpx += px[i] - cx; mpy += py[i] - cy }
        mpx /= k; mpy /= k
        for ((i, r) in good) {
            val qx = px[i] - cx - mpx
            val qy = py[i] - cy - mpy
            val dx = r!!.first - mdx
            val dy = r.second - mdy
            num += -qy * dx + qx * dy
            den += qx * qx + qy * qy
        }
        val angle = if (den > 0f) (num / den).coerceIn(-0.05f, 0.05f) else 0f
        // Сдвиг в центре кадра = средний сдвиг участков с поправкой на поворот их центра масс.
        val tx = mdx - (-angle * mpy)
        val ty = mdy - (angle * mpx)
        return refine(y, Transform(tx, ty, angle))
    }

    /**
     * Точная подгонка сдвига и поворота по яркости (Лукас-Канаде, 3 параметра).
     * Работает в 5 участках кадра, пересвет и движущиеся объекты отбрасываются.
     */
    private fun refine(y: ByteArray, start: Transform): Transform {
        val ref = refY ?: return start
        val half = min(192, min(width, height) / 8)
        val cxs = intArrayOf(width / 4, width * 3 / 4, width / 4, width * 3 / 4, width / 2)
        val cys = intArrayOf(height / 4, height / 4, height * 3 / 4, height * 3 / 4, height / 2)
        val cx = width / 2f; val cy = height / 2f
        var tx = start.tx; var ty = start.ty; var a = start.angle
        for (iter in 0 until 5) {
            val cs = cos(a); val sn = sin(a)
            // Нормальные уравнения 3x3, суммы по всем участкам параллельно.
            val parts = (0 until 5).map { p -> Callable {
                val m = DoubleArray(9 + 3)
                var yy = cys[p] - half
                while (yy < cys[p] + half) {
                    if (yy in 1 until height - 1) {
                        var xx = cxs[p] - half
                        while (xx < cxs[p] + half) {
                            if (xx in 1 until width - 1) {
                                val o = yy * width + xx
                                val r0 = ref[o].toInt() and 0xFF
                                if (r0 in 6..249) {
                                    val qx = xx - cx; val qy = yy - cy
                                    val fx = cs * qx - sn * qy + cx + tx
                                    val fy = sn * qx + cs * qy + cy + ty
                                    val ix = fx.toInt(); val iy = fy.toInt()
                                    if (fx >= 0f && fy >= 0f && ix < width - 1 && iy < height - 1) {
                                        val ax = fx - ix; val ay = fy - iy
                                        val k = iy * width + ix
                                        val v = ((y[k].toInt() and 0xFF) * (1 - ax) + (y[k + 1].toInt() and 0xFF) * ax) * (1 - ay) +
                                            ((y[k + width].toInt() and 0xFF) * (1 - ax) + (y[k + width + 1].toInt() and 0xFF) * ax) * ay
                                        val res = v - r0
                                        if (abs(res) < 40f) {
                                            val gx = ((ref[o + 1].toInt() and 0xFF) - (ref[o - 1].toInt() and 0xFF)) * 0.5f
                                            val gy = ((ref[o + width].toInt() and 0xFF) - (ref[o - width].toInt() and 0xFF)) * 0.5f
                                            val j0 = gx.toDouble(); val j1 = gy.toDouble()
                                            val j2 = (gx * -qy + gy * qx).toDouble()
                                            m[0] += j0 * j0; m[1] += j0 * j1; m[2] += j0 * j2
                                            m[4] += j1 * j1; m[5] += j1 * j2; m[8] += j2 * j2
                                            m[9] += j0 * res; m[10] += j1 * res; m[11] += j2 * res
                                        }
                                    }
                                }
                            }
                            xx += 2
                        }
                    }
                    yy += 2
                }
                m
            } }
            val m = DoubleArray(12)
            for (f in pool.invokeAll(parts)) { val v = f.get(); for (i in 0 until 12) m[i] += v[i] }
            m[3] = m[1]; m[6] = m[2]; m[7] = m[5]
            val d = solve3(m) ?: return start
            tx -= d[0].toFloat(); ty -= d[1].toFloat(); a -= d[2].toFloat()
            if (abs(d[0]) < 0.02 && abs(d[1]) < 0.02) break
        }
        // Если уточнение «уехало» далеко - не доверяем ему.
        if (abs(tx - start.tx) > 6f || abs(ty - start.ty) > 6f || abs(a - start.angle) > 0.01f) return start
        return Transform(tx, ty, a)
    }

    private fun solve3(m: DoubleArray): DoubleArray? {
        val a = m[0]; val b = m[1]; val c = m[2]; val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        if (abs(det) < 1e-9) return null
        val r0 = m[9]; val r1 = m[10]; val r2 = m[11]
        val x = (r0 * (e * i - f * h) - b * (r1 * i - f * r2) + c * (r1 * h - e * r2)) / det
        val yv = (a * (r1 * i - f * r2) - r0 * (d * i - f * g) + c * (d * r2 - r1 * g)) / det
        val z = (a * (e * r2 - r1 * h) - b * (d * r2 - r1 * g) + r0 * (d * h - e * g)) / det
        return doubleArrayOf(x, yv, z)
    }

    private fun pyramid(y: ByteArray): List<Level> {
        val levels = ArrayList<Level>()
        var w = width; var h = height; var src = y
        levels.add(Level(w, h, src, median(src)))
        while (min(w, h) > 64) {
            val nw = w / 2; val nh = h / 2
            val dst = ByteArray(nw * nh)
            val s = src; val sw = w
            parallel(nh) { a, b ->
                for (yy in a until b) {
                    val r0 = yy * 2 * sw; val r1 = r0 + sw; val o = yy * nw
                    for (xx in 0 until nw) {
                        val x2 = xx * 2
                        val sum = (s[r0 + x2].toInt() and 0xFF) + (s[r0 + x2 + 1].toInt() and 0xFF) +
                            (s[r1 + x2].toInt() and 0xFF) + (s[r1 + x2 + 1].toInt() and 0xFF)
                        dst[o + xx] = (sum shr 2).toByte()
                    }
                }
            }
            levels.add(Level(nw, nh, dst, median(dst)))
            src = dst; w = nw; h = nh
        }
        return levels
    }

    private fun median(a: ByteArray): Int {
        val hist = IntArray(256)
        val step = max(1, a.size / 200_000)
        var cnt = 0; var i = 0
        while (i < a.size) { hist[a[i].toInt() and 0xFF]++; cnt++; i += step }
        var s = 0
        for (v in 0 until 256) { s += hist[v]; if (s >= cnt / 2) return v }
        return 128
    }

    /** Грубый общий сдвиг по пирамиде (без полного разрешения). */
    private fun globalShift(ref: List<Level>, pyr: List<Level>): Pair<Int, Int> {
        var dx = 0; var dy = 0
        for (li in pyr.indices.reversed()) {
            if (li < pyr.size - 1) { dx *= 2; dy *= 2 }
            if (li == 0) break
            var best = Long.MAX_VALUE; var bx = dx; var by = dy
            for (oy in -1..1) for (ox in -1..1) {
                val c = xor(ref[li], pyr[li], dx + ox, dy + oy)
                if (c < best) { best = c; bx = dx + ox; by = dy + oy }
            }
            dx = bx; dy = by
        }
        val lim = min(width, height) / 5
        return dx.coerceIn(-lim, lim) to dy.coerceIn(-lim, lim)
    }

    private fun xor(a: Level, b: Level, dx: Int, dy: Int): Long {
        val w = a.w; val h = a.h
        val x0 = max(0, -dx); val x1 = min(w, w - dx)
        val y0 = max(0, -dy); val y1 = min(h, h - dy)
        if (x1 <= x0 || y1 <= y0) return Long.MAX_VALUE
        val step = if (w * h > 600_000) 2 else 1
        val ma = a.median; val mb = b.median
        var count = 0L; var total = 0L
        var y = y0
        while (y < y1) {
            val ra = y * w; val rb = (y + dy) * w + dx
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
        if (total < 500) return Long.MAX_VALUE
        return count * 1_000_000L / total
    }

    /** Доля несовпадающих бит в прямоугольнике (координаты в уровне a), со сдвигом (dx,dy). */
    private fun regionScore(a: Level, b: Level, x0: Int, y0: Int, x1: Int, y1: Int, dx: Int, dy: Int, step: Int, ma: Int, mb: Int): Long {
        val w = a.w; val h = a.h
        val xs = max(max(0, x0), -dx); val xe = min(min(w, x1), w - dx)
        val ys = max(max(0, y0), -dy); val ye = min(min(h, y1), h - dy)
        if (xe <= xs || ye <= ys) return Long.MAX_VALUE
        var count = 0L; var total = 0L
        var y = ys
        while (y < ye) {
            val ra = y * w; val rb = (y + dy) * w + dx
            var x = xs
            while (x < xe) {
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
        if (total < 400) return Long.MAX_VALUE
        return count * 1_000_000L / total
    }

    private fun levelMedian(l: Level, x0: Int, y0: Int, x1: Int, y1: Int): Int {
        val hist = IntArray(256); var cnt = 0
        val st = max(1, (x1 - x0) / 64)
        var y = max(0, y0)
        while (y < min(l.h, y1)) {
            var x = max(0, x0)
            while (x < min(l.w, x1)) { hist[l.data[y * l.w + x].toInt() and 0xFF]++; cnt++; x += st }
            y += st
        }
        if (cnt == 0) return 128
        var s = 0
        for (v in 0 until 256) { s += hist[v]; if (s >= cnt / 2) return v }
        return 128
    }

    /**
     * Точный сдвиг участка вокруг (px,py): сначала грубо на уменьшенной копии (широкое окно),
     * потом на полном разрешении + субпиксель. null - участок без текстуры.
     */
    private fun patchShift(ref: List<Level>, pyr: List<Level>, px: Int, py: Int, gx: Int, gy: Int): Pair<Float, Float>? {
        val L = min(2, ref.size - 1)
        val sc = 1 shl L
        val ra = ref[L]; val fb = pyr[L]
        val half = min(192, min(width, height) / 8)
        val hx0 = (px - half) / sc; val hx1 = (px + half) / sc
        val hy0 = (py - half) / sc; val hy1 = (py + half) / sc
        val ma = levelMedian(ra, hx0, hy0, hx1, hy1)
        val mb = levelMedian(fb, hx0 + gx / sc, hy0 + gy / sc, hx1 + gx / sc, hy1 + gy / sc)
        var best = Long.MAX_VALUE; var cx = gx / sc; var cy = gy / sc
        val r1 = 10
        for (oy in -r1..r1) for (ox in -r1..r1) {
            val c = regionScore(ra, fb, hx0, hy0, hx1, hy1, gx / sc + ox, gy / sc + oy, 1, ma, mb)
            if (c < best) { best = c; cx = gx / sc + ox; cy = gy / sc + oy }
        }
        if (best == Long.MAX_VALUE || best > 350_000) return null

        // Полное разрешение
        val a0 = ref[0]; val b0 = pyr[0]
        val x0 = px - half; val x1 = px + half; val y0 = py - half; val y1 = py + half
        val m0 = levelMedian(a0, x0, y0, x1, y1)
        val m1 = levelMedian(b0, x0 + cx * sc, y0 + cy * sc, x1 + cx * sc, y1 + cy * sc)
        val r = sc + 1
        val scores = HashMap<Long, Long>()
        best = Long.MAX_VALUE
        var bx = cx * sc; var by = cy * sc
        for (oy in -r..r) for (ox in -r..r) {
            val dx = cx * sc + ox; val dy = cy * sc + oy
            val c = regionScore(a0, b0, x0, y0, x1, y1, dx, dy, 2, m0, m1)
            if (c == Long.MAX_VALUE) continue
            scores[(dx.toLong() shl 32) or (dy.toLong() and 0xFFFFFFFFL)] = c
            if (c < best) { best = c; bx = dx; by = dy }
        }
        if (best == Long.MAX_VALUE || best > 300_000) return null
        fun s(x: Int, y: Int) = scores[(x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)]?.toFloat()
        var fx = bx.toFloat(); var fy = by.toFloat()
        val c0 = best.toFloat()
        val l = s(bx - 1, by); val rr = s(bx + 1, by)
        if (l != null && rr != null) { val d = l - 2 * c0 + rr; if (d > 0) fx += ((l - rr) / (2 * d)).coerceIn(-0.5f, 0.5f) }
        val u = s(bx, by - 1); val dd = s(bx, by + 1)
        if (u != null && dd != null) { val d = u - 2 * c0 + dd; if (d > 0) fy += ((u - dd) / (2 * d)).coerceIn(-0.5f, 0.5f) }
        return fx to fy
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
                // src = R*(p - c) + c + t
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

    /** Область, покрытая всеми кадрами (с запасом), чётные координаты. */
    fun cropRect(): IntArray {
        val diag = sqrt((width * width + height * height).toFloat()) / 2
        val m = (maxShift + maxAngle * diag + 4).toInt()
        val mx = min(m, width * 15 / 100) and 1.inv()
        val my = min(m, height * 15 / 100) and 1.inv()
        return intArrayOf(mx, my, (width - mx) and 1.inv(), (height - my) and 1.inv())
    }

    private val enc = ByteArray(4097) { i ->
        val v = i / 4096f
        val s = if (gamma22) v.toDouble().pow(1 / 2.2).toFloat()
        else if (v <= 0.0031308f) v * 12.92f else (1.055f * v.toDouble().pow(1 / 2.4).toFloat() - 0.055f)
        (s * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
    }

    /** Цвет пикселя (x,y) в гамме 0..255: r,g,b в out. */
    private fun rgb8(x: Int, y: Int, out: IntArray) {
        val o = y * width + x
        val c = cntY[o].toInt()
        val yl = if (c > 0) accY[o] / c else 0f
        val yv = (enc[(yl.coerceIn(0f, 1f) * 4096f).toInt()].toInt() and 0xFF).toFloat()
        val co = min(y shr 1, ch - 1) * cw + min(x shr 1, cw - 1)
        val cc = cntC[co].toInt()
        val u = if (cc > 0) accU[co] / cc - 128f else 0f
        val v = if (cc > 0) accV[co] / cc - 128f else 0f
        out[0] = (yv + 1.402f * v).toInt().coerceIn(0, 255)
        out[1] = (yv - 0.344136f * u - 0.714136f * v).toInt().coerceIn(0, 255)
        out[2] = (yv + 1.772f * u).toInt().coerceIn(0, 255)
    }

    fun render(rotation: Int): Bitmap {
        val c = cropRect()
        val w = c[2] - c[0]; val h = c[3] - c[1]
        val rot = rotation == 90 || rotation == 270
        val outW = if (rot) h else w
        val outH = if (rot) w else h
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        parallel(outH) { a, b ->
            val row = IntArray(outW)
            val px = IntArray(3)
            for (oy in a until b) {
                for (ox in 0 until outW) {
                    val x: Int; val y: Int
                    when (rotation) {
                        90 -> { x = oy; y = h - 1 - ox }
                        180 -> { x = w - 1 - ox; y = h - 1 - oy }
                        270 -> { x = w - 1 - oy; y = ox }
                        else -> { x = ox; y = oy }
                    }
                    rgb8(x + c[0], y + c[1], px)
                    row[ox] = (0xFF shl 24) or (px[0] shl 16) or (px[1] shl 8) or px[2]
                }
                synchronized(bmp) { bmp.setPixels(row, 0, outW, 0, oy, outW, 1) }
            }
        }
        return bmp
    }

    fun writeDng(out: OutputStream, orientation: Int, make: String, model: String) {
        val c = cropRect()
        val w = c[2] - c[0]; val h = c[3] - c[1]
        val px = IntArray(3)
        LinearDng.write(BufferedOutputStream(out, 1 shl 20), w, h, orientation, 0.0, make, model) { y, row ->
            var o = 0
            for (x in 0 until w) {
                rgb8(x + c[0], y + c[1], px)
                for (k in 0 until 3) {
                    val v = (lin[px[k]] * 65535f + 0.5f).toInt().coerceIn(0, 65535)
                    row[o++] = (v and 0xFF).toByte()
                    row[o++] = (v shr 8).toByte()
                }
            }
        }
    }

    /** Для проверки без камеры. */
    fun pixel(x: Int, y: Int): IntArray = IntArray(3).also { rgb8(x, y, it) }

    fun release() {
        pool.shutdownNow()
    }
}
