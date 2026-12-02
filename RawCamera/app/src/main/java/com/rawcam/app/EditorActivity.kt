package com.rawcam.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Просмотр и «проявка» снимка (DNG, JPEG, PNG) с сохранением в PNG. */
class EditorActivity : Activity() {

    private class Slider(
        val title: String,
        val min: Float,
        val max: Float,
        val get: (Developer.Params) -> Float,
        val set: (Developer.Params, Float) -> Developer.Params,
        val format: (Float) -> String,
    ) {
        lateinit var seek: SeekBar
        lateinit var label: TextView
    }

    private lateinit var uri: Uri
    private var mime: String? = null
    private var name = ""

    private lateinit var image: ImageView
    private lateinit var progress: ProgressBar
    private lateinit var btnSave: TextView
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile private var params = Developer.Params()
    @Volatile private var dev: Developer? = null
    private var current: Bitmap? = null
    private var original: Bitmap? = null
    @Volatile private var rendering = false
    @Volatile private var dirty = false
    private var ignoreSeek = false
    private var editMode = false

    private fun pct(v: Float) = (if (v > 0) "+" else "") + (v * 100).roundToInt()

    private val sliders = listOf(
        Slider("Экспозиция", -5f, 5f, { it.exposure }, { p, v -> p.copy(exposure = v) }) {
            (if (it > 0) "+" else "") + String.format(Locale.US, "%.2f", it)
        },
        Slider("Контраст", -1f, 1f, { it.contrast }, { p, v -> p.copy(contrast = v) }, ::pct),
        Slider("Светлые", -1f, 1f, { it.highlights }, { p, v -> p.copy(highlights = v) }, ::pct),
        Slider("Тени", -1f, 1f, { it.shadows }, { p, v -> p.copy(shadows = v) }, ::pct),
        Slider("Белые", -1f, 1f, { it.whites }, { p, v -> p.copy(whites = v) }, ::pct),
        Slider("Чёрные", -1f, 1f, { it.blacks }, { p, v -> p.copy(blacks = v) }, ::pct),
        Slider("Насыщенность", -1f, 1f, { it.saturation }, { p, v -> p.copy(saturation = v) }, ::pct),
        Slider("Красочность", -1f, 1f, { it.vibrance }, { p, v -> p.copy(vibrance = v) }, ::pct),
        Slider("Резкость / мягкость", -1f, 1f, { it.sharpness }, { p, v -> p.copy(sharpness = v) }, ::pct),
    )

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = Uri.parse(intent.getStringExtra(EXTRA_URI) ?: run { finish(); return })
        mime = intent.getStringExtra(EXTRA_MIME)
        name = intent.getStringExtra(EXTRA_NAME) ?: "photo"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        // Верхняя панель
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }
        bar.addView(textButton("‹ Назад") { finish() })
        bar.addView(TextView(this).apply {
            text = name
            setTextColor(0x99FFFFFF.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 1
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val btnReset = textButton("Сброс") { reset() }
        bar.addView(btnReset)
        btnSave = textButton("Сохранить PNG") { save() }.apply { setTextColor(0xFFFFC83D.toInt()) }
        bar.addView(btnSave)
        val btnEdit = textButton("Редактировать") {}.apply { setTextColor(0xFFFFC83D.toInt()) }
        bar.addView(btnEdit)
        root.addView(bar, LinearLayout.LayoutParams(-1, dp(52)))

        // Картинка (удерживайте палец - покажет оригинал)
        val imgFrame = android.widget.FrameLayout(this)
        image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        image.setOnTouchListener { _, e ->
            if (!editMode) return@setOnTouchListener true
            when (e.action) {
                MotionEvent.ACTION_DOWN -> original?.let { image.setImageBitmap(it) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> current?.let { image.setImageBitmap(it) }
            }
            true
        }
        progress = ProgressBar(this)
        imgFrame.addView(image, android.widget.FrameLayout.LayoutParams(-1, -1))
        imgFrame.addView(progress, android.widget.FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        root.addView(imgFrame, LinearLayout.LayoutParams(-1, 0, 1.1f))

        val hint = TextView(this).apply {
            text = "Удерживайте фото - оригинал. Двойное нажатие на название - сброс ползунка."
            setTextColor(0x66FFFFFF)
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        root.addView(hint)

        // Ползунки
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        for (s in sliders) list.addView(buildSlider(s))
        val scroll = ScrollView(this).apply { addView(list) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        // Сначала - просмотр; ползунки появляются по кнопке «Редактировать».
        val editViews = listOf<View>(btnReset, btnSave, hint, scroll)
        editViews.forEach { it.visibility = View.GONE }
        btnEdit.setOnClickListener {
            editMode = true
            editViews.forEach { it.visibility = View.VISIBLE }
            btnEdit.visibility = View.GONE
        }

        worker.execute {
            try {
                val img = LinearImage.load(contentResolver, uri, mime, PREVIEW_SIDE)
                val d = Developer(img)
                dev = d
                val orig = d.renderBitmap(Developer.Params())
                main.post {
                    original = orig
                    progress.visibility = View.GONE
                    requestRender()
                }
            } catch (e: Throwable) {
                main.post {
                    progress.visibility = View.GONE
                    Toast.makeText(this, "Не удалось открыть: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun textButton(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(10), dp(10), dp(10), dp(10))
        setOnClickListener { onClick() }
    }

    private fun buildSlider(s: Slider): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        s.label = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(0, dp(6), 0, 0)
        }
        var lastTap = 0L
        s.label.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastTap < 350) {
                params = s.set(params, 0f)
                syncSliders()
                requestRender()
            }
            lastTap = now
        }
        s.seek = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser || ignoreSeek) return
                    var v = s.min + (s.max - s.min) * p / 1000f
                    if (kotlin.math.abs(v) < (s.max - s.min) * 0.01f) v = 0f // «прилипание» к нулю
                    params = s.set(params, v)
                    s.label.text = "${s.title}   ${s.format(v)}"
                    requestRender()
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        box.addView(s.label)
        box.addView(s.seek, LinearLayout.LayoutParams(-1, dp(36)))
        syncSlider(s)
        return box
    }

    private fun syncSlider(s: Slider) {
        val v = s.get(params)
        ignoreSeek = true
        s.seek.progress = ((v - s.min) / (s.max - s.min) * 1000f).roundToInt()
        ignoreSeek = false
        s.label.text = "${s.title}   ${s.format(v)}"
    }

    private fun syncSliders() = sliders.forEach { syncSlider(it) }

    private fun reset() {
        params = Developer.Params()
        syncSliders()
        requestRender()
    }

    /** Перерисовка превью в фоне; пока рисуется, новые изменения копятся и рисуются следом. */
    private fun requestRender() {
        val d = dev ?: return
        dirty = true
        if (rendering) return
        rendering = true
        worker.execute {
            while (dirty) {
                dirty = false
                val p = params
                val bmp = try { d.renderBitmap(p) } catch (_: Throwable) { null }
                if (bmp != null) main.post {
                    current = bmp
                    image.setImageBitmap(bmp)
                }
            }
            rendering = false
        }
    }

    private fun save() {
        btnSave.isEnabled = false
        btnSave.text = "Сохранение..."
        val p = params
        Thread {
            var msg: String
            try {
                val full = LinearImage.load(contentResolver, uri, mime, null)
                val bmp = Developer(full).renderBitmap(p)
                val base = name.substringBeforeLast('.')
                val out = writePng("${base}_edit.png", bmp)
                bmp.recycle()
                msg = if (out != null) "Сохранено: ${base}_edit.png (DCIM/RawCamera)" else "Не удалось сохранить"
            } catch (e: OutOfMemoryError) {
                msg = "Не хватило памяти для полного размера"
            } catch (e: Exception) {
                msg = "Ошибка сохранения: ${e.message}"
            }
            main.post {
                btnSave.isEnabled = true
                btnSave.text = "Сохранить PNG"
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun writePng(fileName: String, bmp: Bitmap): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/RawCamera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val u = contentResolver.insert(collection, values) ?: return null
        try {
            contentResolver.openOutputStream(u)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                ?: throw IllegalStateException("нет доступа к файлу")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(u, values, null, null)
        } catch (e: Exception) {
            contentResolver.delete(u, null, null)
            throw e
        }
        return u
    }

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_MIME = "mime"
        const val EXTRA_NAME = "name"
        private const val PREVIEW_SIDE = 1600
    }
}
