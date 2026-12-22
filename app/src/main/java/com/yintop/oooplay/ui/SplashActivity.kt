package com.yintop.oooplay.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.appcompat.app.AppCompatActivity
import com.yintop.oooplay.databinding.ActivitySplashBinding

/**
 * 启动页：品牌圆盘 / 标题 / 版本号依次入场，再整体淡出平滑进入主界面，
 * 复刻原作“从启动画面开始连贯衔接”的过渡。
 */
class SplashActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySplashBinding
    private val handler = Handler(Looper.getMainLooper())
    private var navigated = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val theme = ThemeController(this)
        theme.apply()
        super.onCreate(savedInstanceState)
        binding = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 初始隐藏态，避免入场前闪现终态
        binding.splashDisc.alpha = 0f
        binding.splashDisc.scaleX = 0.6f
        binding.splashDisc.scaleY = 0.6f
        binding.splashTitle.alpha = 0f
        binding.splashTitle.translationY = 40f
        binding.splashVersion.alpha = 0f

        animateIn()
        handler.postDelayed(::animateOutAndNavigate, SPLASH_DURATION)
    }

    private fun animateIn() {
        // 圆盘回弹入场
        binding.splashDisc.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setInterpolator(OvershootInterpolator())
            .setDuration(380)
            .start()
        // 标题上浮淡入，错开节拍
        binding.splashTitle.animate()
            .alpha(1f).translationY(0f)
            .setStartDelay(160)
            .setDuration(300)
            .setInterpolator(DecelerateInterpolator())
            .start()
        // 版本号最后淡入
        binding.splashVersion.animate()
            .alpha(1f)
            .setStartDelay(320)
            .setDuration(300)
            .start()
    }

    private fun animateOutAndNavigate() {
        if (navigated) return
        navigated = true
        // 圆盘轻微放大淡出，与主界面底部圆盘形态呼应
        binding.splashDisc.animate()
            .alpha(0f).scaleX(1.15f).scaleY(1.15f)
            .setDuration(260)
            .start()
        binding.splashTitle.animate()
            .alpha(0f).translationY(-20f)
            .setDuration(260)
            .start()
        binding.splashVersion.animate()
            .alpha(0f)
            .setDuration(220)
            .start()
        binding.root.animate()
            .alpha(0f)
            .setDuration(260)
            .withEndAction(::navigate)
            .start()
    }

    private fun navigate() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val SPLASH_DURATION = 1100L
    }
}
