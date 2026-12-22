package com.yintop.oooplay.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ImageButton
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.yintop.oooplay.R
import com.yintop.oooplay.data.SongRepository
import com.yintop.oooplay.databinding.ActivityMainBinding
import com.yintop.oooplay.model.Song
import com.yintop.oooplay.player.PlaybackEngine
import com.yintop.oooplay.player.PlaybackNotifier
import com.yintop.oooplay.widget.CoverLoader

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: SongRepository
    private lateinit var engine: PlaybackEngine
    private lateinit var adapter: SongListAdapter
    private lateinit var theme: ThemeController
    private lateinit var notifier: PlaybackNotifier
    private var currentCover: Bitmap? = null

    private var query: String = ""
    private var artistFilter: String? = null
    private var suppressWatcher = false
    private var permissionDenied = false

    private val audioPermission: String
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.READ_MEDIA_AUDIO
        else
            Manifest.permission.READ_EXTERNAL_STORAGE

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                permissionDenied = false
                loadLibrary()
            } else {
                permissionDenied = true
                updateEmptyState()
            }
        }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        theme = ThemeController(this)
        theme.apply()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = SongRepository(this)
        engine = PlaybackEngine(this, repo)
        notifier = PlaybackNotifier(this, engine)
        adapter = SongListAdapter(repo, adapterCallback)

        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        SongTouchCallback(
            recyclerView = binding.list,
            adapter = adapter,
            onSwipeTop = adapterCallback::onSwipeTop,
            onSwipeBottom = adapterCallback::onSwipeBottom,
        )

        engine.addListener(engineListener)
        bindSideBar()
        bindAboutPanel()
        bindSearch()
        bindDisc()
        bindTransport()

        ensurePermissionAndLoad()
    }

    // ---------- 本地音乐加载 ----------

    private fun ensurePermissionAndLoad() {
        // Android 13+ 通知栏媒体控件所需通知权限（拒绝不影响本地音乐加载）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (ContextCompat.checkSelfPermission(this, audioPermission) == PackageManager.PERMISSION_GRANTED) {
            loadLibrary()
        } else {
            permissionLauncher.launch(audioPermission)
        }
    }

    private fun loadLibrary() {
        repo.load {
            refresh()
            binding.trackCount.text = "♪ ${repo.songs.size}"
            updateEmptyState()
        }
    }

    // ---------- 列表数据 ----------

    private fun refresh() {
        adapter.submit(repo.filtered(query, artistFilter), query, artistFilter)
        updateEmptyState()
    }

    private fun updateEmptyState() {
        val empty = adapter.itemCount == 0
        binding.emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        binding.emptyView.setText(
            if (permissionDenied) R.string.permission_denied else R.string.empty_state
        )
    }

    private val adapterCallback = object : SongListAdapter.Callback {
        override fun onSongClick(song: Song) = engine.play(song)

        override fun onArtistClick(song: Song) {
            // 仅筛出该演唱者的歌曲（全局列表顺序保持不变）
            artistFilter = song.artist
            query = ""
            suppressWatcher = true
            binding.searchInput.setText("")
            suppressWatcher = false
            openSearch()
            refresh()
        }

        override fun onSwipeTop(song: Song) {
            // 左滑升级：置顶；正在播放的歌曲不中断播放，队列锚点保持原位（规则 1）
            repo.moveToTop(song)
            refresh()
        }

        override fun onSwipeBottom(song: Song) {
            // 右滑降级：置底；正在播放则停止并切到下一首（规则 1）
            val isCurrent = song.id == engine.current?.id
            repo.moveToBottom(song)
            refresh()
            if (isCurrent) engine.next()
        }
    }

    // ---------- 左侧栏 ----------

    private fun bindSideBar() {
        // 关于入口：切换左半屏关于面板显隐（与原作同屏分栏一致，不另起弹窗）
        binding.btnInfo.setOnClickListener {
            binding.aboutPanel.visibility =
                if (binding.aboutPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        binding.btnSearch.setOnClickListener { toggleSearch() }
        binding.btnShuffle.setOnClickListener { engine.toggleShuffle() }
        binding.btnRepeat.setOnClickListener { engine.toggleRepeat() }
        binding.btnSleep.setOnClickListener { engine.cycleSleep() }
        // 原作：无外部输出设备时 AirPlay 入口不显示
        binding.btnAirPlay.visibility = View.GONE

        updateSideBarTint()
    }

    private fun bindAboutPanel() {
        binding.switchNight.isChecked = theme.isNight
        binding.switchNight.setOnCheckedChangeListener { _, _ -> theme.toggle() }
        // 左栏圆盘与底部圆盘一致：点击播放 / 暂停
        binding.aboutDisc.setOnClickListener { engine.togglePlayPause() }
        binding.btnFeedback.setOnClickListener { mailFeedback() }
        binding.btnShare.setOnClickListener { shareApp() }
        binding.btnMail.setOnClickListener { mailFeedback() }
        val onDark = getColor(R.color.text_on_dark)
        listOf(binding.btnFeedback, binding.btnShare, binding.btnMail).forEach {
            it.imageTintList = android.content.res.ColorStateList.valueOf(onDark)
        }
    }

    private fun shareApp() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "OooPlay · 极简音乐播放器 Android 复刻")
        }
        startActivity(Intent.createChooser(intent, "分享"))
    }

    private fun mailFeedback() {
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:")
            putExtra(Intent.EXTRA_SUBJECT, "OooPlay 反馈")
        }
        startActivity(Intent.createChooser(intent, "邮件"))
    }

    private fun bindSearch() {
        binding.searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (suppressWatcher) return
                query = s?.toString() ?: ""
                if (query.isNotEmpty()) artistFilter = null
                refresh()
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        binding.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) hideKeyboard()
            true
        }
        binding.btnClear.setOnClickListener {
            binding.searchInput.setText("")
            if (artistFilter == null) closeSearch()
        }
    }

    private fun bindDisc() {
        binding.disc.listener = object : com.yintop.oooplay.widget.DiscView.Listener {
            override fun onCenterClick() = engine.togglePlayPause()
            override fun onEdgeClick() = scrollToCurrent()
            override fun onLongPress() = searchLyrics()
        }
    }

    private val repeatHandler = Handler(Looper.getMainLooper())
    private var repeatRunnable: Runnable? = null

    private fun bindTransport() {
        // 短按切歌；按住不放持续快退 / 快进，松开停止
        binding.btnPrev.setOnClickListener { engine.prev() }
        binding.btnNext.setOnClickListener { engine.next() }
        binding.btnPrev.setOnTouchListener { v, e -> transportTouch(v, e, -SEEK_STEP_SEC) }
        binding.btnNext.setOnTouchListener { v, e -> transportTouch(v, e, SEEK_STEP_SEC) }
    }

    /** 按住期间周期性 seek；UP / CANCEL 停止。返回 false 不拦截点击，保证短按切歌。 */
    private fun transportTouch(v: View, e: MotionEvent, deltaSec: Int): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> startRepeatSeek(deltaSec)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stopRepeatSeek()
        }
        return false
    }

    private fun startRepeatSeek(deltaSec: Int) {
        stopRepeatSeek()
        val r = object : Runnable {
            override fun run() {
                engine.seekBy(deltaSec)
                repeatHandler.postDelayed(this, REPEAT_INTERVAL_MS)
            }
        }
        repeatRunnable = r
        repeatHandler.postDelayed(r, REPEAT_INITIAL_MS)
    }

    private fun stopRepeatSeek() {
        repeatRunnable?.let { repeatHandler.removeCallbacks(it) }
        repeatRunnable = null
    }

    // ---------- 引擎回调 ----------

    private val coverLoader by lazy { CoverLoader(this) }

    private val engineListener = object : PlaybackEngine.Listener {
        override fun onSongChanged(song: Song?) {
            adapter.setCurrent(song?.id)
            binding.disc.setCoverHue(song?.coverHue ?: 0)
            currentCover = null
            val path = song?.albumArt
            coverLoader.load(path) { bmp ->
                // 切歌后忽略迟到的旧封面回调，避免覆盖当前歌曲
                if (engine.current?.albumArt == path) {
                    currentCover = bmp
                    binding.disc.setCoverBitmap(bmp)
                    pushNotification()
                }
            }
            pushNotification()
        }
        override fun onPlayStateChanged(isPlaying: Boolean) {
            binding.disc.setPlaying(isPlaying)
            adapter.setPlaying(isPlaying)
            pushNotification()
        }
        override fun onProgressChanged(progressSec: Int, durationSec: Int) {
            binding.disc.setProgress(progressSec, durationSec)
            pushNotification(progressSec, durationSec)
        }
        override fun onShuffleChanged(on: Boolean) = updateSideBarTint()
        override fun onRepeatChanged(on: Boolean) = updateSideBarTint()
        override fun onSleepChanged(minutes: Int?) = updateSideBarTint()
    }

    /** 刷新 MediaSession 状态与通知栏控件。 */
    private fun pushNotification(progress: Int = engine.progressSec, duration: Int = engine.durationSec) {
        notifier.update(engine.current, engine.isPlaying, progress, duration, currentCover)
    }

    private fun updateSideBarTint() {
        tint(binding.btnShuffle, engine.shuffle)
        tint(binding.btnRepeat, engine.repeatOne)
        tint(binding.btnSleep, engine.sleepMinutes != null)
        tint(binding.btnSearch, binding.searchBar.visibility == View.VISIBLE)
    }

    private fun tint(button: ImageButton, active: Boolean) {
        val color = if (active) getColor(R.color.accent) else getColor(R.color.icon_idle)
        button.imageTintList = android.content.res.ColorStateList.valueOf(color)
    }

    // ---------- 辅助 ----------

    private fun scrollToCurrent() {
        val pos = adapter.indexOf(engine.current?.id)
        if (pos >= 0) binding.list.scrollToPosition(pos)
    }

    private fun searchLyrics() {
        val song = engine.current ?: return
        val q = Uri.encode("${song.title} ${song.artist} 歌词")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$q"))
        startActivity(intent)
    }

    private fun toggleSearch() {
        if (binding.searchBar.visibility == View.VISIBLE) closeSearch() else openSearch()
    }

    private fun openSearch() {
        binding.searchBar.visibility = View.VISIBLE
        binding.searchInput.requestFocus()
        updateSideBarTint()
    }

    private fun closeSearch() {
        binding.searchBar.visibility = View.GONE
        hideKeyboard()
        artistFilter = null
        query = ""
        binding.searchInput.setText("")
        refresh()
        updateSideBarTint()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(binding.searchInput.windowToken, 0)
    }

    override fun onDestroy() {
        stopRepeatSeek()
        engine.release()
        notifier.hide()
        super.onDestroy()
    }

    companion object {
        private const val SEEK_STEP_SEC = 10
        private const val REPEAT_INITIAL_MS = 400L
        private const val REPEAT_INTERVAL_MS = 300L
    }
}
