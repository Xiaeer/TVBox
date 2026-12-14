package com.xiaeer.tvbox.ui.adapter

import android.graphics.Outline
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.toColorInt
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import coil3.request.Disposable
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.request.error
import coil3.request.placeholder
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.network.SourceCover
import com.xiaeer.tvbox.network.sourceCover
import com.xiaeer.tvbox.parser.ParsedMediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 媒体网格适配器
 */
class MediaGridAdapter(
    private val items: MutableList<ParsedMediaItem> = mutableListOf(),
    private val onItemClick: (ParsedMediaItem) -> Unit
) : RecyclerView.Adapter<MediaGridAdapter.ViewHolder>() {

    companion object {
        private val PLACEHOLDER_DRAWABLE = "#181C28".toColorInt().toDrawable()
        private val COVER_DECODER_CONTEXT = Dispatchers.IO.limitedParallelism(2)
    }

    private var onItemLongClick: ((ParsedMediaItem) -> Unit)? = null
    private var onItemFocusChanged: ((Boolean) -> Unit)? = null
    private var onItemFocused: ((Int) -> Unit)? = null
    private var imageLoadingPaused = false

    fun setOnItemLongClickListener(listener: (ParsedMediaItem) -> Unit) {
        onItemLongClick = listener
    }

    fun setOnItemFocusChangedListener(listener: (Boolean) -> Unit) {
        onItemFocusChanged = listener
    }

    fun setOnItemFocusedListener(listener: (Int) -> Unit) {
        onItemFocused = listener
    }

    fun getItemOrNull(position: Int): ParsedMediaItem? = items.getOrNull(position)

    fun setData(list: List<ParsedMediaItem>) {
        val oldSize = items.size
        items.clear()
        items.addAll(list)
        if (oldSize > 0) {
            notifyItemRangeRemoved(0, oldSize)
        }
        if (list.isNotEmpty()) {
            notifyItemRangeInserted(0, list.size)
        }
    }

    fun addData(list: List<ParsedMediaItem>) {
        val start = items.size
        items.addAll(list)
        notifyItemRangeInserted(start, list.size)
    }

    fun clear() {
        items.clear()
        notifyDataSetChanged()
    }

    /** 搜索分页使用差量更新，避免已有卡片重新绑定并闪烁。 */
    suspend fun updateData(list: List<ParsedMediaItem>) {
        val old = items.toList()
        val diff = withContext(Dispatchers.Default) {
            if (old == list) return@withContext null
            DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = old.size
                override fun getNewListSize() = list.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int) =
                    old[oldItemPosition].id == list[newItemPosition].id

                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int) =
                    old[oldItemPosition] == list[newItemPosition]
            })
        } ?: return
        items.clear()
        items.addAll(list)
        diff.dispatchUpdatesTo(this)
    }

    fun pauseImageLoading(recyclerView: RecyclerView) {
        imageLoadingPaused = true
        forEachAttachedHolder(recyclerView) { it.cancelPendingCoverLoad() }
    }

    fun resumeVisibleImageLoading(recyclerView: RecyclerView) {
        imageLoadingPaused = false
        val viewportTop = recyclerView.paddingTop
        val viewportBottom = recyclerView.height - recyclerView.paddingBottom
        forEachAttachedHolder(recyclerView) { holder ->
            val itemView = holder.itemView
            if (itemView.bottom > viewportTop && itemView.top < viewportBottom) {
                val position = holder.bindingAdapterPosition
                if (position in items.indices) bindCover(holder, items[position].sourceCover)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_media_grid, parent, false)
        val holder = ViewHolder(view)
        // 对整张卡片统一做圆角裁剪，消除海报与文字栏之间的边角缝隙
        val density = view.resources.displayMetrics.density
        val cornerRadius = 12f * density
        holder.cardContent.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(target: View, outline: Outline) {
                outline.setRoundRect(0, 0, target.width, target.height, cornerRadius)
            }
        }
        holder.cardContent.clipToOutline = true

        holder.itemView.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position in items.indices) onItemClick(items[position])
        }
        holder.itemView.setOnLongClickListener {
            val position = holder.bindingAdapterPosition
            if (position in items.indices) onItemLongClick?.invoke(items[position])
            true
        }
        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.06f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(130).start()
            v.elevation = if (hasFocus) 12f * density else 0f
            if (hasFocus) {
                onItemFocusChanged?.invoke(true)
                val position = holder.bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) onItemFocused?.invoke(position)
            }
        }
        return holder
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.tvTitle.text = item.title
        holder.tvRemarks.text = item.remarks ?: ""
        if (!holder.itemView.isFocused) {
            holder.itemView.animate().cancel()
            holder.itemView.scaleX = 1f
            holder.itemView.scaleY = 1f
            holder.itemView.elevation = 0f
        }

        bindCover(holder, item.sourceCover)
    }

    override fun getItemCount() = items.size

    override fun onViewRecycled(holder: ViewHolder) {
        holder.itemView.animate().cancel()
        holder.itemView.scaleX = 1f
        holder.itemView.scaleY = 1f
        holder.itemView.elevation = 0f
        holder.coverDisposable?.dispose()
        holder.coverDisposable = null
        holder.boundCover = null
        holder.requestedCover = null
        holder.ivCover.setImageDrawable(PLACEHOLDER_DRAWABLE)
        super.onViewRecycled(holder)
    }

    private fun bindCover(holder: ViewHolder, cover: SourceCover?) {
        if (holder.boundCover != cover) {
            holder.coverDisposable?.dispose()
            holder.coverDisposable = null
            holder.boundCover = cover
            holder.requestedCover = null
            holder.ivCover.setImageDrawable(PLACEHOLDER_DRAWABLE)
        }
        if (cover == null || imageLoadingPaused ||
            holder.requestedCover == cover
        ) {
            return
        }

        holder.requestedCover = cover
        holder.coverDisposable = holder.ivCover.load(cover) {
            crossfade(false)
            allowRgb565(true)
            decoderCoroutineContext(COVER_DECODER_CONTEXT)
            placeholder(PLACEHOLDER_DRAWABLE)
            error(PLACEHOLDER_DRAWABLE)
        }
    }

    private inline fun forEachAttachedHolder(
        recyclerView: RecyclerView,
        action: (ViewHolder) -> Unit
    ) {
        for (index in 0 until recyclerView.childCount) {
            val holder = recyclerView.getChildViewHolder(recyclerView.getChildAt(index)) as? ViewHolder
            if (holder != null) action(holder)
        }
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val cardContent: View = view.findViewById(R.id.cardMediaContent)
        val ivCover: ImageView = view.findViewById(R.id.ivCover)
        val tvTitle: TextView = view.findViewById(R.id.tvTitle)
        val tvRemarks: TextView = view.findViewById(R.id.tvRemarks)
        val viewFocusBorder: View = view.findViewById(R.id.viewFocusBorder)
        var coverDisposable: Disposable? = null
        var boundCover: SourceCover? = null
        var requestedCover: SourceCover? = null

        fun cancelPendingCoverLoad() {
            val disposable = coverDisposable ?: return
            if (!disposable.isDisposed) {
                disposable.dispose()
                coverDisposable = null
                requestedCover = null
            }
        }
    }
}
