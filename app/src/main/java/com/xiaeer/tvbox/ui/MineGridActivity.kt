package com.xiaeer.tvbox.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.leanback.widget.VerticalGridView
import androidx.leanback.widget.ViewHolderTask
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.TVBoxApplication
import com.xiaeer.tvbox.data.AppDatabase
import com.xiaeer.tvbox.data.model.MediaVariant
import com.xiaeer.tvbox.ui.adapter.MineMediaAdapter
import com.xiaeer.tvbox.ui.adapter.MineMediaItem
import com.xiaeer.tvbox.ui.adapter.MineSection
import com.xiaeer.tvbox.ui.adapter.toMineItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MineGridActivity : BaseThemeActivity() {

    companion object {
        private const val PAGE_SIZE = 48
        const val EXTRA_SECTION = "mine_section"
        private const val COVER_LOAD_RESUME_DELAY_MS = 180L
    }

    private lateinit var grid: VerticalGridView
    private lateinit var adapter: MineMediaAdapter
    private lateinit var section: MineSection
    private lateinit var tvCount: TextView
    private lateinit var tvEmpty: TextView
    private var spanCount = 4
    private val requestedCount = MutableStateFlow(PAGE_SIZE)
    private var totalCount = 0

    private val resumeCovers = Runnable { adapter.resumeVisibleImageLoading(grid) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mine_grid)
        section = runCatching {
            MineSection.valueOf(intent.getStringExtra(EXTRA_SECTION) ?: MineSection.HISTORY.name)
        }.getOrDefault(MineSection.HISTORY)

        findViewById<TextView>(R.id.tvMineGridTitle).text =
            if (section == MineSection.HISTORY) "全部最近观看" else "全部收藏"
        tvCount = findViewById(R.id.tvMineGridCount)
        tvEmpty = findViewById(R.id.tvMineGridEmpty)
        tvEmpty.text = if (section == MineSection.HISTORY) "暂无观看记录" else "暂无收藏影片"
        grid = findViewById(R.id.rvMineGrid)
        spanCount = (resources.configuration.screenWidthDp / 190).coerceIn(4, 8)
        grid.setNumColumns(spanCount)
        grid.setColumnWidth(0)
        grid.itemAnimator = null
        grid.setItemViewCacheSize(spanCount)
        adapter = MineMediaAdapter(
            onItemClick = ::openDetail,
            onItemLongClick = ::showItemActions,
            onItemFocused = { position ->
                val loaded = adapter.itemCount
                if (position >= loaded - spanCount * 2 && loaded < totalCount) {
                    // Leanback 在布局期间也会分发焦点。等本轮布局结束再请求，避免同步回写列表。
                    grid.post {
                        if (adapter.itemCount == loaded && grid.hasFocus()) {
                            requestedCount.value = loaded + PAGE_SIZE
                        }
                    }
                }
            },
            onKeyPressed = ::handleGridKey,
            fillParentWidth = true
        )
        grid.adapter = adapter
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                rv.removeCallbacks(resumeCovers)
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    rv.postDelayed(resumeCovers, COVER_LOAD_RESUME_DELAY_MS)
                } else {
                    adapter.pauseImageLoading(rv)
                }
            }
        })
        observeItems()
    }

    private fun observeItems() {
        val db = AppDatabase.getDatabase(this)
        val dao = db.mediaContentDao()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // 翻页只追加新增区间。数据变化或重返页面时重新读取已展开的范围。
                db.invalidationTracker.createFlow("media_contents", "media_variants", "playback_progress")
                    .collectLatest {
                        val items = mutableListOf<MineMediaItem>()
                        requestedCount.collect { target ->
                            val offset = items.size
                            if (target <= offset || offset > 0 && offset >= totalCount) return@collect
                            val rows = if (section == MineSection.HISTORY) {
                                dao.getHistory(target - offset, offset)
                            } else {
                                dao.getFavorites(target - offset, offset)
                            }
                            totalCount = rows.firstOrNull()?.totalCount ?: offset
                            items += withContext(Dispatchers.Default) { rows.map { it.toMineItem(section) } }
                            adapter.setData(items)
                            tvCount.text = getString(R.string.mine_total, totalCount)
                            tvCount.visibility = if (totalCount == 0) View.GONE else View.VISIBLE
                            tvEmpty.visibility = if (totalCount == 0) View.VISIBLE else View.GONE
                            grid.removeCallbacks(resumeCovers)
                            grid.postDelayed(resumeCovers, COVER_LOAD_RESUME_DELAY_MS)
                        }
                    }
            }
        }
    }

    private fun openDetail(item: MineMediaItem, variant: MediaVariant? = item.preferredVariant) {
        val selected = variant ?: run {
            showSourceSelector(item)
            return
        }
        val sourceId = selected.sourceId ?: run {
            showSourceSelector(item)
            return
        }
        startActivity(Intent(this, DetailActivity::class.java).apply {
            putExtra("content_id", item.contentId)
            putExtra("variant_id", selected.id)
            putExtra("source_id", sourceId)
            putExtra("vod_id", selected.mediaId)
            putExtra("title", item.title)
        })
    }

    private fun showItemActions(item: MineMediaItem) {
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(arrayOf("选择播放源", "删除全部记录")) { _, which ->
                if (which == 0) showSourceSelector(item) else confirmDelete(item)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSourceSelector(item: MineMediaItem) {
        val labels = item.variants.map {
            if (it.invalid) "${it.sourceName}（已失效，确认可删除）" else it.sourceName
        } + "查找更多来源"
        AlertDialog.Builder(this)
            .setTitle("选择播放源")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == item.variants.size) {
                    findMoreSources(item)
                } else {
                    val variant = item.variants[which]
                    if (variant.invalid || variant.sourceId.isNullOrBlank()) {
                        AlertDialog.Builder(this)
                            .setTitle("删除失效来源")
                            .setMessage("确认删除「${variant.sourceName}」这条来源线路？")
                            .setPositiveButton("删除") { _, _ ->
                                lifecycleScope.launch {
                                    TVBoxApplication.repository.deleteVariant(variant.id)
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    } else openDetail(item, variant)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun findMoreSources(item: MineMediaItem) {
        Toast.makeText(this, "正在查找更多来源…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val found = TVBoxApplication.repository.findMoreVariants(item.contentId)
            Toast.makeText(
                this@MineGridActivity,
                if (found.isEmpty()) "没有找到可确认的同影片来源" else "新增 ${found.size} 个来源",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun confirmDelete(item: MineMediaItem) {
        AlertDialog.Builder(this)
            .setTitle("删除全部记录")
            .setMessage("会删除「${item.title}」的收藏、进度和全部来源记录，确认继续？")
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    TVBoxApplication.repository.deleteAggregatedContent(item.contentId)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun handleGridKey(position: Int, keyCode: Int): Boolean = when {
        keyCode == KeyEvent.KEYCODE_DPAD_LEFT && position % spanCount == 0 -> {
            moveFocusToPosition(position - 1)
            true
        }
        keyCode == KeyEvent.KEYCODE_DPAD_RIGHT &&
            (position == adapter.itemCount - 1 || position % spanCount == spanCount - 1) -> {
            moveFocusToPosition(position + 1)
            true
        }
        keyCode == KeyEvent.KEYCODE_DPAD_UP && position < spanCount -> true
        keyCode == KeyEvent.KEYCODE_DPAD_DOWN && position + spanCount >= adapter.itemCount -> true
        else -> false
    }

    private fun moveFocusToPosition(position: Int) {
        if (position !in 0 until adapter.itemCount) return
        grid.setSelectedPosition(position, ViewHolderTask { holder ->
            holder.itemView.requestFocus()
        })
    }

    override fun onPause() {
        grid.removeCallbacks(resumeCovers)
        adapter.pauseImageLoading(grid)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        grid.postDelayed(resumeCovers, COVER_LOAD_RESUME_DELAY_MS)
    }
}
