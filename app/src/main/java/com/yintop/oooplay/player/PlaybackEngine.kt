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
class PlaybackEngine(
    private val context: Context,
    private val repo: SongRepository,
) {
    interface Listener {
        fun onSongChanged(song: Song?) {}
        fun onPlayStateChanged(isPlaying: Boolean) {}
        fun onProgressChanged(progressSec: Int, durationSec: Int) {}
        fun onShuffleChanged(on: Boolean) {}
        fun onRepeatChanged(on: Boolean) {}
        fun onSleepChanged(minutes: Int?) {}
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

    var shuffle = false
        private set
    var repeatOne = false
        private set
    var sleepMinutes: Int? = null
        private set

    /** 当前曲目是否退化为模拟推进（无真实音频 Uri 或 MediaPlayer 出错）。 */
    private var useMock = false
    /** 切歌/回退时需要在 prepare 完成后定位到的位置（毫秒）。 */
    private var pendingSeekMs = 0L

    /** 播放队列快照（id 顺序），独立于展示列表的重排。 */
    private var queueIds: List<Long> = emptyList()
    private var queueIndex = -1

    /** 最近一次手动切歌前的断点，用于 5 秒内误操作回退。 */
    private var undo: UndoEntry? = null
    private var lastManualSwitchMs = 0L

    private var sleepRunnable: Runnable? = null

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

    /** 以当前全量列表建立播放队列快照。 */
    private fun rebuildQueue() {
        queueIds = repo.songs.map { it.id }
        queueIndex = queueIds.indexOf(current?.id ?: -1)
    }

    fun play(song: Song, fromUser: Boolean = true) {
        if (fromUser) recordUndoIfNeeded()
        rebuildQueue()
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
        when {
            repeatOne -> replayCurrent()
            shuffle -> pickShuffle()
            else -> step(forward = true)
        }
        lastManualSwitchMs = System.currentTimeMillis()
    }

    /** 手动上一首，按原作规则判定。 */
    fun prev() {
        val dur = current?.durationSec ?: 0
        // 规则 6：最后 25 秒内按上一首 → 重播当前。
        if (dur - progressSec <= REPLAY_WINDOW_SEC && current != null) {
            replayCurrent()
            return
        }
        // 规则 5：5 秒内误操作，回到原歌曲并从断点续播。
        val u = undo
        if (u != null && System.currentTimeMillis() - lastManualSwitchMs <= UNDO_WINDOW_MS) {
            val song = repo.byId(u.songId)
            if (song != null) {
                undo = null
                rebuildQueue()
                startSong(song, fromUser = true, positionSec = u.positionSec)
                return
            }
        }
        step(forward = false)
        lastManualSwitchMs = System.currentTimeMillis()
    }

    /** 长按快进 / 快退。 */
    fun seekBy(deltaSec: Int) {
        val dur = current?.durationSec ?: return
        val target = (progressSec + deltaSec).coerceIn(0, dur)
        progressSec = target
        if (!useMock) mediaPlayer?.seekTo(target * 1000)
        emitProgress(target, dur)
    }

    fun toggleShuffle() {
        shuffle = !shuffle
        listeners.forEach { it.onShuffleChanged(shuffle) }
    }

    fun toggleRepeat() {
        repeatOne = !repeatOne
        listeners.forEach { it.onRepeatChanged(repeatOne) }
    }

    /** 定时关闭：关 → 30 分钟 → 60 分钟 → 关。 */
    fun cycleSleep() {
        clearSleep()
        sleepMinutes = when (sleepMinutes) {
            null -> 30
            30 -> 60
            else -> null
        }
        sleepMinutes?.let { minutes ->
            val r = Runnable { pause() }
            sleepRunnable = r
            handler.postDelayed(r, minutes * 60_000L)
        }
        listeners.forEach { it.onSleepChanged(sleepMinutes) }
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
        when {
            repeatOne -> replayCurrent()          // 规则 8：单曲循环优先
            shuffle -> pickShuffle()
            else -> step(forward = true, auto = true)
        }
    }

    private fun step(forward: Boolean, auto: Boolean = false) {
        if (queueIds.isEmpty()) rebuildQueue()
        val target = if (forward) queueIndex + 1 else queueIndex - 1
        if (target < 0 || target > queueIds.lastIndex) {
            if (forward) { pause(); return }
            replayCurrent()
            return
        }
        queueIndex = target
        val song = repo.byId(queueIds[queueIndex]) ?: return
        startSong(song, fromUser = false, positionSec = 0)
        if (!auto) recordUndoIfNeeded()
    }

    private fun replayCurrent() {
        current ?: return
        startSong(current!!, fromUser = false, positionSec = 0)
    }

    private fun pickShuffle() {
        val candidates = repo.shuffleCandidates().map { it.id }.toMutableList()
        candidates.remove(current?.id)
        if (candidates.isEmpty()) { replayCurrent(); return }
        val id = candidates[Random.nextInt(candidates.size)]
        val song = repo.byId(id) ?: return
        rebuildQueue()
        startSong(song, fromUser = false, positionSec = 0)
    }

    /** 装载并播放指定歌曲，可从 [positionSec] 处续播。 */
    private fun startSong(song: Song, fromUser: Boolean, positionSec: Int) {
        current = song
        queueIndex = queueIds.indexOf(song.id)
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
                    useMock = true
                    startMock()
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

    private fun releasePlayer() {
        mediaPlayer?.release()
        mediaPlayer = null
    }

    private fun clearSleep() {
        sleepRunnable?.let { handler.removeCallbacks(it) }
        sleepRunnable = null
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
    }
}
