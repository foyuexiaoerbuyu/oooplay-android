package com.yintop.oooplay.ui

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.yintop.oooplay.R
import com.yintop.oooplay.data.PlaylistManager
import com.yintop.oooplay.data.SongRepository
import com.yintop.oooplay.databinding.ActivityMainBinding
import com.yintop.oooplay.model.Song
import com.yintop.oooplay.player.PlaybackEngine
import com.yintop.oooplay.player.PlaybackService
import com.yintop.oooplay.player.PlayMode
import com.yintop.oooplay.widget.CoverLoader

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var service: PlaybackService? = null
    private lateinit var adapter: SongListAdapter
    private lateinit var theme: ThemeController
    private var currentCover: Bitmap? = null

    private val repo: SongRepository get() = service!!.repo
    private val playlistManager: PlaylistManager get() = service!!.playlistManager
    private val engine: PlaybackEngine get() = service!!.engine
    private lateinit var playlistAdapter: PlaylistPanelAdapter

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

        binding.list.layoutManager = LinearLayoutManager(this)
        bindSideBar()
        bindAboutPanel()
        bindPlaylistPanel()
        bindSearch()
        bindDisc()
        bindTransport()
        binding.btnPermissionSettings.setOnClickListener { openAppSettings() }

        // 启动后台播放服务并绑定，复用同一套引擎 / 仓库 / 通知；播放开始时服务再上前台
        val svcIntent = Intent(this, PlaybackService::class.java)
        startService(svcIntent)
        bindService(svcIntent, conn, BIND_AUTO_CREATE)
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? PlaybackService.LocalBinder)?.service ?: return
            service = svc
            adapter = SongListAdapter(svc.repo, adapterCallback)
            binding.list.adapter = adapter
            SongTouchCallback(
                recyclerView = binding.list,
                adapter = adapter,
                onSwipeTop = adapterCallback::onSwipeTop,
                onSwipeBottom = adapterCallback::onSwipeBottom,
            )
            svc.engine.addListener(engineListener)
            svc.repo.onLibraryChanged = {
                playlistManager.cleanMissing(repo.songs.map { it.id }.toSet())
                refresh()
                binding.trackCount.text = "♪ ${repo.songs.size}"
                updateEmptyState()
            }
            updateSideBarTint()
            ensurePermissionAndLoad()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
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
        service?.loadLibrary {
            playlistManager.cleanMissing(repo.songs.map { it.id }.toSet())
            refresh()
            binding.trackCount.text = "♪ ${repo.songs.size}"
            updateEmptyState()
        }
    }

    // ---------- 列表数据 ----------

    private fun refresh() {
        adapter.submit(visibleSongs(), query, artistFilter)
        updateEmptyState()
        refreshPlaylistPanel()
    }

    /** 当前歌单 + 搜索 / 演唱者筛选后的可见列表。全部音乐时不过滤。 */
    private fun visibleSongs(): List<Song> {
        val base = repo.filtered(query, artistFilter)
        val ids = playlistManager.currentSongIds()
        if (ids.isEmpty()) return base
        return base.filter { it.id in ids }
    }

    /** 刷新歌单面板的歌单列表与选中高亮。 */
    private fun refreshPlaylistPanel() {
        playlistAdapter.submit(repo.songs.size, playlistManager.playlists(), playlistManager.currentId)
    }

    private fun updateEmptyState() {
        val empty = adapter.itemCount == 0
        binding.emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        binding.btnPermissionSettings.visibility =
            if (permissionDenied) View.VISIBLE else View.GONE
        binding.emptyView.setText(when {
            permissionDenied -> R.string.permission_denied
            repo.songs.isEmpty() -> R.string.empty_state
            isCurrentPlaylistEmpty() -> R.string.playlist_empty
            else -> R.string.no_match
        })
        binding.btnPrev.isEnabled = !empty
        binding.btnNext.isEnabled = !empty
    }

    /** 当前是否处于一个还没有歌曲的自建歌单。 */
    private fun isCurrentPlaylistEmpty(): Boolean {
        if (playlistManager.currentId == PlaylistManager.ALL_MUSIC_ID) return false
        return playlistManager.playlist(playlistManager.currentId)?.songIds.isNullOrEmpty()
    }

    /** 跳转应用详情设置页，引导用户开启音频权限。 */
    private fun openAppSettings() {
        val intent = Intent(
            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
        )
        startActivity(intent)
    }

    private fun toast(resId: Int) =
        android.widget.Toast.makeText(this, resId, android.widget.Toast.LENGTH_SHORT).show()

    private fun toast(text: String) =
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()

    /** 秒数格式化为 mm:ss。 */
    private fun formatSleep(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return "%02d:%02d".format(m, s)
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
            binding.searchInput.hint = getString(R.string.filter_by_artist, song.artist)
            refresh()
        }

        override fun onSwipeTop(song: Song) {
            // 左滑升级：置顶；正在播放的歌曲不中断播放，队列锚点保持原位（规则 1）
            repo.moveToTop(song)
            refresh()
            toast(R.string.snack_pinned_top)
        }

        override fun onSwipeBottom(song: Song) {
            // 右滑降级：置底；正在播放则停止并切到下一首（规则 1）
            val isCurrent = song.id == engine.current?.id
            repo.moveToBottom(song)
            refresh()
            if (isCurrent) engine.next()
            toast(R.string.snack_pinned_bottom)
        }

        override fun onSongLongClick(song: Song, anchor: View) = showSongMenu(song, anchor)
    }

    /** 长按歌曲行：添加到歌单，或从当前自建歌单移除。 */
    private fun showSongMenu(song: Song, anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, MENU_ADD, 0, R.string.add_to_playlist)
        val inCurrent = playlistManager.currentId != PlaylistManager.ALL_MUSIC_ID &&
            playlistManager.playlist(playlistManager.currentId)
                ?.songIds?.contains(song.id) == true
        if (inCurrent) menu.menu.add(0, MENU_REMOVE, 1, R.string.remove_from_playlist)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_ADD -> showAddToPlaylistDialog(song)
                MENU_REMOVE -> {
                    playlistManager.removeFrom(playlistManager.currentId, song.id)
                    refresh()
                    toast(R.string.removed_from_playlist)
                }
            }
            true
        }
        menu.show()
    }

    /** 选择目标自建歌单并加入；还没有歌单时提示先新建。 */
    private fun showAddToPlaylistDialog(song: Song) {
        val pls = playlistManager.playlists()
        if (pls.isEmpty()) {
            toast(R.string.no_playlist_yet)
            return
        }
        val names = pls.map { "${it.name}（${it.songIds.size}）" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.add_to_playlist)
            .setItems(names) { _, which ->
                playlistManager.addTo(pls[which].id, song.id)
                refresh()
                toast(R.string.added_to_playlist)
            }
            .show()
    }

    // ---------- 左侧栏 ----------

    private fun bindSideBar() {
        // 关于入口：切换左半屏关于面板显隐（与原作同屏分栏一致，不另起弹窗），带淡入 + 侧滑动画
        binding.btnInfo.setOnClickListener {
            closePlaylistPanel()
            if (binding.aboutPanel.visibility == View.VISIBLE) {
                fadeOut(binding.aboutPanel, dx = -panelOffset)
            } else {
                fadeIn(binding.aboutPanel, dx = -panelOffset)
            }
        }
        binding.btnPlaylists.setOnClickListener { togglePlaylistPanel() }
        binding.btnSearch.setOnClickListener { toggleSearch() }
        binding.btnMode.setOnClickListener {
            engine.cycleMode()
            toast(modeLabelRes(engine.mode))
        }
        binding.btnSleep.setOnClickListener {
            engine.cycleSleep()
            val m = engine.sleepMinutes
            if (m == null) toast(R.string.sleep_canceled)
            else toast(getString(R.string.sleep_on_fmt, m))
        }
        // 原作：无外部输出设备时 AirPlay 入口不显示
        binding.btnAirPlay.visibility = View.GONE

        updateSideBarTint()
    }

    private fun bindAboutPanel() {
        binding.switchNight.isChecked = theme.isNight
        binding.switchNight.setOnCheckedChangeListener { _, _ -> theme.toggle() }
        // 左栏圆盘与底部圆盘一致：点击播放 / 暂停
        binding.aboutDisc.setOnClickListener { engine.togglePlayPause() }
        binding.btnFeedback.setOnClickListener { openFeedback() }
        binding.btnShare.setOnClickListener { shareApp() }
        binding.btnMail.setOnClickListener { mailFeedback() }
        val onDark = getColor(R.color.hole_icon)
        listOf(binding.btnFeedback, binding.btnShare, binding.btnMail).forEach {
            it.imageTintList = android.content.res.ColorStateList.valueOf(onDark)
        }
    }

    // ---------- 歌单面板 ----------

    private fun bindPlaylistPanel() {
        binding.playlistList.layoutManager = LinearLayoutManager(this)
        playlistAdapter = PlaylistPanelAdapter { playlistId -> onPlaylistSelected(playlistId) }
        binding.playlistList.adapter = playlistAdapter
        binding.btnNewPlaylist.setOnClickListener { showNewPlaylistDialog() }
    }

    private fun togglePlaylistPanel() {
        if (binding.playlistPanel.visibility == View.VISIBLE) closePlaylistPanel() else openPlaylistPanel()
    }

    private fun openPlaylistPanel() {
        closeAboutPanel()
        refreshPlaylistPanel()
        fadeIn(binding.playlistPanel, dx = panelOffset)
    }

    private fun closePlaylistPanel() {
        if (binding.playlistPanel.visibility != View.VISIBLE) return
        fadeOut(binding.playlistPanel, dx = panelOffset)
    }

    private fun closeAboutPanel() {
        if (binding.aboutPanel.visibility != View.VISIBLE) return
        fadeOut(binding.aboutPanel, dx = -panelOffset)
    }

    private fun onPlaylistSelected(id: Long) {
        playlistManager.select(id)
        refresh()
        closePlaylistPanel()
        val name = if (id == PlaylistManager.ALL_MUSIC_ID) getString(R.string.all_music)
            else playlistManager.playlist(id)?.name.orEmpty()
        toast(name)
    }

    private fun showNewPlaylistDialog() {
        val input = EditText(this).apply {
            hint = getString(R.string.playlist_name_hint)
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.new_playlist)
            .setView(input)
            .setPositiveButton(R.string.confirm) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    toast(R.string.playlist_name_empty)
                    return@setPositiveButton
                }
                val pl = playlistManager.create(name)
                playlistManager.select(pl.id)
                refresh()
                closePlaylistPanel()
                toast(getString(R.string.playlist_created, pl.name))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 面板 / 搜索栏滑入滑出的位移量（dp 转 px）。 */
    private val panelOffset by lazy { 28f * resources.displayMetrics.density }

    /** 淡入 + 平移展开：先置可见，再从 (dx, dy) 偏移归位；两端缓动 + 硬件层保证顺滑。 */
    private fun fadeIn(view: View, dx: Float = 0f, dy: Float = 0f) {
        view.animate().cancel()
        view.visibility = View.VISIBLE
        view.alpha = 0f
        view.translationX = dx
        view.translationY = dy
        view.animate()
            .alpha(1f).translationX(0f).translationY(0f)
            .setDuration(300)
            .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
            .withLayer()
            .start()
    }

    /** 淡出 + 平移收起：动画结束后置为 GONE 并复位透明度；两端缓动 + 硬件层。 */
    private fun fadeOut(view: View, dx: Float = 0f, dy: Float = 0f) {
        view.animate().cancel()
        view.animate()
            .alpha(0f).translationX(dx).translationY(dy)
            .setDuration(240)
            .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
            .withLayer()
            .withEndAction {
                view.visibility = View.GONE
                view.alpha = 1f
            }
            .start()
    }

    private fun shareApp() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "OooPlay · 极简音乐播放器 Android 复刻")
        }
        startActivity(Intent.createChooser(intent, "分享"))
    }

    /** 意见反馈：邮件意图，主题标记为反馈。 */
    private fun openFeedback() {
        val subject = Uri.encode("OooPlay 意见反馈")
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:?subject=$subject"))
        startActivity(Intent.createChooser(intent, getString(R.string.feedback)))
    }

    /** 联系邮件：邮件意图，主题标记为联系。 */
    private fun mailFeedback() {
        val subject = Uri.encode("OooPlay 联系")
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:?subject=$subject"))
        startActivity(Intent.createChooser(intent, getString(R.string.mail)))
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
            artistFilter = null
            binding.searchInput.hint = getString(R.string.search_hint)
            refresh()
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
    /** 本次按住是否已真正进入长按 seek（用于吞掉松手后的误触点击）。 */
    private var seekActive = false

    private fun bindTransport() {
        // 短按切歌；按住不放持续快退 / 快进，松开停止。长按触发过 seek 时吞掉紧随的点击。
        binding.btnPrev.setOnClickListener { if (consumeSeekClick()) engine.prev() }
        binding.btnNext.setOnClickListener { if (consumeSeekClick()) engine.next() }
        binding.btnPrev.setOnTouchListener { v, e -> transportTouch(v, e, -SEEK_STEP_SEC) }
        binding.btnNext.setOnTouchListener { v, e -> transportTouch(v, e, SEEK_STEP_SEC) }
    }

    /** 长按 seek 已触发则消费本次点击（返回 false 不执行切歌）；短按返回 true 正常切歌。 */
    private fun consumeSeekClick(): Boolean {
        if (seekActive) {
            seekActive = false
            return false
        }
        return true
    }

    /** 按住期间周期性 seek；UP 停止（不复位标志，留给紧随的 click）；CANCEL 直接复位。 */
    private fun transportTouch(v: View, e: MotionEvent, deltaSec: Int): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                seekActive = false
                startRepeatSeek(deltaSec)
            }
            MotionEvent.ACTION_UP -> stopRepeatSeek()
            MotionEvent.ACTION_CANCEL -> {
                stopRepeatSeek()
                seekActive = false
            }
        }
        return false
    }

    private fun startRepeatSeek(deltaSec: Int) {
        stopRepeatSeek()
        val r = object : Runnable {
            override fun run() {
                seekActive = true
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
        override fun onModeChanged(mode: PlayMode) = updateSideBarTint()
        override fun onSleepChanged(minutes: Int?) {
            updateSideBarTint()
            if (minutes == null) {
                binding.tvSleepRemaining.visibility = View.GONE
                binding.btnSleep.tooltipText = getString(R.string.sleep)
            } else {
                binding.tvSleepRemaining.text = formatSleep(engine.sleepRemainingSec)
                binding.tvSleepRemaining.visibility = View.VISIBLE
            }
        }
        override fun onSleepTick(remainingSec: Int) {
            val text = formatSleep(remainingSec)
            binding.tvSleepRemaining.text = text
            binding.tvSleepRemaining.visibility = View.VISIBLE
            binding.btnSleep.tooltipText = getString(R.string.sleep_remaining, text)
        }
        override fun onQueueEnded() = toast(R.string.queue_ended)
        override fun onTrackSkipped(song: Song?) = toast(R.string.track_skipped)
    }

    /** 刷新 MediaSession 状态与通知栏控件。 */
    private fun pushNotification(progress: Int = 0, duration: Int = 0) {
        service?.notify(currentCover)
    }

    private fun updateSideBarTint() {
        if (service == null) return
        refreshModeButton()
        tint(binding.btnSleep, engine.sleepMinutes != null)
        tint(binding.btnSearch, binding.searchBar.visibility == View.VISIBLE)
    }

    /** 按当前播放模式刷新单按钮图标 / 高亮 / 提示文案。 */
    private fun refreshModeButton() {
        val iconRes = when (engine.mode) {
            PlayMode.NORMAL -> R.drawable.ic_order
            PlayMode.REPEAT_ONE -> R.drawable.ic_repeat_one
            PlayMode.SHUFFLE -> R.drawable.ic_shuffle
        }
        binding.btnMode.setImageResource(iconRes)
        binding.btnMode.tooltipText = getString(modeLabelRes(engine.mode))
        tint(binding.btnMode, engine.mode != PlayMode.NORMAL)
    }

    private fun modeLabelRes(mode: PlayMode): Int = when (mode) {
        PlayMode.NORMAL -> R.string.mode_normal
        PlayMode.REPEAT_ONE -> R.string.repeat
        PlayMode.SHUFFLE -> R.string.shuffle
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
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.baidu.com/s?wd=$q"))
        startActivity(intent)
    }

    private fun toggleSearch() {
        if (binding.searchBar.visibility == View.VISIBLE) closeSearch() else openSearch()
    }

    private fun openSearch() {
        fadeIn(binding.searchBar, dy = -panelOffset)
        binding.searchInput.requestFocus()
        updateSideBarTint()
    }

    private fun closeSearch() {
        fadeOut(binding.searchBar, dy = -panelOffset)
        hideKeyboard()
        artistFilter = null
        query = ""
        binding.searchInput.setText("")
        binding.searchInput.hint = getString(R.string.search_hint)
        refresh()
        updateSideBarTint()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(binding.searchInput.windowToken, 0)
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置返回后，若已补授权则重新加载曲库
        if (permissionDenied &&
            ContextCompat.checkSelfPermission(this, audioPermission) == PackageManager.PERMISSION_GRANTED
        ) {
            permissionDenied = false
            loadLibrary()
        }
    }

    override fun onDestroy() {
        stopRepeatSeek()
        try { unbindService(conn) } catch (_: IllegalArgumentException) { }
        service = null
        super.onDestroy()
    }

    companion object {
        private const val SEEK_STEP_SEC = 10
        private const val REPEAT_INITIAL_MS = 400L
        private const val REPEAT_INTERVAL_MS = 300L
        private const val MENU_ADD = 1
        private const val MENU_REMOVE = 2
    }
}
