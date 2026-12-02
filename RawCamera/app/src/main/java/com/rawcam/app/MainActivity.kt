package com.rawcam.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.hardware.camera2.CameraMetadata
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraController.Listener {

    private enum class Param(val title: String) {
        ISO("ISO"),
        SHUTTER("Выдержка"),
        FOCUS("Фокус"),
        WB("Баланс"),
        EV("Экспо"),
    }

    private lateinit var controller: CameraController
    private lateinit var prefs: SharedPreferences

    private lateinit var textureView: AutoFitTextureView
    private lateinit var overlay: OverlayView
    private lateinit var txtReadout: TextView
    private lateinit var txtCountdown: TextView
    private lateinit var txtStatus: TextView
    private lateinit var btnFormat: TextView
    private lateinit var btnFlash: TextView
    private lateinit var btnStack: TextView
    private lateinit var btnTimer: TextView
    private lateinit var btnGrid: TextView
    private lateinit var sliderPanel: LinearLayout
    private lateinit var txtSliderTitle: TextView
    private lateinit var btnSliderAuto: TextView
    private lateinit var seek: SeekBar
    private lateinit var paramsRow: LinearLayout
    private lateinit var modeAuto: TextView
    private lateinit var modePro: TextView
    private lateinit var imgThumb: ImageView
    private lateinit var btnShutter: View
    private lateinit var btnLens: TextView

    private val paramViews = LinkedHashMap<Param, TextView>()
    private var activeParam: Param? = null
    private var ignoreSeek = false

    private var isoValues: List<Int> = emptyList()
    private var shutterValues: List<Long> = emptyList()
    private var awbValues: List<Int> = emptyList()

    private var liveIso = 0
    private var liveExp = 0L
    private var liveFocus: Float? = null

    /** Формат, выбранный пользователем (может временно заменяться на JPEG). */
    private var userFormat = PhotoFormat.RAW_JPEG
    private var timerSeconds = 0
    private var rawHintShown = false
    private var countdownLeft = 0
    private var busy = false
    private var lastUri: Uri? = null
    private var lastMime: String? = null

    private val main = Handler(Looper.getMainLooper())
    private lateinit var orientationListener: OrientationEventListener

    // ---------- Жизненный цикл ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        // Отступы под строку состояния и навигацию (Android 15 рисует приложение под ними).
        requireViewById<View>(R.id.root).setOnApplyWindowInsetsListener { v, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        prefs = getSharedPreferences("settings", MODE_PRIVATE)

        textureView = requireViewById<AutoFitTextureView>(R.id.texture)
        overlay = requireViewById<OverlayView>(R.id.overlay)
        txtReadout = requireViewById<TextView>(R.id.txtReadout)
        txtCountdown = requireViewById<TextView>(R.id.txtCountdown)
        txtStatus = requireViewById<TextView>(R.id.txtStatus)
        btnFormat = requireViewById<TextView>(R.id.btnFormat)
        btnFlash = requireViewById<TextView>(R.id.btnFlash)
        btnStack = requireViewById<TextView>(R.id.btnStack)
        btnTimer = requireViewById<TextView>(R.id.btnTimer)
        btnGrid = requireViewById<TextView>(R.id.btnGrid)
        sliderPanel = requireViewById<LinearLayout>(R.id.sliderPanel)
        txtSliderTitle = requireViewById<TextView>(R.id.txtSliderTitle)
        btnSliderAuto = requireViewById<TextView>(R.id.btnSliderAuto)
        seek = requireViewById<SeekBar>(R.id.seek)
        paramsRow = requireViewById<LinearLayout>(R.id.paramsRow)
        modeAuto = requireViewById<TextView>(R.id.modeAuto)
        modePro = requireViewById<TextView>(R.id.modePro)
        imgThumb = requireViewById<ImageView>(R.id.imgThumb)
        btnShutter = requireViewById<View>(R.id.btnShutter)
        btnLens = requireViewById<TextView>(R.id.btnLens)

        controller = CameraController(this, textureView, this)
        loadPrefs()
        buildParamViews()
        setupListeners()
        refreshTopBar()
        refreshMode()

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                controller.deviceOrientation = ((orientation + 45) / 90 * 90) % 360
            }
        }

        textureView.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            overlay.setFrame(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat())
        }
    }

    override fun onResume() {
        super.onResume()
        // Последний снимок - на миниатюру (быстрый вход в галерею).
        Thread {
            val last = GalleryActivity.query(this).firstOrNull { it.mime != CameraController.MIME_DNG }
                ?: GalleryActivity.query(this).firstOrNull()
            val bmp = last?.let { LinearImage.thumbnail(contentResolver, it.uri, it.mime, 160) }
            if (bmp != null) runOnUiThread { if (imgThumb.drawable == null) imgThumb.setImageBitmap(bmp) }
        }.start()
        orientationListener.enable()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            controller.start()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onPause() {
        orientationListener.disable()
        cancelCountdown()
        controller.stop()
        savePrefs()
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CAMERA) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            controller.start()
        } else {
            toast("Без доступа к камере приложение не работает")
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_CAMERA
        ) {
            if (event.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- Настройки ----------

    private fun loadPrefs() {
        val s = controller.settings
        userFormat = PhotoFormat.entries.getOrElse(prefs.getInt("userFormat", 0)) { PhotoFormat.RAW_JPEG }
        s.format = userFormat
        s.flash = FlashMode.entries.getOrElse(prefs.getInt("flash", 0)) { FlashMode.OFF }
        s.proMode = prefs.getBoolean("pro", false)
        s.stackPreset = StackPreset.entries.getOrElse(prefs.getInt("stackPreset", 0)) { StackPreset.HDR }
        timerSeconds = prefs.getInt("timer", 0)
        controller.preferredId = prefs.getString("camera", null)
        overlay.gridEnabled = prefs.getBoolean("grid", true)
    }

    private fun savePrefs() {
        val s = controller.settings
        prefs.edit()
            .putInt("userFormat", userFormat.ordinal)
            .putInt("flash", s.flash.ordinal)
            .putBoolean("pro", s.proMode)
            .putInt("stackPreset", s.stackPreset.ordinal)
            .putInt("timer", timerSeconds)
            .putBoolean("grid", overlay.gridEnabled)
            .putString("camera", controller.current?.id)
            .apply()
    }

    // ---------- Построение интерфейса ----------

    private fun buildParamViews() {
        paramsRow.removeAllViews()
        for (p in Param.entries) {
            val tv = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                gravity = Gravity.CENTER
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setOnClickListener { onParamClick(p) }
            }
            paramViews[p] = tv
            paramsRow.addView(tv)
        }
    }

    private fun setupListeners() {
        btnFormat.setOnClickListener {
            val info = controller.current ?: return@setOnClickListener
            val s = controller.settings
            val allowed = ArrayList<PhotoFormat>()
            if (info.rawSupported) allowed.addAll(listOf(PhotoFormat.RAW_JPEG, PhotoFormat.RAW))
            allowed.add(PhotoFormat.JPEG)
            if (info.yuvSizes.isNotEmpty()) allowed.add(PhotoFormat.STACK)
            val next = allowed[(allowed.indexOf(s.format) + 1) % allowed.size]
            val wasStack = s.format == PhotoFormat.STACK
            s.format = next
            userFormat = next
            refreshTopBar()
            if (next == PhotoFormat.STACK && !info.rawSupported) {
                toast("Программный RAW: серия кадров складывается в 16-битный DNG")
            }
            if (wasStack != (next == PhotoFormat.STACK)) controller.reopen()
        }
        btnStack.setOnClickListener {
            val s = controller.settings
            s.stackPreset = StackPreset.entries[(s.stackPreset.ordinal + 1) % StackPreset.entries.size]
            refreshTopBar()
            val p = s.stackPreset
            if (p.durationSec > 0) {
                toast(p.title + ": поток кадров со стабилизацией - вода и огни размываются, остальное резкое")
            } else {
                val extra = if (p.adaptive) " + доп. кадры для светов/теней, если нужны" else ""
                toast(p.title + ": " + p.frames + " кадров" + extra)
            }
        }
        btnFlash.setOnClickListener {
            val s = controller.settings
            if (controller.current?.hasFlash != true) {
                toast("У этой камеры нет вспышки")
                return@setOnClickListener
            }
            s.flash = FlashMode.entries[(s.flash.ordinal + 1) % FlashMode.entries.size]
            refreshTopBar()
            controller.updatePreview()
        }
        btnTimer.setOnClickListener {
            timerSeconds = when (timerSeconds) { 0 -> 2; 2 -> 5; 5 -> 10; else -> 0 }
            refreshTopBar()
        }
        btnGrid.setOnClickListener {
            overlay.gridEnabled = !overlay.gridEnabled
            refreshTopBar()
        }
        requireViewById<View>(R.id.btnInfo).setOnClickListener { showInfo() }

        modeAuto.setOnClickListener { setProMode(false) }
        modePro.setOnClickListener { setProMode(true) }

        btnShutter.setOnClickListener { onShutter() }
        btnLens.setOnClickListener { chooseLens() }
        imgThumb.setOnClickListener {
            startActivity(android.content.Intent(this, GalleryActivity::class.java))
        }

        overlay.onTap = { nx, ny, x, y ->
            if (controller.isManualFocus() && controller.isManualExposure()) {
                toast("В ручном фокусе и экспозиции касание не используется")
            } else {
                overlay.showRing(x, y)
                controller.tapToFocus(nx, ny)
            }
        }

        btnSliderAuto.setOnClickListener {
            val s = controller.settings
            when (activeParam) {
                Param.ISO -> s.isoAuto = true
                Param.SHUTTER -> s.shutterAuto = true
                Param.FOCUS -> s.focusAuto = true
                Param.WB -> s.awbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO
                Param.EV -> s.ev = 0
                null -> {}
            }
            syncSlider()
            refreshParams()
            controller.updatePreview()
        }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || ignoreSeek) return
                onSliderChanged(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    private fun setProMode(pro: Boolean) {
        val s = controller.settings
        if (s.proMode == pro) return
        if (pro) {
            // Стартуем с текущих автоматических значений, чтобы картинка не прыгала.
            s.iso = controller.lastIso
            s.exposureNs = controller.lastExp
            s.focusDiopters = controller.lastFocus ?: 0f
        }
        s.proMode = pro
        refreshMode()
        controller.updatePreview()
    }

    private fun refreshMode() {
        val pro = controller.settings.proMode
        modeAuto.setTextColor(getColor(if (pro) R.color.text_dim else R.color.accent))
        modePro.setTextColor(getColor(if (pro) R.color.accent else R.color.text_dim))
        val visible = if (pro) Param.entries.toSet() else setOf(Param.WB, Param.EV)
        for ((p, v) in paramViews) v.visibility = if (p in visible) View.VISIBLE else View.GONE
        if (activeParam != null && activeParam !in visible) closeSlider()
        refreshParams()
    }

    private fun refreshTopBar() {
        val s = controller.settings
        btnFormat.text = s.format.title
        btnStack.visibility = if (s.format == PhotoFormat.STACK) View.VISIBLE else View.GONE
        btnStack.text = "Серия: " + s.stackPreset.title
        btnFlash.text = s.flash.title
        btnTimer.text = if (timerSeconds == 0) "Таймер: выкл" else "Таймер: ${timerSeconds}с"
        btnGrid.text = if (overlay.gridEnabled) "Сетка: вкл" else "Сетка: выкл"
    }

    private fun refreshParams() {
        val info = controller.current ?: return
        val s = controller.settings
        for ((p, tv) in paramViews) {
            val (value, auto) = when (p) {
                Param.ISO -> if (!controller.manualExposureUsable(info)) "-" to true
                    else if (s.isoAuto) autoIsoText() to true else s.iso.toString() to false
                Param.SHUTTER -> if (!controller.manualExposureUsable(info)) "-" to true
                    else if (s.shutterAuto) autoShutterText() to true else Values.shutterText(s.exposureNs) to false
                Param.FOCUS -> if (!info.manualFocus) "-" to true
                    else if (s.focusAuto) (liveFocus?.let { Values.focusText(it) } ?: "AF") to true
                    else Values.focusText(s.focusDiopters) to false
                Param.WB -> Values.awbText(s.awbMode) to (s.awbMode == CameraMetadata.CONTROL_AWB_MODE_AUTO)
                Param.EV -> Values.evText(s.ev, info) to (s.ev == 0)
            }
            val title = if (auto && p != Param.WB && p != Param.EV) "${p.title} A" else p.title
            tv.text = "$title\n$value"
            val color = when {
                p == activeParam -> R.color.accent
                auto -> R.color.text_dim
                else -> R.color.text
            }
            tv.setTextColor(getColor(color))
        }
    }

    private fun autoIsoText(): String =
        if (controller.isManualExposure()) controller.resolveManualExposure().first.toString()
        else if (liveIso > 0) liveIso.toString() else "-"

    private fun autoShutterText(): String =
        if (controller.isManualExposure()) Values.shutterText(controller.resolveManualExposure().second)
        else if (liveExp > 0) Values.shutterText(liveExp) else "-"

    // ---------- Ползунок ----------

    private fun onParamClick(p: Param) {
        val info = controller.current ?: return
        val unsupported = when (p) {
            Param.ISO, Param.SHUTTER -> !controller.manualExposureUsable(info)
            Param.FOCUS -> !info.manualFocus
            Param.EV -> info.evRange.lower == info.evRange.upper
            Param.WB -> false
        }
        if (unsupported) {
            toast("Эта камера не даёт управлять параметром «${p.title}»")
            return
        }
        if (activeParam == p) {
            closeSlider()
            return
        }
        activeParam = p
        sliderPanel.visibility = View.VISIBLE
        syncSlider()
        refreshParams()
    }

    private fun closeSlider() {
        activeParam = null
        sliderPanel.visibility = View.GONE
        refreshParams()
    }

    /** Выставить ползунок по текущему значению параметра. */
    private fun syncSlider() {
        val info = controller.current ?: return
        val s = controller.settings
        val p = activeParam ?: return
        ignoreSeek = true
        when (p) {
            Param.ISO -> {
                seek.max = (isoValues.size - 1).coerceAtLeast(0)
                val v = if (s.isoAuto) (if (liveIso > 0) liveIso else s.iso) else s.iso
                seek.progress = Values.nearestIndexInt(isoValues, v)
            }
            Param.SHUTTER -> {
                seek.max = (shutterValues.size - 1).coerceAtLeast(0)
                val v = if (s.shutterAuto) (if (liveExp > 0) liveExp else s.exposureNs) else s.exposureNs
                seek.progress = Values.nearestIndex(shutterValues, v)
            }
            Param.FOCUS -> {
                seek.max = 1000
                val d = if (s.focusAuto) (liveFocus ?: 0f) else s.focusDiopters
                seek.progress = if (info.minFocus > 0f) (d / info.minFocus * 1000).roundToInt().coerceIn(0, 1000) else 0
            }
            Param.WB -> {
                seek.max = (awbValues.size - 1).coerceAtLeast(0)
                seek.progress = awbValues.indexOf(s.awbMode).coerceAtLeast(0)
            }
            Param.EV -> {
                seek.max = info.evRange.upper - info.evRange.lower
                seek.progress = s.ev - info.evRange.lower
            }
        }
        ignoreSeek = false
        updateSliderTitle()
    }

    private fun onSliderChanged(progress: Int) {
        val info = controller.current ?: return
        val s = controller.settings
        when (activeParam) {
            Param.ISO -> {
                if (s.isoAuto && s.shutterAuto) s.exposureNs = controller.lastExp
                s.iso = isoValues.getOrElse(progress) { s.iso }
                s.isoAuto = false
            }
            Param.SHUTTER -> {
                if (s.isoAuto && s.shutterAuto) s.iso = controller.lastIso
                s.exposureNs = shutterValues.getOrElse(progress) { s.exposureNs }
                s.shutterAuto = false
            }
            Param.FOCUS -> {
                s.focusDiopters = info.minFocus * progress / 1000f
                s.focusAuto = false
            }
            Param.WB -> s.awbMode = awbValues.getOrElse(progress) { CameraMetadata.CONTROL_AWB_MODE_AUTO }
            Param.EV -> s.ev = progress + info.evRange.lower
            null -> return
        }
        updateSliderTitle()
        refreshParams()
        controller.updatePreview()
    }

    private fun updateSliderTitle() {
        val p = activeParam ?: return
        val hint = when (p) {
            Param.ISO -> "чувствительность"
            Param.SHUTTER -> "время экспозиции"
            Param.FOCUS -> "влево - бесконечность, вправо - макро"
            Param.WB -> "баланс белого"
            Param.EV -> if (controller.isManualExposure() && !controller.settings.isoAuto && !controller.settings.shutterAuto)
                "не действует при полностью ручной экспозиции" else "поправка экспозиции"
        }
        txtSliderTitle.text = "${p.title}: $hint"
    }

    // ---------- Съёмка ----------

    private fun onShutter() {
        if (busy) return
        if (countdownLeft > 0) {
            cancelCountdown()
            return
        }
        if (timerSeconds > 0) {
            countdownLeft = timerSeconds
            tickCountdown()
        } else {
            shoot()
        }
    }

    private val countdownRunnable = Runnable { tickCountdown() }

    private fun tickCountdown() {
        if (countdownLeft <= 0) {
            txtCountdown.visibility = View.GONE
            shoot()
            return
        }
        txtCountdown.visibility = View.VISIBLE
        txtCountdown.text = countdownLeft.toString()
        countdownLeft--
        main.postDelayed(countdownRunnable, 1000)
    }

    private fun cancelCountdown() {
        main.removeCallbacks(countdownRunnable)
        countdownLeft = 0
        txtCountdown.visibility = View.GONE
    }

    private fun shoot() {
        busy = true
        btnShutter.isEnabled = false
        controller.takePicture()
        // Страховка: если камера не ответила, разблокируем кнопку.
        main.postDelayed(unlockShutter, if (controller.settings.format == PhotoFormat.STACK) 180_000L else 8000L)
    }

    private val unlockShutter = Runnable {
        busy = false
        btnShutter.isEnabled = true
        txtCountdown.visibility = View.GONE
    }

    // ---------- Колбэки камеры ----------

    override fun onCameraReady(info: CameraInfo, rawActive: Boolean) {
        isoValues = Values.isoList(info)
        shutterValues = Values.shutterList(info)
        awbValues = Values.awbList(info)
        btnLens.text = info.shortLabel
        btnLens.text = if (controller.settings.zoomRatio != 1f) Values.zoomText(controller.settings.zoomRatio) else info.shortLabel
        val s = controller.settings
        if (controller.stackActive) {
            s.format = PhotoFormat.STACK
        } else if (userFormat == PhotoFormat.STACK) {
            // Хотели серию, но сейчас обычная сессия - переключаемся.
            s.format = PhotoFormat.STACK
            controller.reopen()
        } else if (rawActive) {
            s.format = userFormat
        } else if (userFormat != PhotoFormat.JPEG) {
            s.format = PhotoFormat.JPEG
            if (!rawHintShown) {
                rawHintShown = true
                toast("Аппаратного RAW нет. Нажмите на формат и выберите «Прогр. RAW»")
            }
        }
        if (!info.hasFlash) s.flash = FlashMode.OFF
        refreshTopBar()
        syncSlider()
        refreshParams()
    }

    override fun onReadout(iso: Int, exposureNs: Long, focusDiopters: Float?) {
        liveIso = iso
        liveExp = exposureNs
        liveFocus = focusDiopters
        val parts = mutableListOf("ISO $iso", Values.shutterText(exposureNs))
        if (focusDiopters != null && controller.current?.manualFocus == true) parts.add(Values.focusText(focusDiopters))
        txtReadout.text = parts.joinToString("   ")
        refreshParams()
    }

    override fun onCaptureStarted(exposureNs: Long) {
        if (exposureNs >= 500_000_000L) {
            txtCountdown.visibility = View.VISIBLE
            txtCountdown.textSize = 28f
            txtCountdown.text = "Экспозиция ${Values.shutterText(exposureNs)}\nне двигайте телефон"
            txtCountdown.gravity = Gravity.CENTER
            main.removeCallbacks(unlockShutter)
            main.postDelayed(unlockShutter, exposureNs / 1_000_000L + 8000)
        }
        btnShutter.animate().scaleX(0.85f).scaleY(0.85f).setDuration(80).withEndAction {
            btnShutter.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }.start()
    }

    override fun onShotSaved(uri: Uri?, mime: String?, thumb: Bitmap?, message: String?) {
        main.removeCallbacks(unlockShutter)
        unlockShutter.run()
        txtCountdown.textSize = 96f
        if (uri != null) {
            lastUri = uri
            lastMime = mime
            if (thumb != null) imgThumb.setImageBitmap(thumb)
            else imgThumb.setImageDrawable(null)
        }
        txtStatus.visibility = View.GONE
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onFocusResult(success: Boolean) {
        overlay.ringResult(success)
    }

    override fun onStackProgress(text: String?, center: Boolean) {
        if (!center) {
            txtStatus.visibility = if (text == null) View.GONE else View.VISIBLE
            txtStatus.text = text
            return
        }
        if (text == null) {
            if (countdownLeft == 0) txtCountdown.visibility = View.GONE
            return
        }
        txtCountdown.visibility = View.VISIBLE
        txtCountdown.textSize = 22f
        txtCountdown.gravity = Gravity.CENTER
        txtCountdown.text = text
    }

    override fun onManualRejected() {
        toast("Телефон не выполняет ручные ISO и выдержку. Работают авто, экспокоррекция и серии")
        controller.settings.isoAuto = true
        controller.settings.shutterAuto = true
        if (activeParam == Param.ISO || activeParam == Param.SHUTTER) closeSlider()
        refreshParams()
    }

    override fun onError(message: String) {
        toast(message)
        main.removeCallbacks(unlockShutter)
        unlockShutter.run()
    }

    // ---------- Прочее ----------

    private fun chooseLens() {
        val list = controller.cameras
        if (list.isEmpty()) return
        // Варианты: каждая камера + зум (меньше 1x - широкоугольный модуль, если телефон его так отдаёт).
        val options = ArrayList<Pair<CameraInfo, Float>>()
        for (c in list) {
            val zr = c.zoomRange
            if (zr != null && zr.lower < 0.95f) options.add(c to zr.lower)
            options.add(c to 1f)
            if (zr != null && zr.upper >= 2f) options.add(c to 2f)
        }
        val cur = controller.current
        val curZoom = controller.settings.zoomRatio
        val names = options.map { (c, z) ->
            val mark = if (c.id == cur?.id && z == curZoom) "• " else ""
            val zoom = when {
                z < 1f -> "  ширик " + Values.zoomText(z)
                z > 1f -> "  зум " + Values.zoomText(z)
                else -> ""
            }
            mark + c.label + zoom
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Объектив")
            .setItems(names) { _, which ->
                val (info, zoom) = options[which]
                if (info.id != cur?.id || zoom != curZoom) {
                    closeSlider()
                    if (info.id == cur?.id) {
                        controller.settings.zoomRatio = zoom
                        btnLens.text = if (zoom != 1f) Values.zoomText(zoom) else info.shortLabel
                        controller.updatePreview()
                    } else {
                        controller.switchTo(info, zoom)
                    }
                }
            }
            .show()
    }

    private fun openLast() {
        val uri = lastUri ?: run {
            toast("Снимки сохраняются в DCIM/RawCamera")
            return
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, lastMime ?: "image/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        } catch (_: Exception) {
            toast("Нет приложения для просмотра")
        }
    }

    private fun showInfo() {
        val info = controller.current ?: return
        val sb = StringBuilder()
        sb.appendLine("Камера: ${info.label}")
        sb.appendLine("Уровень Camera2: ${info.hardwareLevelName()}")
        sb.appendLine("RAW (DNG): ${if (controller.rawActive) "да, ${info.rawSize?.width}x${info.rawSize?.height}" else "нет"}")
        sb.appendLine("JPEG: ${info.jpegSize?.width}x${info.jpegSize?.height}")
        sb.appendLine("Ручная экспозиция: " + when {
            info.manualSensorOfficial -> "да"
            controller.manualConfirmed(info) -> "да (работает без официального флага)"
            controller.manualExposureUsable(info) -> "не заявлена, пробуем (проверится в режиме ПРО)"
            else -> "нет (телефон игнорирует)"
        })
        sb.appendLine("Размер кадра сейчас: ${controller.activeOutput ?: "-"}")
        info.zoomRange?.let { sb.appendLine("Зум: ${it.lower}x - ${it.upper}x") }
        sb.appendLine("Ручной фокус: ${yesNo(info.manualFocus)}")
        sb.appendLine("ISO: ${info.isoRange.lower}-${info.isoRange.upper}")
        sb.appendLine("Выдержка: ${Values.shutterText(info.expRange.lower)} - ${Values.shutterText(info.expRange.upper)}")
        if (info.minFocus > 0f) sb.appendLine("Мин. дистанция фокуса: ${Values.focusText(info.minFocus)}")
        if (info.apertures.isNotEmpty()) {
            sb.appendLine("Диафрагма: " + info.apertures.joinToString { "f/" + String.format(Locale.US, "%.1f", it) })
        }
        if (info.focalLength > 0f) {
            sb.appendLine("Фокусное: ${String.format(Locale.US, "%.2f", info.focalLength)} мм (экв. ${info.equivFocal} мм)")
        }
        sb.appendLine("Стабилизатор (OIS): ${yesNo(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in info.oisModes)}")
        sb.appendLine("Вспышка: ${yesNo(info.hasFlash)}")
        sb.appendLine()
        sb.appendLine("Файлы: DCIM/RawCamera")
        sb.appendLine("Кнопки громкости тоже делают снимок.")
        AlertDialog.Builder(this)
            .setTitle("Возможности камеры (сборка ${appVersion()})")
            .setMessage(sb.toString())
            .setPositiveButton("OK", null)
            .setNeutralButton("Все камеры") { _, _ -> showDiagnostics() }
            .show()
    }

    private fun showDiagnostics() {
        val text = CameraInfo.diagnostics(controller.manager)
        AlertDialog.Builder(this)
            .setTitle("Все камеры телефона")
            .setMessage(text)
            .setPositiveButton("OK", null)
            .setNeutralButton("Копировать") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("cameras", text))
                toast("Скопировано")
            }
            .show()
    }

    private fun yesNo(b: Boolean) = if (b) "да" else "нет"

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) { "?" }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQ_CAMERA = 1
    }
}
