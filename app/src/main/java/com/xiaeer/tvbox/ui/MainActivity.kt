package com.xiaeer.tvbox.ui

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.drawable.toDrawable
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.xiaeer.tvbox.BuildConfig
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.network.SourceCover
import com.xiaeer.tvbox.TVBoxApplication
import com.xiaeer.tvbox.data.AppDatabase
import com.xiaeer.tvbox.data.model.Source
import com.xiaeer.tvbox.parser.ParsedCategory
import com.xiaeer.tvbox.parser.FilterStateStore
import com.xiaeer.tvbox.parser.SourceRule
import com.xiaeer.tvbox.ui.adapter.CategoryTabAdapter
import com.xiaeer.tvbox.util.LogUtil
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil3.load
import coil3.request.crossfade
import coil3.request.placeholder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 主界面 - 分类标签 + ViewPager2 媒体网格
 * TV D-Pad 导航：顶部按钮栏 ↔ 分类标签 ↔ 媒体网格
 */
class MainActivity : BaseThemeActivity() {

    override val supportsDynamicCoverBackground: Boolean = true

    companion object {
        private const val CATEGORY_UI_RESUME_DELAY_MS = 220L
        private const val MINE_CATEGORY_ID = "local:mine"
        private val MINE_CATEGORY = ParsedCategory(MINE_CATEGORY_ID, "我的")
    }

    private lateinit var categoryAdapter: CategoryTabAdapter
    private lateinit var viewPager: ViewPager2
    private var categories: List<ParsedCategory> = emptyList()
    private var currentSource: Source? = null
    private var categoryLoadJob: Job? = null
    private var currentRule: SourceRule? = null
    private lateinit var filterStore: FilterStateStore
    private lateinit var filterStatus: TextView
    private data class FilterRowUi(
        val key: String,
        val defaultValue: String,
        val values: List<String>,
        val buttons: List<TextView>
    )
    private val categoryPages = mutableMapOf<String, CategoryPageFragment>()
    private var minePage: MineFragment? = null
    private var pendingMediaFocusPosition: Int? = null
    private val categoryUiHandler = Handler(Looper.getMainLooper())
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var categoryUiDeferred = false
    private var lastCategoryFocusChangeTime = 0L
    private val resumeCategoryUiRunnable = Runnable { resumeCurrentCategoryUiWhenReady() }
    /** 焦点层级：0=顶部按钮栏，1=分类标签，2=影视列表 */
    private var focusLevel = 0
    /** 双击退出计时 */
    private var backPressedTime = 0L
    /** 动态封面背景：记录最近一次触发的封面地址 */
    private var lastDynamicCover: SourceCover? = null

    private val pageChangeCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
            categoryAdapter.setSelectedPosition(position)
            findViewById<RecyclerView>(R.id.mGridViewCategory).smoothScrollToPosition(position)
            if (pendingMediaFocusPosition == position) {
                tryFocusPendingMediaPage()
            }
            updateFilterStatus()
        }

        override fun onPageScrollStateChanged(state: Int) {
            if (state == ViewPager2.SCROLL_STATE_IDLE) {
                resumeCurrentCategoryUiWhenReady()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // 先禁用顶部按钮的焦点，防止首次进入焦点停在 WiFi 图标
        disableTopBarFocus()

        initViews()
        applyCustomization()
        focusLevel = 1
        observeSources()
        setupBackPressCallback()
    }

    override fun onResume() {
        super.onResume()
        applyCustomization()
        syncDynamicCoverForActivePage(immediate = lastDynamicCover == null)
    }

    /** 临时禁用顶部栏焦点，等分类标签加载完再恢复 */
    private fun disableTopBarFocus() {
        val topLayout = findViewById<android.widget.LinearLayout>(R.id.topLayout)
        for (i in 0 until topLayout.childCount) {
            topLayout.getChildAt(i).isFocusable = false
        }
    }

    /** 恢复顶部栏焦点 */
    private fun enableTopBarFocus() {
        val topLayout = findViewById<android.widget.LinearLayout>(R.id.topLayout)
        for (i in 0 until topLayout.childCount) {
            val child = topLayout.getChildAt(i)
            if (child is ImageView && child.id != R.id.ivAppLogo) {
                child.isFocusable = true
            }
        }
    }

    /** 禁用分类标签所有子项的焦点，影视列表有焦点时防止逃出 */
    private fun disableCategoryTabsFocus() {
        val rvCategory = findViewById<RecyclerView>(R.id.mGridViewCategory)
        rvCategory.isFocusable = false
        rvCategory.isFocusableInTouchMode = false
        rvCategory.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
    }

    /** 恢复分类标签焦点 */
    private fun enableCategoryTabsFocus() {
        val rvCategory = findViewById<RecyclerView>(R.id.mGridViewCategory)
        // RecyclerView 容器本身不获取焦点，只允许分类子项获取焦点。
        rvCategory.isFocusable = false
        rvCategory.isFocusableInTouchMode = false
        rvCategory.descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
    }

    /** 注册返回键回调（兼容 Android 13+ predictive back） */
    private fun setupBackPressCallback() {
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                LogUtil.d("handleOnBackPressed focusLevel=$focusLevel")
                when (focusLevel) {
                    2 -> {
                        // 影视列表 → 分类标签
                        focusSelectedCategoryTab()
                    }
                    else -> {
                        // 分类标签或顶部按钮栏 → 双击退出
                        val now = System.currentTimeMillis()
                        if (now - backPressedTime < 2000) {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        } else {
                            backPressedTime = now
                            Toast.makeText(this@MainActivity, "再按一次返回键退出", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        })
    }

    /** 应用自定义名称和 Logo */
    private fun applyCustomization() {
        val prefs = getSharedPreferences("tvbox_prefs", MODE_PRIVATE)
        // 自定义名称
        val customName = prefs.getString("custom_app_name", null)
        val tvName = findViewById<TextView>(R.id.tvName)
        tvName.text = customName?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)
        // 自定义 Logo
        val logoUri = prefs.getString("custom_app_logo", null)
        val ivLogo = findViewById<ImageView>(R.id.ivAppLogo)
        if (!logoUri.isNullOrBlank()) {
            ivLogo.load(logoUri) {
                crossfade(true)
                placeholder(Color.TRANSPARENT.toDrawable())
            }
        } else {
            // 无自定义 Logo 时用 Coil 加载默认图标（自动按尺寸采样，避免模糊）
            ivLogo.load(R.mipmap.app_icon) {
                crossfade(true)
            }
        }
    }

    private fun initViews() {
        filterStore = FilterStateStore(this)
        filterStatus = findViewById(R.id.tvCategoryFilterStatus)
        val rvCategory = findViewById<RecyclerView>(R.id.mGridViewCategory)
        categoryAdapter = CategoryTabAdapter(
            onItemClick = { category, position ->
                deferCategoryUiUpdates()
                if (viewPager.currentItem == position) {
                    if (category.id != MINE_CATEGORY_ID) {
                        categoryPages[category.id]?.refresh()
                    }
                } else {
                    viewPager.currentItem = position
                }
            },
            onItemFocused = {
                updateFocusLevel(1)
                deferCategoryUiUpdates()
            },
            onDownKeyPressed = { position -> focusMediaPageFromCategory(position) },
            onMenuRequested = { anchor, position -> showCategoryMenu(anchor, position) }
        )
        rvCategory.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvCategory.itemAnimator = null
        rvCategory.adapter = categoryAdapter

        viewPager = findViewById(R.id.mViewPager)
        viewPager.isFocusable = false
        viewPager.isFocusableInTouchMode = false
        // ViewPager2 内部也是 RecyclerView，禁止容器抢走空页面的焦点。
        viewPager.getChildAt(0)?.apply {
            isFocusable = false
            isFocusableInTouchMode = false
        }
        viewPager.registerOnPageChangeCallback(pageChangeCallback)

        // WiFi 图标 -> 系统 WiFi 设置
        val btnWifi = findViewById<ImageView>(R.id.tvWifi)
        setupClickable(btnWifi) { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }

        // 搜索按钮
        val btnFind = findViewById<ImageView>(R.id.tvFind)
        setupClickable(btnFind) { openSearch() }

        // 左右箭头 -> 快速切换源
        val btnStyle = findViewById<ImageView>(R.id.tvStyle)
        setupClickable(btnStyle) { showSourceSwitchDialog() }

        // 四宫格 -> 功能面板菜单
        val btnDrawer = findViewById<ImageView>(R.id.tvDrawer)
        setupClickable(btnDrawer) { showFunctionMenu() }

        // 齿轮 -> 设置页
        val btnMenu = findViewById<ImageView>(R.id.tvMenu)
        setupClickable(btnMenu) { startActivity(Intent(this, SettingActivity::class.java)) }
    }

    /** 统一设置 click + D-Pad center 监听，下键聚焦到当前选中的导航项 */
    private fun setupClickable(view: android.view.View, action: () -> Unit) {
        view.setOnClickListener { action() }
        view.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                event.repeatCount == 0 &&
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            ) {
                focusSelectedCategoryTab()
                true
            } else {
                false
            }
        }
        view.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) focusLevel = 0
            val scale = if (hasFocus) 1.12f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.elevation = if (hasFocus) 6f * resources.displayMetrics.density else 0f
        }
    }

    override fun onStart() {
        super.onStart()
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val icon = findViewById<ImageView>(R.id.tvWifi)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()

            private fun refresh() {
                categoryUiHandler.post {
                    // 切换网络或重新进入首页时，旧回调可能仍在主线程排队。
                    if (networkCallback === this) updateWifiIcon(icon, manager.activeNetwork != null)
                }
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: RuntimeException) {
            LogUtil.e("Network callback registration failed", e)
        }
        updateWifiIcon(icon, manager.activeNetwork != null)
    }

    override fun onStop() {
        val callback = networkCallback
        networkCallback = null
        if (callback != null) {
            try {
                getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
            } catch (e: RuntimeException) {
                LogUtil.e("Network callback removal failed", e)
            }
        }
        super.onStop()
    }

    private fun updateWifiIcon(btnWifi: ImageView, connected: Boolean) {
        btnWifi.setImageResource(if (connected) R.drawable.hm_wifi_on else R.drawable.hm_wifi_no)
    }

    /** 快速切换源弹窗 */
    private fun showSourceSwitchDialog() {
        lifecycleScope.launch {
            try {
                val db = AppDatabase.getDatabase(this@MainActivity)
                val sources = db.sourceDao().getAllSync().filter { it.enabled }
                if (sources.isEmpty()) {
                    openSourceManage()
                    return@launch
                }
                val names = sources.map { it.name }.toTypedArray()
                val currentIdx = sources.indexOfFirst { it.id == currentSource?.id }.coerceAtLeast(0)
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("切换源")
                    .setSingleChoiceItems(names, currentIdx) { dialog, which ->
                        dialog.dismiss()
                        loadCategories(sources[which])
                    }
                    .show()
            } catch (e: Exception) {
                LogUtil.e("Source switch failed", e)
            }
        }
    }

    /** 功能面板菜单 */
    private fun showFunctionMenu() {
        val items = arrayOf("源管理", "代理设置")
        AlertDialog.Builder(this)
            .setTitle("功能")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> openSourceManage()
                    1 -> startActivity(Intent(this, ProxySettingActivity::class.java))
                }
            }
            .show()
    }

    private fun openSearch() {
        startActivity(Intent(this, SearchActivity::class.java))
    }

    private fun openSourceManage() {
        startActivity(Intent(this, SourceManageActivity::class.java))
    }

    private fun observeSources() {
        lifecycleScope.launch {
            try {
                TVBoxApplication.repository.ensureRulesMigrated()
                if (BuildConfig.BUILD_TYPE == "personal") {
                    syncPersonalSource()
                }

                // 从源管理返回时保留当前选择，首次添加或禁用当前源后自动刷新。
                val sourceDao = AppDatabase.getDatabase(this@MainActivity).sourceDao()
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    sourceDao.getAll().collect { sources ->
                        val selected = sources.firstOrNull { it.enabled && it.id == currentSource?.id }
                            ?: sources.firstOrNull { it.enabled }
                        if (selected == null) {
                            categoryLoadJob?.cancel()
                            currentSource = null
                            val message = if (sources.isEmpty()) {
                                "请在「设置 → 源管理」中添加点播源"
                            } else {
                                "请在「设置 → 源管理」中启用点播源"
                            }
                            showHomeLoadFailure(message)
                        } else if (selected != currentSource) {
                            loadCategories(selected)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e("Error loading sources", e)
                showHomeLoadFailure("加载源失败，请检查源配置")
            }
        }
    }

    private suspend fun syncPersonalSource() {
        try {
            val ruleJson = withContext(Dispatchers.IO) {
                assets.open("default_source.json").bufferedReader().use { it.readText() }
            }
            TVBoxApplication.repository.syncPersonalSource(ruleJson)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtil.e("Failed to import personal rule", e)
            Toast.makeText(this, "本地规则导入失败，请检查配置", Toast.LENGTH_LONG).show()
        }
    }

    private fun loadCategories(source: Source) {
        categoryLoadJob?.cancel()
        currentSource = source
        categoryLoadJob = lifecycleScope.launch {
            try {
                currentRule = TVBoxApplication.repository.getRule(source)
                val cats = TVBoxApplication.repository.fetchCategories(source)
                if (cats.isEmpty()) {
                    showHomeLoadFailure("无法加载分类，请检查网络或源配置")
                } else {
                    categories = listOf(MINE_CATEGORY) + cats
                    hideCategoryError()
                    categoryAdapter.setData(categories)
                    setupViewPager()
                    // “我的”固定在第一个，正常进入主页默认展示第一个远程分类。
                    focusSelectedCategoryTab()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e("Error loading categories", e)
                showHomeLoadFailure("加载分类失败，请检查网络或源配置")
            }
        }
    }

    private fun showHomeLoadFailure(message: String) {
        currentRule = null
        if (::filterStatus.isInitialized) filterStatus.visibility = View.GONE
        categories = listOf(MINE_CATEGORY)
        categoryAdapter.setData(categories)
        categoryPages.clear()
        minePage = null
        pendingMediaFocusPosition = null
        setupViewPager()
        showCategoryError(message)
        enableCategoryTabsFocus()
        focusSelectedCategoryTab()
    }

    private fun focusTopBar() {
        val wifi = findViewById<android.view.View>(R.id.tvWifi)
        wifi.post {
            if (wifi.requestFocus()) focusLevel = 0
        }
    }

    private fun showCategoryError(msg: String) {
        val tvError = findViewById<android.widget.TextView>(R.id.tvCategoryEmpty)
        tvError?.text = msg
        tvError?.visibility = android.view.View.VISIBLE
    }

    private fun hideCategoryError() {
        findViewById<android.widget.TextView>(R.id.tvCategoryEmpty)?.visibility = android.view.View.GONE
    }

    private fun setupViewPager() {
        val sourceId = currentSource?.id

        categoryUiHandler.removeCallbacks(resumeCategoryUiRunnable)
        categoryUiDeferred = false
        lastCategoryFocusChangeTime = 0L
        categoryPages.clear()
        minePage = null
        pendingMediaFocusPosition = null
        viewPager.offscreenPageLimit = 1
        viewPager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount() = categories.size
            override fun createFragment(position: Int): Fragment {
                val cat = categories[position]
                return if (cat.id == MINE_CATEGORY_ID) {
                    MineFragment()
                } else {
                    CategoryPageFragment.newInstance(requireNotNull(sourceId), cat.id)
                }
            }
        }
        val defaultPosition = if (categories.size > 1) 1 else 0
        categoryAdapter.setSelectedPosition(defaultPosition)
        viewPager.setCurrentItem(defaultPosition, false)
        updateFilterStatus()
    }

    private fun updateFilterStatus() {
        if (!::filterStatus.isInitialized || !::viewPager.isInitialized) return
        val source = currentSource
        val rule = currentRule
        val category = categories.getOrNull(viewPager.currentItem)
        if (source == null || rule == null || category == null || category.id == MINE_CATEGORY_ID) {
            filterStatus.visibility = View.GONE
            return
        }
        val available = filterStore.available(rule, category.id)
        if (available.isEmpty()) {
            filterStatus.visibility = View.GONE
            return
        }
        val values = filterStore.load(rule, source.id, category.id)
        val count = filterStore.activeCount(rule, category.id, values)
        if (count > 0) {
            filterStatus.text = getString(R.string.filter_count, count)
            filterStatus.visibility = View.VISIBLE
        } else {
            filterStatus.visibility = View.GONE
        }
    }

    private fun showCategoryMenu(anchor: View, position: Int) {
        val source = currentSource
        val rule = currentRule
        val category = categories.getOrNull(position)
        if (source == null || rule == null || category == null || category.id == MINE_CATEGORY_ID ||
            filterStore.available(rule, category.id).isEmpty()
        ) {
            Toast.makeText(this, "当前分类没有可用功能", Toast.LENGTH_SHORT).show()
            return
        }

        categoryAdapter.commitPendingSwitch()
        categoryAdapter.setSelectedPosition(position)
        if (viewPager.currentItem != position) viewPager.setCurrentItem(position, false)
        updateFilterStatus()

        val count = filterStore.activeCount(
            rule,
            category.id,
            filterStore.load(rule, source.id, category.id)
        )
        val content = layoutInflater.inflate(R.layout.popup_category_actions, null)
        val filterAction = content.findViewById<View>(R.id.actionFilter)
        content.findViewById<TextView>(R.id.tvFilterActionStatus).text =
            if (count > 0) "已选择 ${count} 项条件" else "未设置条件"

        var openingDialog = false
        val popup = PopupWindow(
            content,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
            isOutsideTouchable = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            elevation = 18f * resources.displayMetrics.density
            animationStyle = R.style.CategoryActionPopupAnimation
            setOnDismissListener {
                if (!openingDialog) anchor.post { anchor.requestFocus() }
            }
        }
        filterAction.setOnClickListener {
            if (!openingDialog) {
                openingDialog = true
                popup.dismiss()
                showFilterDialog(position)
            }
        }
        filterAction.setOnKeyListener { _, keyCode, event ->
            event.action == KeyEvent.ACTION_DOWN && keyCode in setOf(
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN
            )
        }

        content.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val anchorLocation = IntArray(2)
        anchor.getLocationOnScreen(anchorLocation)
        val margin = (16 * resources.displayMetrics.density).toInt()
        val maxLeft = resources.displayMetrics.widthPixels - content.measuredWidth - margin
        val popupLeft = anchorLocation[0].coerceAtMost(maxLeft).coerceAtLeast(margin)
        val xOffset = popupLeft - anchorLocation[0]
        val yOffset = (8 * resources.displayMetrics.density).toInt()
        popup.showAsDropDown(anchor, xOffset, yOffset)
        content.post {
            if (popup.isShowing) {
                filterAction.requestFocus()
            }
        }
    }

    private fun showFilterDialog(targetPosition: Int) {
        val source = currentSource ?: return
        val rule = currentRule ?: return
        val category = categories.getOrNull(targetPosition) ?: return
        categoryAdapter.cancelPendingSwitch()
        if (viewPager.currentItem != targetPosition) {
            categoryAdapter.setSelectedPosition(targetPosition)
            viewPager.setCurrentItem(targetPosition, false)
        }
        val filters = filterStore.available(rule, category.id)
        if (filters.isEmpty()) return
        val current = filterStore.load(rule, source.id, category.id)
        val draft = current.toMutableMap()
        val panel = layoutInflater.inflate(R.layout.dialog_filter_panel, null)
        panel.findViewById<TextView>(R.id.tvFilterTitle).text = getString(R.string.category_filter_title, category.name)
        val rowsContainer = panel.findViewById<ViewGroup>(R.id.filterRows)
        val resetButton = panel.findViewById<TextView>(R.id.btnFilterReset)
        val applyButton = panel.findViewById<TextView>(R.id.btnFilterApply)
        val rows = mutableListOf<FilterRowUi>()

        fun selectedButton(row: FilterRowUi): TextView {
            val index = row.values.indexOf(draft[row.key]).coerceAtLeast(0)
            return row.buttons.getOrElse(index) { row.buttons.first() }
        }

        fun renderSelections() {
            rows.forEach { row ->
                row.buttons.forEachIndexed { index, button ->
                    button.isSelected = row.values[index] == draft[row.key]
                }
            }
        }

        fun updateFocusGraph() {
            if (rows.isEmpty()) return
            rows.forEachIndexed { rowIndex, row ->
                val upId = if (rowIndex == 0) null else selectedButton(rows[rowIndex - 1]).id
                val downId = if (rowIndex == rows.lastIndex) {
                    applyButton.id
                } else {
                    selectedButton(rows[rowIndex + 1]).id
                }
                row.buttons.forEachIndexed { buttonIndex, button ->
                    button.nextFocusLeftId = row.buttons.getOrElse(buttonIndex - 1) { button }.id
                    button.nextFocusRightId = row.buttons.getOrElse(buttonIndex + 1) { button }.id
                    button.nextFocusUpId = upId ?: button.id
                    button.nextFocusDownId = downId
                }
            }
            val lastSelectedId = selectedButton(rows.last()).id
            resetButton.nextFocusUpId = lastSelectedId
            resetButton.nextFocusDownId = resetButton.id
            resetButton.nextFocusLeftId = resetButton.id
            resetButton.nextFocusRightId = applyButton.id
            applyButton.nextFocusUpId = lastSelectedId
            applyButton.nextFocusDownId = applyButton.id
            applyButton.nextFocusLeftId = resetButton.id
            applyButton.nextFocusRightId = applyButton.id
        }

        filters.forEach { filter ->
            val options = filter.optionsFor(category.id)
            if (options.isEmpty()) return@forEach
            val rowView = layoutInflater.inflate(R.layout.item_filter_row, rowsContainer, false)
            rowView.findViewById<TextView>(R.id.tvFilterRowLabel).text = filter.label
            val optionContainer = rowView.findViewById<ViewGroup>(R.id.filterOptionContainer)
            val buttons = options.mapIndexed { optionIndex, option ->
                (layoutInflater.inflate(
                    R.layout.item_filter_option,
                    optionContainer,
                    false
                ) as TextView).apply {
                    if (optionIndex == options.lastIndex) {
                        (layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                            params.marginEnd = (16 * resources.displayMetrics.density).toInt()
                            layoutParams = params
                        }
                    }
                    id = View.generateViewId()
                    text = option.label
                    setOnClickListener {
                        draft[filter.key] = option.value
                        renderSelections()
                        updateFocusGraph()
                    }
                    setOnFocusChangeListener { view, hasFocus ->
                        val scale = if (hasFocus) 1.05f else 1f
                        view.animate().scaleX(scale).scaleY(scale).setDuration(100).start()
                        view.elevation = if (hasFocus) 8f * resources.displayMetrics.density else 0f
                    }
                    optionContainer.addView(this)
                }
            }
            rows += FilterRowUi(
                key = filter.key,
                defaultValue = filter.defaultValue,
                values = options.map { it.value },
                buttons = buttons
            )
            rowsContainer.addView(rowView)
        }

        if (rows.isEmpty()) return
        renderSelections()
        updateFocusGraph()

        val dialog = Dialog(this).apply {
            setContentView(panel)
            setCanceledOnTouchOutside(true)
        }
        val bindActionFocus = View.OnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.05f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
            v.elevation = if (hasFocus) 8f * resources.displayMetrics.density else 0f
        }
        resetButton.onFocusChangeListener = bindActionFocus
        applyButton.onFocusChangeListener = bindActionFocus
        resetButton.setOnClickListener {
            rows.forEach { row -> draft[row.key] = row.defaultValue }
            renderSelections()
            updateFocusGraph()
        }
        applyButton.setOnClickListener {
            val values = rows.associate { row -> row.key to (draft[row.key] ?: row.defaultValue) }
            filterStore.save(source.id, category.id, values)
            categoryPages[category.id]?.applyFilters(values)
            updateFilterStatus()
            dialog.dismiss()
        }
        dialog.setOnDismissListener { focusSelectedCategoryTab() }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply { dimAmount = 0.58f }
            setLayout(
                (resources.displayMetrics.widthPixels * 0.88f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
        panel.post { selectedButton(rows.first()).requestFocus() }
    }

    /** 从影视列表上键回到导航栏时，聚焦到当前选中的导航项 */
    fun focusSelectedCategoryTab() {
        enableCategoryTabsFocus()
        val rvCategory = findViewById<RecyclerView>(R.id.mGridViewCategory)
        val pos = categoryAdapter.getSelectedPosition()
        if (pos !in categories.indices) {
            enableTopBarFocus()
            focusTopBar()
            return
        }
        rvCategory.scrollToPosition(pos)
        rvCategory.post {
            val holder = rvCategory.findViewHolderForAdapterPosition(pos)
            if (holder?.itemView?.requestFocus() == true) {
                enableTopBarFocus()
                focusLevel = 1
            } else {
                rvCategory.post {
                    val retryHolder = rvCategory.findViewHolderForAdapterPosition(pos)
                    if (retryHolder?.itemView?.requestFocus() == true) {
                        enableTopBarFocus()
                        focusLevel = 1
                    } else {
                        enableTopBarFocus()
                        focusTopBar()
                    }
                }
            }
        }
    }

    private fun focusMediaPageFromCategory(position: Int) {
        if (position !in categories.indices) return
        pendingMediaFocusPosition = position
        categoryAdapter.commitPendingSwitch()
        if (viewPager.currentItem == position && viewPager.scrollState == ViewPager2.SCROLL_STATE_IDLE) {
            tryFocusPendingMediaPage()
        }
    }

    private fun tryFocusPendingMediaPage() {
        val position = pendingMediaFocusPosition ?: return
        if (viewPager.currentItem != position) return
        val category = categories.getOrNull(position) ?: run {
            pendingMediaFocusPosition = null
            return
        }
        if (category.id == MINE_CATEGORY_ID) {
            val page = minePage ?: return
            pendingMediaFocusPosition = null
            page.focusFirstItem()
        } else {
            val page = categoryPages[category.id] ?: return
            pendingMediaFocusPosition = null
            page.focusFirstMediaItem()
        }
    }

    fun registerMinePage(fragment: MineFragment) {
        minePage = fragment
        fragment.setUiUpdatesDeferred(categoryUiDeferred || viewPager.currentItem != 0)
        if (pendingMediaFocusPosition == 0) tryFocusPendingMediaPage()
    }

    fun unregisterMinePage(fragment: MineFragment) {
        if (minePage === fragment) minePage = null
    }

    fun registerCategoryPage(typeId: String, fragment: CategoryPageFragment) {
        categoryPages[typeId] = fragment
        val currentTypeId = categories.getOrNull(viewPager.currentItem)?.id
        fragment.setUiUpdatesDeferred(categoryUiDeferred || typeId != currentTypeId)
        val position = pendingMediaFocusPosition
        if (position != null && categories.getOrNull(position)?.id == typeId) {
            tryFocusPendingMediaPage()
        }
    }

    fun unregisterCategoryPage(typeId: String, fragment: CategoryPageFragment) {
        if (categoryPages[typeId] === fragment) categoryPages.remove(typeId)
    }

    private fun deferCategoryUiUpdates() {
        categoryUiDeferred = true
        lastCategoryFocusChangeTime = SystemClock.uptimeMillis()
        categoryUiHandler.removeCallbacks(resumeCategoryUiRunnable)
        categoryPages.values.forEach { it.setUiUpdatesDeferred(true) }
        minePage?.setUiUpdatesDeferred(true)
        categoryUiHandler.postDelayed(resumeCategoryUiRunnable, CATEGORY_UI_RESUME_DELAY_MS)
    }

    private fun resumeCurrentCategoryUiWhenReady() {
        if (!::viewPager.isInitialized) return
        val elapsed = SystemClock.uptimeMillis() - lastCategoryFocusChangeTime
        val remainingDelay = CATEGORY_UI_RESUME_DELAY_MS - elapsed
        if (categoryUiDeferred && remainingDelay > 0) {
            categoryUiHandler.removeCallbacks(resumeCategoryUiRunnable)
            categoryUiHandler.postDelayed(resumeCategoryUiRunnable, remainingDelay)
            return
        }
        if (viewPager.scrollState != ViewPager2.SCROLL_STATE_IDLE) return

        categoryUiDeferred = false
        val typeId = categories.getOrNull(viewPager.currentItem)?.id ?: return
        if (typeId == MINE_CATEGORY_ID) {
            minePage?.setUiUpdatesDeferred(false)
        } else {
            categoryPages[typeId]?.setUiUpdatesDeferred(false)
        }
        syncDynamicCoverForActivePage(immediate = false)
    }

    /** 首页影片卡片获得焦点时，触发动态封面背景切换 */
    fun onMediaCoverFocused(cover: SourceCover?) {
        if (cover == null) return
        lastDynamicCover = cover
        globalBackgroundView?.setDynamicCover(cover, immediate = false)
    }

    /** 分类首屏加载完成后，若当前正好展示该分类则提供默认封面给动态背景 */
    fun onPageDefaultCoverAvailable(typeId: String, cover: SourceCover?) {
        if (!::viewPager.isInitialized) return
        val activeTypeId = categories.getOrNull(viewPager.currentItem)?.id ?: return
        if (activeTypeId != typeId) return
        if (cover == null) return
        val isInitial = lastDynamicCover == null
        lastDynamicCover = cover
        globalBackgroundView?.setDynamicCover(cover, immediate = isInitial)
    }

    private fun syncDynamicCoverForActivePage(immediate: Boolean) {
        if (!::viewPager.isInitialized || categories.isEmpty()) return
        val typeId = categories.getOrNull(viewPager.currentItem)?.id ?: return
        val cover = if (typeId == MINE_CATEGORY_ID) {
            minePage?.getFeaturedCover()
        } else {
            categoryPages[typeId]?.getFeaturedCover()
        } ?: lastDynamicCover
        if (cover != null) {
            lastDynamicCover = cover
            globalBackgroundView?.setDynamicCover(cover, immediate = immediate)
        }
    }


    /** 更新焦点层级（供 Fragment 调用） */
    fun updateFocusLevel(level: Int) {
        if (level != focusLevel) {
            focusLevel = level
            if (level == 2) {
                // 影视列表有焦点时禁用顶部栏和分类标签所有子项，防止焦点逃出
                disableTopBarFocus()
                disableCategoryTabsFocus()
            } else if (level == 1) {
                // 焦点回到分类标签时恢复
                enableTopBarFocus()
                enableCategoryTabsFocus()
            }
        }
    }

    override fun onDestroy() {
        categoryUiHandler.removeCallbacks(resumeCategoryUiRunnable)
        if (::viewPager.isInitialized) {
            viewPager.unregisterOnPageChangeCallback(pageChangeCallback)
        }
        if (::categoryAdapter.isInitialized) {
            categoryAdapter.cancelPendingSwitch()
        }
        categoryPages.clear()
        minePage = null
        super.onDestroy()
    }
}
