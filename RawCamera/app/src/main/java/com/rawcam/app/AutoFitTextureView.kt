package com.rawcam.app

import android.content.Context
import android.util.AttributeSet
import android.view.TextureView

/** TextureView, который держит заданное соотношение сторон и вписывается в доступное место. */
class AutoFitTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextureView(context, attrs) {

    private var ratioW = 0
    private var ratioH = 0

    fun setAspectRatio(width: Int, height: Int) {
        ratioW = width
        ratioH = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (ratioW == 0 || ratioH == 0) {
            setMeasuredDimension(width, height)
        } else if (width.toLong() * ratioH <= height.toLong() * ratioW) {
            setMeasuredDimension(width, (width.toLong() * ratioH / ratioW).toInt())
        } else {
            setMeasuredDimension((height.toLong() * ratioW / ratioH).toInt(), height)
        }
    }
}
