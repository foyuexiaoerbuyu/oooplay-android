package com.yintop.oooplay.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import com.yintop.oooplay.R
import kotlin.math.hypot

/**
 * CD 圆盘：封面 + 中央播放 / 暂停键 + 围绕中心按钮一圈的进度环。
 *
 * - 播放中封面匀速旋转（进度环、中心孔、图标保持固定方向）；
 * - 进度环围绕中心播放按钮一圈，按播放进度绘制；
 * - 点按圆盘中心 → 播放 / 暂停；点按边缘 → 列表回滚定位；长按 → 搜索歌词。
 */
class DiscView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onCenterClick()
        fun onEdgeClick()
        fun onLongPress()
    }

    var listener: Listener? = null

    private var isPlaying = false
    private var coverHue = 0
    private var coverBitmap: Bitmap? = null
    private var longPressFired = false

    private var progressSec = 0
    private var durationSec = 0

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val coverPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val holePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var spin: ValueAnimator? = null
    private var coverRotation = 0f
    private var downX = 0f
    private var downY = 0f
    private val touchSlop by lazy { android.view.ViewConfiguration.get(context).scaledTouchSlop }
    private val longPressRunnable = Runnable {
        longPressFired = true
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        listener?.onLongPress()
    }

    private val arcRect = RectF()

    init {
        ringPaint.color = context.getColor(R.color.btn_dark)
        holePaint.color = context.getColor(R.color.btn_dark)
        progressPaint.color = context.getColor(R.color.accent)
        progressPaint.style = Paint.Style.STROKE
        progressPaint.strokeCap = Paint.Cap.ROUND
        iconPaint.color = context.getColor(R.color.accent)
    }

    fun setPlaying(playing: Boolean) {
        isPlaying = playing
        if (playing) startSpin() else stopSpin()
        invalidate()
    }

    fun setCoverHue(hue: Int) {
        coverHue = hue
        invalidate()
    }

    /** 设置真实专辑封面；传 null 时回退到色相渐变占位。 */
    fun setCoverBitmap(bmp: Bitmap?) {
        coverBitmap = bmp
        invalidate()
    }

    /** 更新外圈进度环。 */
    fun setProgress(sec: Int, duration: Int) {
        progressSec = sec.coerceAtLeast(0)
        durationSec = duration.coerceAtLeast(0)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val ringStroke = 3f * resources.displayMetrics.density
        val r = width / 2f - ringStroke

        // 封面（随自转旋转）
        val bmp = coverBitmap
        if (bmp != null) {
            val scale = (width.toFloat() / bmp.width).coerceAtLeast(height.toFloat() / bmp.height)
            val matrix = Matrix()
            matrix.setScale(scale, scale)
            matrix.postTranslate(cx - bmp.width * scale / 2f, cy - bmp.height * scale / 2f)
            val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            shader.setLocalMatrix(matrix)
            coverPaint.shader = shader
        } else {
            val colors = coverColors()
            coverPaint.shader = RadialGradient(cx, cy, r, colors[0], colors[1], Shader.TileMode.CLAMP)
        }
        canvas.save()
        canvas.rotate(coverRotation, cx, cy)
        canvas.drawCircle(cx, cy, r, coverPaint)
        canvas.restore()

        // 外圈唱片轮廓细边（固定方向）
        ringPaint.style = Paint.Style.STROKE
        ringPaint.strokeWidth = ringStroke
        canvas.drawCircle(cx, cy, r, ringPaint)

        // 中心孔
        val holeR = r * 0.22f
        canvas.drawCircle(cx, cy, holeR, holePaint)

        // 围绕中心播放按钮一圈的环形进度：底环 + 进度弧（描边圆环，贴紧中心孔外缘，从正上方起顺时针）
        val progressR = holeR + ringStroke * 1.5f
        ringPaint.strokeWidth = ringStroke
        canvas.drawCircle(cx, cy, progressR, ringPaint)
        if (durationSec > 0) {
            val fraction = progressSec.toFloat() / durationSec
            progressPaint.strokeWidth = ringStroke
            arcRect.set(cx - progressR, cy - progressR, cx + progressR, cy + progressR)
            canvas.drawArc(arcRect, -90f, fraction * 360f, false, progressPaint)
        }

        // 中央播放 / 暂停图标（深底孔内固定浅色，避免夜间反色后不可见）
        iconPaint.color = context.getColor(R.color.hole_icon)
        val iconR = holeR * 0.9f
        if (isPlaying) {
            val barW = iconR * 0.35f
            val barH = iconR * 1.5f
            canvas.drawRect(cx - iconR * 0.5f, cy - barH / 2, cx - iconR * 0.5f + barW, cy + barH / 2, iconPaint)
            canvas.drawRect(cx + iconR * 0.5f - barW, cy - barH / 2, cx + iconR * 0.5f, cy + barH / 2, iconPaint)
        } else {
            iconPaint.color = context.getColor(R.color.accent)
            val tri = floatArrayOf(
                cx - iconR * 0.5f, cy - iconR,
                cx - iconR * 0.5f, cy + iconR,
                cx + iconR * 0.9f, cy
            )
            val path = android.graphics.Path()
            path.moveTo(tri[0], tri[1])
            path.lineTo(tri[2], tri[3])
            path.lineTo(tri[4], tri[5])
            path.close()
            canvas.drawPath(path, iconPaint)
        }
    }

    private fun coverColors(): IntArray {
        val a = context.getColor(R.color.cover_a)
        val b = context.getColor(R.color.cover_b)
        val factor = 0.85f + (coverHue % 5) * 0.07f
        return intArrayOf(
            Color.rgb(
                (Color.red(a) * factor).toInt(),
                (Color.green(a) * factor).toInt(),
                (Color.blue(a) * factor).toInt()
            ),
            b
        )
    }

    private fun startSpin() {
        if (spin != null) return
        spin = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 8000
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                coverRotation = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopSpin() {
        spin?.cancel()
        spin = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val cx = width / 2f
        val cy = height / 2f
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                longPressFired = false
                downX = event.x
                downY = event.y
                postDelayed(longPressRunnable, LONG_PRESS_MS)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // 手指拖动超过滑动阈值：取消长按，避免拖动圆盘时误触发搜歌词
                if (hypot(event.x - downX, event.y - downY) > touchSlop) {
                    removeCallbacks(longPressRunnable)
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                if (longPressFired) return true
                val dist = hypot(event.x - cx, event.y - cy)
                if (dist < width / 2f * CENTER_RATIO) listener?.onCenterClick()
                else listener?.onEdgeClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        stopSpin()
        removeCallbacks(longPressRunnable)
        super.onDetachedFromWindow()
    }

    companion object {
        private const val LONG_PRESS_MS = 500L
        private const val CENTER_RATIO = 0.62f
    }
}
