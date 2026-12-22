package com.yintop.oooplay.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.yintop.oooplay.data.SongRepository
import com.yintop.oooplay.databinding.RowSongBinding
import com.yintop.oooplay.model.Song

/**
 * 歌曲列表适配器。
 * 左右滑置顶 / 置底由 [SongTouchCallback] 驱动；这里只负责绑定与点击。
 */
class SongListAdapter(
    private val repo: SongRepository,
    private val callback: Callback,
) : RecyclerView.Adapter<SongListAdapter.VH>() {

    interface Callback {
        fun onSongClick(song: Song)
        fun onArtistClick(song: Song)
        fun onSwipeTop(song: Song)
        fun onSwipeBottom(song: Song)
        /** 长按歌曲行：弹出添加到歌单 / 移除菜单。 */
        fun onSongLongClick(song: Song, anchor: android.view.View)
    }

    private val items = mutableListOf<Song>()
    var currentId: Long? = null
        private set
    var playing = false
        private set
    var activeQuery: String = ""
        private set
    var activeArtistFilter: String? = null
        private set

    fun submit(list: List<Song>, query: String, artistFilter: String?) {
        activeQuery = query
        activeArtistFilter = artistFilter
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = items.size
            override fun getNewListSize() = list.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int) =
                items[oldPos].id == list[newPos].id
            override fun areContentsTheSame(oldPos: Int, newPos: Int) =
                items[oldPos] == list[newPos]
        })
        items.clear()
        items.addAll(list)
        diff.dispatchUpdatesTo(this)
    }

    fun setCurrent(id: Long?) {
        val old = currentId
        currentId = id
        val oldPos = indexOf(old)
        val newPos = indexOf(id)
        if (oldPos >= 0) notifyItemChanged(oldPos)
        if (newPos >= 0 && newPos != oldPos) notifyItemChanged(newPos)
    }

    /** 更新播放 / 暂停状态并刷新当前行首图标。 */
    fun setPlaying(isPlaying: Boolean) {
        if (playing == isPlaying) return
        playing = isPlaying
        val pos = indexOf(currentId)
        if (pos >= 0) notifyItemChanged(pos)
    }

    fun getItem(position: Int): Song = items[position]

    fun indexOf(id: Long?): Int = items.indexOfFirst { it.id == id }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = RowSongBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount() = items.size

    inner class VH(val binding: RowSongBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.content.setOnClickListener {
                val song = items.getOrNull(bindingAdapterPosition) ?: return@setOnClickListener
                callback.onSongClick(song)
            }
            binding.content.setOnLongClickListener {
                val song = items.getOrNull(bindingAdapterPosition) ?: return@setOnLongClickListener false
                callback.onSongLongClick(song, binding.content)
                true
            }
            binding.artistIcon.setOnClickListener {
                val song = items.getOrNull(bindingAdapterPosition) ?: return@setOnClickListener
                callback.onArtistClick(song)
            }
        }

        fun bind(song: Song) {
            val isCurrent = song.id == currentId
            binding.root.isSelected = isCurrent
            binding.title.text = song.title
            binding.sub.text = "${song.album} / ${song.artist}"

            // 当前行首：播放中显示暂停，暂停态显示播放（复刻草图行首图标）
            binding.stateIcon.visibility =
                if (isCurrent) android.view.View.VISIBLE else android.view.View.GONE
            binding.stateIcon.setImageResource(
                if (playing) com.yintop.oooplay.R.drawable.ic_pause
                else com.yintop.oooplay.R.drawable.ic_play
            )
            // 当前行背景随日夜反色，行首图标同色反相
            binding.stateIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                itemView.context.getColor(com.yintop.oooplay.R.color.text_on_dark)
            )

            // 搜索态匹配高亮（复刻原作橙色歌名 / 副标题）
            val inSearch = activeQuery.isNotEmpty() || activeArtistFilter != null
            val ctx = itemView.context
            binding.title.setTextColor(
                when {
                    isCurrent -> ctx.getColor(com.yintop.oooplay.R.color.text_on_dark)
                    inSearch -> ctx.getColor(com.yintop.oooplay.R.color.accent)
                    else -> ctx.getColor(com.yintop.oooplay.R.color.text_title)
                }
            )
            binding.sub.setTextColor(
                when {
                    isCurrent -> ctx.getColor(com.yintop.oooplay.R.color.text_on_dark)
                    inSearch -> ctx.getColor(com.yintop.oooplay.R.color.accent)
                    else -> ctx.getColor(com.yintop.oooplay.R.color.text_sub)
                }
            )

            // 规则 3：演唱者歌曲数 > 1 才显示图标
            val count = repo.artistCount[song.artist] ?: 0
            if (count > 1) {
                binding.artistIcon.visibility = android.view.View.VISIBLE
                binding.artistIcon.setImageResource(
                    if (inSearch) com.yintop.oooplay.R.drawable.ic_person_search
                    else com.yintop.oooplay.R.drawable.ic_person
                )
            } else {
                binding.artistIcon.visibility = android.view.View.GONE
            }

            // 复位滑动露出层：条目复用时不残留箭头、底色与内容偏移
            binding.content.translationX = 0f
            binding.revealLeft.visibility = android.view.View.INVISIBLE
            binding.revealRight.visibility = android.view.View.INVISIBLE
            binding.revealLeft.alpha = 0f
            binding.revealRight.alpha = 0f
            resetArrow(binding.arrowDown)
            resetArrow(binding.arrowUp)
        }

        private fun resetArrow(arrow: android.widget.ImageView) {
            arrow.imageAlpha = 0
            arrow.translationX = 0f
            arrow.scaleX = 1f
            arrow.scaleY = 1f
        }
    }
}
