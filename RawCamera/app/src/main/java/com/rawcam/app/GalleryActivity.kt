package com.rawcam.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/** Галерея снимков приложения (папка DCIM/RawCamera). */
class GalleryActivity : Activity() {

    data class Item(val uri: Uri, val name: String, val mime: String?)

    private val items = ArrayList<Item>()
    private lateinit var grid: GridView
    private lateinit var empty: TextView
    private lateinit var title: TextView
    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newFixedThreadPool(3)
    private val cache = object : LruCache<Uri, Bitmap>((Runtime.getRuntime().maxMemory() / 12).toInt()) {
        override fun sizeOf(key: Uri, value: Bitmap) = value.byteCount
    }
    private val adapter = Adapter()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(16), 0)
        }
        bar.addView(barButton("‹ Камера") { finish() })
        title = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        bar.addView(title, LinearLayout.LayoutParams(0, dp(52), 1f))
        root.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)))

        val frame = FrameLayout(this)
        grid = GridView(this).apply {
            numColumns = 3
            horizontalSpacing = dp(2)
            verticalSpacing = dp(2)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            adapter = this@GalleryActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> open(items[pos]) }
            setOnItemLongClickListener { _, _, pos, _ -> menu(items[pos]); true }
        }
        empty = TextView(this).apply {
            text = "Пока нет снимков"
            setTextColor(0x99FFFFFF.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        frame.addView(grid, FrameLayout.LayoutParams(-1, -1))
        frame.addView(empty, FrameLayout.LayoutParams(-1, -1))
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroy() {
        loader.shutdownNow()
        super.onDestroy()
    }

    private fun barButton(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 16f
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setOnClickListener { onClick() }
    }

    private fun reload() {
        loader.execute {
            val list = query(this)
            main.post {
                items.clear()
                items.addAll(list)
                adapter.notifyDataSetChanged()
                title.text = "Галерея (${items.size})"
                empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun open(it: Item) {
        startActivity(
            Intent(this, EditorActivity::class.java)
                .putExtra(EditorActivity.EXTRA_URI, it.uri.toString())
                .putExtra(EditorActivity.EXTRA_MIME, it.mime)
                .putExtra(EditorActivity.EXTRA_NAME, it.name),
        )
    }

    private fun menu(item: Item) {
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setItems(arrayOf("Редактировать", "Открыть в другом приложении", "Удалить")) { _, which ->
                when (which) {
                    0 -> open(item)
                    1 -> try {
                        startActivity(
                            Intent(Intent.ACTION_VIEW).setDataAndType(item.uri, item.mime ?: "image/*")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                        )
                    } catch (_: Exception) {
                        Toast.makeText(this, "Нет подходящего приложения", Toast.LENGTH_SHORT).show()
                    }
                    2 -> delete(item)
                }
            }
            .show()
    }

    private fun delete(item: Item) {
        try {
            // Система сама спросит подтверждение.
            val req = MediaStore.createDeleteRequest(contentResolver, listOf(item.uri))
            startIntentSenderForResult(req.intentSender, REQ_DELETE, null, 0, 0, 0)
        } catch (e: Exception) {
            Toast.makeText(this, "Не удалось удалить: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_DELETE) reload()
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = (convertView as? FrameLayout) ?: FrameLayout(this@GalleryActivity).apply {
                val size = (parent.width - dp(4)) / 3
                layoutParams = AbsListView.LayoutParams(-1, if (size > 0) size else dp(120))
                setBackgroundColor(0xFF1A1A1A.toInt())
                addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }, FrameLayout.LayoutParams(-1, -1))
                addView(TextView(context).apply {
                    setTextColor(Color.WHITE)
                    textSize = 10f
                    typeface = Typeface.DEFAULT_BOLD
                    setBackgroundColor(0x99000000.toInt())
                    setPadding(dp(4), dp(1), dp(4), dp(1))
                }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END))
            }
            val item = items[position]
            val iv = cell.getChildAt(0) as ImageView
            val label = cell.getChildAt(1) as TextView
            label.text = when {
                item.mime == CameraController.MIME_DNG -> "DNG"
                item.mime == "image/png" -> "PNG"
                else -> "JPG"
            }
            iv.tag = item.uri
            val cached = cache.get(item.uri)
            if (cached != null) {
                iv.setImageBitmap(cached)
            } else {
                iv.setImageDrawable(null)
                loader.execute {
                    val bmp = LinearImage.thumbnail(contentResolver, item.uri, item.mime, 256)
                    if (bmp != null) cache.put(item.uri, bmp)
                    main.post { if (iv.tag == item.uri) iv.setImageBitmap(bmp) }
                }
            }
            return cell
        }
    }

    companion object {
        private const val REQ_DELETE = 7

        fun query(ctx: Context): List<Item> {
            val out = ArrayList<Item>()
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val proj = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.MIME_TYPE)
            try {
                ctx.contentResolver.query(
                    collection, proj,
                    "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?", arrayOf("DCIM/RawCamera%"),
                    "${MediaStore.Images.Media.DATE_ADDED} DESC",
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        out.add(Item(ContentUris.withAppendedId(collection, id), c.getString(1) ?: "", c.getString(2)))
                    }
                }
            } catch (_: Exception) {
            }
            return out
        }
    }
}
