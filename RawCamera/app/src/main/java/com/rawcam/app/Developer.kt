package com.rawcam.app

import android.graphics.Bitmap
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * «Проявка» линейной картинки, как вкладка «Свет» в Lightroom + цвет и резкость.
 *
 * Порядок: экспозиция (линейно) -> мягкое «плечо» светов -> тоновые инструменты
 * в воспринимаемой яркости (белые, светлые, тени, чёрные, контраст) -> цвет -> резкость/мягкость.
 * Тон меняется по яркости, цвет сохраняется (без сдвига оттенков).
 */
class Developer(private val img: LinearImage) {

    /** Значения ползунков: экспозиция в ступенях (-5..5), остальное -1..1. */
    data class Params(
        val exposure: Float = 0f,
        val contrast: Float = 0f,
        val highlights: Float = 0f,
        val shadows: Float = 0f,
        val whites: Float = 0f,
        val blacks: Float = 0f,
        val saturation: Float = 0f,
        val vibrance: Float = 0f,
        val sharpness: Float = 0f,
    )

    private val w = img.width
    private val h = img.height
    private val n = w * h

    private val threads = max(2, min(8, Runtime.getRuntime().availableProcessors()))
    private val pool: ExecutorService = sharedPool

    private val encLut = FloatArray(ENC_N + 1) { i ->
        val v = i / ENC_N.toFloat()
        if (v <= 0.0031308f) v * 12.92f else (1.055f * v.toDouble().pow(1 / 2.4).toFloat() - 0.055f)
    }
    private val decLut = FloatArray(ENC_N + 1) { i ->
        val v = i / ENC_N.toFloat()
        if (v <= 0.04045f) v / 12.92f else ((v + 0.055) / 1.055).pow(2.4).toFloat()
    }

    private fun enc(v: Float): Float {
        val f = v.coerceIn(0f, 1f) * ENC_N
        val i = min(f.toInt(), ENC_N - 1)
        val a = f - i
        return encLut[i] * (1 - a) + encLut[i + 1] * a
    }

    private fun dec(v: Float): Float {
        val f = v.coerceIn(0f, 1f) * ENC_N
        val i = min(f.toInt(), ENC_N - 1)
        val a = f - i
        return decLut[i] * (1 - a) + decLut[i + 1] * a
    }

    private fun parallel(rows: Int, body: (Int, Int) -> Unit) {
        val chunk = max(1, (rows + threads * 4 - 1) / (threads * 4))
        val tasks = ArrayList<Callable<Unit>>()
        var s = 0
        while (s < rows) { val a = s; val b = min(rows, s + chunk); tasks.add(Callable { body(a, b) }); s = b }
        pool.invokeAll(tasks).forEach { it.get() }
    }

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /** Тоновая кривая по воспринимаемой яркости v (0..1). */
    private fun tone(v0: Float, p: Params): Float {
        var v = v0
        // Белые / чёрные - двигают крайние точки
        v += p.whites * 0.18f * v * v * v * v
        v += p.blacks * 0.18f * (1 - v).let { it * it * it * it }
        // Светлые / тени - зоны выше и ниже середины
        val hl = smooth(0.35f, 0.85f, v) * (1 - smooth(0.92f, 1.05f, v) * 0.5f)
        val sh = 1 - smooth(0.1f, 0.6f, v)
        v += p.highlights * 0.28f * hl * (if (p.highlights < 0) v else (1 - v))
        v += p.shadows * 0.32f * sh * (if (p.shadows > 0) (1 - v) * smooth(0f, 0.08f, v0) else v)
        // Контраст - S-кривая вокруг середины, концы на месте
        val d = v - 0.5f
        v = 0.5f + d * (1 + p.contrast * 0.5f * (1 - 4 * d * d))
        return v.coerceIn(0f, 1f)
    }

    /** Отрисовка в Bitmap (построчно - без лишних больших массивов). */
    fun renderBitmap(p: Params): Bitmap {
        val gain = 2.0.pow((img.baselineEv + p.exposure).toDouble()).toFloat()
        // Всё, что ярче 0.6, плавно укладывается до белой точки (запас по светам из RAW/серии).
        val white = max(1f, img.whitePoint * gain)
        val knee = 0.6f
        val xw = (white - knee) / (1 - knee)
        val compress = white > 1.001f
        val data = img.data

        // Проход 1: воспринимаемая яркость после тона (для резкости) + коэффициент тона.
        val vOut = FloatArray(n)
        parallel(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) {
                val k = i * 3
                val l = (0.2126f * data[k] + 0.7152f * data[k + 1] + 0.0722f * data[k + 2]) * gain + 1e-7f
                var lc = l
                if (compress && l > knee) {
                    val x = (l - knee) / (1 - knee)
                    lc = knee + (1 - knee) * (x * (1 + x / (xw * xw)) / (1 + x))
                }
                val v = tone(enc(min(lc, 1f)), p)
                vOut[i] = v
            }
        }

        // Резкость (+) или мягкость (-): нерезкое маскирование по яркости.
        var sharpV: FloatArray? = null
        if (p.sharpness != 0f) {
            val blur = boxBlur(boxBlur(vOut))
            val amt = if (p.sharpness > 0) p.sharpness * 1.5f else p.sharpness
            parallel(h) { y0, y1 -> for (i in y0 * w until y1 * w) blur[i] = (vOut[i] + amt * (vOut[i] - blur[i])).coerceIn(0f, 1f) }
            sharpV = blur
        }

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val sat = p.saturation
        val vib = p.vibrance
        parallel(h) { y0, y1 ->
          val row = IntArray(w)
          for (yy in y0 until y1) {
            for (i in yy * w until (yy + 1) * w) {
                val k = i * 3
                val l = (0.2126f * data[k] + 0.7152f * data[k + 1] + 0.0722f * data[k + 2]) * gain + 1e-7f
                val f = dec(vOut[i]) / l * gain
                var r = data[k] * f; var g = data[k + 1] * f; var b = data[k + 2] * f
                // Канал выше 1 - тянем к нейтральному, а не обрезаем
                val mx = max(r, max(g, b))
                if (mx > 1f) {
                    val ln = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    val t = ((mx - 1f) / mx).coerceIn(0f, 1f)
                    r += (ln - r) * t; g += (ln - g) * t; b += (ln - b) * t
                }
                var R = enc(r); var G = enc(g); var B = enc(b)
                // Насыщенность и красочность (красочность сильнее действует на блёклые цвета)
                if (sat != 0f || vib != 0f) {
                    val gray = 0.2126f * R + 0.7152f * G + 0.0722f * B
                    val cmax = max(R, max(G, B)); val cmin = min(R, min(G, B))
                    val s0 = if (cmax > 1e-3f) (cmax - cmin) / cmax else 0f
                    val fs = max(0f, (1 + sat) * (1 + vib * (1 - s0) * (if (vib > 0) 1.2f else 1f)))
                    R = gray + (R - gray) * fs; G = gray + (G - gray) * fs; B = gray + (B - gray) * fs
                }
                val sv = sharpV
                if (sv != null) {
                    val v = vOut[i]
                    val m = if (v > 1e-3f) sv[i] / v else 1f
                    R *= m; G *= m; B *= m
                }
                val ri = (R.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val gi = (G.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val bi = (B.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                row[i - yy * w] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
            synchronized(bmp) { bmp.setPixels(row, 0, w, 0, yy, w, 1) }
          }
        }
        return bmp
    }

    /** Размытие 3x3 (повторённое дважды - почти гауссово). */
    private fun boxBlur(src: FloatArray): FloatArray {
        val tmp = FloatArray(n)
        val out = FloatArray(n)
        parallel(h) { y0, y1 ->
            for (y in y0 until y1) {
                val o = y * w
                for (x in 0 until w) {
                    val a = src[o + max(0, x - 1)]; val b = src[o + x]; val c = src[o + min(w - 1, x + 1)]
                    tmp[o + x] = (a + b + c) / 3f
                }
            }
        }
        parallel(h) { y0, y1 ->
            for (y in y0 until y1) {
                val up = max(0, y - 1) * w; val o = y * w; val dn = min(h - 1, y + 1) * w
                for (x in 0 until w) out[o + x] = (tmp[up + x] + tmp[o + x] + tmp[dn + x]) / 3f
            }
        }
        return out
    }

    companion object {
        private const val ENC_N = 4096
        private val sharedPool: ExecutorService by lazy {
            Executors.newFixedThreadPool(max(2, min(8, Runtime.getRuntime().availableProcessors()))) { r ->
                Thread(r, "develop").apply { isDaemon = true }
            }
        }
    }
}
