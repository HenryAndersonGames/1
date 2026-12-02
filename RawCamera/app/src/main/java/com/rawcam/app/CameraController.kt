package com.rawcam.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

class CameraController(
    private val activity: Activity,
    private val textureView: AutoFitTextureView,
    private val listener: Listener,
) {

    interface Listener {
        fun onCameraReady(info: CameraInfo, rawActive: Boolean)
        fun onReadout(iso: Int, exposureNs: Long, focusDiopters: Float?)
        fun onCaptureStarted(exposureNs: Long)
        fun onShotSaved(uri: Uri?, mime: String?, thumb: Bitmap?, message: String?)
        fun onFocusResult(success: Boolean)
        fun onError(message: String)
        fun onStackProgress(text: String?, center: Boolean)
        fun onManualRejected()
    }

    private class Shot(
        val name: String,
        val wantRaw: Boolean,
        val wantJpeg: Boolean,
        val orientation: Int,
        val info: CameraInfo,
    ) {
        val remaining = AtomicInteger((if (wantRaw) 1 else 0) + (if (wantJpeg) 1 else 0))
        var timestamp = 0L
        var result: TotalCaptureResult? = null
        var rawImage: Image? = null
        var rawStarted = false
        var uri: Uri? = null
        var mime: String? = null
        var error: String? = null
    }

    val manager: CameraManager = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val cameras: List<CameraInfo> by lazy { CameraInfo.enumerate(manager) }
    val settings = CaptureSettings()

    /** Камера, выбранная в прошлый раз. */
    var preferredId: String? = null

    @Volatile var current: CameraInfo? = null
        private set
    @Volatile var rawActive = false
        private set

    /** Поворот телефона (0/90/180/270), обновляется из OrientationEventListener. */
    @Volatile var deviceOrientation = 0

    private var bgThread: HandlerThread? = null
    private var bg: Handler? = null
    private val main = Handler(Looper.getMainLooper())
    private val saver = Executors.newSingleThreadExecutor()
    private val openLock = Semaphore(1)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null

    // Последние значения автоэкспозиции, нужны для полуавтоматики (приоритет ISO/выдержки).
    @Volatile var lastIso = 100
        private set
    @Volatile var lastExp = 16_666_667L
        private set
    @Volatile var lastFocus: Float? = null
        private set

    // Состояние съёмки
    private var state = STATE_PREVIEW
    private var waitStart = 0L
    private var framesSinceTrigger = 0
    private var afTriggered = false
    private var aeTriggered = false
    private var pendingShot: Shot? = null
    private val shots = ConcurrentHashMap<Long, Shot>()

    // Фокус касанием
    private var tapRegions: Array<MeteringRectangle>? = null
    private var lastAfState: Int? = null
    private var lastReadoutAt = 0L

    // ---------- Жизненный цикл ----------

    fun start() {
        motion.start()
        startThread()
        if (textureView.isAvailable) openCamera()
        else textureView.surfaceTextureListener = surfaceListener
    }

    fun stop() {
        motion.stop()
        closeCamera()
        stopThread()
    }

    fun switchTo(info: CameraInfo, zoom: Float = 1f) {
        if (state == STATE_STACK) return
        closeCamera()
        current = info
        settings.zoomRatio = zoom
        tapRegions = null
        manualMismatch = 0
        openCamera()
    }

    /** Переоткрыть текущую камеру (например, при смене обычной съёмки на программный RAW). */
    fun reopen() {
        val info = current ?: return
        switchTo(info, settings.zoomRatio)
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = openCamera()
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    }

    private fun startThread() {
        if (bgThread != null) return
        bgThread = HandlerThread("camera").also { it.start() }
        bg = Handler(bgThread!!.looper)
    }

    private fun stopThread() {
        bgThread?.quitSafely()
        try { bgThread?.join(1500) } catch (_: InterruptedException) {}
        bgThread = null
        bg = null
    }

    private fun defaultCamera(): CameraInfo? {
        cameras.firstOrNull { it.id == preferredId }?.let { return it }
        val official = try { manager.cameraIdList.toList() } catch (_: Exception) { emptyList() }
        val firstBackId = official.firstOrNull { id ->
            cameras.any { it.id == id && it.facing == CameraMetadata.LENS_FACING_BACK }
        }
        return cameras.firstOrNull { it.id == firstBackId } ?: cameras.firstOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val info = current ?: defaultCamera()
        if (info == null) {
            listener.onError("Камера не найдена")
            return
        }
        current = info
        try {
            if (!openLock.tryAcquire(3, TimeUnit.SECONDS)) {
                listener.onError("Камера занята")
                return
            }
            manager.openCamera(info.id, deviceCallback, bg)
        } catch (e: Exception) {
            openLock.release()
            listener.onError("Не удалось открыть камеру ${info.id}: ${e.message}")
        }
    }

    private fun closeCamera() {
        try {
            openLock.acquire()
            state = STATE_PREVIEW
            pendingShot = null
            try { session?.close() } catch (_: Exception) {}
            session = null
            try { device?.close() } catch (_: Exception) {}
            device = null
            // Ридеры закрываем после сохранения уже снятых кадров.
            val jr = jpegReader
            val rr = rawReader
            val yr = yuvReader
            jpegReader = null
            rawReader = null
            yuvReader = null
            saver.execute {
                try { jr?.close() } catch (_: Exception) {}
                try { rr?.close() } catch (_: Exception) {}
            }
            stackExec.execute { try { yr?.close() } catch (_: Exception) {} }
            previewSurface?.release()
            previewSurface = null
        } catch (_: InterruptedException) {
        } finally {
            openLock.release()
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            openLock.release()
            device = camera
            current?.let { createSession(plansFor(it)) }
        }

        override fun onDisconnected(camera: CameraDevice) {
            openLock.release()
            camera.close()
            if (device == camera) device = null
        }

        override fun onError(camera: CameraDevice, error: Int) {
            openLock.release()
            camera.close()
            if (device == camera) device = null
            main.post { listener.onError("Ошибка камеры (код $error)") }
        }
    }

    // ---------- Сессия ----------

    /** Вариант набора потоков. Пробуем по очереди, пока камера не согласится. */
    private data class SessionPlan(val jpeg: Size?, val raw: Size?, val yuv: Size?)

    @Volatile var activeOutput: Size? = null
        private set
    @Volatile var stackActive = false
        private set

    private fun plansFor(info: CameraInfo): List<SessionPlan> {
        if (settings.format == PhotoFormat.STACK && info.yuvSizes.isNotEmpty()) {
            return info.yuvSizes.take(3).map { SessionPlan(null, null, it) }
        }
        val raw = if (info.rawSupported) info.rawSize else null
        val plans = ArrayList<SessionPlan>()
        if (info.jpegHiRes != null) {
            if (raw != null) plans.add(SessionPlan(info.jpegHiRes, raw, null))
            plans.add(SessionPlan(info.jpegHiRes, null, null))
        }
        if (raw != null) plans.add(SessionPlan(info.jpegSize, raw, null))
        plans.add(SessionPlan(info.jpegSize, null, null))
        // Обычный порядок: сначала с RAW, потом без; hi-res - только если он есть.
        return plans.distinct()
    }

    private fun createSession(plans: List<SessionPlan>, index: Int = 0) {
        val dev = device ?: return
        val info = current ?: return
        val tex = textureView.surfaceTexture ?: return
        val handler = bg ?: return
        if (index >= plans.size) {
            main.post { listener.onError("Не удалось запустить камеру") }
            return
        }
        val plan = plans[index]
        val output = plan.yuv ?: plan.jpeg ?: info.previewSize()
        val preview = info.previewSize(output)
        tex.setDefaultBufferSize(preview.width, preview.height)
        main.post { textureView.setAspectRatio(preview.height, preview.width) }

        previewSurface?.release()
        val surface = Surface(tex)
        previewSurface = surface

        jpegReader?.close()
        rawReader?.close()
        yuvReader?.close()
        jpegReader = plan.jpeg?.let { sz ->
            ImageReader.newInstance(sz.width, sz.height, ImageFormat.JPEG, 3).apply {
                setOnImageAvailableListener({ onJpeg(it) }, handler)
            }
        }
        rawReader = plan.raw?.let { sz ->
            ImageReader.newInstance(sz.width, sz.height, ImageFormat.RAW_SENSOR, 3).apply {
                setOnImageAvailableListener({ onRaw(it) }, handler)
            }
        }
        yuvReader = plan.yuv?.let { sz ->
            ImageReader.newInstance(sz.width, sz.height, ImageFormat.YUV_420_888, 4).apply {
                setOnImageAvailableListener({ r -> try { r.acquireNextImage()?.close() } catch (_: Exception) {} }, handler)
            }
        }

        val outputs = listOfNotNull(surface, jpegReader?.surface, rawReader?.surface, yuvReader?.surface)
            .map { OutputConfiguration(it) }
        val executor = Executor { handler.post(it) }
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outputs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device != dev) return
                    session = s
                    rawActive = rawReader != null
                    stackActive = yuvReader != null
                    activeOutput = output
                    state = STATE_PREVIEW
                    updatePreviewNow()
                    val raw = rawActive
                    main.post { listener.onCameraReady(info, raw) }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    Log.w(TAG, "Сессия $plan не создалась, пробуем следующий вариант")
                    createSession(plans, index + 1)
                }
            },
        )
        try {
            dev.createCaptureSession(config)
        } catch (e: Exception) {
            Log.w(TAG, "createCaptureSession", e)
            createSession(plans, index + 1)
        }
    }

    // ---------- Параметры запроса ----------

    fun isManualExposure(): Boolean {
        val info = current ?: return false
        return settings.proMode && manualExposureUsable(info) && (!settings.isoAuto || !settings.shutterAuto)
    }

    /** Ручные ISO/выдержка доступны (заявлены или не отвергнуты проверкой). */
    fun manualExposureUsable(info: CameraInfo): Boolean = info.manualSensor && info.id !in manualRejected

    /** Камера реально выполняет ручные ISO/выдержку (проверено по результатам кадров). */
    fun manualConfirmed(info: CameraInfo): Boolean = info.manualSensorOfficial || info.id in manualConfirmedIds

    private val manualRejected = HashSet<String>()
    private val manualConfirmedIds = HashSet<String>()
    @Volatile private var manualMismatch = 0
    @Volatile private var requestedPreviewIso = 0
    @Volatile private var requestedPreviewExp = 0L

    fun isManualFocus(): Boolean {
        val info = current ?: return false
        return settings.proMode && info.manualFocus && !settings.focusAuto
    }

    /** ISO и выдержка для ручного/полуавтоматического режима. */
    fun resolveManualExposure(): Pair<Int, Long> {
        val info = current!!
        val s = settings
        val evFactor = 2.0.pow(s.ev * info.evStep.toDouble())
        val product = lastIso.toDouble() * lastExp * evFactor
        return when {
            !s.isoAuto && !s.shutterAuto -> info.clampIso(s.iso) to info.clampExp(s.exposureNs)
            !s.isoAuto -> info.clampIso(s.iso) to info.clampExp((product / s.iso).toLong())
            else -> info.clampIso((product / s.exposureNs).roundToInt()) to info.clampExp(s.exposureNs)
        }
    }

    private fun applySettings(b: CaptureRequest.Builder, forCapture: Boolean, includeRaw: Boolean) {
        val info = current ?: return
        val s = settings
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        // Зум (на некоторых Samsung меньше 1x включает широкоугольный модуль)
        val zr = info.zoomRange
        if (android.os.Build.VERSION.SDK_INT >= 30 && zr != null) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoomRatio.coerceIn(zr.lower, zr.upper))
        }

        // Экспозиция
        if (isManualExposure()) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            var (iso, exp) = resolveManualExposure()
            if (!forCapture && exp > PREVIEW_MAX_EXP) {
                // Длинная выдержка: превью показываем с короткой, компенсируя яркость ISO.
                iso = info.clampIso((iso * exp.toDouble() / PREVIEW_MAX_EXP).roundToInt())
                exp = PREVIEW_MAX_EXP
            }
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, exp)
            if (!forCapture) {
                requestedPreviewIso = iso
                requestedPreviewExp = exp
            }
            val flash = forCapture && s.flash == FlashMode.ON && info.hasFlash
            b.set(
                CaptureRequest.FLASH_MODE,
                if (flash) CameraMetadata.FLASH_MODE_SINGLE else CameraMetadata.FLASH_MODE_OFF,
            )
        } else {
            val ae = when {
                !info.hasFlash -> CameraMetadata.CONTROL_AE_MODE_ON
                s.flash == FlashMode.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                s.flash == FlashMode.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CameraMetadata.CONTROL_AE_MODE_ON
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, ae)
            b.set(
                CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                s.ev.coerceIn(info.evRange.lower, info.evRange.upper),
            )
            val regions = tapRegions
            if (regions != null && info.maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, regions)
        }

        // Фокус
        val regions = tapRegions
        when {
            isManualFocus() -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDiopters.coerceIn(0f, info.minFocus))
            }
            regions != null && CameraMetadata.CONTROL_AF_MODE_AUTO in info.afModes -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                if (info.maxAfRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, regions)
            }
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in info.afModes ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            CameraMetadata.CONTROL_AF_MODE_AUTO in info.afModes ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            else -> b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        }

        // Баланс белого
        b.set(
            CaptureRequest.CONTROL_AWB_MODE,
            if (s.awbMode in info.awbModes) s.awbMode else CameraMetadata.CONTROL_AWB_MODE_AUTO,
        )

        // Оптическая стабилизация
        if (CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in info.oisModes) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }

        if (forCapture) {
            // Максимальное качество обработки для JPEG.
            if (CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in info.nrModes) {
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            }
            if (CameraMetadata.EDGE_MODE_HIGH_QUALITY in info.edgeModes) {
                b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            }
            // Карта виньетирования попадёт в DNG - редакторы исправят затемнение углов.
            if (includeRaw && CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON in info.shadingMapModes) {
                b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }
        }
    }

    private fun buildPreview(): CaptureRequest.Builder? {
        val dev = device ?: return null
        val surface = previewSurface ?: return null
        return try {
            dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                applySettings(this, forCapture = false, includeRaw = false)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Применить изменённые настройки к превью. */
    fun updatePreview() {
        bg?.post { if (state == STATE_PREVIEW) updatePreviewNow() }
    }

    private fun updatePreviewNow() {
        val s = session ?: return
        val b = buildPreview() ?: return
        try {
            s.setRepeatingRequest(b.build(), previewCallback, bg)
        } catch (e: Exception) {
            Log.w(TAG, "setRepeatingRequest", e)
        }
    }

    // ---------- Фокус касанием ----------

    /** nx, ny - точка в кадре видоискателя (0..1), телефон в портрете. */
    fun tapToFocus(nx: Float, ny: Float) {
        bg?.post {
            val info = current ?: return@post
            val s = session ?: return@post
            if (state != STATE_PREVIEW) return@post
            if (info.maxAfRegions == 0 && info.maxAeRegions == 0) return@post

            // Переводим точку экрана в координаты сенсора.
            val x0 = if (info.facing == CameraMetadata.LENS_FACING_FRONT) 1f - nx else nx
            val (sx, sy) = when (info.sensorOrientation) {
                90 -> ny to 1f - x0
                180 -> 1f - x0 to 1f - ny
                270 -> 1f - ny to x0
                else -> x0 to ny
            }
            val a = info.activeArray
            val half = (minOf(a.width(), a.height()) / 10).coerceAtLeast(16)
            val cx = (a.left + sx * a.width()).toInt()
            val cy = (a.top + sy * a.height()).toInt()
            val rect = Rect(
                (cx - half).coerceAtLeast(a.left), (cy - half).coerceAtLeast(a.top),
                (cx + half).coerceAtMost(a.right - 1), (cy + half).coerceAtMost(a.bottom - 1),
            )
            tapRegions = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX))
            lastAfState = null

            try {
                if (!isManualFocus() && CameraMetadata.CONTROL_AF_MODE_AUTO in info.afModes) {
                    buildPreview()?.let {
                        it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                        s.capture(it.build(), null, bg)
                    }
                    updatePreviewNow()
                    buildPreview()?.let {
                        it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                        s.capture(it.build(), previewCallback, bg)
                    }
                } else {
                    updatePreviewNow()
                }
            } catch (e: Exception) {
                Log.w(TAG, "tapToFocus", e)
            }
            bg?.removeCallbacks(resetTapFocus)
            bg?.postDelayed(resetTapFocus, TAP_FOCUS_HOLD_MS)
        }
    }

    private val resetTapFocus = object : Runnable {
        override fun run() {
            if (tapRegions == null) return
            if (state != STATE_PREVIEW) {
                bg?.postDelayed(this, 1000)
                return
            }
            tapRegions = null
            val s = session ?: return
            try {
                buildPreview()?.let {
                    it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                    s.capture(it.build(), null, bg)
                }
            } catch (_: Exception) {}
            updatePreviewNow()
        }
    }

    // ---------- Съёмка ----------

    fun takePicture() {
        bg?.post { startCapture() }
    }

    private fun startCapture() {
        val info = current ?: return
        val s = session ?: return
        if (state != STATE_PREVIEW) return
        if (stackActive) {
            if (stackBusy) return
            stackBusy = true
            captureOrientation = jpegOrientation(info)
            state = STATE_STACK
            stackExec.execute { runStackSafe() }
            return
        }
        if (shots.size >= 2) return // ещё сохраняются предыдущие кадры

        val wantRaw = rawActive && settings.format != PhotoFormat.JPEG
        val wantJpeg = settings.format != PhotoFormat.RAW || !wantRaw
        val name = "RAW_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        pendingShot = Shot(name, wantRaw, wantJpeg, jpegOrientation(info), info)

        val manualExp = isManualExposure()
        val manualFocus = isManualFocus()
        afTriggered = !manualFocus && tapRegions == null && info.hasAf
        aeTriggered = !manualExp && settings.flash != FlashMode.OFF && info.hasFlash

        if (!afTriggered && !aeTriggered) {
            state = STATE_CAPTURING
            captureStill()
            return
        }
        try {
            val b = buildPreview() ?: return
            if (afTriggered) b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            if (aeTriggered) {
                b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            }
            state = STATE_WAITING
            framesSinceTrigger = 0
            waitStart = SystemClock.elapsedRealtime()
            s.capture(b.build(), previewCallback, bg)
        } catch (e: Exception) {
            state = STATE_PREVIEW
            main.post { listener.onError("Ошибка съёмки: ${e.message}") }
        }
    }

    private fun captureStill() {
        val dev = device
        val s = session
        val shot = pendingShot
        if (dev == null || s == null || shot == null) {
            state = STATE_PREVIEW
            return
        }
        pendingShot = null
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            if (shot.wantJpeg) jpegReader?.surface?.let { b.addTarget(it) }
            if (shot.wantRaw) rawReader?.surface?.let { b.addTarget(it) }
            applySettings(b, forCapture = true, includeRaw = shot.wantRaw)
            b.set(CaptureRequest.JPEG_ORIENTATION, shot.orientation)
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            b.setTag(shot)

            val expNs = if (isManualExposure()) resolveManualExposure().second else lastExp
            main.post { listener.onCaptureStarted(expNs) }

            s.stopRepeating()
            s.capture(b.build(), stillCallback, bg)
        } catch (e: Exception) {
            state = STATE_PREVIEW
            main.post { listener.onError("Ошибка съёмки: ${e.message}") }
            unlockAndResume()
        }
    }

    private fun unlockAndResume() {
        val s = session ?: return
        try {
            if (afTriggered) {
                buildPreview()?.let {
                    it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                    s.capture(it.build(), null, bg)
                }
            }
        } catch (_: Exception) {}
        afTriggered = false
        aeTriggered = false
        state = STATE_PREVIEW
        updatePreviewNow()
    }

    private fun jpegOrientation(info: CameraInfo): Int {
        val dev = motion.orientation
        return if (info.facing == CameraMetadata.LENS_FACING_FRONT) {
            (info.sensorOrientation - dev + 360) % 360
        } else {
            (info.sensorOrientation + dev) % 360
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            process(result)
        }
    }

    private fun process(result: CaptureResult) {
        val aeMode = result.get(CaptureResult.CONTROL_AE_MODE)
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
        val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        if (aeMode != null && aeMode != CameraMetadata.CONTROL_AE_MODE_OFF && iso != null && exp != null) {
            lastIso = iso
            lastExp = exp
        }
        if (focus != null) lastFocus = focus
        frameCounter++
        lastAeState = result.get(CaptureResult.CONTROL_AE_STATE)
        lastComp = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
        checkManualHonored(iso, exp)

        val now = SystemClock.elapsedRealtime()
        if (now - lastReadoutAt > 200 && iso != null && exp != null) {
            lastReadoutAt = now
            main.post { listener.onReadout(iso, exp, focus) }
        }

        val af = result.get(CaptureResult.CONTROL_AF_STATE)
        if (tapRegions != null && af != lastAfState && state == STATE_PREVIEW) {
            if (af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED) main.post { listener.onFocusResult(true) }
            if (af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) main.post { listener.onFocusResult(false) }
        }
        lastAfState = af

        if (state == STATE_WAITING) {
            framesSinceTrigger++
            val ae = result.get(CaptureResult.CONTROL_AE_STATE)
            val afDone = !afTriggered || af == null ||
                af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
                af == CameraMetadata.CONTROL_AF_STATE_INACTIVE && framesSinceTrigger > 5
            val aeDone = !aeTriggered || ae == null ||
                (framesSinceTrigger >= 3 && ae != CameraMetadata.CONTROL_AE_STATE_PRECAPTURE)
            val timeout = now - waitStart > CAPTURE_WAIT_TIMEOUT_MS
            if ((afDone && aeDone) || timeout) {
                state = STATE_CAPTURING
                captureStill()
            }
        }
    }

    private val stillCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(s: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
            val shot = request.tag as? Shot ?: return
            shot.timestamp = timestamp
            shots[timestamp] = shot
        }

        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val shot = request.tag as? Shot
            if (shot != null) {
                synchronized(shot) { shot.result = result }
                maybeSaveRaw(shot)
            }
            unlockAndResume()
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            val shot = request.tag as? Shot
            if (shot != null) {
                shots.remove(shot.timestamp)
                synchronized(shot) { shot.rawImage?.close(); shot.rawImage = null }
            }
            main.post { listener.onError("Кадр не получился, попробуйте ещё раз") }
            main.post { listener.onShotSaved(null, null, null, null) }
            unlockAndResume()
        }
    }

    private fun findShot(timestamp: Long): Shot? = shots[timestamp]

    private fun onJpeg(reader: ImageReader) {
        val image = try { reader.acquireNextImage() } catch (_: Exception) { null } ?: return
        val shot = findShot(image.timestamp)
        if (shot == null) {
            image.close()
            return
        }
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        image.close()
        saver.execute {
            try {
                val uri = writeToMediaStore("${shot.name}.jpg", "image/jpeg") { it.write(bytes) }
                synchronized(shot) {
                    if (shot.uri == null || !shot.wantRaw) { shot.uri = uri; shot.mime = "image/jpeg" }
                }
            } catch (e: Exception) {
                Log.e(TAG, "JPEG save", e)
                shot.error = "JPEG не сохранён: ${e.message}"
            }
            finishPart(shot)
        }
    }

    private fun onRaw(reader: ImageReader) {
        val image = try { reader.acquireNextImage() } catch (_: Exception) { null } ?: return
        val shot = findShot(image.timestamp)
        if (shot == null) {
            image.close()
            return
        }
        synchronized(shot) { shot.rawImage = image }
        maybeSaveRaw(shot)
    }

    private fun maybeSaveRaw(shot: Shot) {
        val image: Image
        val result: TotalCaptureResult
        synchronized(shot) {
            if (shot.rawStarted) return
            image = shot.rawImage ?: return
            result = shot.result ?: return
            shot.rawStarted = true
        }
        saver.execute {
            try {
                DngCreator(shot.info.ch, result).use { dng ->
                    dng.setOrientation(exifOrientation(shot.orientation))
                    val uri = writeToMediaStore("${shot.name}.dng", MIME_DNG) { dng.writeImage(it, image) }
                    synchronized(shot) { shot.uri = uri; shot.mime = MIME_DNG }
                }
            } catch (e: Exception) {
                Log.e(TAG, "DNG save", e)
                shot.error = "RAW не сохранён: ${e.message}"
            } finally {
                try { image.close() } catch (_: Exception) {}
            }
            finishPart(shot)
        }
    }

    private fun finishPart(shot: Shot) {
        if (shot.remaining.decrementAndGet() > 0) return
        shots.remove(shot.timestamp)
        // Миниатюра: из JPEG, если есть, иначе пробуем DNG.
        var thumb: Bitmap? = null
        val uri = shot.uri
        if (uri != null) {
            thumb = try {
                activity.contentResolver.loadThumbnail(uri, Size(240, 240), null)
            } catch (_: Exception) { null }
        }
        val parts = listOfNotNull(if (shot.wantRaw) "RAW (DNG)" else null, if (shot.wantJpeg) "JPEG" else null)
        val msg = shot.error ?: "Сохранено: ${parts.joinToString(" + ")}"
        val mime = shot.mime
        main.post { listener.onShotSaved(uri, mime, thumb, msg) }
    }

    private fun writeToMediaStore(fileName: String, mime: String, write: (java.io.OutputStream) -> Unit): Uri {
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/RawCamera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IllegalStateException("MediaStore insert failed")
        try {
            resolver.openOutputStream(uri)?.use(write) ?: throw IllegalStateException("Нет доступа к файлу")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private fun exifOrientation(degrees: Int): Int = when (degrees) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    // ---------- Проверка ручного режима ----------

    /** Применились ли ручные ISO/выдержку на самом деле. Если нет - отключаем их для этой камеры. */
    private fun checkManualHonored(iso: Int?, exp: Long?) {
        val info = current ?: return
        if (state != STATE_PREVIEW || !isManualExposure() || info.manualSensorOfficial) {
            manualMismatch = 0
            return
        }
        if (iso == null || exp == null || requestedPreviewIso == 0) return
        val isoOk = abs(iso - requestedPreviewIso) <= requestedPreviewIso * 0.2
        val expOk = abs(exp - requestedPreviewExp) <= requestedPreviewExp * 0.2
        if (isoOk && expOk) {
            manualMismatch = 0
            manualConfirmedIds.add(info.id)
        } else if (info.id !in manualConfirmedIds) {
            manualMismatch++
            if (manualMismatch > 20) {
                manualRejected.add(info.id)
                manualMismatch = 0
                updatePreviewNow()
                main.post { listener.onManualRejected() }
            }
        }
    }

    // ---------- Программный RAW (серия кадров) ----------

    private val stackExec = Executors.newSingleThreadExecutor()
    private val motion = MotionDetector(activity)
    private val procExec = Executors.newSingleThreadExecutor()
    @Volatile private var frameCounter = 0L
    @Volatile private var lastAeState: Int? = null
    @Volatile private var lastComp: Int? = null

    private enum class Tonemap { PRESET_SRGB, GAMMA22, CURVE_SRGB, DEFAULT }

    /**
     * Тоновая кривая кадров серии. Оставляем «родную» кривую камеры (как в её превью и JPEG):
     * так картинка выглядит естественно, а сложение уменьшает шум и спасает света.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun tonemapFor(info: CameraInfo): Tonemap = Tonemap.DEFAULT

    @Suppress("unused")
    private fun tonemapForced(info: CameraInfo): Tonemap = when {
        CameraMetadata.TONEMAP_MODE_PRESET_CURVE in info.tonemapModes -> Tonemap.PRESET_SRGB
        CameraMetadata.TONEMAP_MODE_GAMMA_VALUE in info.tonemapModes -> Tonemap.GAMMA22
        CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in info.tonemapModes && info.maxCurvePoints >= 16 -> Tonemap.CURVE_SRGB
        else -> Tonemap.DEFAULT
    }

    private fun srgbCurve(points: Int): FloatArray {
        val out = FloatArray(points * 2)
        for (i in 0 until points) {
            val x = i / (points - 1f)
            val y = if (x <= 0.0031308f) x * 12.92f else (1.055 * x.toDouble().pow(1 / 2.4) - 0.055).toFloat()
            out[i * 2] = x
            out[i * 2 + 1] = y.coerceIn(0f, 1f)
        }
        return out
    }

    /** Запрос кадра серии: минимум «улучшайзеров» ISP, известная тоновая кривая. */
    private fun stackRequest(
        info: CameraInfo,
        preset: StackPreset,
        tm: Tonemap,
        manual: Pair<Int, Long>?,
        comp: Int,
        lock: Boolean,
        toYuv: Boolean,
    ): CaptureRequest.Builder? {
        val dev = device ?: return null
        val preview = previewSurface ?: return null
        val b = dev.createCaptureRequest(
            if (toYuv) CameraDevice.TEMPLATE_STILL_CAPTURE else CameraDevice.TEMPLATE_PREVIEW,
        )
        b.addTarget(preview)
        if (toYuv) yuvReader?.surface?.let { b.addTarget(it) } ?: return null
        applySettings(b, forCapture = toYuv, includeRaw = false)
        if (manual != null) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, manual.first)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manual.second)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, manual.second)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, comp)
            b.set(CaptureRequest.CONTROL_AE_LOCK, lock)
            if (preset.night) info.slowFpsRange?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }
        if (toYuv) {
            // Выдержка: шумодав камеры выключен - шум убирает само сложение десятков кадров,
            // а детали не размазываются. Ночная серия - качественный шумодав, остальное - лёгкий.
            when {
                preset.durationSec > 0 && CameraMetadata.NOISE_REDUCTION_MODE_OFF in info.nrModes ->
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                preset.durationSec > 0 && CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL in info.nrModes ->
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
                preset.night && CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in info.nrModes ->
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                CameraMetadata.NOISE_REDUCTION_MODE_FAST in info.nrModes ->
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
            }
            if (preset.durationSec > 0 && CameraMetadata.EDGE_MODE_OFF in info.edgeModes) {
                b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            } else if (CameraMetadata.EDGE_MODE_FAST in info.edgeModes) {
                b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
            }
            when (tm) {
                Tonemap.PRESET_SRGB -> {
                    b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
                    b.set(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_SRGB)
                }
                Tonemap.GAMMA22 -> {
                    b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_GAMMA_VALUE)
                    b.set(CaptureRequest.TONEMAP_GAMMA, 2.2f)
                }
                Tonemap.CURVE_SRGB -> {
                    val c = srgbCurve(min(32, info.maxCurvePoints))
                    b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                    b.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(c, c, c))
                }
                Tonemap.DEFAULT -> {}
            }
        }
        return b
    }

    /** Делит «количество света» на выдержку и ISO: сначала выдержка (до предела), потом ISO. */
    private fun splitExposure(info: CameraInfo, product: Double, maxExp: Long): Pair<Int, Long> {
        val isoMin = info.isoRange.lower
        var exp = min(maxExp.toDouble(), product / isoMin).toLong()
        exp = info.clampExp(exp)
        var iso = (product / exp).roundToInt()
        if (iso > info.isoRange.upper) {
            iso = info.isoRange.upper
            exp = info.clampExp((product / iso).toLong())
        }
        return info.clampIso(iso) to exp
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (cond()) return true
            Thread.sleep(15)
        }
        return cond()
    }

    private fun progress(text: String?, center: Boolean = true) = main.post { listener.onStackProgress(text, center) }

    @Volatile private var stackBusy = false
    /** Ориентация телефона в момент нажатия (а не в конце обработки). */
    @Volatile private var captureOrientation = 0

    private fun runStackSafe() {
        try {
            runStack()
        } catch (e: OutOfMemoryError) {
            main.post { listener.onError("Не хватило памяти для серии, уменьшите число кадров") }
        } catch (e: Exception) {
            Log.e(TAG, "stack", e)
            main.post { listener.onError("Ошибка серии: ${e.message}") }
        } finally {
            progress(null)
            bg?.post {
                if (state == STATE_STACK) {
                    afTriggered = true
                    unlockAndResume()
                }
            }
            stackBusy = false
            main.post { listener.onShotSaved(null, null, null, null) }
        }
    }

    private fun runStack() {
        val info = current ?: return
        val s = session ?: return
        val reader = yuvReader ?: return
        val size = activeOutput ?: return
        val preset = settings.stackPreset
        if (preset.durationSec > 0) {
            runLong(preset)
            return
        }
        val tm = tonemapFor(info)
        val t0 = SystemClock.elapsedRealtime()

        progress("Не двигайте телефон")

        // 1. Фокус
        if (!isManualFocus() && info.hasAf && tapRegions == null) {
            buildPreview()?.let {
                it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                s.capture(it.build(), previewCallback, bg)
            }
            waitFor(1200) {
                lastAfState == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    lastAfState == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
            }
        }

        // 2. Штатив или руки? Со штатива можно длинные выдержки и низкий ISO.
        val steady = motion.isSteady()
        val maxExp = if (steady) preset.steadyMaxExpNs else preset.handheldMaxExpNs
        val baseCount = if (steady) preset.steadyFrames else preset.frames

        // 3. Конвейер: кадр сразу копируется в память (камера свободна), обработка - отдельно.
        val merger = StackMerger(size.width, size.height, preset.deghost, tm == Tonemap.GAMMA22)
        val processed = java.util.concurrent.atomic.AtomicInteger(0)
        val failed = java.util.concurrent.atomic.AtomicInteger(0)
        var requested = 0
        var procError: String? = null
        var firstStats: FloatArray? = null
        val frameBytes = Frame.bytesFor(size.width, size.height)
        val copyExec = Executors.newSingleThreadExecutor()
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireNextImage() } catch (_: Exception) { null }
            if (img != null) copyExec.execute {
                var frame: Frame? = null
                try {
                    // Если памяти мало - ждём, пока обработка освободит место.
                    waitFor(20_000) { freeMemory() > frameBytes + 48L * 1024 * 1024 }
                    frame = Frame.from(img)
                } catch (e: Throwable) {
                    procError = "копирование кадра: ${e.message}"
                } finally {
                    img.close()
                }
                val f = frame
                if (f == null) {
                    failed.incrementAndGet()
                } else {
                    if (firstStats == null) firstStats = f.stats()
                    procExec.execute {
                        try {
                            if (procError == null) merger.add(f)
                        } catch (e: Throwable) {
                            procError = e.message ?: e.toString()
                        } finally {
                            processed.incrementAndGet()
                            if (state != STATE_STACK) progress("Обработка ${processed.get()}/$requested", center = false)
                        }
                    }
                }
            }
        }, bg)

        fun burstAndWait(reqs: List<CaptureRequest>) {
            if (reqs.isEmpty()) return
            requested += reqs.size
            val latch = java.util.concurrent.CountDownLatch(reqs.size)
            val cb = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(sess: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    latch.countDown()
                }
                override fun onCaptureFailed(sess: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    failed.incrementAndGet()
                    latch.countDown()
                }
            }
            s.captureBurst(reqs, cb, bg)
            latch.await(reqs.size * 3L + 10L, TimeUnit.SECONDS)
        }

        /** Сколько и каких дополнительных кадров нужно, судя по первому кадру. */
        fun bracketPlan(): List<Pair<Double, Int>> {
            if (!preset.adaptive) return emptyList()
            waitFor(3000) { firstStats != null }
            val st = firstStats ?: return emptyList()
            val clip = st[0]
            val dark = st[1]
            val plan = ArrayList<Pair<Double, Int>>()
            if (clip > 0.003f) plan.add(-2.0 to 2)          // пересвет -> тёмные кадры для светов
            if (clip > 0.04f) plan.add(-4.0 to 1)           // сильный пересвет (лампы, солнце)
            if (!preset.night && dark > 0.25f) plan.add(1.5 to 2) // глубокие тени -> светлые кадры
            return plan
        }

        val expForUi: Long
        if (manualExposureUsable(info)) {
            // Точные ISO и выдержка на каждый кадр.
            val base = if (isManualExposure()) resolveManualExposure().let { it.first.toDouble() * it.second }
            else lastIso.toDouble() * lastExp * 2.0.pow(settings.ev * info.evStep.toDouble())
            val bm = splitExposure(info, base, maxExp)
            expForUi = bm.second
            main.post { listener.onCaptureStarted(bm.second) }
            progress("Не двигайте телефон: ISO ${bm.first}, ${Values.shutterText(bm.second)} x $baseCount" +
                if (steady) " (штатив)" else "")
            s.stopRepeating()
            burstAndWait((0 until baseCount).mapNotNull { stackRequest(info, preset, tm, bm, 0, false, true)?.build() })
            for ((ev, count) in bracketPlan()) {
                val m = splitExposure(info, base * 2.0.pow(ev), maxExp)
                burstAndWait((0 until count).mapNotNull { stackRequest(info, preset, tm, m, 0, false, true)?.build() })
            }
        } else {
            // Камера не слушается ручных настроек: экспокоррекция + блокировка автоэкспозиции.
            expForUi = lastExp
            main.post { listener.onCaptureStarted(lastExp) }
            val step = info.evStep.toDouble()
            fun group(ev: Double, count: Int) {
                val comp = (settings.ev + Math.round(ev / step).toInt()).coerceIn(info.evRange.lower, info.evRange.upper)
                stackRequest(info, preset, tm, null, comp, false, false)?.let { s.setRepeatingRequest(it.build(), previewCallback, bg) }
                val f0 = frameCounter
                waitFor(2000) {
                    frameCounter - f0 >= 4 && lastComp == comp && (
                        lastAeState == CameraMetadata.CONTROL_AE_STATE_CONVERGED ||
                            lastAeState == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED ||
                            lastAeState == CameraMetadata.CONTROL_AE_STATE_LOCKED)
                }
                stackRequest(info, preset, tm, null, comp, true, false)?.let { s.setRepeatingRequest(it.build(), previewCallback, bg) }
                val f1 = frameCounter
                waitFor(500) { frameCounter - f1 >= 3 }
                burstAndWait((0 until count).mapNotNull { stackRequest(info, preset, tm, null, comp, true, true)?.build() })
            }
            group(0.0, baseCount)
            for ((ev, count) in bracketPlan()) group(ev, count)
        }
        val tCapture = SystemClock.elapsedRealtime()

        // 4. Камера свободна - сразу возвращаем живое превью, обработка идёт в фоне.
        bg?.post {
            afTriggered = true
            unlockAndResume()
        }
        progress(null)
        progress("Обработка ${processed.get()}/$requested", center = false)

        waitFor(requested * 6000L + 20_000L) { processed.get() + failed.get() >= requested || procError != null }
        copyExec.shutdown()
        reader.setOnImageAvailableListener({ r -> try { r.acquireNextImage()?.close() } catch (_: Exception) {} }, bg)
        procError?.let { throw IllegalStateException(it) }
        if (merger.frames == 0) throw IllegalStateException("не получено ни одного кадра")
        val tProc = SystemClock.elapsedRealtime()

        // 5. Проявка и сохранение
        progress("Проявка (${merger.frames} кадров)...", center = false)
        val white = merger.finish()
        val orientation = captureOrientation
        val name = "STACK_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val bmp = merger.render(white, orientation)
        val jpgUri = writeToMediaStore("$name.jpg", "image/jpeg") { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val thumb = Bitmap.createScaledBitmap(bmp, 240, 240 * bmp.height / bmp.width, true)
        bmp.recycle()
        progress("Сохранение DNG...", center = false)
        writeToMediaStore("$name.dng", MIME_DNG) {
            merger.writeDng(it, white, orientation, android.os.Build.MANUFACTURER, android.os.Build.MODEL)
        }
        merger.release()
        val tSave = SystemClock.elapsedRealtime()

        val hdr = if (white > 1.05f) ", света +%.1f EV".format(Locale.US, ln(white.toDouble()) / ln(2.0)) else ""
        val dropped = if (merger.blurry + merger.unaligned > 0) ", отброшено: ${merger.blurry} смазанных, ${merger.unaligned} не выровнялось" else ""
        val msg = "$name (поворот $orientation°)\n" + "Готово: ${merger.frames} кадров по ${Values.shutterText(expForUi)}$hdr$dropped\n" +
            "съёмка %.1f с, обработка %.1f с, сохранение %.1f с".format(
                Locale.US, (tCapture - t0) / 1000.0, (tProc - tCapture) / 1000.0, (tSave - tProc) / 1000.0,
            )
        Log.i(TAG, msg)
        main.post { listener.onShotSaved(jpgUri, "image/jpeg", thumb, msg) }
    }

    /** Длинная выдержка: поток коротких кадров, каждый выравнивается и сразу добавляется. */
    private fun runLong(preset: StackPreset) {
        val info = current ?: return
        val s = session ?: return
        val reader = yuvReader ?: return
        val size = activeOutput ?: return
        val tm = tonemapFor(info)

        progress(if (preset.centerOnly) "Плавно ведите телефон по маленькому кругу,\nобъект держите в центре" else "Не двигайте телефон")
        if (!isManualFocus() && info.hasAf && tapRegions == null) {
            buildPreview()?.let {
                it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                s.capture(it.build(), previewCallback, bg)
            }
            waitFor(1200) {
                lastAfState == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    lastAfState == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
            }
        }
        val steady = motion.isSteady()
        val frameMax = if (steady) preset.steadyMaxExpNs else preset.handheldMaxExpNs

        val acc = LongExposure(size.width, size.height, tm == Tonemap.GAMMA22, preset.centerOnly)
        val busy = java.util.concurrent.atomic.AtomicBoolean(false)
        val processed = java.util.concurrent.atomic.AtomicInteger(0)
        val arrived = java.util.concurrent.atomic.AtomicInteger(0)
        val collecting = java.util.concurrent.atomic.AtomicBoolean(true)
        var procError: String? = null
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            arrived.incrementAndGet()
            // Не успеваем обработать - пропускаем кадр, чтобы камера не вставала.
            if (!collecting.get() || procError != null || !busy.compareAndSet(false, true)) {
                img.close()
                return@setOnImageAvailableListener
            }
            procExec.execute {
                var frame: Frame? = null
                try {
                    frame = Frame.from(img)
                } catch (e: Throwable) {
                    procError = e.message ?: e.toString()
                } finally {
                    img.close()
                }
                try {
                    if (frame != null && acc.add(frame)) processed.incrementAndGet()
                } catch (e: Throwable) {
                    procError = e.message ?: e.toString()
                } finally {
                    busy.set(false)
                }
            }
        }, bg)

        val expUsed: Long
        val isoUsed: Int
        // Ночная сцена? (по замеру автоматики в превью)
        val nightScene = lastIso >= 800 || lastExp >= 50_000_000L
        // Насколько кадры темнее нужного из-за предела ISO - компенсируем после сложения.
        var deficitEv = 0f
        if (manualExposureUsable(info)) {
            val base = if (isManualExposure()) resolveManualExposure().let { it.first.toDouble() * it.second }
            else lastIso.toDouble() * lastExp * 2.0.pow(settings.ev * info.evStep.toDouble())
            val m = splitExposure(info, base, frameMax)
            expUsed = m.second
            isoUsed = m.first
            deficitEv = max(0f, (ln(base / (m.first.toDouble() * m.second)) / ln(2.0)).toFloat())
            stackRequest(info, preset, tm, m, 0, false, true)?.let { s.setRepeatingRequest(it.build(), null, bg) }
        } else {
            expUsed = lastExp
            isoUsed = lastIso
            val comp = settings.ev.coerceIn(info.evRange.lower, info.evRange.upper)
            stackRequest(info, preset, tm, null, comp, true, false)?.let { s.setRepeatingRequest(it.build(), previewCallback, bg) }
            val f1 = frameCounter
            waitFor(500) { frameCounter - f1 >= 3 }
            stackRequest(info, preset, tm, null, comp, true, true)?.let { s.setRepeatingRequest(it.build(), null, bg) }
        }
        main.post { listener.onCaptureStarted(0L) }

        val start = SystemClock.elapsedRealtime()
        val durMs = preset.durationSec * 1000L
        while (SystemClock.elapsedRealtime() - start < durMs && procError == null) {
            val t = (SystemClock.elapsedRealtime() - start) / 1000.0
            val hint = if (preset.centerOnly) "\nведите по кругу, объект в центре" else ""
            progress("Выдержка %.1f / %d с\n%d кадров%s".format(Locale.US, t, preset.durationSec, processed.get(), hint))
            Thread.sleep(200)
        }
        collecting.set(false)
        waitFor(10_000) { !busy.get() }
        reader.setOnImageAvailableListener({ r -> try { r.acquireNextImage()?.close() } catch (_: Exception) {} }, bg)
        bg?.post {
            afTriggered = true
            unlockAndResume()
        }
        progress(null)
        procError?.let { throw IllegalStateException(it) }
        if (acc.frames == 0) throw IllegalStateException("не получено ни одного кадра")

        progress("Проявка (${acc.frames} кадров)...", center = false)
        val orientation = captureOrientation
        val name = "LONG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val crop = acc.cropRect()
        val kept = (crop[2] - crop[0]).toLong() * (crop[3] - crop[1]) * 100 / (size.width.toLong() * size.height)
        val nFrames = acc.frames
        val nSkipped = acc.skipped
        val nBlurry = acc.blurry
        val (linear, lw, lh) = acc.toLinear()
        acc.release()
        // Та же «проявка», что и у серий: автоэкспозиция, сжатие светов, вытягивание теней.
        val dev = StackMerger(lw, lh, false, tm == Tonemap.GAMMA22, linear)
        val white = dev.whitePoint()
        // Осветление: недобор экспозиции + ночью ещё до +1.5 ступени (шума после сложения мало).
        val extraEv = if (nightScene) min(1.5f, 0.5f * (ln(max(1, nFrames).toDouble()) / ln(2.0)).toFloat()) else 0f
        val gainEv = min(4f, deficitEv + extraEv)
        val bmp = dev.render(white, orientation, sharpen = 0.6f, gainLog2 = gainEv)
        val jpgUri = writeToMediaStore("$name.jpg", "image/jpeg") { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val thumb = Bitmap.createScaledBitmap(bmp, 240, 240 * bmp.height / bmp.width, true)
        bmp.recycle()
        progress("Сохранение DNG...", center = false)
        writeToMediaStore("$name.dng", MIME_DNG) {
            dev.writeDng(it, white, orientation, android.os.Build.MANUFACTURER, android.os.Build.MODEL, gainEv)
        }
        dev.release()
        val msg = "$name (поворот $orientation°)\n" + "Выдержка ${preset.durationSec} с: сложено $nFrames кадров по ${Values.shutterText(expUsed)}, ISO $isoUsed" +
            (if (steady) " (штатив)" else " (с рук)") +
            (if (gainEv > 0.05f) ", осветлено +%.1f EV".format(Locale.US, gainEv) else "") +
            "\nотброшено: $nBlurry смазанных, $nSkipped не выровнялось; кадр после обрезки: $kept%"
        Log.i(TAG, msg + ", пришло кадров: ${arrived.get()}")
        main.post { listener.onShotSaved(jpgUri, "image/jpeg", thumb, msg) }
    }

    private fun freeMemory(): Long {
        val rt = Runtime.getRuntime()
        return rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
    }

    companion object {
        private const val TAG = "RawCamera"
        const val MIME_DNG = "image/x-adobe-dng"

        private const val STATE_PREVIEW = 0
        private const val STATE_WAITING = 1
        private const val STATE_CAPTURING = 2
        private const val STATE_STACK = 3

        private const val PREVIEW_MAX_EXP = 66_000_000L // 1/15 с
        private const val CAPTURE_WAIT_TIMEOUT_MS = 2500L
        private const val TAP_FOCUS_HOLD_MS = 6000L
    }
}
