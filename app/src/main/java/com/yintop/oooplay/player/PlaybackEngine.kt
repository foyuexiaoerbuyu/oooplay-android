package com.yintop.oooplay.player

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.yintop.oooplay.data.SongRepository
import com.yintop.oooplay.model.Song
import kotlin.random.Random

/**
 * 播放引擎：真实出声播放（[MediaPlayer]）。
 *
 * 复刻原作的切歌规则：
 * - 单曲循环优先于随机（规则 8）；
 * - 歌曲最后 25 秒内按上一首 → 重播当前（规则 6）；
 * - 切歌后 5 秒内按上一首 → 回到原歌曲并从断点续播（规则 5）；
 * - 随机播放排除曲库尾部若干首（交给 [SongRepository.shuffleCandidates]）；
 * - 播放队列锚点独立于展示列表：左滑置顶 / 右滑置底改动的是展示顺序，
 *   正在播放的歌曲播完后仍衔接队列里紧随其后的那一首（规则 1）。
 *
 * 内置兜底示例曲库没有真实音频文件（audioUri 为 null），此时退化为模拟进度推进，
 * 便于在空设备上演示交互；设备本地音乐走 MediaPlayer 真实播放。
 */
enum class PlayMode { NORMAL, REPEAT_ONE, SHUFFLE }

class PlaybackEngine(
    private val context: Context,
    private val repo: SongRepository,
) {
    interface Listener {
        fun onSongChanged(song: Song?) {}
        fun onPlayStateChanged(isPlaying: Boolean) {}
        fun onProgressChanged(progressSec: Int, durationSec: Int) {}
        fun onModeChanged(mode: PlayMode) {}
        fun onSleepChanged(minutes: Int?) {}
        /** 定时关闭倒计时每秒回调剩余秒数。 */
        fun onSleepTick(remainingSec: Int) {}
        /** 顺序播放到列表末尾并停止。 */
        fun onQueueEnded() {}
        /** 曲目解码失败被自动跳过。 */
        fun onTrackSkipped(song: Song?) {}
    }

    private val listeners = mutableListOf<Listener>()
    private val handler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var mediaPlayer: MediaPlayer? = null
    private var focusGranted = false
    private var transientPaused = false

    var current: Song? = null
        private set
    var isPlaying = false
        private set
    var progressSec = 0
        private set
    var durationSec = 0
        private set

    var mode: PlayMode = PlayMode.NORMAL
        private set
    var sleepMinutes: Int? = null
        private set

    /** 定时关闭触发时刻（elapsedRealtime 毫秒）。 */
    private var sleepEndAtMs = 0L
    private var sleepTickRunnable: Runnable? = null

    /** 定时关闭剩余秒数；未开启时为 0。 */
    val sleepRemainingSec: Int
        get() = if (sleepMinutes == null) 0
        else ((sleepEndAtMs - android.os.SystemClock.elapsedRealtime()) / 1000)
            .coerceAtLeast(0).toInt()

    /** 当前曲目是否退化为模拟推进（无真实音频 Uri 或 MediaPlayer 出错）。 */
    private var useMock = false
    /** 切歌/回退时需要在 prepare 完成后定位到的位置（毫秒）。 */
    private var pendingSeekMs = 0L

    /** 近期播放历史（id），随机时排除，避免连续重复。 */
    private val recentIds = mutableListOf<Long>()

    /** 最近一次手动切歌前的断点，用于 5 秒内误操作回退。 */
    private var undo: UndoEntry? = null
    private var lastManualSwitchMs = 0L

    /** 音频焦点变更：长时间丢失暂停并释放；短暂丢失（来电）挂起后可恢复；可闪避时降低音量。 */
    private val focusListener = AudioManager.OnAudioFocusChangeListener { focus ->
        when (focus) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                abandonFocus()
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                transientPaused = isPlaying
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                mediaPlayer?.setVolume(DUCK_VOLUME, DUCK_VOLUME)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                mediaPlayer?.setVolume(1f, 1f)
                if (transientPaused) {
                    transientPaused = false
                    start()
                }
            }
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isPlaying) return
            if (useMock) {
                progressSec++
                val dur = current?.durationSec ?: 0
                emitProgress(progressSec, dur)
                if (progressSec >= dur) {
                    onTrackEnded()
                    return
                }
            } else {
                val mp = mediaPlayer
                if (mp != null) {
                    progressSec = mp.currentPosition / 1000
                    durationSec = (mp.duration / 1000).coerceAtLeast(1)
                    emitProgress(progressSec, durationSec)
                }
            }
            handler.postDelayed(this, POLL_MS)
        }
    }

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    fun play(song: Song, fromUser: Boolean = true) {
        if (fromUser) recordUndoIfNeeded()
        startSong(song, fromUser = fromUser, positionSec = 0)
    }

    fun togglePlayPause() {
        if (current == null) {
            repo.songs.firstOrNull()?.let { play(it) }
            return
        }
        if (isPlaying) pause() else start()
    }

    fun start() {
        if (current == null) return
        if (!useMock) requestFocus()
        isPlaying = true
        if (useMock) {
            handler.removeCallbacks(pollRunnable)
            handler.postDelayed(pollRunnable, TICK_MS)
        } else {
            mediaPlayer?.start()
        }
        emitState()
    }

    fun pause() {
        isPlaying = false
        if (!useMock) mediaPlayer?.pause()
        abandonFocus()
        handler.removeCallbacks(pollRunnable)
        emitState()
    }

    /** 手动下一首。 */
    fun next() {
        recordUndoIfNeeded()
        when (mode) {
            PlayMode.REPEAT_ONE -> replayCurrent()
            PlayMode.SHUFFLE -> pickShuffle()
            PlayMode.NORMAL -> step(forward = true)
        }
        lastManualSwitchMs = System.currentTimeMillis()
    }

    /** 手动上一首，按原作规则判定。 */
    fun prev() {
        // 规则 5：5 秒内误操作，优先回到原歌曲并从断点续播。
        val u = undo
        if (u != null && System.currentTimeMillis() - lastManualSwitchMs <= UNDO_WINDOW_MS) {
            val song = repo.byId(u.songId)
            if (song != null) {
                undo = null
                startSong(song, fromUser = true, positionSec = u.positionSec)
                return
            }
        }
        // 规则 6：停留较久、最后 25 秒内按上一首 → 重播当前。
        val dur = current?.durationSec ?: 0
        if (dur - progressSec <= REPLAY_WINDOW_SEC && current != null) {
            replayCurrent()
            return
        }
        step(forward = false)
        lastManualSwitchMs = System.currentTimeMillis()
    }

    /** 长按快进 / 快退。真实模式进度交给轮询对齐，避免手动改值造成短暂回跳。 */
    fun seekBy(deltaSec: Int) {
        val dur = current?.durationSec ?: return
        val target = (progressSec + deltaSec).coerceIn(0, dur)
        if (useMock) {
            progressSec = target
        } else {
            mediaPlayer?.seekTo(target * 1000)
        }
        emitProgress(target, dur)
    }

    /** 模式循环：顺序 → 单曲循环 → 随机 → 顺序。 */
    fun cycleMode() {
        mode = when (mode) {
            PlayMode.NORMAL -> PlayMode.REPEAT_ONE
            PlayMode.REPEAT_ONE -> PlayMode.SHUFFLE
            PlayMode.SHUFFLE -> PlayMode.NORMAL
        }
        listeners.forEach { it.onModeChanged(mode) }
    }

    /** 定时关闭循环：关闭 → 30 → 45 → 60 → 关闭。 */
    fun cycleSleep() {
        val next = when (sleepMinutes) {
            null -> SLEEP_OPTIONS[0]
            SLEEP_OPTIONS[0] -> SLEEP_OPTIONS[1]
            SLEEP_OPTIONS[1] -> SLEEP_OPTIONS[2]
            else -> null
        }
        applySleep(next)
        listeners.forEach { it.onSleepChanged(sleepMinutes) }
    }

    private fun applySleep(minutes: Int?) {
        clearSleep()
        sleepMinutes = minutes ?: return
        sleepEndAtMs = android.os.SystemClock.elapsedRealtime() + minutes * 60_000L
        val r = object : Runnable {
            override fun run() {
                val remaining = sleepRemainingSec
                if (remaining <= 0) {
                    onSleepTimeout()
                    return
                }
                listeners.forEach { it.onSleepTick(remaining) }
                handler.postDelayed(this, SLEEP_TICK_MS)
            }
        }
        sleepTickRunnable = r
        handler.postDelayed(r, SLEEP_TICK_MS)
    }

    private fun onSleepTimeout() {
        clearSleep()
        pause()
        listeners.forEach { it.onSleepChanged(null) }
    }

    fun release() {
        handler.removeCallbacks(pollRunnable)
        clearSleep()
        abandonFocus()
        releasePlayer()
        listeners.clear()
    }

    private fun requestFocus() {
        val res = audioManager.requestAudioFocus(
            focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN
        )
        focusGranted = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        if (focusGranted) audioManager.abandonAudioFocus(focusListener)
        focusGranted = false
        transientPaused = false
    }

    private fun onTrackEnded() {
        when (mode) {
            PlayMode.REPEAT_ONE -> replayCurrent()          // 规则 8：单曲循环优先
            PlayMode.SHUFFLE -> pickShuffle()
            PlayMode.NORMAL -> step(forward = true, auto = true)
        }
    }

    /** 解码失败：跳过当前坏曲，单曲模式下也不再重播坏曲。 */
    private fun onPlayerError() {
        val bad = current
        listeners.forEach { it.onTrackSkipped(bad) }
        when (mode) {
            PlayMode.SHUFFLE -> pickShuffle()
            else -> step(forward = true, auto = true)
        }
    }

    private fun step(forward: Boolean, auto: Boolean = false) {
        val list = repo.songs
        if (list.isEmpty()) return
        val idx = list.indexOfFirst { it.id == current?.id }
        val target = when {
            idx < 0 -> if (forward) 0 else list.lastIndex
            else -> if (forward) idx + 1 else idx - 1
        }
        if (target !in list.indices) {
            if (forward) {
                pause()
                listeners.forEach { it.onQueueEnded() }
            } else {
                replayCurrent()
            }
            return
        }
        val song = list[target]
        startSong(song, fromUser = false, positionSec = 0)
        if (!auto) recordUndoIfNeeded()
    }

    private fun replayCurrent() {
        current ?: return
        startSong(current!!, fromUser = false, positionSec = 0)
    }

    private fun pickShuffle() {
        var candidates = repo.shuffleCandidates().map { it.id }.toMutableList()
        candidates.remove(current?.id)
        candidates.removeAll(recentIds)
        if (candidates.isEmpty()) {
            // 历史排除后无候选：清空历史再从全量候选里选
            recentIds.clear()
            candidates = repo.shuffleCandidates().map { it.id }.toMutableList()
            candidates.remove(current?.id)
        }
        if (candidates.isEmpty()) { step(forward = true, auto = true); return }
        val id = candidates[Random.nextInt(candidates.size)]
        val song = repo.byId(id) ?: return
        startSong(song, fromUser = false, positionSec = 0)
    }

    /** 装载并播放指定歌曲，可从 [positionSec] 处续播。 */
    private fun startSong(song: Song, fromUser: Boolean, positionSec: Int) {
        current = song
        pushRecent(song.id)
        progressSec = positionSec
        durationSec = song.durationSec
        pendingSeekMs = positionSec.toLong() * 1000L
        useMock = song.audioUri == null

        releasePlayer()

        if (!useMock) {
            try {
                val mp = MediaPlayer()
                mp.setDataSource(context, Uri.parse(song.audioUri))
                mp.setOnPreparedListener { prepared ->
                    if (pendingSeekMs > 0) prepared.seekTo(pendingSeekMs.toInt())
                    prepared.start()
                    isPlaying = true
                    emitState()
                    schedulePoll()
                }
                mp.setOnCompletionListener { onTrackEnded() }
                mp.setOnErrorListener { _, _, _ ->
                    onPlayerError()
                    true
                }
                mp.prepareAsync()
                mediaPlayer = mp
            } catch (e: Exception) {
                releasePlayer()
                useMock = true
            }
        }

        if (useMock) startMock()
        if (fromUser) lastManualSwitchMs = System.currentTimeMillis()

        listeners.forEach { it.onSongChanged(song) }
        emitProgress(progressSec, durationSec)
    }

    private fun startMock() {
        isPlaying = true
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(pollRunnable, TICK_MS)
    }

    private fun schedulePoll() {
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(pollRunnable, POLL_MS)
    }

    private fun recordUndoIfNeeded() {
        val c = current ?: return
        undo = UndoEntry(c.id, progressSec)
    }

    private fun pushRecent(id: Long) {
        recentIds.remove(id)
        recentIds.add(id)
        if (recentIds.size > RECENT_LIMIT) recentIds.removeAt(0)
    }

    private fun releasePlayer() {
        mediaPlayer?.release()
        mediaPlayer = null
    }

    private fun clearSleep() {
        sleepTickRunnable?.let { handler.removeCallbacks(it) }
        sleepTickRunnable = null
        sleepEndAtMs = 0
        sleepMinutes = null
    }

    private fun emitState() {
        listeners.forEach { it.onPlayStateChanged(isPlaying) }
    }

    private fun emitProgress(progress: Int, duration: Int) {
        listeners.forEach { it.onProgressChanged(progress, duration) }
    }

    private data class UndoEntry(val songId: Long, val positionSec: Int)

    companion object {
        private const val POLL_MS = 500L
        private const val TICK_MS = 1000L
        private const val UNDO_WINDOW_MS = 5_000L      // 规则 5：5 秒内误操作回退
        private const val REPLAY_WINDOW_SEC = 25        // 规则 6：最后 25 秒重播当前
        private const val DUCK_VOLUME = 0.2f            // 可闪避时的压低音量
        private const val RECENT_LIMIT = 8              // 随机排除的近期历史条数
        private val SLEEP_OPTIONS = listOf(30, 45, 60) // 定时关闭档位（分钟）
        private const val SLEEP_TICK_MS = 1_000L       // 倒计时刷新间隔
    }
}
