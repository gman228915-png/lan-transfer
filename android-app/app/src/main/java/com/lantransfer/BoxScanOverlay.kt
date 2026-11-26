package com.lantransfer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * 扫码取景覆盖层：只画「方框 + 四角」，不画竖线/激光扫描线。
 * 取景范围与 zxing 默认一致（屏宽高的 5/8 取较小边作正方形，居中）。
 */
class BoxScanOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val dimPaint = Paint().apply { color = 0x99000000.toInt() }

    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = Color.WHITE
    }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4f)
        strokeCap = Paint.Cap.ROUND
        color = 0xFF31D6B0.toInt()
    }

    private val rect = RectF()

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val side = minOf(w * 5f / 8f, h * 5f / 8f)
        val left = (w - side) / 2f
        val top = (h - side) / 2f
        rect.set(left, top, left + side, top + side)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (rect.width() <= 0f || rect.height() <= 0f) return

        // 方框外四块半透明遮罩，形成中间镂空
        canvas.drawRect(0f, 0f, width.toFloat(), rect.top, dimPaint)
        canvas.drawRect(0f, rect.bottom, width.toFloat(), height.toFloat(), dimPaint)
        canvas.drawRect(0f, rect.top, rect.left, rect.bottom, dimPaint)
        canvas.drawRect(rect.right, rect.top, width.toFloat(), rect.bottom, dimPaint)

        // 方框
        canvas.drawRect(rect, framePaint)

        // 四个角加粗高亮
        val corner = dp(26f)
        canvas.drawLine(rect.left, rect.top, rect.left + corner, rect.top, cornerPaint)
        canvas.drawLine(rect.left, rect.top, rect.left, rect.top + corner, cornerPaint)
        canvas.drawLine(rect.right, rect.top, rect.right - corner, rect.top, cornerPaint)
        canvas.drawLine(rect.right, rect.top, rect.right, rect.top + corner, cornerPaint)
        canvas.drawLine(rect.left, rect.bottom, rect.left + corner, rect.bottom, cornerPaint)
        canvas.drawLine(rect.left, rect.bottom, rect.left, rect.bottom - corner, cornerPaint)
        canvas.drawLine(rect.right, rect.bottom, rect.right - corner, rect.bottom, cornerPaint)
        canvas.drawLine(rect.right, rect.bottom, rect.right, rect.bottom - corner, cornerPaint)
    }
}
