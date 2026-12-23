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
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.yintop.oooplay.R
import com.yintop.oooplay.data.PlaylistManager
import com.yintop.oooplay.data.SongRepository
import com.yintop.oooplay.databinding.ActivityMainBinding
import com.yintop.oooplay.databinding.RowPlaylistBinding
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

    /** 待撤销的置顶 / 置底快照：歌曲、移动前原索引、置底前是否为当前播放曲、是否置底。 */
    private class UndoAction(
        val song: Song,
        val originalIndex: Int,
        val wasCurrent: Boolean,
        val movedToBottom: Boolean,
    )

    private val undoHandler = Handler(Looper.getMainLooper())
    private var undoAction: UndoAction? = null
    private val undoBarDismiss = Runnable { hideUndoBar() }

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

        // 返回键：关于页 / 歌单页展开时，整页向左平移关闭；否则交给系统默认行为
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    aboutOpen -> closeAboutPanel()
                    playlistViewOpen -> closePlaylistView()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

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

    /** 当前歌单 + 搜索 / 演唱者筛选后的可见列表。全部音乐时不过滤；自建歌单即使为空也按空列表过滤。 */
    private fun visibleSongs(): List<Song> {
        val base = repo.filtered(query, artistFilter)
        if (playlistManager.currentId == PlaylistManager.ALL_MUSIC_ID) return base
        val ids = playlistManager.currentSongIds()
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

    // ---------- 撤销提示条 ----------

    /** 底部弹出撤销条：左侧提示文案，右侧「撤销」；约 4 秒后自动收起。 */
    private fun showUndoBar(messageRes: Int, action: UndoAction) {
        undoAction = action
        undoHandler.removeCallbacks(undoBarDismiss)
        binding.undoMessage.setText(messageRes)
        binding.undoAction.setOnClickListener { onUndoClicked() }

        val bar = binding.undoBar
        bar.animate().cancel()
        bar.visibility = View.VISIBLE
        val slide = 24f * resources.displayMetrics.density
        bar.alpha = 0f
        bar.translationY = slide
        bar.animate()
            .alpha(1f).translationY(0f)
            .setDuration(250)
            .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
            .withLayer()
            .start()
        undoHandler.postDelayed(undoBarDismiss, 4000)
    }

    /** 收起撤销条并复位透明度 / 位移。 */
    private fun hideUndoBar() {
        undoHandler.removeCallbacks(undoBarDismiss)
        val bar = binding.undoBar
        if (bar.visibility != View.VISIBLE) return
        bar.animate().cancel()
        val slide = 24f * resources.displayMetrics.density
        bar.animate()
            .alpha(0f).translationY(slide)
            .setDuration(200)
            .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
            .withLayer()
            .withEndAction {
                bar.visibility = View.GONE
                bar.alpha = 1f
                bar.translationY = 0f
            }
            .start()
        undoAction = null
    }

    /** 点击「撤销」：恢复移动前的排序；置底且原为当前曲则回退播放该曲。 */
    private fun onUndoClicked() {
        val action = undoAction ?: return
        undoHandler.removeCallbacks(undoBarDismiss)
        repo.restoreToIndex(action.song, action.originalIndex)
        if (action.movedToBottom && action.wasCurrent) {
            engine.play(action.song)
        }
        refresh()
        hideUndoBar()
    }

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
            val orig = repo.songs.indexOfFirst { it.id == song.id }
            if (orig <= 0) return // 本就在顶部或不存在，无需撤销
            repo.moveToTop(song)
            refresh()
            showUndoBar(
                R.string.snack_pinned_top,
                UndoAction(song, orig, wasCurrent = false, movedToBottom = false)
            )
        }

        override fun onSwipeBottom(song: Song) {
            // 右滑降级：置底；正在播放则停止并切到下一首（规则 1）
            val orig = repo.songs.indexOfFirst { it.id == song.id }
            if (orig < 0 || orig == repo.songs.lastIndex) return
            val isCurrent = song.id == engine.current?.id
            repo.moveToBottom(song)
            refresh()
            if (isCurrent) engine.next()
            showUndoBar(
                R.string.snack_pinned_bottom,
                UndoAction(song, orig, wasCurrent = isCurrent, movedToBottom = true)
            )
        }

        override fun onSongLongClick(song: Song, anchor: View) = showSongMenu(song, anchor)
    }

    /** 长按歌曲行：添加到歌单，或从当前自建歌单移除。 */
    private fun showSongMenu(song: Song, anchor: View) {
        // 5 参构造：第 4 位为主题 attr 槽（传 0），第 5 位才是弹窗样式资源
        val menu = PopupMenu(this, anchor, GravityCompat.START, 0, R.style.OooPlayPopup)
        menu.menu.add(0, MENU_ADD, 0, R.string.add_to_playlist)
        val inCurrent = playlistManager.currentId != PlaylistManager.ALL_MUSIC_ID &&
            playlistManager.playlist(playlistManager.currentId)
                ?.songIds?.contains(song.id) == true
        if (inCurrent) menu.menu.add(0, MENU_REMOVE, 1, R.string.remove_from_playlist)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_ADD -> {
                    menu.dismiss()
                    showAddToPlaylistDialog(song)
                }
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

    /** 选择目标自建歌单并加入：屏幕居中弹框；还没有歌单时提示先新建。 */
    private fun showAddToPlaylistDialog(song: Song) {
        val pls = playlistManager.playlists()
        if (pls.isEmpty()) {
            toast(R.string.no_playlist_yet)
            return
        }

        val dialog = android.app.Dialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_to_playlist, null)
        val container = view.findViewById<LinearLayout>(R.id.playlistContainer)

        pls.forEach { pl ->
            val row = RowPlaylistBinding.inflate(LayoutInflater.from(this), container, false)
            row.plName.text = pl.name
            row.plCount.text = getString(R.string.playlist_count, pl.songIds.size)
            row.root.setOnClickListener {
                playlistManager.addTo(pl.id, song.id)
                refresh()
                toast(R.string.added_to_playlist)
                dialog.dismiss()
            }
            container.addView(row.root)
        }

        view.findViewById<TextView>(R.id.btnCancel).setOnClickListener { dialog.dismiss() }
        dialog.setContentView(view)

        val window = dialog.window
        window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        window?.setGravity(android.view.Gravity.CENTER)
        val lp = window?.attributes
        lp?.width = (320f * resources.displayMetrics.density).toInt()
        lp?.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT
        lp?.dimAmount = 0.5f
        window?.attributes = lp

        dialog.show()
    }

    // ---------- 左侧栏 ----------

    private fun bindSideBar() {
        // 关于入口：左栏页面逐帧推入，主页与竖排菜单被挤压右移；再次点击跟随左移归位
        binding.btnInfo.setOnClickListener {
            if (aboutOpen) closeAboutPanel() else openAboutPanel()
        }
        binding.btnPlaylists.setOnClickListener { togglePlaylistView() }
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

    private fun togglePlaylistView() {
        if (playlistViewOpen) closePlaylistView() else openPlaylistView()
    }

    private fun openPlaylistView() {
        closeAboutPanel(animated = false)
        refreshPlaylistPanel()
        playlistViewOpen = true
        swapListView(showPlaylist = true)
    }

    private fun closePlaylistView() {
        if (!playlistViewOpen) return
        playlistViewOpen = false
        swapListView(showPlaylist = false)
    }

    /** 歌曲视图 / 歌单视图切换：旧视图淡出滑出、新视图淡入滑入，带切换动画。 */
    private fun swapListView(showPlaylist: Boolean) {
        val from = if (showPlaylist) binding.songView else binding.playlistView
        val to = if (showPlaylist) binding.playlistView else binding.songView
        if (to.visibility == View.VISIBLE) return
        val slide = 24f * resources.displayMetrics.density
        to.visibility = View.VISIBLE
        to.alpha = 0f
        to.translationX = if (showPlaylist) slide else -slide
        to.animate()
            .alpha(1f).translationX(0f)
            .setDuration(220)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withLayer()
            .start()
        from.animate()
            .alpha(0f)
            .setDuration(180)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction {
                from.visibility = View.GONE
                from.alpha = 1f
                from.translationX = 0f
            }
            .start()
    }

    /** 打开关于页：左栏逐帧变宽把主页与竖排菜单向右推出。 */
    private fun openAboutPanel() {
        closePlaylistView()
        aboutOpen = true
        pushPanel(binding.aboutPanel, open = true)
    }

    /** 关闭关于页：左栏逐帧变窄，主页与竖排菜单跟随向左归位。 */
    private fun closeAboutPanel(animated: Boolean = true) {
        if (!aboutOpen) return
        aboutOpen = false
        if (animated) {
            pushPanel(binding.aboutPanel, open = false)
        } else {
            forceHidePanel(binding.aboutPanel)
        }
    }

    private fun onPlaylistSelected(id: Long) {
        playlistManager.select(id)
        refresh()
        closePlaylistView()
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
            .setTitle(R.string.new_playlist_title)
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
                closePlaylistView()
                toast(getString(R.string.playlist_created, pl.name))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 关于 / 歌单页的逻辑展开状态：以状态判断开合，动画途中再次点击可直接反向。 */
    private var aboutOpen = false
    private var playlistViewOpen = false

    /** 滑入动画的时长（ms）。 */
    private val slideInDuration = 320L

    /** 滑出动画的时长（ms）。 */
    private val slideOutDuration = 280L

    /**
     * XML 中左栏与主页栏的权重，用于换算展开后左栏应占的宽度。
     * 动画期间两个子 View 改用像素宽度（weight 置 0），结束后恢复权重布局，因此权重只读取一次。
     */
    private var panelWeight = 1f
    private var mainWeight = 1.15f
    private var weightsCaptured = false

    /** 当前推挤进度：0 完全收起，1 完全展开；动画途中反向时以此为起点连续过渡。 */
    private var pushProgress = 0f
    private var pushAnim: ValueAnimator? = null

    private fun captureWeights() {
        if (weightsCaptured) return
        panelWeight = (binding.aboutPanel.layoutParams as LinearLayout.LayoutParams).weight
        mainWeight = (binding.mainLayer.layoutParams as LinearLayout.LayoutParams).weight
        weightsCaptured = true
    }

    /** 展开后左栏页面应占的宽度（px）。 */
    private fun panelFullWidth(): Float {
        val row = binding.mainLayer.parent as LinearLayout
        val total = if (row.width > 0) row.width.toFloat()
            else resources.displayMetrics.widthPixels.toFloat()
        return total * panelWeight / (panelWeight + mainWeight)
    }

    /**
     * 按进度写入左右两栏的实际宽度：左栏逐帧变宽、主页逐帧变窄，
     * 竖排菜单随主页一起向右移动，观感即"被关于页推着走"；关闭时同速反向归位。
     */
    private fun applyPush(panel: View, progress: Float) {
        val row = panel.parent as LinearLayout
        val total = row.width
        if (total <= 0) return
        val full = panelFullWidth()
        val panelW = (full * progress).toInt().coerceIn(0, full.toInt())
        // 取整后宽度未变的帧直接跳过，避免无谓的整树重排
        if (panelW == lastPushWidth) return
        lastPushWidth = panelW
        (panel.layoutParams as LinearLayout.LayoutParams).apply {
            width = panelW
            weight = 0f
        }
        (binding.mainLayer.layoutParams as LinearLayout.LayoutParams).apply {
            width = (total - panelW).coerceAtLeast(1)
            weight = 0f
        }
        contentOf(panel)?.let { content ->
            if (content.width != full.toInt()) {
                content.layoutParams = content.layoutParams.apply { width = full.toInt() }
            }
            content.translationX = (panelW - full).toFloat()
        }
        row.requestLayout()
    }

    /** 上一帧已生效的左栏宽度，用于跳过宽度无变化的冗余帧。 */
    private var lastPushWidth = -1

    /** 取页面容器内的内容层（首个子 View）。 */
    private fun contentOf(panel: View): View? = (panel as? LinearLayout)?.getChildAt(0)
        ?: (panel as? FrameLayout)?.getChildAt(0)

    /** 动画收尾：完全展开则恢复权重布局；完全收起则置回隐藏并复位。 */
    private fun finishPush(panel: View, opened: Boolean) {
        if (opened) {
            pushProgress = 1f
        } else {
            pushProgress = 0f
            panel.visibility = View.GONE
        }
        panel.translationX = 0f
        (panel.layoutParams as LinearLayout.LayoutParams).apply {
            width = 0
            weight = panelWeight
        }
        (binding.mainLayer.layoutParams as LinearLayout.LayoutParams).apply {
            width = 0
            weight = mainWeight
        }
        // 内容层交还给权重布局自适应，恢复满宽且不偏移
        contentOf(panel)?.let { content ->
            content.layoutParams = content.layoutParams.apply { width = FrameLayout.LayoutParams.MATCH_PARENT }
            content.translationX = 0f
        }
        panel.requestLayout()
    }

    /** 逐帧推挤开合：宽度重排与位移在同一帧完成，中途点击可从当前进度连续反向。 */
    private fun pushPanel(panel: View, open: Boolean) {
        captureWeights()
        // 先摘掉句柄再取消，避免上一次动画的收尾回调覆盖本次目标状态
        pushAnim?.let {
            pushAnim = null
            it.cancel()
        }
        lastPushWidth = -1
        if (open && panel.visibility != View.VISIBLE) {
            // 置为可见前先锁定为收起宽度，避免首帧出现一闪的满宽画面
            val total = (panel.parent as LinearLayout).width
            (panel.layoutParams as LinearLayout.LayoutParams).apply {
                width = 0
                weight = 0f
            }
            (binding.mainLayer.layoutParams as LinearLayout.LayoutParams).apply {
                width = total
                weight = 0f
            }
            panel.visibility = View.VISIBLE
            pushProgress = 0f
        }
        val to = if (open) 1f else 0f
        val span = Math.abs(to - pushProgress)
        if (span < 0.001f) {
            finishPush(panel, open)
            return
        }
        val anim = ValueAnimator.ofFloat(pushProgress, to)
        anim.duration = ((if (open) slideInDuration else slideOutDuration) * span)
            .toLong().coerceAtLeast(90L)
        anim.interpolator = if (open) android.view.animation.DecelerateInterpolator()
            else android.view.animation.AccelerateInterpolator()
        anim.addUpdateListener {
            pushProgress = it.animatedValue as Float
            applyPush(panel, pushProgress)
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (pushAnim !== animation) return
                pushAnim = null
                finishPush(panel, to > 0.5f)
            }
        })
        pushAnim = anim
        anim.start()
    }

    /** 立即收起页面：取消动画，恢复权重布局并置回隐藏，不产生中间帧。 */
    private fun forceHidePanel(view: View) {
        pushAnim?.let {
            pushAnim = null
            it.cancel()
        }
        finishPush(view, opened = false)
    }

    // ---------- 搜索条抽屉 ----------

    /** 搜索条是否展开。 */
    private var searchOpen = false

    /** 当前抽屉展开进度：0 完全收起，1 完全拉出；中途反向时以此为起点连续过渡。 */
    private var searchProgress = 0f
    private var searchAnim: ValueAnimator? = null
    private var lastSearchHeight = -1

    /** 抽屉完全拉出后再聚焦输入框，避免输入法动画与抽屉动画同帧叠加造成掉帧。 */
    private var searchFocusPending = false

    /** 抽屉完全拉出时的外壳高度（搜索条高度加上下外边距）。 */
    private fun searchFullHeight(): Int {
        val bar = binding.searchBar
        val lp = bar.layoutParams as FrameLayout.LayoutParams
        val h = bar.measuredHeight + lp.topMargin + lp.bottomMargin
        return if (h > 0) h else (64f * resources.displayMetrics.density).toInt()
    }

    /** 逐帧写入外壳高度并让搜索条同步位移：列表被连续向下挤压，观感为整条从上方拉出。 */
    private fun applySearchDrawer(progress: Float) {
        val full = searchFullHeight()
        val h = (full * progress).toInt().coerceIn(0, full)
        // 取整后高度未变的帧直接跳过，避免无谓的整树重排
        if (h == lastSearchHeight) return
        lastSearchHeight = h
        (binding.searchDrawer.layoutParams as LinearLayout.LayoutParams).height = h
        binding.searchBar.translationY = (h - full).toFloat()
        binding.searchDrawer.requestLayout()
    }

    /** 抽屉收尾：展开则交回自适应高度，收起则锁 0 高并置为隐藏。 */
    private fun finishSearchDrawer(opened: Boolean) {
        val drawer = binding.searchDrawer
        val lp = drawer.layoutParams as LinearLayout.LayoutParams
        if (opened) {
            searchOpen = true
            searchProgress = 1f
            lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
            binding.searchBar.translationY = 0f
            if (searchFocusPending) {
                searchFocusPending = false
                drawer.post { binding.searchInput.requestFocus() }
            }
        } else {
            searchOpen = false
            searchProgress = 0f
            lp.height = 0
            binding.searchBar.translationY = 0f
            drawer.visibility = View.GONE
        }
        drawer.layoutParams = lp
        // 动画收尾后按抽屉可见性刷新侧边栏高亮，避免收起后搜索图标残留橙色
        updateSideBarTint()
    }

    /** 逐帧推拉开合：高度挤压与位移在同一帧完成，中途点击可从当前进度连续反向。 */
    private fun animateSearchDrawer(open: Boolean) {
        val drawer = binding.searchDrawer
        searchAnim?.let {
            searchAnim = null
            it.cancel()
        }
        lastSearchHeight = -1
        if (open && drawer.visibility != View.VISIBLE) {
            // 置为可见前先锁 0 高，避免首帧出现一闪的满高画面
            (drawer.layoutParams as LinearLayout.LayoutParams).height = 0
            binding.searchBar.translationY = -searchFullHeight().toFloat()
            searchProgress = 0f
            drawer.visibility = View.VISIBLE
        }
        val to = if (open) 1f else 0f
        val span = Math.abs(to - searchProgress)
        if (span < 0.001f) {
            finishSearchDrawer(open)
            return
        }
        val anim = ValueAnimator.ofFloat(searchProgress, to)
        anim.duration = ((if (open) slideInDuration else slideOutDuration) * span)
            .toLong().coerceAtLeast(90L)
        anim.interpolator = if (open) android.view.animation.DecelerateInterpolator()
            else android.view.animation.AccelerateInterpolator()
        anim.addUpdateListener {
            searchProgress = it.animatedValue as Float
            applySearchDrawer(searchProgress)
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (searchAnim !== animation) return
                searchAnim = null
                finishSearchDrawer(to > 0.5f)
            }
        })
        searchAnim = anim
        anim.start()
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
            // 搜索框无内容时再次点叉号：模拟点按左侧菜单的搜索按钮，收起搜索抽屉
            if (binding.searchInput.text.isNullOrEmpty()) {
                binding.btnSearch.performClick()
                return@setOnClickListener
            }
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
        tint(binding.btnSearch, binding.searchDrawer.visibility == View.VISIBLE)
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
        if (searchOpen) closeSearch() else openSearch()
    }

    private fun openSearch() {
        searchFocusPending = true
        animateSearchDrawer(true)
        updateSideBarTint()
    }

    private fun closeSearch() {
        searchFocusPending = false
        animateSearchDrawer(false)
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
        undoHandler.removeCallbacks(undoBarDismiss)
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
