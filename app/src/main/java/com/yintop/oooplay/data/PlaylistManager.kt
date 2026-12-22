package com.yintop.oooplay.data

import android.content.Context
import com.yintop.oooplay.model.Playlist

/**
 * 歌单管理：固定「全部音乐」全集 + 用户自建歌单，全部本地持久化。
 *
 * - 「全部音乐」始终是设备曲库全集，不可删、不可改名；
 * - 一首歌可同时加入多个自建歌单；从歌单移除只移出收藏，不删除本地音频文件；
 * - 上次打开的歌单会被记住，下次进入 App 自动选中。
 *
 * 存储采用扁平 SharedPreferences：歌单 id 顺序、各歌单名称与曲目 id 列表分键保存，
 * 不引入额外序列化依赖。
 */
class PlaylistManager(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 当前选中歌单 id；[ALL_MUSIC_ID] 即「全部音乐」。 */
    var currentId: Long = prefs.getLong(KEY_CURRENT, ALL_MUSIC_ID)
        private set

    /** 全部自建歌单（按保存顺序）。 */
    fun playlists(): List<Playlist> {
        return playlistIds().mapNotNull { id ->
            val name = prefs.getString(KEY_NAME.format(id), null) ?: return@mapNotNull null
            Playlist(id, name, songIdsOf(id).toMutableList())
        }
    }

    /** 取指定歌单；不存在返回 null。 */
    fun playlist(id: Long): Playlist? = playlists().firstOrNull { it.id == id }

    /** 切换当前歌单并持久化选中态。 */
    fun select(id: Long) {
        currentId = id
        prefs.edit().putLong(KEY_CURRENT, id).apply()
    }

    /** 当前歌单内曲目 id；全部音乐时返回空集（表示不过滤）。 */
    fun currentSongIds(): Set<Long> {
        if (currentId == ALL_MUSIC_ID) return emptySet()
        return playlist(currentId)?.songIds?.toSet() ?: emptySet()
    }

    /** 新建歌单并返回；默认选中由界面层决定。 */
    fun create(name: String): Playlist {
        val clean = name.trim()
        val id = prefs.getLong(KEY_NEXT_ID, 1L)
        val ids = playlistIds().toMutableList()
        ids.add(id)
        prefs.edit()
            .putString(KEY_IDS, ids.joinToString(","))
            .putString(KEY_NAME.format(id), clean)
            .putString(KEY_SONGS.format(id), "")
            .putLong(KEY_NEXT_ID, id + 1)
            .apply()
        return Playlist(id, clean, mutableListOf())
    }

    /** 把曲目加入指定歌单（已存在则去重）。 */
    fun addTo(playlistId: Long, songId: Long) {
        if (playlistId == ALL_MUSIC_ID) return
        val pl = playlist(playlistId) ?: return
        if (songId in pl.songIds) return
        pl.songIds.add(songId)
        persist(playlistId, pl.name, pl.songIds)
    }

    /** 把曲目从指定歌单移除（不删本地文件）。 */
    fun removeFrom(playlistId: Long, songId: Long) {
        if (playlistId == ALL_MUSIC_ID) return
        val pl = playlist(playlistId) ?: return
        if (pl.songIds.remove(songId)) persist(playlistId, pl.name, pl.songIds)
    }

    /** 删除自建歌单；若正选中它则回到「全部音乐」。 */
    fun delete(playlistId: Long) {
        if (playlistId == ALL_MUSIC_ID) return
        val ids = playlistIds().toMutableList()
        ids.remove(playlistId)
        prefs.edit()
            .remove(KEY_NAME.format(playlistId))
            .remove(KEY_SONGS.format(playlistId))
            .putString(KEY_IDS, ids.joinToString(","))
            .apply()
        if (currentId == playlistId) select(ALL_MUSIC_ID)
    }

    /** 曲库重载后，清理各歌单里已从设备消失的曲目 id。 */
    fun cleanMissing(existingIds: Set<Long>) {
        playlists().forEach { pl ->
            val kept = pl.songIds.filter { it in existingIds }
            if (kept.size != pl.songIds.size) persist(pl.id, pl.name, kept)
        }
    }

    private fun playlistIds(): List<Long> =
        prefs.getString(KEY_IDS, "")?.split(",")
            ?.filter { it.isNotBlank() }
            ?.mapNotNull { it.trim().toLongOrNull() }
            ?: emptyList()

    private fun songIdsOf(id: Long): List<Long> =
        prefs.getString(KEY_SONGS.format(id), "")?.split(",")
            ?.filter { it.isNotBlank() }
            ?.mapNotNull { it.trim().toLongOrNull() }
            ?: emptyList()

    private fun persist(id: Long, name: String, songs: List<Long>) {
        prefs.edit()
            .putString(KEY_NAME.format(id), name)
            .putString(KEY_SONGS.format(id), songs.joinToString(","))
            .apply()
    }

    companion object {
        /** 固定「全部音乐」全集的 id。 */
        const val ALL_MUSIC_ID = 0L

        private const val PREFS = "oooplay_prefs"
        private const val KEY_IDS = "playlist_ids"
        private const val KEY_NAME = "playlist_name_%d"
        private const val KEY_SONGS = "playlist_songs_%d"
        private const val KEY_CURRENT = "current_playlist"
        private const val KEY_NEXT_ID = "next_playlist_id"
    }
}
