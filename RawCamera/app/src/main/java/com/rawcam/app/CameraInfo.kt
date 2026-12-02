package com.rawcam.app

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Range
import android.util.Rational
import android.util.Size
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Всё, что нужно знать о конкретной камере (объективе). */
class CameraInfo(val id: String, val ch: CameraCharacteristics) {

    val facing: Int = ch.get(CameraCharacteristics.LENS_FACING) ?: CameraMetadata.LENS_FACING_BACK
    val caps: Set<Int> = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
    val hwLevel: Int = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

    private val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

    val jpegSize: Size? = map?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }

    /** Скрытые «high-res» размеры JPEG (бывают больше обычного списка). */
    val jpegHiRes: Size? = map?.getHighResolutionOutputSizes(ImageFormat.JPEG)
        ?.filter { jpegSize == null || it.width.toLong() * it.height > jpegSize.width.toLong() * jpegSize.height }
        ?.maxByOrNull { it.width.toLong() * it.height }

    /** YUV для программного RAW: самый большой размер до ~12.6 Мп (иначе не хватит памяти). */
    val yuvSizes: List<Size> = (
        (map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()) +
            (map?.getHighResolutionOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray())
        ).filter { it.width.toLong() * it.height <= 12_600_000L }
        .sortedByDescending { it.width.toLong() * it.height }
        .distinct()

    /** Диапазон зума (Android 11+). Меньше 1 - значит доступен широкоугольный модуль. */
    val zoomRange: Range<Float>? =
        if (android.os.Build.VERSION.SDK_INT >= 30) ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null

    val tonemapModes: Set<Int> = ch.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.toSet() ?: emptySet()
    val maxCurvePoints: Int = ch.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
    val fpsRanges: List<Range<Int>> = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()

    /** Самый «медленный» диапазон кадров - разрешает автоматике более длинные выдержки. */
    val slowFpsRange: Range<Int>? = fpsRanges.minWithOrNull(compareBy<Range<Int>>({ it.lower }, { it.upper }))
    val rawSize: Size? = (
        (map?.getOutputSizes(ImageFormat.RAW_SENSOR) ?: emptyArray()) +
            (map?.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR) ?: emptyArray())
        ).maxByOrNull { it.width.toLong() * it.height }

    /** Камера официально заявляет RAW. */
    val rawCapability: Boolean = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps

    /** Пробуем RAW, если есть хоть какой-то RAW-поток (некоторые Samsung не ставят флаг). */
    val rawSupported: Boolean = rawSize != null
    /** Официально заявленный ручной режим. */
    val manualSensorOfficial: Boolean = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps

    /**
     * Пробуем ручные ISO/выдержку и без флага, если камера сообщает их диапазоны:
     * многие телефоны (особенно на MediaTek) их всё равно выполняют. Работает ли - проверяем по факту.
     */
    val manualSensor: Boolean = manualSensorOfficial ||
        (ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) != null &&
            ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) != null)

    val minFocus: Float = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val manualFocus: Boolean = minFocus > 0f

    val afModes: Set<Int> = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet() ?: emptySet()
    val hasAf: Boolean = CameraMetadata.CONTROL_AF_MODE_AUTO in afModes ||
        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes
    val awbModes: Set<Int> = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toSet() ?: emptySet()
    val hasFlash: Boolean = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

    val isoRange: Range<Int> = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 800)
    val expRange: Range<Long> = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        ?: Range(100_000L, 100_000_000L)
    val evRange: Range<Int> = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Rational = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 3)

    val sensorOrientation: Int = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val activeArray: Rect = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)
    val maxAfRegions: Int = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
    val maxAeRegions: Int = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0

    val nrModes: Set<Int> = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet() ?: emptySet()
    val edgeModes: Set<Int> = ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toSet() ?: emptySet()
    val oisModes: Set<Int> = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toSet() ?: emptySet()
    val shadingMapModes: Set<Int> = ch.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)?.toSet() ?: emptySet()

    val focalLength: Float = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
    val apertures: FloatArray = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES) ?: FloatArray(0)

    /** Эквивалентное фокусное расстояние (как у полного кадра 35 мм). */
    val equivFocal: Int = run {
        val s = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (s == null || focalLength <= 0f) 0
        else (focalLength * 43.27f / sqrt(s.width * s.width + s.height * s.height)).roundToInt()
    }

    val usable: Boolean = jpegSize != null && map != null &&
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in caps

    val label: String
        get() {
            val side = when (facing) {
                CameraMetadata.LENS_FACING_FRONT -> "Фронт."
                CameraMetadata.LENS_FACING_BACK -> "Основн."
                else -> "Внешн."
            }
            val mm = if (equivFocal > 0) " ${equivFocal}мм" else ""
            val raw = if (rawSupported) "  RAW" else "  (без RAW)"
            return "$side$mm  [id $id]$raw"
        }

    val shortLabel: String
        get() = when {
            facing == CameraMetadata.LENS_FACING_FRONT -> "Фронт"
            equivFocal > 0 -> "${equivFocal}мм"
            else -> "id $id"
        }

    /** Размер превью с тем же соотношением сторон, что и фото, не больше ~1080p. */
    fun previewSize(output: Size? = null): Size {
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1440, 1080)
        val target = output ?: jpegSize ?: Size(4, 3)
        val aspect = target.width.toDouble() / target.height
        val fitting = sizes.filter { it.width <= 1920 && it.height <= 1440 }
        val sameAspect = fitting.filter { abs(it.width.toDouble() / it.height - aspect) < 0.02 }
        return (sameAspect.ifEmpty { fitting }.ifEmpty { sizes.toList() })
            .maxByOrNull { it.width.toLong() * it.height }!!
    }

    fun clampIso(v: Int): Int = v.coerceIn(isoRange.lower, isoRange.upper)
    fun clampExp(v: Long): Long = v.coerceIn(expRange.lower, expRange.upper)

    fun hardwareLevelName(): String = when (hwLevel) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY (минимальный)"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3 (максимальный)"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> hwLevel.toString()
    }

    companion object {
        /** Подробная сводка по всем камерам телефона - для диагностики RAW. */
        fun diagnostics(manager: CameraManager): String {
            val sb = StringBuilder()
            sb.appendLine("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
            val official = try { manager.cameraIdList.toList() } catch (_: Exception) { emptyList() }
            sb.appendLine("Официальный список: ${official.joinToString()}")
            val ids = LinkedHashSet<String>(official)
            for (i in 0..31) ids.add(i.toString())
            for (id in ids.toList()) {
                try { ids.addAll(manager.getCameraCharacteristics(id).physicalCameraIds) } catch (_: Exception) {}
            }
            for (id in ids) {
                val ch = try { manager.getCameraCharacteristics(id) } catch (_: Exception) { continue }
                val c = CameraInfo(id, ch)
                val m = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val rawStd = m?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
                val rawHi = m?.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
                val raw10 = m?.getOutputSizes(ImageFormat.RAW10)?.isNotEmpty() == true
                val rawMax = if (android.os.Build.VERSION.SDK_INT >= 31) {
                    ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                        ?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
                } else null
                val facing = when (c.facing) {
                    CameraMetadata.LENS_FACING_FRONT -> "фронт"
                    CameraMetadata.LENS_FACING_BACK -> "задняя"
                    else -> "внешняя"
                }
                sb.appendLine()
                sb.appendLine("id $id: $facing ${c.equivFocal}мм, ${c.hardwareLevelName()}" +
                    (if (id in official) "" else ", скрытая"))
                sb.appendLine("  RAW флаг: ${if (c.rawCapability) "да" else "нет"}, RAW: ${rawStd ?: "-"}, hi-res: ${rawHi ?: "-"}, max-res: ${rawMax ?: "-"}, RAW10: ${if (raw10) "да" else "нет"}")
                sb.appendLine("  ручной режим (флаг): ${if (c.manualSensorOfficial) "да" else "нет"}, JPEG: ${c.jpegSize ?: "-"}, JPEG hi-res: ${c.jpegHiRes ?: "-"}")
                sb.appendLine("  YUV: ${c.yuvSizes.firstOrNull() ?: "-"}, зум: ${c.zoomRange ?: "-"}, тон.кривые: ${c.tonemapModes.sorted().joinToString()}")
                sb.appendLine("  FPS: ${c.fpsRanges.joinToString()}")
                if (ch.physicalCameraIds.isNotEmpty()) sb.appendLine("  физические модули: ${ch.physicalCameraIds.joinToString()}")
            }
            return sb.toString()
        }

        /**
         * Список камер. Кроме официального списка пробуем id 0..15: на многих Samsung
         * так находятся дополнительные объективы (широкоугольный, теле).
         */
        fun enumerate(manager: CameraManager): List<CameraInfo> {
            val ids = LinkedHashSet<String>()
            try { ids.addAll(manager.cameraIdList) } catch (_: Exception) {}
            for (i in 0..31) ids.add(i.toString())
            // Физические модули логических камер (у некоторых RAW есть только у них).
            for (id in ids.toList()) {
                try { ids.addAll(manager.getCameraCharacteristics(id).physicalCameraIds) } catch (_: Exception) {}
            }
            val all = ids.mapNotNull { id ->
                try { CameraInfo(id, manager.getCameraCharacteristics(id)).takeIf { it.usable } } catch (_: Exception) { null }
            }
            // Убираем точные дубликаты (тот же сенсор под другим id).
            val unique = ArrayList<CameraInfo>()
            for (c in all) {
                val dup = unique.any {
                    it.facing == c.facing && it.focalLength == c.focalLength &&
                        it.activeArray == c.activeArray && it.rawSupported == c.rawSupported
                }
                if (!dup) unique.add(c)
            }
            return unique.sortedWith(
                compareBy<CameraInfo>({ if (it.facing == CameraMetadata.LENS_FACING_BACK) 0 else 1 }, { it.equivFocal })
            )
        }
    }
}
