package com.yintop.oooplay.data

import android.database.ContentObserver
import android.content.ContentResolver
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.yintop.oooplay.model.Song
import kotlin.concurrent.thread

/**
 * 曲库仓库：读取设备本地音乐（MediaStore.Audio）。
 *
 * 列表顺序即用户在界面上看到的顺序；左右滑置顶 / 置底会直接改动这个顺序，
 * 且排序全局生效——在搜索结果里调整过的歌曲，回到全部歌曲列表依然在顶部 / 底部。
 *
 * 新加入设备的歌曲（按 DATE_ADDED 近似）排在最前，原有顺序保留（复刻原作规则 8）。
 * 设备没有音乐时回退内置示例曲库，方便在空设备上演示交互。
 */
class SongRepository(
    context: Context,
) {

    private val appContext = context.applicationContext
    private val resolver: ContentResolver get() = appContext.contentResolver
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 当前可重排的歌曲列表。 */
    val songs: MutableList<Song> = mutableListOf()

    /** 演唱者 -> 歌曲数量（>1 才显示行尾演唱者图标）；结果缓存，曲库重载后失效。 */
    private var artistCountCache: Map<String, Int>? = null
    val artistCount: Map<String, Int>
        get() = artistCountCache ?: songs.groupingBy { it.artist }.eachCount()
            .also { artistCountCache = it }

    /** 是否使用了内置兜底示例曲库（设备无本地音乐时）。 */
    var isFallback: Boolean = false
        private set

    /** 曲库内容变化后主线程回调（供界面刷新）。 */
    var onLibraryChanged: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var observerRegistered = false

    private val mediaObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = reload()
    }

    /** 后台加载本地音乐，完成后在主线程回调 [onLoaded]。 */
    fun load(onLoaded: () -> Unit) {
        registerObserver()
        thread {
            reloadSongs()
            mainHandler.post(onLoaded)
        }
    }

    /** 媒体库变化：后台重载并主线程通知界面。 */
    private fun reload() {
        thread {
            reloadSongs()
            mainHandler.post { onLibraryChanged?.invoke() }
        }
    }

    private fun reloadSongs() {
        val deviceSongs = queryDeviceSongs()
        val fresh = if (deviceSongs.isNotEmpty()) deviceSongs else fallbackSongs()
        isFallback = deviceSongs.isEmpty()
        songs.clear()
        songs.addAll(applySavedOrder(fresh))
        artistCountCache = null
        // 用现存曲目顺序重写本地排序，清除已删除曲目的残留 id
        persistOrder()
    }

    private fun registerObserver() {
        if (observerRegistered) return
        observerRegistered = true
        resolver.registerContentObserver(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, mediaObserver
        )
    }

    /**
     * 套用上次保存的手动排序：新加入设备、未被手动调整过的歌曲按默认顺序排在最前，
     * 其余歌曲保留上次保存的相对顺序（置顶 / 置底位置在重启后依然生效）。
     */
    private fun applySavedOrder(fresh: List<Song>): List<Song> {
        val savedIds = prefs.getString(KEY_ORDER, null)
            ?.split(",")?.mapNotNull { it.trim().toLongOrNull() }
        if (savedIds.isNullOrEmpty()) return fresh

        val byId = fresh.associateBy { it.id }
        val savedInList = savedIds.mapNotNull { byId[it] }
        val savedSet = savedInList.map { it.id }.toSet()
        val newOnes = fresh.filter { it.id !in savedSet }
        return newOnes + savedInList
    }

    /** 把当前手动排序持久化到本地（兜底示例曲库不保存）。 */
    private fun persistOrder() {
        if (isFallback) return
        prefs.edit()
            .putString(KEY_ORDER, songs.joinToString(",") { it.id.toString() })
            .apply()
    }

    private fun queryDeviceSongs(): List<Song> {
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DATA,
        )
        val selection =
            "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND ${MediaStore.Audio.Media.DURATION} > 0"
        val order = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        val result = mutableListOf<Song>()
        val artMap = albumArtMap()
        resolver.query(collection, projection, selection, null, order)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val albumCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
            val albumIdCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
            val dataCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)

            val weekAgo = System.currentTimeMillis() / 1000 - NEW_SECONDS
            while (c.moveToNext()) {
                val title = c.getString(titleCol)?.trim().orEmpty()
                if (title.isEmpty()) continue
                // 排除录音 / 语音备忘文件夹，只收录音乐
                val dataPath = c.getString(dataCol).orEmpty()
                if (isRecordingPath(dataPath)) continue
                val album = c.getString(albumCol)?.trim().orEmpty().ifEmpty { UNKNOWN_ALBUM }
                val artist = c.getString(artistCol)?.trim().orEmpty().ifEmpty { UNKNOWN_ARTIST }
                val durationMs = c.getLong(durCol)
                val dateAdded = c.getLong(dateCol)
                val id = c.getLong(idCol)
                val albumId = c.getLong(albumIdCol)
                val audioUri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    .buildUpon().appendPath(id.toString()).build().toString()
                result += Song(
                    id = id,
                    title = title,
                    album = album,
                    artist = artist,
                    durationSec = (durationMs / 1000).toInt().coerceAtLeast(1),
                    isNew = dateAdded >= weekAgo,
                    coverHue = (id % 18).toInt(),
                    audioUri = audioUri,
                    albumArt = artMap[albumId],
                )
            }
        }
        return result
    }

    /** 路径命中录音 / 语音备忘目录关键词则判定为录音，不进音乐曲库。 */
    private fun isRecordingPath(path: String): Boolean {
        if (path.isEmpty()) return false
        val lower = path.lowercase()
        return RECORDING_DIR_KEYWORDS.any { lower.contains(it) }
    }

    /** 一次性查询 Albums 表，得到 专辑 id -> 封面文件路径 的映射。 */
    private fun albumArtMap(): Map<Long, String> {
        val map = mutableMapOf<Long, String>()
        resolver.query(
            MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Albums._ID, MediaStore.Audio.Albums.ALBUM_ART),
            null, null, null
        )?.use { ac ->
            val idCol = ac.getColumnIndexOrThrow(MediaStore.Audio.Albums._ID)
            val artCol = ac.getColumnIndexOrThrow(MediaStore.Audio.Albums.ALBUM_ART)
            while (ac.moveToNext()) {
                val path = ac.getString(artCol)
                if (!path.isNullOrEmpty()) map[ac.getLong(idCol)] = path
            }
        }
        return map
    }

    /** 左滑升级：移到列表顶部。 */
    fun moveToTop(song: Song) {
        val idx = songs.indexOfFirst { it.id == song.id }
        if (idx <= 0) return
        songs.removeAt(idx)
        songs.add(0, song)
        persistOrder()
    }

    /** 右滑降级：移到列表底部。 */
    fun moveToBottom(song: Song) {
        val idx = songs.indexOfFirst { it.id == song.id }
        if (idx < 0 || idx == songs.lastIndex) return
        songs.removeAt(idx)
        songs.add(song)
        persistOrder()
    }

    /**
     * 撤销置顶 / 置底：把歌曲插回移动前的原索引（边界自动夹紧）。
     * 曲目已不在列表（被删 / 库变）时返回 false。
     */
    fun restoreToIndex(song: Song, originalIndex: Int): Boolean {
        val idx = songs.indexOfFirst { it.id == song.id }
        if (idx < 0) return false
        val target = originalIndex.coerceIn(0, songs.lastIndex)
        if (idx == target) {
            persistOrder()
            return true
        }
        songs.removeAt(idx)
        val clamped = target.coerceIn(0, songs.size)
        songs.add(clamped, song)
        persistOrder()
        return true
    }

    /**
     * 搜索 / 演唱者筛选后的可见列表。排序仍与全量列表一致（全局生效）。
     */
    fun filtered(query: String, artistFilter: String?): List<Song> {
        val q = norm(query)
        return songs.filter { song ->
            val byArtist = artistFilter == null || norm(song.artist) == norm(artistFilter)
            val byQuery = q.isEmpty() ||
                norm(song.title).contains(q) ||
                norm(song.album).contains(q) ||
                norm(song.artist).contains(q)
            byArtist && byQuery
        }
    }

    /** 搜索归一：小写并去掉空格、括号与常见分隔符，避免写法差异漏匹配。 */
    private fun norm(s: String?): String =
        s?.lowercase()?.replace(Regex("[\\s\\[\\]()（）\\-_·.]"), "").orEmpty()

    /**
     * 随机播放候选：曲库 10 首以上排除最底部 1 首，20 首以上排除 2 首，
     * 依此类推，最多排除最底部 30 首（复刻原作规则 4）。
     */
    fun shuffleCandidates(): List<Song> {
        val n = songs.size
        if (n <= 1) return songs.toList()
        val exclude = minOf(MAX_EXCLUDE_TAIL, n / 10)
        return if (exclude <= 0) songs.toList() else songs.subList(0, n - exclude).toList()
    }

    fun byId(id: Long?): Song? = songs.firstOrNull { it.id == id }

    /** 设备无本地音乐时的内置示例（仅用于演示交互）。 */
    private fun fallbackSongs(): List<Song> {
        fun s(id: Long, title: String, album: String, artist: String, dur: Int, hue: Int, fresh: Boolean = false) =
            Song(id, title, album, artist, dur, isNew = fresh, coverHue = hue)
        return listOf(
            s(1, "Just One Last Dance", "The Singles Collection", "Sarah Connor", 267, 0),
            s(2, "Earth Song", "King Of Pop", "Michael Jackson", 349, 1),
            s(3, "Halo", "2010 Grammy Nominees", "Beyoncé", 256, 2),
            s(4, "Apologize", "Apologize", "OneRepublic", 258, 3),
            s(5, "Bad Romance", "The Fame Monster", "Lady Gaga", 254, 4),
            s(6, "Telephone", "The Fame Monster", "Lady Gaga", 226, 4),
            s(7, "Paparazzi", "The Fame", "Lady Gaga", 255, 4),
            s(8, "Poker Face", "The Fame", "Lady Gaga", 238, 4),
            s(9, "Just Dance", "The Fame", "Lady Gaga", 241, 4),
            s(10, "Part Of Me", "Part Of Me", "Katy Perry", 235, 5),
            s(11, "Making Love Out Of Nothing", "Greatest Hits", "Air Supply", 257, 6),
            s(12, "Inevitable Sinner", "Game", "Lene Marlin", 228, 7),
            s(13, "Hallelujah", "Certified Hits", "Jeff Buckley", 327, 8),
            s(14, "Losing My Religion", "Out Of Time", "R.E.M.", 268, 9),
            s(15, "Wonderwall", "Morning Glory", "Oasis", 250, 10),
            s(16, "Creep", "Pablo Honey", "Radiohead", 239, 11),
            s(17, "Fix You", "X&Y", "Coldplay", 296, 12),
            s(18, "Chasing Cars", "Eyes Open", "Snow Patrol", 255, 13),
            s(19, "Dreams", "Rumours", "Fleetwood Mac", 257, 14),
            s(20, "With Or Without You", "The Joshua Tree", "U2", 296, 15),
            s(21, "Hello", "25", "Adele", 295, 17),
            s(22, "Someone Like You", "21", "Adele", 285, 17),
            s(23, "New Morning", "Fresh Tracks", "Sarah Connor", 198, 0, fresh = true),
            s(24, "First Light", "Fresh Tracks", "Michael Jackson", 187, 1, fresh = true),
        )
    }

    companion object {
        private const val PREFS = "oooplay_prefs"
        private const val KEY_ORDER = "song_order"
        private const val MAX_EXCLUDE_TAIL = 30
        private const val NEW_SECONDS = 7 * 24 * 60 * 60L
        private const val UNKNOWN_ARTIST = "未知演唱者"
        private const val UNKNOWN_ALBUM = "未知专辑"

        /** 录音 / 语音备忘目录关键词（路径小写命中即排除）。 */
        private val RECORDING_DIR_KEYWORDS = listOf(
            "recorder", "recordings", "/record/", "录音", "voice memo", "voicemail", "/voice/"
        )
    }
}
