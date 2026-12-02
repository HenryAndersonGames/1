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
        startThread()
        if (textureView.isAvailable) openCamera()
        else textureView.surfaceTextureListener = surfaceListener
    }

    fun stop() {
        closeCamera()
        stopThread()
    }

    fun switchTo(info: CameraInfo) {
        closeCamera()
        current = info
        tapRegions = null
        openCamera()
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
        val preview = info.previewSize()
        // Телефон в портрете: ширина/высота превью меняются местами.
        textureView.setAspectRatio(preview.height, preview.width)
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
            jpegReader = null
            rawReader = null
            saver.execute {
                try { jr?.close() } catch (_: Exception) {}
                try { rr?.close() } catch (_: Exception) {}
            }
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
            createSession(current?.rawSupported == true)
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

    private fun createSession(includeRaw: Boolean) {
        val dev = device ?: return
        val info = current ?: return
        val tex = textureView.surfaceTexture ?: return
        val handler = bg ?: return
        val preview = info.previewSize()
        tex.setDefaultBufferSize(preview.width, preview.height)

        previewSurface?.release()
        val surface = Surface(tex)
        previewSurface = surface

        jpegReader?.close()
        rawReader?.close()
        val jpegSize = info.jpegSize ?: preview
        jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 3).apply {
            setOnImageAvailableListener({ onJpeg(it) }, handler)
        }
        rawReader = if (includeRaw && info.rawSize != null) {
            ImageReader.newInstance(info.rawSize.width, info.rawSize.height, ImageFormat.RAW_SENSOR, 3).apply {
                setOnImageAvailableListener({ onRaw(it) }, handler)
            }
        } else null

        val outputs = listOfNotNull(surface, jpegReader?.surface, rawReader?.surface).map { OutputConfiguration(it) }
        val executor = Executor { handler.post(it) }
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outputs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device != dev) return
                    session = s
                    rawActive = rawReader != null
                    state = STATE_PREVIEW
                    updatePreviewNow()
                    val raw = rawActive
                    main.post { listener.onCameraReady(info, raw) }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (includeRaw) {
                        Log.w(TAG, "RAW+JPEG сессия не создалась, пробуем без RAW")
                        createSession(false)
                    } else {
                        main.post { listener.onError("Не удалось запустить камеру") }
                    }
                }
            },
        )
        try {
            dev.createCaptureSession(config)
        } catch (e: Exception) {
            main.post { listener.onError("Ошибка сессии: ${e.message}") }
        }
    }

    // ---------- Параметры запроса ----------

    fun isManualExposure(): Boolean {
        val info = current ?: return false
        return settings.proMode && info.manualSensor && (!settings.isoAuto || !settings.shutterAuto)
    }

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
        val dev = deviceOrientation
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

    companion object {
        private const val TAG = "RawCamera"
        const val MIME_DNG = "image/x-adobe-dng"

        private const val STATE_PREVIEW = 0
        private const val STATE_WAITING = 1
        private const val STATE_CAPTURING = 2

        private const val PREVIEW_MAX_EXP = 66_000_000L // 1/15 с
        private const val CAPTURE_WAIT_TIMEOUT_MS = 2500L
        private const val TAP_FOCUS_HOLD_MS = 6000L
    }
}
