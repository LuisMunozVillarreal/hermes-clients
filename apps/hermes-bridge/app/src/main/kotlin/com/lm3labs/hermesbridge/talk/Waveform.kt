package com.lm3labs.hermesbridge.talk

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.lm3labs.hermesbridge.R
import kotlin.math.sqrt

class Waveform(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val levels = FloatArray(44)
    private val active = context.getColor(R.color.primary)
    private val muted = context.getColor(R.color.outline)
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private var count = 0

    fun append(peak: Int) {
        if (count == levels.size) levels.copyInto(levels, endIndex = levels.size, startIndex = 1)
        else count++
        levels[count - 1] = sqrt((peak / 16000f).coerceIn(0f, 1f))
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val step = width.toFloat() / levels.size
        pen.strokeWidth = minOf(step * .5f, resources.displayMetrics.density * 4)
        val mid = height / 2f
        for (i in levels.indices) {
            val x = (i + .5f) * step
            pen.color = if (i < count) active else muted
            val half = levels[i] * mid * .75f
            if (half < .5f) canvas.drawPoint(x, mid, pen)
            else canvas.drawLine(x, mid - half, x, mid + half, pen)
        }
    }
}
