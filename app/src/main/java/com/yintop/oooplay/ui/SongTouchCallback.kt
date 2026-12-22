package com.yintop.oooplay.ui

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import com.yintop.oooplay.model.Song
import kotlin.math.abs

/**
 * 列表左右滑手势（复刻原作 Clear 式跟手滑动）。
 *
 * - 左滑（内容左移，右侧露出）→ 升级置顶；
 * - 右滑（内容右移，左侧露出）→ 降级置底；
 * - 露出层固定不动，仅内容层跟手平移；露出底色与箭头随拖动进度渐显、平移跟随，
 *   接近触发阈值时箭头轻微放大强调；松手超过阈值触发重排，否则回弹。
 * 不支持长按拖拽排序（原作刻意不保留拖拽）。
 */
class SongTouchCallback(
    private val recyclerView: RecyclerView,
    private val adapter: SongListAdapter,
    private val onSwipeTop: (Song) -> Unit,
    private val onSwipeBottom: (Song) -> Unit,
) : RecyclerView.OnItemTouchListener {

    private val touchSlop = ViewConfiguration.get(recyclerView.context).scaledTouchSlop
    private val density = recyclerView.resources.displayMetrics.density
    private val screenWidth = recyclerView.resources.displayMetrics.widthPixels.toFloat()
    private val threshold = screenWidth * 0.18f
    private val maxFollow = screenWidth * 0.22f

    private var content: View? = null
    private var revealLeft: View? = null
    private var revealRight: View? = null
    private var arrowLeft: ImageView? = null
    private var arrowRight: ImageView? = null
    private var activeSong: Song? = null
    private var startX = 0f
    private var startY = 0f
    private var tracking = false

    init {
        recyclerView.addOnItemTouchListener(this)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                tracking = false
                startX = e.x
                startY = e.y
                val child = rv.findChildViewUnder(e.x, e.y)
                content = child?.findViewById(com.yintop.oooplay.R.id.content)
                revealLeft = child?.findViewById(com.yintop.oooplay.R.id.revealLeft)
                revealRight = child?.findViewById(com.yintop.oooplay.R.id.revealRight)
                arrowLeft = child?.findViewById(com.yintop.oooplay.R.id.arrowDown)
                arrowRight = child?.findViewById(com.yintop.oooplay.R.id.arrowUp)
                val pos = child?.let { rv.getChildAdapterPosition(it) }
                activeSong = pos?.let { p -> if (p in 0 until adapter.itemCount) adapter.getItem(p) else null }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - startX
                val dy = e.y - startY
                if (!tracking && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                    tracking = true
                    rv.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        val c = content ?: return
        when (e.action) {
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return
                var dx = e.x - startX
                dx = dx.coerceIn(-maxFollow, maxFollow)
                c.translationX = dx
                updateReveal(dx)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dx = c.translationX
                val song = activeSong
                if (tracking && song != null && abs(dx) > threshold) {
                    if (dx < 0) onSwipeTop(song) else onSwipeBottom(song)
                    c.translationX = 0f
                } else {
                    rebound(c)
                }
                resetReveal()
                reset()
            }
        }
    }

    override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        // 无需处理
    }

    private fun updateReveal(dx: Float) {
        val progress = (abs(dx) / threshold).coerceIn(0f, 1f)
        when {
            dx < -8f -> {
                revealLeft?.visibility = View.INVISIBLE
                revealRight?.visibility = View.VISIBLE
                applyReveal(revealRight, arrowRight, progress, fromEnd = true)
            }
            dx > 8f -> {
                revealRight?.visibility = View.INVISIBLE
                revealLeft?.visibility = View.VISIBLE
                applyReveal(revealLeft, arrowLeft, progress, fromEnd = false)
            }
            else -> {
                revealLeft?.visibility = View.INVISIBLE
                revealRight?.visibility = View.INVISIBLE
            }
        }
    }

    /** 底色与箭头随进度渐显，箭头从边缘滑入并轻微放大。 */
    private fun applyReveal(panel: View?, arrow: ImageView?, progress: Float, fromEnd: Boolean) {
        panel?.alpha = progress
        arrow?.let {
            it.imageAlpha = (progress * 255).toInt()
            val dir = if (fromEnd) 1f else -1f
            it.translationX = (1f - progress) * dir * ARROW_SLIDE_DP * density
            val scale = 1f + ARROW_SCALE * progress
            it.scaleX = scale
            it.scaleY = scale
        }
    }

    /** 清掉露出层底色与箭头：松手后条目恢复正常，不残留指示。 */
    private fun resetReveal() {
        revealLeft?.let { it.visibility = View.INVISIBLE; it.alpha = 0f }
        revealRight?.let { it.visibility = View.INVISIBLE; it.alpha = 0f }
        arrowLeft?.let {
            it.imageAlpha = 0
            it.translationX = 0f
            it.scaleX = 1f
            it.scaleY = 1f
        }
        arrowRight?.let {
            it.imageAlpha = 0
            it.translationX = 0f
            it.scaleX = 1f
            it.scaleY = 1f
        }
    }

    private fun rebound(c: View) {
        c.animate().translationX(0f).setDuration(180).start()
    }

    private fun reset() {
        tracking = false
        content = null
        revealLeft = null
        revealRight = null
        arrowLeft = null
        arrowRight = null
        activeSong = null
    }

    companion object {
        private const val ARROW_SLIDE_DP = 12f
        private const val ARROW_SCALE = 0.1f
    }
}
