package com.xiaeer.tvbox.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.VerticalGridView
import androidx.leanback.widget.ViewHolderTask
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.network.SourceCover
import com.xiaeer.tvbox.network.sourceCover
import com.xiaeer.tvbox.TVBoxApplication
import com.xiaeer.tvbox.data.AppDatabase
import com.xiaeer.tvbox.data.model.Source
import com.xiaeer.tvbox.parser.ParserResult
import com.xiaeer.tvbox.parser.FilterStateStore
import com.xiaeer.tvbox.ui.adapter.MediaGridAdapter
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job

/**
 * 分类页面 Fragment - ViewPager2 中每个分类对应一个页面
 */
class CategoryPageFragment : Fragment() {

    companion object {
        private const val ARG_SOURCE_ID = "source_id"
        private const val ARG_TYPE_ID = "type_id"
        private const val COVER_LOAD_RESUME_DELAY_MS = 180L

        fun newInstance(sourceId: String, typeId: String): CategoryPageFragment {
            return CategoryPageFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SOURCE_ID, sourceId)
                    putString(ARG_TYPE_ID, typeId)
                }
            }
        }
    }

    private data class PendingLoadResult(
        val result: ParserResult,
        val isRefresh: Boolean,
        val requestedPage: Int
    )

    private lateinit var adapter: MediaGridAdapter
    private var currentPage = 1
    private var totalPages = 0
    private var isLoading = false
    private var source: Source? = null
    private var typeId: String = "1"
    private var spanCount = 4
    private var reachedEnd = false
    private var initialLoadStarted = false
    private var uiUpdatesDeferred = false
    private var pendingLoadResult: PendingLoadResult? = null
    private var gridView: VerticalGridView? = null
    private var progressBar: ProgressBar? = null
    private var tvEmpty: TextView? = null
    private var currentFilters: Map<String, String> = emptyMap()
    private var loadGeneration = 0
    private var loadJob: Job? = null
    private val resumeImageLoadingRunnable = Runnable {
        val rv = gridView ?: return@Runnable
        if (rv.scrollState == RecyclerView.SCROLL_STATE_IDLE && ::adapter.isInitialized) {
            adapter.resumeVisibleImageLoading(rv)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.fragment_category_page, container, false)
        val rv = view.findViewById<VerticalGridView>(R.id.rvMediaGrid)
        gridView = rv
        progressBar = view.findViewById(R.id.progressBar)
        tvEmpty = view.findViewById(R.id.tvEmpty)

        typeId = arguments?.getString(ARG_TYPE_ID) ?: "1"
        val sourceId = arguments?.getString(ARG_SOURCE_ID) ?: ""

        adapter = MediaGridAdapter { item ->
            val intent = Intent(requireContext(), DetailActivity::class.java).apply {
                putExtra("source_id", source?.id)
                putExtra("vod_id", item.id)
                putExtra("media_type", typeId)
                putExtra("title", item.title)
            }
            startActivity(intent)
        }

        // 根据屏幕宽度自动计算列数，每列目标宽度约 160dp
        val targetItemWidthDp = 160
        val screenWidthDp = resources.configuration.screenWidthDp
        spanCount = (screenWidthDp / targetItemWidthDp).coerceIn(4, 7)
        rv.setNumColumns(spanCount)
        rv.setColumnWidth(0)
        rv.setWindowAlignment(BaseGridView.WINDOW_ALIGN_BOTH_EDGE)
        rv.setWindowAlignmentOffset(rv.paddingTop)
        rv.setWindowAlignmentOffsetPercent(0f)
        rv.setWindowAlignmentPreferKeyLineOverLowEdge(false)
        rv.setWindowAlignmentPreferKeyLineOverHighEdge(false)
        rv.setItemAlignmentOffset(0)
        rv.setItemAlignmentOffsetPercent(0f)
        rv.adapter = adapter
        // 缓存一整行，反向移动时避免刚离屏的条目立刻重绑并重启封面请求。
        rv.setItemViewCacheSize(spanCount)

        // 只处理媒体区的业务边界，行间移动和滚动完全交给 VerticalGridView。
        rv.setOnKeyInterceptListener { event ->
            if (event.action != KeyEvent.ACTION_DOWN) {
                false
            } else {
                val position = rv.selectedPosition
                when {
                    event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT &&
                        position != RecyclerView.NO_POSITION &&
                        position % spanCount == 0 -> {
                        moveFocusToPosition(rv, position - 1)
                        true
                    }
                    event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT &&
                        position != RecyclerView.NO_POSITION &&
                        (position % spanCount == spanCount - 1 ||
                            position == adapter.itemCount - 1) -> {
                        moveFocusToPosition(rv, position + 1)
                        true
                    }
                    event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
                        position in 0 until spanCount -> {
                        (activity as? MainActivity)?.focusSelectedCategoryTab()
                        true
                    }
                    event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                        position != RecyclerView.NO_POSITION &&
                        position + spanCount >= adapter.itemCount -> {
                        loadMore()
                        true
                    }
                    else -> false
                }
            }
        }

        // 影视 item 获得焦点时，更新 MainActivity 的焦点层级为"影视列表"并同步动态封面背景
        adapter.setOnItemFocusChangedListener { hasFocus ->
            if (hasFocus) {
                (activity as? MainActivity)?.updateFocusLevel(2)
            }
        }
        adapter.setOnItemFocusedListener { position ->
            val cover = adapter.getItemOrNull(position)?.sourceCover
            (activity as? MainActivity)?.onMediaCoverFocused(cover)
        }

        rv.addOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(
                parent: RecyclerView,
                child: RecyclerView.ViewHolder?,
                position: Int,
                subposition: Int
            ) {
                if (position != RecyclerView.NO_POSITION &&
                    position >= adapter.itemCount - spanCount
                ) {
                    loadMore()
                }
            }
        })
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                rv.removeCallbacks(resumeImageLoadingRunnable)
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    rv.postDelayed(resumeImageLoadingRunnable, COVER_LOAD_RESUME_DELAY_MS)
                } else {
                    adapter.pauseImageLoading(rv)
                }
            }
        })

        (activity as? MainActivity)?.registerCategoryPage(typeId, this)

        lifecycleScope.launch {
            source = getSourceById(sourceId)
            if (source != null) {
                TVBoxApplication.repository.getRule(requireNotNull(source))?.let { rule ->
                    currentFilters = FilterStateStore(requireContext()).load(rule, sourceId, typeId)
                }
                startInitialLoadIfReady()
            } else {
                tvEmpty?.visibility = View.VISIBLE
            }
        }

        return view
    }

    override fun onResume() {
        super.onResume()
        startInitialLoadIfReady()
        applyPendingLoadResultIfReady()
        if (!uiUpdatesDeferred) scheduleImageLoadingResume()
    }

    override fun onPause() {
        gridView?.let { rv ->
            rv.removeCallbacks(resumeImageLoadingRunnable)
            if (::adapter.isInitialized) adapter.pauseImageLoading(rv)
        }
        super.onPause()
    }

    private fun startInitialLoadIfReady() {
        if (initialLoadStarted || source == null || !isResumed || uiUpdatesDeferred) return
        initialLoadStarted = true
        progressBar?.visibility = View.VISIBLE
        loadData(isRefresh = true)
    }

    private suspend fun getSourceById(id: String): Source? {
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val db = AppDatabase.getDatabase(requireContext())
                db.sourceDao().getById(id)
            } catch (e: Exception) {
                LogUtil.e("getSourceById failed", e)
                null
            }
        }
    }

    private fun loadData(isRefresh: Boolean, requestedPage: Int = currentPage) {
        val src = source ?: run {
            LogUtil.e("CategoryPage: source is null, cannot load data")
            tvEmpty?.text = "源未找到"
            tvEmpty?.visibility = View.VISIBLE
            return
        }
        if (isRefresh) reachedEnd = false
        isLoading = true
        val generation = loadGeneration
        if (isRefresh) progressBar?.visibility = View.VISIBLE

        LogUtil.i("CategoryPage: loadData page=$requestedPage")

        loadJob = lifecycleScope.launch {
            try {
                val result = TVBoxApplication.repository.fetchCategoryList(
                    src, typeId, requestedPage, currentFilters
                )
                if (generation != loadGeneration) return@launch
                LogUtil.i("CategoryPage: fetchCategoryList returned ${result.items.size} items, pageCount=${result.pageCount}")

                val pendingResult = PendingLoadResult(result, isRefresh, requestedPage)
                if (uiUpdatesDeferred || !isResumed) {
                    pendingLoadResult = pendingResult
                } else {
                    applyLoadResult(pendingResult)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation != loadGeneration) return@launch
                LogUtil.e("CategoryPage: loadData error", e)
                if (isRefresh) {
                    tvEmpty?.text = getString(R.string.category_load_failed)
                    tvEmpty?.visibility = View.VISIBLE
                }
            } finally {
                if (generation == loadGeneration) {
                    isLoading = false
                    progressBar?.visibility = View.GONE
                }
            }
        }
    }

    fun applyFilters(filters: Map<String, String>) {
        if (filters == currentFilters) return
        currentFilters = filters
        loadGeneration++
        loadJob?.cancel()
        pendingLoadResult = null
        currentPage = 1
        totalPages = 0
        reachedEnd = false
        isLoading = false
        initialLoadStarted = true
        loadData(isRefresh = true, requestedPage = 1)
    }

    /** 使用当前筛选条件重新请求第一页。 */
    fun refresh() {
        if (source == null) return
        loadGeneration++
        loadJob?.cancel()
        pendingLoadResult = null
        currentPage = 1
        totalPages = 0
        reachedEnd = false
        isLoading = false
        initialLoadStarted = true
        loadData(isRefresh = true, requestedPage = 1)
    }

    private fun loadMore() {
        if (isLoading) return
        if (reachedEnd || (totalPages > 0 && currentPage >= totalPages)) return
        loadData(isRefresh = false, requestedPage = currentPage + 1)
    }

    private fun scheduleViewportFillCheck() {
        val rv = gridView ?: return
        rv.post {
            if (!isLoading && !reachedEnd && totalPages > 0 &&
                currentPage < totalPages && !rv.canScrollVertically(1)
            ) {
                loadMore()
            }
        }
    }

    private fun applyLoadResult(pending: PendingLoadResult) {
        val result = pending.result
        if (pending.isRefresh) {
            totalPages = result.pageCount.coerceAtLeast(0)
        } else if (result.pageCount > 0) {
            totalPages = result.pageCount
        }

        currentPage = pending.requestedPage
        if (result.items.isEmpty() || (totalPages > 0 && currentPage >= totalPages)) {
            reachedEnd = true
        }

        if (pending.isRefresh) {
            adapter.setData(result.items)
            if (result.items.isNotEmpty()) gridView?.setSelectedPosition(0)
        } else {
            gridView?.let { rv ->
                rv.removeCallbacks(resumeImageLoadingRunnable)
                adapter.pauseImageLoading(rv)
            }
            adapter.addData(result.items)
            scheduleImageLoadingResume()
        }

        if (result.items.isNotEmpty()) {
            tvEmpty?.visibility = View.GONE
            if (pending.isRefresh && isResumed && !uiUpdatesDeferred) {
                (activity as? MainActivity)?.onPageDefaultCoverAvailable(typeId, result.items.first().sourceCover)
            }
        } else if (pending.isRefresh) {
            tvEmpty?.text = result.errorMessage ?: "暂无数据\n\n可能原因：\n1. 需要设置代理（设置→代理设置）\n2. API 地址不可访问\n3. 规则配置错误"
            tvEmpty?.visibility = View.VISIBLE
        }
        scheduleViewportFillCheck()
    }

    private fun applyPendingLoadResultIfReady() {
        if (uiUpdatesDeferred || !isResumed) return
        val pending = pendingLoadResult ?: return
        pendingLoadResult = null
        applyLoadResult(pending)
    }

    private fun scheduleImageLoadingResume() {
        val rv = gridView ?: return
        rv.removeCallbacks(resumeImageLoadingRunnable)
        rv.postDelayed(resumeImageLoadingRunnable, COVER_LOAD_RESUME_DELAY_MS)
    }

    fun setUiUpdatesDeferred(deferred: Boolean) {
        if (uiUpdatesDeferred == deferred) return
        uiUpdatesDeferred = deferred
        val rv = gridView
        if (deferred) {
            rv?.removeCallbacks(resumeImageLoadingRunnable)
            if (rv != null && ::adapter.isInitialized) adapter.pauseImageLoading(rv)
        } else if (isResumed) {
            startInitialLoadIfReady()
            applyPendingLoadResultIfReady()
            scheduleImageLoadingResume()
        }
    }

    fun getFeaturedCover(): SourceCover? {
        if (!::adapter.isInitialized || adapter.itemCount == 0) return null
        val selected = gridView?.selectedPosition
            ?.takeIf { it != RecyclerView.NO_POSITION }
            ?: 0
        return adapter.getItemOrNull(selected)?.sourceCover ?: adapter.getItemOrNull(0)?.sourceCover
    }

    fun focusFirstMediaItem(): Boolean {
        val rv = gridView ?: return false
        if (adapter.itemCount == 0) return false
        val rowStart = findFirstVisibleRowStart(rv)
        val selectedColumn = rv.selectedPosition
            .takeIf { it != RecyclerView.NO_POSITION }
            ?.rem(spanCount)
            ?: 0
        val rowEnd = minOf(rowStart + spanCount - 1, adapter.itemCount - 1)
        val targetPosition = (rowStart + selectedColumn).coerceAtMost(rowEnd)

        rv.setSelectedPosition(targetPosition, ViewHolderTask { holder ->
            holder.itemView.requestFocus()
        })
        return true
    }

    private fun moveFocusToPosition(rv: VerticalGridView, position: Int) {
        if (position !in 0 until adapter.itemCount) return
        rv.setSelectedPosition(position, ViewHolderTask { holder ->
            holder.itemView.requestFocus()
        })
    }

    private fun findFirstVisibleRowStart(rv: VerticalGridView): Int {
        var firstCompletelyVisible = RecyclerView.NO_POSITION
        var firstVisible = RecyclerView.NO_POSITION
        val viewportTop = rv.paddingTop
        val viewportBottom = rv.height - rv.paddingBottom

        for (index in 0 until rv.childCount) {
            val child = rv.getChildAt(index)
            val position = rv.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION) continue
            if (child.bottom > viewportTop && child.top < viewportBottom) {
                if (firstVisible == RecyclerView.NO_POSITION || position < firstVisible) {
                    firstVisible = position
                }
                if (child.top >= viewportTop && child.bottom <= viewportBottom &&
                    (firstCompletelyVisible == RecyclerView.NO_POSITION ||
                        position < firstCompletelyVisible)
                ) {
                    firstCompletelyVisible = position
                }
            }
        }

        val position = when {
            firstCompletelyVisible != RecyclerView.NO_POSITION -> firstCompletelyVisible
            firstVisible != RecyclerView.NO_POSITION -> firstVisible
            rv.selectedPosition != RecyclerView.NO_POSITION -> rv.selectedPosition
            else -> 0
        }
        return position - position % spanCount
    }

    override fun onDestroyView() {
        (activity as? MainActivity)?.unregisterCategoryPage(typeId, this)
        gridView?.let { rv ->
            rv.removeCallbacks(resumeImageLoadingRunnable)
            if (::adapter.isInitialized) adapter.pauseImageLoading(rv)
        }
        pendingLoadResult = null
        loadJob?.cancel()
        loadJob = null
        gridView = null
        progressBar = null
        tvEmpty = null
        super.onDestroyView()
    }
}
