package com.yintop.oooplay.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.yintop.oooplay.R
import com.yintop.oooplay.data.PlaylistManager
import com.yintop.oooplay.databinding.RowPlaylistBinding
import com.yintop.oooplay.model.Playlist

/**
 * 歌单面板列表：第一项固定「全部音乐」，其后为自建歌单；当前选中项高亮。
 */
class PlaylistPanelAdapter(
    private val onSelect: (Long) -> Unit,
) : RecyclerView.Adapter<PlaylistPanelAdapter.VH>() {

    /** 面板展示项：[Playlist] 外加曲目总数。 */
    data class Entry(val playlist: Playlist, val count: Int)

    private val entries = mutableListOf<Entry>()
    private var currentId = PlaylistManager.ALL_MUSIC_ID

    fun submit(allMusicCount: Int, playlists: List<Playlist>, current: Long) {
        currentId = current
        entries.clear()
        entries.add(Entry(Playlist(PlaylistManager.ALL_MUSIC_ID, ""), allMusicCount))
        playlists.forEach { entries.add(Entry(it, it.songIds.size)) }
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = RowPlaylistBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(entries[position])

    override fun getItemCount() = entries.size

    inner class VH(val binding: RowPlaylistBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.root.setOnClickListener {
                val entry = entries.getOrNull(bindingAdapterPosition) ?: return@setOnClickListener
                onSelect(entry.playlist.id)
            }
        }

        fun bind(entry: Entry) {
            val ctx = binding.root.context
            val isAll = entry.playlist.id == PlaylistManager.ALL_MUSIC_ID
            binding.plName.text = if (isAll) ctx.getString(R.string.all_music) else entry.playlist.name
            binding.plCount.text = ctx.getString(R.string.playlist_count, entry.count)
            val selected = entry.playlist.id == currentId
            val tint = if (selected) ctx.getColor(R.color.accent) else ctx.getColor(R.color.icon_idle)
            binding.plIcon.imageTintList = android.content.res.ColorStateList.valueOf(tint)
            binding.plName.setTextColor(
                if (selected) ctx.getColor(R.color.accent) else ctx.getColor(R.color.text_title)
            )
        }
    }
}
