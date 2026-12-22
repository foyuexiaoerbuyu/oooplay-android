package com.yintop.oooplay.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.Build
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import com.yintop.oooplay.R
import com.yintop.oooplay.model.Song
import com.yintop.oooplay.player.PlayMode
import com.yintop.oooplay.ui.MainActivity

/**
 * 通知栏媒体控件：封装 [MediaSessionCompat] 与 MediaStyle 通知。
 *
 * - 会话状态 / 元数据（标题、演唱者、专辑、时长、封面）随播放进度更新；
 * - 通知提供上一首 / 播放暂停 / 下一首，并兼容锁屏与蓝牙耳机线控；
 * - 动作经内部广播转发到播放引擎。
 */
class PlaybackNotifier(
    private val context: Context,
    private val engine: PlaybackEngine,
) {
    private val appContext = context.applicationContext
    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val session = MediaSessionCompat(appContext, "OooPlay")

    private var lastNotification: Notification? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PREV -> engine.prev()
                ACTION_NEXT -> engine.next()
                ACTION_TOGGLE -> engine.togglePlayPause()
            }
        }
    }

    init {
        createChannel()
        session.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() = engine.start()
            override fun onPause() = engine.pause()
            override fun onSkipToPrevious() = engine.prev()
            override fun onSkipToNext() = engine.next()
        })

        val filter = IntentFilter().apply {
            addAction(ACTION_PREV); addAction(ACTION_NEXT); addAction(ACTION_TOGGLE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(receiver, filter)
        }
    }

    /** 刷新会话状态、元数据与通知。 */
    fun update(song: Song?, isPlaying: Boolean, progressSec: Int, durationSec: Int, cover: Bitmap?) {
        session.isActive = true

        val metadata = MediaMetadataCompat.Builder()
            .putText(MediaMetadataCompat.METADATA_KEY_TITLE, song?.title)
            .putText(MediaMetadataCompat.METADATA_KEY_ARTIST, song?.artist)
            .putText(MediaMetadataCompat.METADATA_KEY_ALBUM, song?.album)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationSec * 1000L)
            .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, cover)
            .build()
        session.setMetadata(metadata)

        // 同步当前播放模式到会话，供锁屏 / 线控展示
        session.setShuffleMode(
            if (engine.mode == PlayMode.SHUFFLE) MediaSessionCompat.SHUFFLE_MODE_ALL
            else MediaSessionCompat.SHUFFLE_MODE_NONE
        )
        session.setRepeatMode(
            when (engine.mode) {
                PlayMode.REPEAT_ONE -> MediaSessionCompat.REPEAT_MODE_ONE
                else -> MediaSessionCompat.REPEAT_MODE_NONE
            }
        )

        val state = PlaybackStateCompat.Builder()
            .setState(
                if (isPlaying) PlaybackStateCompat.STATE_PLAYING
                else PlaybackStateCompat.STATE_PAUSED,
                progressSec * 1000L,
                1f
            )
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SEEK_TO
            )
            .build()
        session.setPlaybackState(state)

        lastNotification = buildNotification(song, isPlaying, cover)
        notificationManager.notify(NOTIF_ID, lastNotification!!)
    }

    /** 最近一次构建的通知，供服务上前台使用。 */
    fun currentNotification(): Notification? = lastNotification

    /** 收起通知并释放会话。 */
    fun hide() {
        notificationManager.cancel(NOTIF_ID)
        session.isActive = false
        session.release()
        runCatching { appContext.unregisterReceiver(receiver) }
    }

    private fun buildNotification(song: Song?, isPlaying: Boolean, cover: Bitmap?): Notification {
        val contentIntent = PendingIntentHelper.activity(
            appContext, Intent(appContext, MainActivity::class.java)
        )

        val prev = NotificationCompat.Action(
            R.drawable.ic_prev, appContext.getString(R.string.playback_prev),
            PendingIntentHelper.broadcast(appContext, ACTION_PREV, REQUEST_PREV)
        )
        val toggle = NotificationCompat.Action(
            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
            appContext.getString(if (isPlaying) R.string.playback_pause else R.string.playback_play),
            PendingIntentHelper.broadcast(appContext, ACTION_TOGGLE, REQUEST_TOGGLE)
        )
        val next = NotificationCompat.Action(
            R.drawable.ic_next, appContext.getString(R.string.playback_next),
            PendingIntentHelper.broadcast(appContext, ACTION_NEXT, REQUEST_NEXT)
        )

        return NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            .setContentTitle(song?.title ?: appContext.getString(R.string.app_name))
            .setContentText(song?.artist ?: "")
            .setSubText(song?.album ?: "")
            .setLargeIcon(cover)
            .setContentIntent(contentIntent)
            .setOngoing(isPlaying)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .addAction(prev)
            .addAction(toggle)
            .addAction(next)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, appContext.getString(R.string.app_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "播放控制"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "oooplay_media"
        private const val NOTIF_ID = 1001
        private const val ACTION_PREV = "com.yintop.oooplay.PREV"
        private const val ACTION_NEXT = "com.yintop.oooplay.NEXT"
        private const val ACTION_TOGGLE = "com.yintop.oooplay.TOGGLE"
        private const val REQUEST_PREV = 11
        private const val REQUEST_NEXT = 12
        private const val REQUEST_TOGGLE = 13
    }
}
