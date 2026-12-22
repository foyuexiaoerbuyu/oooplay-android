package com.yintop.oooplay.model

/**
 * 自建歌单。
 *
 * @param id 歌单本地自增 id；[PlaylistManager.ALL_MUSIC_ID] 代表固定的「全部音乐」全集
 * @param name 歌单名称
 * @param songIds 歌单内曲目 id；一首歌可同时属于多个歌单
 */
data class Playlist(
    val id: Long,
    val name: String,
    val songIds: MutableList<Long> = mutableListOf(),
)
