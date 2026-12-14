package com.xiaeer.tvbox.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.leanback.widget.HorizontalGridView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.network.SourceCover
import com.xiaeer.tvbox.TVBoxApplication
import com.xiaeer.tvbox.data.AppDatabase
import com.xiaeer.tvbox.data.model.AggregatedMedia
import com.xiaeer.tvbox.data.model.MediaVariant
import com.xiaeer.tvbox.ui.adapter.MineMediaAdapter
import com.xiaeer.tvbox.ui.adapter.MineMediaItem
import com.xiaeer.tvbox.ui.adapter.MineSection
import com.xiaeer.tvbox.ui.adapter.toMineItem
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MineFragment : Fragment() {

    companion object {
        private const val PREVIEW_LIMIT = 10
        private const val COVER_LOAD_RESUME_DELAY_MS = 180L
    }

    private lateinit var historyAdapter: MineMediaAdapter
    private lateinit var favoriteAdapter: MineMediaAdapter
    private var historyList: HorizontalGridView? = null
    private var favoriteList: HorizontalGridView? = null
    private var historyEmpty: TextView? = null
    private var favoriteEmpty: TextView? = null
    private var historyCount: TextView? = null
    private var favoriteCount: TextView? = null
    private var lastHistoryPosition = 0
    private var lastFavoritePosition = 0
    private var uiUpdatesDeferred = true

    private val resumeHistoryCovers = Runnable {
        historyList?.let(historyAdapter::resumeVisibleImageLoading)
    }
    private val resumeFavoriteCovers = Runnable {
        favoriteList?.let(favoriteAdapter::resumeVisibleImageLoading)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.fragment_mine, container, false)
        historyList = view.findViewById(R.id.rvMineHistory)
        favoriteList = view.findViewById(R.id.rvMineFavorites)
        historyEmpty = view.findViewById(R.id.tvMineHistoryEmpty)
        favoriteEmpty = view.findViewById(R.id.tvMineFavoritesEmpty)
        historyCount = view.findViewById(R.id.tvMineHistoryCount)
        favoriteCount = view.findViewById(R.id.tvMineFavoritesCount)

        historyAdapter = createAdapter(MineSection.HISTORY)
        favoriteAdapter = createAdapter(MineSection.FAVORITE)
        setupRow(requireNotNull(historyList), historyAdapter, resumeHistoryCovers)
        setupRow(requireNotNull(favoriteList), favoriteAdapter, resumeFavoriteCovers)

        (activity as? MainActivity)?.registerMinePage(this)
        observeLocalMedia()
        return view
    }

    private fun createAdapter(section: MineSection) = MineMediaAdapter(
        onItemClick = { item ->
            if (item.viewAll) openAll(section) else openDetail(item)
        },
        onItemLongClick = { item ->
            if (!item.viewAll) showItemActions(item)
        },
        onItemFocused = { position ->
            if (section == MineSection.HISTORY) lastHistoryPosition = position
            else lastFavoritePosition = position
            val focusedItem = if (section == MineSection.HISTORY) {
                historyAdapter.getItemOrNull(position)
            } else {
                favoriteAdapter.getItemOrNull(position)
            }
            if (focusedItem != null && !focusedItem.viewAll) {
                (activity as? MainActivity)?.onMediaCoverFocused(focusedItem.cover)
            }
            (activity as? MainActivity)?.updateFocusLevel(2)
        },
        onKeyPressed = { position, keyCode -> handleRowKey(section, position, keyCode) }
    )

    private fun setupRow(
        row: HorizontalGridView,
        adapter: MineMediaAdapter,
        resumeCovers: Runnable
    ) {
        row.setNumRows(1)
        row.itemAnimator = null
        row.setItemViewCacheSize(6)
        row.adapter = adapter
        row.isFocusable = false
        row.isFocusableInTouchMode = false
        row.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                rv.removeCallbacks(resumeCovers)
                if (newState == RecyclerView.SCROLL_STATE_IDLE && !uiUpdatesDeferred) {
                    rv.postDelayed(resumeCovers, COVER_LOAD_RESUME_DELAY_MS)
                } else {
                    adapter.pauseImageLoading(rv)
                }
            }
        })
    }

    private fun observeLocalMedia() {
        val db = AppDatabase.getDatabase(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    db.mediaContentDao().observeHistory(PREVIEW_LIMIT),
                    db.mediaContentDao().observeFavorites(PREVIEW_LIMIT)
                ) { histories, favorites -> histories to favorites }
                    .collect { (histories, favorites) ->
                        applyLocalMedia(histories, favorites)
                    }
            }
        }
    }

    private suspend fun applyLocalMedia(
        histories: List<AggregatedMedia>,
        favorites: List<AggregatedMedia>
    ) {
        historyAdapter.setData(buildPreviewItems(histories, MineSection.HISTORY))
        favoriteAdapter.setData(buildPreviewItems(favorites, MineSection.FAVORITE))
        historyList?.visibility = if (histories.isEmpty()) View.GONE else View.VISIBLE
        favoriteList?.visibility = if (favorites.isEmpty()) View.GONE else View.VISIBLE
        historyEmpty?.visibility = if (histories.isEmpty()) View.VISIBLE else View.GONE
        favoriteEmpty?.visibility = if (favorites.isEmpty()) View.VISIBLE else View.GONE
        historyCount?.apply {
            text = getString(R.string.mine_count, histories.firstOrNull()?.totalCount ?: 0)
            visibility = if (histories.isEmpty()) View.GONE else View.VISIBLE
        }
        favoriteCount?.apply {
            text = getString(R.string.mine_count, favorites.firstOrNull()?.totalCount ?: 0)
            visibility = if (favorites.isEmpty()) View.GONE else View.VISIBLE
        }
        lastHistoryPosition = lastHistoryPosition.coerceIn(0, historyAdapter.itemCount.dec().coerceAtLeast(0))
        lastFavoritePosition = lastFavoritePosition.coerceIn(0, favoriteAdapter.itemCount.dec().coerceAtLeast(0))
        if (!uiUpdatesDeferred) scheduleCoverLoading()
    }

    private fun buildPreviewItems(
        media: List<AggregatedMedia>,
        section: MineSection
    ): List<MineMediaItem> {
        val total = media.firstOrNull()?.totalCount ?: 0
        val items = media.map { it.toMineItem(section) }.toMutableList()
        if (total > PREVIEW_LIMIT) {
            items += MineMediaItem(
                contentId = "view-all:${section.name}",
                title = "查看全部",
                cover = null,
                preferredVariant = null,
                variants = emptyList(),
                subtitle = getString(R.string.mine_total, total),
                progressPercent = null,
                section = section,
                viewAll = true
            )
        }
        return items
    }

    private fun openDetail(item: MineMediaItem, variant: MediaVariant? = item.preferredVariant) {
        val selected = variant ?: run {
            Toast.makeText(requireContext(), "暂无可用来源", Toast.LENGTH_SHORT).show()
            showSourceSelector(item)
            return
        }
        val sourceId = selected.sourceId
        if (sourceId.isNullOrBlank()) {
            showSourceSelector(item)
            return
        }
        startActivity(Intent(requireContext(), DetailActivity::class.java).apply {
            putExtra("content_id", item.contentId)
            putExtra("variant_id", selected.id)
            putExtra("source_id", sourceId)
            putExtra("vod_id", selected.mediaId)
            putExtra("title", item.title)
        })
    }

    private fun openAll(section: MineSection) {
        startActivity(Intent(requireContext(), MineGridActivity::class.java).apply {
            putExtra(MineGridActivity.EXTRA_SECTION, section.name)
        })
    }

    private fun showItemActions(item: MineMediaItem) {
        AlertDialog.Builder(requireContext())
            .setTitle(item.title)
            .setItems(arrayOf("选择播放源", "删除全部记录")) { _, which ->
                if (which == 0) showSourceSelector(item) else confirmDelete(item)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSourceSelector(item: MineMediaItem) {
        val labels = item.variants.map { variant ->
            if (variant.invalid) "${variant.sourceName}（已失效，确认可删除）" else variant.sourceName
        } + "查找更多来源"
        AlertDialog.Builder(requireContext())
            .setTitle("选择播放源")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == item.variants.size) {
                    findMoreSources(item)
                } else {
                    val variant = item.variants[which]
                    if (variant.invalid || variant.sourceId.isNullOrBlank()) {
                        confirmDeleteVariant(item, variant)
                    } else {
                        openDetail(item, variant)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun findMoreSources(item: MineMediaItem) {
        Toast.makeText(requireContext(), "正在查找更多来源…", Toast.LENGTH_SHORT).show()
        viewLifecycleOwner.lifecycleScope.launch {
            val found = TVBoxApplication.repository.findMoreVariants(item.contentId)
            if (found.isEmpty()) {
                Toast.makeText(requireContext(), "没有找到可确认的同影片来源", Toast.LENGTH_SHORT).show()
            } else {
                val refreshed = TVBoxApplication.repository.getAggregatedContent(item.contentId)
                if (refreshed != null) showSourceSelector(refreshed.toMineItem(item.section))
            }
        }
    }

    private fun confirmDeleteVariant(item: MineMediaItem, variant: MediaVariant) {
        AlertDialog.Builder(requireContext())
            .setTitle("删除失效来源")
            .setMessage("确认删除「${variant.sourceName}」这条来源线路？")
            .setPositiveButton("删除") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    TVBoxApplication.repository.deleteVariant(variant.id)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDelete(item: MineMediaItem) {
        AlertDialog.Builder(requireContext())
            .setTitle("删除全部记录")
            .setMessage("会删除「${item.title}」的收藏、进度和全部来源记录，确认继续？")
            .setPositiveButton("删除") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        TVBoxApplication.repository.deleteAggregatedContent(item.contentId)
                    } catch (e: Exception) {
                        LogUtil.e("MineFragment delete failed", e)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun handleRowKey(section: MineSection, position: Int, keyCode: Int): Boolean {
        val currentCount = if (section == MineSection.HISTORY) historyAdapter.itemCount
        else favoriteAdapter.itemCount
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> position == 0
            KeyEvent.KEYCODE_DPAD_RIGHT -> position == currentCount - 1
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (section == MineSection.HISTORY) {
                    (activity as? MainActivity)?.focusSelectedCategoryTab()
                } else if (historyAdapter.itemCount > 0) {
                    focusRow(historyList, historyAdapter, position)
                } else {
                    (activity as? MainActivity)?.focusSelectedCategoryTab()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (section == MineSection.HISTORY && favoriteAdapter.itemCount > 0) {
                    focusRow(favoriteList, favoriteAdapter, position)
                }
                true
            }
            else -> false
        }
    }

    fun getFeaturedCover(): SourceCover? {
        if (!::historyAdapter.isInitialized || !::favoriteAdapter.isInitialized) return null
        val fromHistory = historyAdapter.getItemOrNull(lastHistoryPosition)?.takeIf { !it.viewAll }?.cover
            ?: (0 until historyAdapter.itemCount).firstNotNullOfOrNull { idx ->
                historyAdapter.getItemOrNull(idx)?.takeIf { !it.viewAll }?.cover
            }
        if (fromHistory != null) return fromHistory
        return favoriteAdapter.getItemOrNull(lastFavoritePosition)?.takeIf { !it.viewAll }?.cover
            ?: (0 until favoriteAdapter.itemCount).firstNotNullOfOrNull { idx ->
                favoriteAdapter.getItemOrNull(idx)?.takeIf { !it.viewAll }?.cover
            }
    }

    fun focusFirstItem(): Boolean = when {
        historyAdapter.itemCount > 0 -> {
            focusRow(historyList, historyAdapter, lastHistoryPosition)
            true
        }
        favoriteAdapter.itemCount > 0 -> {
            focusRow(favoriteList, favoriteAdapter, lastFavoritePosition)
            true
        }
        else -> false
    }

    private fun focusRow(
        row: HorizontalGridView?,
        adapter: MineMediaAdapter,
        requestedPosition: Int
    ) {
        val grid = row ?: return
        if (adapter.itemCount == 0) return
        val position = requestedPosition.coerceIn(0, adapter.itemCount - 1)
        grid.setSelectedPosition(position)
        grid.post {
            if (grid.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus() != true) {
                grid.setSelectedPositionSmooth(position)
            }
        }
    }

    fun setUiUpdatesDeferred(deferred: Boolean) {
        if (uiUpdatesDeferred == deferred) return
        uiUpdatesDeferred = deferred
        if (deferred) pauseCoverLoading() else if (isResumed) scheduleCoverLoading()
    }

    private fun pauseCoverLoading() {
        historyList?.let { it.removeCallbacks(resumeHistoryCovers); historyAdapter.pauseImageLoading(it) }
        favoriteList?.let { it.removeCallbacks(resumeFavoriteCovers); favoriteAdapter.pauseImageLoading(it) }
    }

    private fun scheduleCoverLoading() {
        historyList?.let { it.removeCallbacks(resumeHistoryCovers); it.postDelayed(resumeHistoryCovers, COVER_LOAD_RESUME_DELAY_MS) }
        favoriteList?.let { it.removeCallbacks(resumeFavoriteCovers); it.postDelayed(resumeFavoriteCovers, COVER_LOAD_RESUME_DELAY_MS) }
    }

    override fun onResume() {
        super.onResume()
        if (!uiUpdatesDeferred) scheduleCoverLoading()
    }

    override fun onPause() {
        pauseCoverLoading()
        super.onPause()
    }

    override fun onDestroyView() {
        (activity as? MainActivity)?.unregisterMinePage(this)
        pauseCoverLoading()
        historyList = null
        favoriteList = null
        historyEmpty = null
        favoriteEmpty = null
        historyCount = null
        favoriteCount = null
        super.onDestroyView()
    }
}
