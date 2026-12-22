package com.yintop.oooplay.player

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Binder
import android.os.IBinder
import com.yintop.oooplay.data.PlaylistManager
import com.yintop.oooplay.data.SongRepository

/**
 * 后台播放服务：持有曲库仓库、播放引擎与媒体通知。
 *
 * 界面通过 [bindService] 绑定后拿到同一套引擎实例；仅在真正开始播放时以前台
 * 通知保活，暂停后降为普通通知。退出 Activity 后播放不中断，媒体控件继续可用。
 */
class PlaybackService : Service() {

    lateinit var repo: SongRepository
        private set
    lateinit var playlistManager: PlaylistManager
        private set
    lateinit var engine: PlaybackEngine
        private set
    private lateinit var notifier: PlaybackNotifier

    private val binder = LocalBinder()

    /** 耳机 / 蓝牙拔出等音频变噪场景：自动暂停。 */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) engine.pause()
        }
    }

    inner class LocalBinder : Binder() {
        val service: PlaybackService get() = this@PlaybackService
    }

    override fun onCreate() {
        super.onCreate()
        repo = SongRepository(this)
        playlistManager = PlaylistManager(this)
        engine = PlaybackEngine(this, repo)
        notifier = PlaybackNotifier(this, engine)

        // 仅在真正开始播放时上前台；暂停后降为普通通知，避免启动即常驻通知
        engine.addListener(object : PlaybackEngine.Listener {
            override fun onPlayStateChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    notifier.update(
                        engine.current, true, engine.progressSec, engine.durationSec, null
                    )
                    startForeground(NOTIF_ID, notifier.currentNotification()!!)
                } else {
                    notifier.update(
                        engine.current, false, engine.progressSec, engine.durationSec, null
                    )
                    stopForeground(false)
                }
            }
        })

        registerReceiver(
            noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        )
    }

    override fun onBind(intent: Intent?): IBinder = binder

    /** 后台加载本地曲库，主线程回调。 */
    fun loadLibrary(onLoaded: () -> Unit) = repo.load(onLoaded)

    /** 刷新通知栏媒体控件，封面由界面层传入。 */
    fun notify(cover: android.graphics.Bitmap?) {
        notifier.update(
            engine.current, engine.isPlaying, engine.progressSec, engine.durationSec, cover
        )
    }

    override fun onDestroy() {
        unregisterReceiver(noisyReceiver)
        engine.release()
        notifier.hide()
        super.onDestroy()
    }

    companion object {
        const val NOTIF_ID = 1001
    }
}
