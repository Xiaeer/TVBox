package com.xiaeer.tvbox.ui.adapter

import android.graphics.Outline
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.ProgressBar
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
import com.xiaeer.tvbox.data.model.AggregatedMedia
import kotlinx.coroutines.withContext
import com.xiaeer.tvbox.data.model.MediaVariant
import kotlinx.coroutines.Dispatchers

enum class MineSection { HISTORY, FAVORITE }

data class MineMediaItem(
    val contentId: String,
    val title: String,
    val cover: SourceCover?,
    val preferredVariant: MediaVariant?,
    val variants: List<MediaVariant>,
    val subtitle: String,
    val progressPercent: Int?,
    val section: MineSection,
    val viewAll: Boolean = false
)

internal fun AggregatedMedia.toMineItem(section: MineSection): MineMediaItem {
    val latest = latestProgress
    val progressPercent = latest?.takeIf { it.duration > 0L }
        ?.let { (it.position * 100 / it.duration).toInt().coerceIn(0, 100) }
    val preferred = preferredVariant
    val sourceCount = variants.count { !it.invalid }
    val subtitle = buildList {
        if (latest != null && latest.episodeIndex > 0) {
            add(latest.episodeTitle?.takeIf(String::isNotBlank) ?: "第${latest.episodeIndex}集")
        }
        if (progressPercent != null) add("已观看 $progressPercent%")
        if (section == MineSection.FAVORITE && latest == null) add("已收藏")
        add(preferred?.sourceName ?: "来源已失效")
        if (sourceCount > 1) add("${sourceCount}个来源")
    }.joinToString(" · ")
    return MineMediaItem(
        contentId = content.id,
        title = content.title,
        cover = content.sourceCover,
        preferredVariant = preferred,
        variants = variants.sortedWith(
            compareBy<MediaVariant> { it.invalid }.thenByDescending { it.lastSuccessAt ?: 0L }
        ),
        subtitle = subtitle,
        progressPercent = progressPercent,
        section = section
    )
}

class MineMediaAdapter(
    private val onItemClick: (MineMediaItem) -> Unit,
    private val onItemLongClick: (MineMediaItem) -> Unit,
    private val onItemFocused: (Int) -> Unit,
    private val onKeyPressed: (Int, Int) -> Boolean,
    private val fillParentWidth: Boolean = false
) : RecyclerView.Adapter<MineMediaAdapter.ViewHolder>() {

    companion object {
        private val PLACEHOLDER_DRAWABLE = "#181C28".toColorInt().toDrawable()
        private val COVER_DECODER_CONTEXT = Dispatchers.IO.limitedParallelism(2)
    }

    private val items = mutableListOf<MineMediaItem>()
    private var imageLoadingPaused = true

    fun getItemOrNull(position: Int): MineMediaItem? = items.getOrNull(position)

    suspend fun setData(newItems: List<MineMediaItem>) {
        val oldItems = items.toList()
        val diff = withContext(Dispatchers.Default) {
            if (oldItems == newItems) return@withContext null
            DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = oldItems.size
                override fun getNewListSize() = newItems.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                    val old = oldItems[oldItemPosition]
                    val new = newItems[newItemPosition]
                    return old.contentId == new.contentId && old.section == new.section
                }

                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int) =
                    oldItems[oldItemPosition] == newItems[newItemPosition]
            })
        } ?: return
        items.clear()
        items.addAll(newItems)
        diff.dispatchUpdatesTo(this)
    }

    fun pauseImageLoading(recyclerView: RecyclerView) {
        imageLoadingPaused = true
        forEachAttachedHolder(recyclerView) { it.cancelPendingCoverLoad() }
    }

    fun resumeVisibleImageLoading(recyclerView: RecyclerView) {
        imageLoadingPaused = false
        val viewportLeft = recyclerView.paddingLeft
        val viewportRight = recyclerView.width - recyclerView.paddingRight
        forEachAttachedHolder(recyclerView) { holder ->
            val itemView = holder.itemView
            if (itemView.right > viewportLeft && itemView.left < viewportRight) {
                val position = holder.bindingAdapterPosition
                if (position in items.indices) bindCover(holder, items[position].cover)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_mine_media, parent, false)
        if (fillParentWidth) {
            view.layoutParams = view.layoutParams.apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
            }
        }
        val holder = ViewHolder(view)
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
            if (position in items.indices) onItemLongClick(items[position])
            true
        }
        holder.itemView.setOnFocusChangeListener { viewItem, hasFocus ->
            val scale = if (hasFocus) 1.06f else 1f
            viewItem.animate().scaleX(scale).scaleY(scale).setDuration(130).start()
            viewItem.elevation = if (hasFocus) 12f * density else 0f
            if (hasFocus) {
                val position = holder.bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) onItemFocused(position)
            }
        }
        holder.itemView.setOnKeyListener { _, keyCode, event ->
            val position = holder.bindingAdapterPosition
            event.action == KeyEvent.ACTION_DOWN &&
                position != RecyclerView.NO_POSITION &&
                onKeyPressed(position, keyCode)
        }
        return holder
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.title.text = item.title
        holder.subtitle.text = item.subtitle
        holder.more.visibility = if (item.viewAll) View.VISIBLE else View.GONE
        holder.ivCover.visibility = if (item.viewAll) View.INVISIBLE else View.VISIBLE
        val progress = item.progressPercent
        holder.progress.visibility = if (progress == null) View.GONE else View.VISIBLE
        holder.progress.progress = progress ?: 0
        if (!holder.itemView.isFocused) {
            holder.itemView.animate().cancel()
            holder.itemView.scaleX = 1f
            holder.itemView.scaleY = 1f
            holder.itemView.elevation = 0f
        }
        if (item.viewAll) {
            holder.clearCoverBinding()
        } else {
            bindCover(holder, item.cover)
        }
    }

    override fun getItemCount() = items.size

    override fun onViewRecycled(holder: ViewHolder) {
        holder.itemView.animate().cancel()
        holder.itemView.scaleX = 1f
        holder.itemView.scaleY = 1f
        holder.itemView.elevation = 0f
        holder.clearCoverBinding()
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
        val cardContent: View = view.findViewById(R.id.cardMineContent)
        val ivCover: ImageView = view.findViewById(R.id.ivMineCover)
        val title: TextView = view.findViewById(R.id.tvMineTitle)
        val subtitle: TextView = view.findViewById(R.id.tvMineSubtitle)
        val progress: ProgressBar = view.findViewById(R.id.progressMine)
        val more: TextView = view.findViewById(R.id.tvMineMore)
        val focusBorder: View = view.findViewById(R.id.viewMineFocusBorder)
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

        fun clearCoverBinding() {
            coverDisposable?.dispose()
            coverDisposable = null
            boundCover = null
            requestedCover = null
            ivCover.setImageDrawable(PLACEHOLDER_DRAWABLE)
        }
    }
}
