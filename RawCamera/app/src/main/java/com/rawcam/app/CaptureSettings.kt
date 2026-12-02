package com.rawcam.app

import android.hardware.camera2.CameraMetadata
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class PhotoFormat(val title: String) {
    RAW_JPEG("RAW+JPEG"),
    RAW("RAW"),
    JPEG("JPEG"),
    STACK("Прогр. RAW"),
}

/**
 * Режимы программного RAW.
 * frames - кадров с рук, steadyFrames - со штатива; выдержка ограничивается по-разному.
 * adaptive - по первому кадру решаем, нужны ли тёмные/светлые кадры (HDR).
 */
enum class StackPreset(
    val title: String,
    val frames: Int,
    val steadyFrames: Int,
    val deghost: Boolean,
    val night: Boolean,
    val adaptive: Boolean,
    val handheldMaxExpNs: Long,
    val steadyMaxExpNs: Long,
    /** > 0 - режим длинной выдержки: столько секунд снимаем поток кадров. */
    val durationSec: Int = 0,
    /** Выравнивать только по центру: фон размывается за счёт движения телефона (параллакс). */
    val centerOnly: Boolean = false,
) {
    HDR("HDR", 3, 3, true, false, true, 33_000_000L, 250_000_000L),
    CLEAN("Без шума", 6, 6, true, false, false, 33_000_000L, 250_000_000L),
    NIGHT("Ночь", 6, 4, true, true, true, 100_000_000L, 1_000_000_000L),
    LONG2("Выдержка 2 с", 0, 0, false, false, false, 33_000_000L, 250_000_000L, 2),
    LONG4("Выдержка 4 с", 0, 0, false, false, false, 33_000_000L, 250_000_000L, 4),
    LONG8("Выдержка 8 с", 0, 0, false, false, false, 33_000_000L, 250_000_000L, 8),
    LONG15("Выдержка 15 с", 0, 0, false, false, false, 33_000_000L, 250_000_000L, 15),
    LONG30("Выдержка 30 с", 0, 0, false, false, false, 33_000_000L, 250_000_000L, 30),
    BOKEH("Размытие фона", 0, 0, false, false, false, 33_000_000L, 66_000_000L, 3, true),
}

enum class FlashMode(val title: String) {
    OFF("Вспышка: выкл"),
    AUTO("Вспышка: авто"),
    ON("Вспышка: вкл"),
}

/** Текущие настройки съёмки. Меняются из UI, читаются потоком камеры. */
class CaptureSettings {
    @Volatile var proMode = false

    @Volatile var isoAuto = true
    @Volatile var iso = 100

    @Volatile var shutterAuto = true
    @Volatile var exposureNs = 16_666_667L

    @Volatile var focusAuto = true
    @Volatile var focusDiopters = 0f

    @Volatile var awbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO
    @Volatile var ev = 0

    @Volatile var flash = FlashMode.OFF
    @Volatile var format = PhotoFormat.RAW_JPEG
    @Volatile var stackPreset = StackPreset.HDR
    @Volatile var zoomRatio = 1f
}

object Values {

    private val ISO_STOPS = intArrayOf(
        25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
        1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 25600, 51200,
    )

    /** Выдержки в секундах (как на фотоаппарате). */
    private val SHUTTER_STOPS = doubleArrayOf(
        1 / 8000.0, 1 / 6400.0, 1 / 5000.0, 1 / 4000.0, 1 / 3200.0, 1 / 2500.0, 1 / 2000.0, 1 / 1600.0,
        1 / 1250.0, 1 / 1000.0, 1 / 800.0, 1 / 640.0, 1 / 500.0, 1 / 400.0, 1 / 320.0, 1 / 250.0,
        1 / 200.0, 1 / 160.0, 1 / 125.0, 1 / 100.0, 1 / 80.0, 1 / 60.0, 1 / 50.0, 1 / 40.0, 1 / 30.0,
        1 / 25.0, 1 / 20.0, 1 / 15.0, 1 / 13.0, 1 / 10.0, 1 / 8.0, 1 / 6.0, 1 / 5.0, 1 / 4.0,
        0.3, 0.4, 0.5, 0.6, 0.8, 1.0, 1.3, 1.6, 2.0, 2.5, 3.2, 4.0, 5.0, 6.0, 8.0, 10.0, 13.0, 15.0,
        20.0, 25.0, 30.0,
    )

    fun isoList(info: CameraInfo): List<Int> {
        val r = info.isoRange
        val list = ISO_STOPS.filter { it in r.lower..r.upper }.toMutableList()
        if (list.firstOrNull() != r.lower) list.add(0, r.lower)
        if (list.lastOrNull() != r.upper) list.add(r.upper)
        return list.distinct()
    }

    fun shutterList(info: CameraInfo): List<Long> {
        val r = info.expRange
        val list = SHUTTER_STOPS.map { (it * 1e9).roundToLong() }.filter { it in r.lower..r.upper }.toMutableList()
        if (list.isEmpty() || list.last() < r.upper && r.upper - list.last() > list.last() / 10) list.add(r.upper)
        return list
    }

    fun nearestIndex(list: List<Long>, v: Long): Int =
        list.indices.minByOrNull { abs(list[it] - v) } ?: 0

    fun nearestIndexInt(list: List<Int>, v: Int): Int =
        list.indices.minByOrNull { abs(list[it] - v) } ?: 0

    fun shutterText(ns: Long): String {
        val s = ns / 1e9
        return if (s < 0.29) {
            "1/" + (1.0 / s).roundToInt()
        } else {
            val t = if (s >= 10 || abs(s - s.roundToInt()) < 0.05) s.roundToInt().toString()
            else String.format(Locale.US, "%.1f", s)
            "$t\""
        }
    }

    fun zoomText(z: Float): String =
        (if (abs(z - z.roundToInt()) < 0.05f) z.roundToInt().toString() else String.format(Locale.US, "%.1f", z)) + "x"

    fun focusText(diopters: Float): String {
        if (diopters <= 0.01f) return "∞"
        val m = 1f / diopters
        return if (m < 1f) "${(m * 100).roundToInt()}см" else String.format(Locale.US, "%.1fм", m)
    }

    fun evText(ev: Int, info: CameraInfo): String {
        val v = ev * info.evStep.toFloat()
        if (abs(v) < 0.05f) return "0"
        val sign = if (v > 0) "+" else "-"
        return sign + String.format(Locale.US, "%.1f", abs(v))
    }

    val AWB_ORDER = intArrayOf(
        CameraMetadata.CONTROL_AWB_MODE_AUTO,
        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
        CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
        CameraMetadata.CONTROL_AWB_MODE_SHADE,
        CameraMetadata.CONTROL_AWB_MODE_TWILIGHT,
        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
        CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT,
        CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT,
    )

    fun awbList(info: CameraInfo): List<Int> =
        AWB_ORDER.filter { it in info.awbModes }.ifEmpty { listOf(CameraMetadata.CONTROL_AWB_MODE_AUTO) }

    fun awbText(mode: Int): String = when (mode) {
        CameraMetadata.CONTROL_AWB_MODE_AUTO -> "Авто"
        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT -> "Солнце"
        CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "Облачно"
        CameraMetadata.CONTROL_AWB_MODE_SHADE -> "Тень"
        CameraMetadata.CONTROL_AWB_MODE_TWILIGHT -> "Сумерки"
        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT -> "Лампа"
        CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "Тёпл. ЛДС"
        CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT -> "ЛДС"
        else -> mode.toString()
    }
}
