package com.xiaeer.tvbox.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.VerticalGridView
import androidx.leanback.widget.ViewHolderTask
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.TVBoxApplication
import com.xiaeer.tvbox.data.AggregatedSearchCoordinator
import com.xiaeer.tvbox.data.AggregatedSearchItem
import com.xiaeer.tvbox.data.AppDatabase
import com.xiaeer.tvbox.data.SearchSourcePage
import com.xiaeer.tvbox.data.SearchAggregation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.xiaeer.tvbox.data.SearchVariantPayload
import com.xiaeer.tvbox.data.model.Source
import com.xiaeer.tvbox.ui.adapter.MediaGridAdapter
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 多来源保守聚合搜索。结果只驻留内存，详情验证成功后才写入 Room。 */
class SearchActivity : BaseThemeActivity() {
    companion object {
        private const val SEARCH_COLUMNS = 6
    }

    private lateinit var adapter: MediaGridAdapter
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var searchButton: Button
    private lateinit var emptyState: View
    private lateinit var emptyTitle: TextView
    private val coordinator by lazy { AggregatedSearchCoordinator(TVBoxApplication.repository) }
    private val json = Json { encodeDefaults = true }
    private var sources: List<Source> = emptyList()
    private lateinit var rvResults: VerticalGridView
    private var groups: Map<String, AggregatedSearchItem> = emptyMap()
    private val sourcePages = mutableMapOf<String, SearchSourcePage>()
    private var currentKeyword = ""
    private var searchJob: Job? = null
    private var loading = false
    private var searchGeneration = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)

        rvResults = findViewById(R.id.rvSearchResults)
        progressBar = findViewById(R.id.progressBar)
        statusText = findViewById(R.id.tvSearchStatus)
        emptyState = findViewById(R.id.searchEmptyState)
        emptyTitle = findViewById(R.id.tvSearchEmptyTitle)
        val etSearch = findViewById<EditText>(R.id.etSearch)
        searchButton = findViewById(R.id.btnSearch)

        val searchIcon = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.hm_search)?.mutate()
        if (searchIcon != null) {
            val iconSize = (18 * resources.displayMetrics.density).toInt()
            searchIcon.setBounds(0, 0, iconSize, iconSize)
            searchIcon.alpha = 180
            etSearch.setCompoundDrawablesRelative(searchIcon, null, null, null)
        }
        searchButton.setOnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.05f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.elevation = if (hasFocus) 8f * resources.displayMetrics.density else 0f
        }

        adapter = MediaGridAdapter { display ->
            groups[display.id]?.let { openDetail(it, it.preferredVariant()) }
        }.also { mediaAdapter ->
            mediaAdapter.setOnItemLongClickListener { display ->
                groups[display.id]?.let(::showSourceSelector)
            }
            mediaAdapter.setOnItemFocusedListener { position ->
                val loaded = mediaAdapter.itemCount
                if (!loading && sourcePages.isNotEmpty() && position >= loaded - SEARCH_COLUMNS) {
                    rvResults.post {
                        if (mediaAdapter.itemCount == loaded && rvResults.hasFocus()) loadNextPage()
                    }
                }
            }
        }
        rvResults.setNumColumns(SEARCH_COLUMNS)
        rvResults.setColumnWidth(0)
        rvResults.setWindowAlignment(BaseGridView.WINDOW_ALIGN_BOTH_EDGE)
        rvResults.setWindowAlignmentOffset(rvResults.paddingTop)
        rvResults.setWindowAlignmentOffsetPercent(0f)
        rvResults.setWindowAlignmentPreferKeyLineOverLowEdge(false)
        rvResults.setWindowAlignmentPreferKeyLineOverHighEdge(false)
        rvResults.setItemAlignmentOffset(0)
        rvResults.setItemAlignmentOffsetPercent(0f)
        rvResults.adapter = adapter
        rvResults.itemAnimator = null
        rvResults.setItemViewCacheSize(SEARCH_COLUMNS)
        rvResults.setOnKeyInterceptListener { event ->
            if (event.action != KeyEvent.ACTION_DOWN) {
                false
            } else {
                val position = rvResults.selectedPosition
                when {
                    event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT &&
                        position != RecyclerView.NO_POSITION &&
                        position % SEARCH_COLUMNS == 0 -> {
                        moveFocusToPosition(rvResults, position - 1)
                        true
                    }
                    event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT &&
                        position != RecyclerView.NO_POSITION &&
                        (position % SEARCH_COLUMNS == SEARCH_COLUMNS - 1 ||
                            position == adapter.itemCount - 1) -> {
                        moveFocusToPosition(rvResults, position + 1)
                        true
                    }
                    event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
                        position in 0 until SEARCH_COLUMNS -> {
                        etSearch.requestFocus()
                        true
                    }
                    event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                        position != RecyclerView.NO_POSITION &&
                        position + SEARCH_COLUMNS >= adapter.itemCount -> {
                        loadNextPage()
                        true
                    }
                    else -> false
                }
            }
        }
        rvResults.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    recyclerView.postDelayed({
                        if (recyclerView.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                            adapter.resumeVisibleImageLoading(recyclerView)
                        }
                    }, 180)
                } else {
                    adapter.pauseImageLoading(recyclerView)
                }
            }
        })

        searchButton.isEnabled = false
        lifecycleScope.launch {
            try {
                TVBoxApplication.repository.ensureRulesMigrated()
                val database = AppDatabase.getDatabase(this@SearchActivity)
                sources = database.sourceDao().getAllSync().filter { source ->
                    source.enabled && source.searchable &&
                        TVBoxApplication.repository.getRule(source)?.search != null
                }
                statusText.text = if (sources.isEmpty()) "没有可搜索的 v2 来源" else ""
                searchButton.isEnabled = sources.isNotEmpty()
            } catch (e: Exception) {
                LogUtil.e("Error loading search sources", e)
                statusText.text = "加载来源失败"
            }
        }

        searchButton.setOnClickListener { startSearch(etSearch.text.toString().trim()) }
        etSearch.setOnEditorActionListener { _, _, _ ->
            val keyword = etSearch.text.toString().trim()
            if (keyword.isNotEmpty() && searchButton.isEnabled) {
                startSearch(keyword)
                true
            } else false
        }
    }

    private fun startSearch(keyword: String) {
        if (keyword.isBlank() || sources.isEmpty()) return
        searchJob?.cancel()
        searchGeneration++
        currentKeyword = keyword
        groups = emptyMap()
        sourcePages.clear()
        adapter.clear()
        emptyState.visibility = View.GONE
        statusText.text = "正在搜索…"
        runBatch(sources.map { it to 1 }, reset = true, generation = searchGeneration)
    }

    private fun loadNextPage() {
        if (loading || currentKeyword.isBlank()) return
        val requests = sources.mapNotNull { source ->
            val state = sourcePages[source.id] ?: return@mapNotNull null
            if (state.reachedEnd) null else source to (state.page + 1)
        }
        if (requests.isNotEmpty()) runBatch(requests, reset = false, generation = searchGeneration)
    }

    private fun moveFocusToPosition(grid: VerticalGridView, position: Int) {
        if (position !in 0 until adapter.itemCount) return
        grid.setSelectedPosition(position, ViewHolderTask { holder ->
            holder.itemView.requestFocus()
        })
    }

    private suspend fun showResults(
        previous: Map<String, AggregatedSearchItem>,
        incoming: List<AggregatedSearchItem>
    ) {
        val (next, display) = withContext(Dispatchers.Default) {
            val merged = SearchAggregation.merge(previous, incoming)
            merged to merged.values.map(AggregatedSearchItem::displayItem)
        }
        val focused = if (rvResults.hasFocus()) {
            adapter.getItemOrNull(rvResults.selectedPosition)?.let { groups[it.id] }
        } else null
        adapter.updateData(display)
        groups = next
        // 补全年份或类型后，临时单来源键可能合并成影片键。
        if (focused != null && rvResults.hasFocus()) {
            val variant = focused.preferredVariant()
            val position = if (focused.key in next) display.indexOfFirst { it.id == focused.key }
            else next.values.indexOfFirst { item ->
                item.variants.any { it.sourceId == variant.sourceId && it.mediaId == variant.mediaId }
            }
            if (position >= 0 && rvResults.selectedPosition != position) rvResults.selectedPosition = position
        }
    }

    private fun runBatch(
        requests: List<Pair<Source, Int>>,
        reset: Boolean,
        generation: Int
    ) {
        if (requests.isEmpty()) return
        loading = true
        progressBar.visibility = View.VISIBLE
        searchJob = lifecycleScope.launch {
            try {
                val previousPages = groups
                val batch = coordinator.search(currentKeyword, requests) { partial ->
                    if (generation == searchGeneration) {
                        showResults(groups, partial)
                        statusText.text = getString(R.string.search_in_progress, groups.size)
                    }
                }
                if (generation != searchGeneration) return@launch
                batch.pages.forEach { sourcePages[it.sourceId] = it }
                // 用最终分组替换本页临时结果，保留前几页，避免补全后重复显示。
                showResults(previousPages, batch.items)
                emptyState.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
                if (groups.isEmpty()) {
                    emptyTitle.text = if (batch.failedSources == requests.size) "全部来源搜索失败" else "没有找到与「$currentKeyword」相关的内容"
                }
                statusText.text = when {
                    groups.isEmpty() && batch.failedSources == requests.size -> "全部来源搜索失败"
                    groups.isEmpty() && batch.failedSources > 0 -> "没有找到相关内容，${batch.failedSources} 个来源失败"
                    groups.isEmpty() -> "没有找到相关内容"
                    batch.failedSources > 0 -> "已聚合 ${groups.size} 部影片，${batch.failedSources} 个来源失败"
                    else -> "已聚合 ${groups.size} 部影片"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e("Aggregated search failed", e)
                if (generation != searchGeneration) return@launch
                if (!reset || groups.isNotEmpty()) {
                    statusText.text = getString(R.string.search_partial_failure, groups.size)
                } else {
                    statusText.text = "搜索失败，请检查网络或代理设置"
                    emptyTitle.text = "搜索出错，请检查网络或代理设置"
                    emptyState.visibility = View.VISIBLE
                }
            } finally {
                if (generation == searchGeneration) {
                    loading = false
                    progressBar.visibility = View.GONE
                }
            }
        }
    }

    private fun showSourceSelector(item: AggregatedSearchItem) {
        val variants = item.variants.sortedByDescending(SearchVariantPayload::priority)
        AlertDialog.Builder(this)
            .setTitle("选择播放源")
            .setItems(variants.map { it.sourceName }.toTypedArray()) { _, index ->
                openDetail(item, variants[index])
            }
            .show()
    }

    private fun openDetail(item: AggregatedSearchItem, variant: SearchVariantPayload) {
        startActivity(Intent(this, DetailActivity::class.java).apply {
            putExtra("source_id", variant.sourceId)
            putExtra("vod_id", variant.mediaId)
            putExtra("content_id", item.contentId)
            putExtra("media_type", variant.mediaType ?: item.mediaType)
            putExtra("title", item.title)
            putExtra(DetailActivity.EXTRA_SEARCH_VARIANTS, json.encodeToString(item.variants))
        })
    }

    override fun onDestroy() {
        searchJob?.cancel()
        super.onDestroy()
    }
}
