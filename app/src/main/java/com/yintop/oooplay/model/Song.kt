package com.yintop.oooplay.model

/**
 * 歌曲数据模型。复刻原作：读取“同步到设备”的本地音乐。
 *
 * @param isNew 是否为新加入设备的歌曲（自动排在列表顶部，原有排序保留）
 * @param coverHue 封面色调占位，用于圆盘 / 行内封面的视觉区分
 * @param audioUri 本地音频的 content Uri；内置兜底示例曲库为 null（走模拟推进）
 * @param albumArt 系统专辑封面文件路径；无封面或兜底曲库为 null（圆盘回退色相渐变）
 */
data class Song(
    val id: Long,
    val title: String,
    val album: String,
    val artist: String,
    val durationSec: Int,
    val isNew: Boolean = false,
    val coverHue: Int = 0,
    val audioUri: String? = null,
    val albumArt: String? = null,
)
