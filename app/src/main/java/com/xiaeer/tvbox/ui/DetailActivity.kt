package com.xiaeer.tvbox.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit
import androidx.appcompat.app.AlertDialog
import androidx.activity.addCallback
import androidx.lifecycle.lifecycleScope
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.graphics.Color
import android.graphics.Bitmap as AndroidBitmap
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import coil3.load
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.request.crossfade
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.network.SourceCover
import com.xiaeer.tvbox.TVBoxApplication
import com.xiaeer.tvbox.data.AppDatabase
import com.xiaeer.tvbox.data.SearchVariantPayload
import com.xiaeer.tvbox.data.model.PlaybackProgress
import com.xiaeer.tvbox.data.model.Source
import com.xiaeer.tvbox.parser.ParsedEpisode
import com.xiaeer.tvbox.parser.ParsedPlayGroup
import com.xiaeer.tvbox.player.PlaybackManager
import com.xiaeer.tvbox.ui.adapter.EpisodeAdapter
import com.xiaeer.tvbox.ui.adapter.EpisodeRangeAdapter
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.Date

/**
 * 详情页 - 顶部信息区（左小窗预览 + 右信息 + 全屏/收藏按钮）+ 标签栏 + 选集区
 *
 * 小窗预览默认播放第一集或上次播放的集数（静音）。
 * 点击全屏按钮或小窗预览确认键进入全屏播放页。
 */
class DetailActivity : BaseThemeActivity() {

    override val enableGlobalBackground: Boolean = false

    companion object {
        const val EXTRA_SEARCH_VARIANTS = "search_variants_v2"
        private const val PREFS_NAME = "tvbox_prefs"
        private const val KEY_AUTO_PLAY_NEXT = "auto_play_next_episode"
        private const val EPISODES_PER_RANGE = 10
        private const val PLAYBACK_SAVE_INTERVAL_MS = 15_000L
        private val SEARCH_VARIANT_JSON = Json { ignoreUnknownKeys = true }

        internal fun resolveNextAutoEpisodeIndex(
            autoPlayEnabled: Boolean,
            currentIndex: Int,
            totalEpisodes: Int
        ): Int? {
            if (!autoPlayEnabled || currentIndex < 0) return null
            val next = currentIndex + 1
            return if (next < totalEpisodes) next else null
        }
    }

    private lateinit var episodeAdapter: EpisodeAdapter
    private var rangeAdapter: EpisodeRangeAdapter? = null
    private lateinit var rvEpisodes: RecyclerView
    private lateinit var rvRanges: RecyclerView
    private lateinit var llTabs: LinearLayout
    private lateinit var playerViewPreview: PlayerView
    private lateinit var previewPlaceholder: LinearLayout
    private lateinit var tvPreviewEpisodeHint: TextView

    // 背景层：主调色全屏背景 + 右上角清晰封面淡化融入
    private lateinit var ivDetailBg: com.xiaeer.tvbox.ui.view.FadeEdgeImageView
    private lateinit var vMainColorBg: View

    private var sourceId: String? = null
    private var vodId: String? = null
    private var contentId: String? = null
    private var variantId: String? = null
    private var requestedMediaType: String? = null
    private var isFavorite = false
    private var autoPlayNextEpisode = true
    private var detailTitle: String = ""
    private lateinit var btnAutoNext: Button

    private var playGroups: List<ParsedPlayGroup> = emptyList()
    private var selectedGroupIndex = 0
    private val allEpisodes: List<ParsedEpisode>
        get() = playGroups.getOrNull(selectedGroupIndex)?.episodes.orEmpty()
    private var detailMeta: List<String> = emptyList()
    private var currentRangeIndex = 0
    private var previewEpisodeIndex = 0

    // 小窗播放器
    private var previewPlayer: PlaybackManager? = null
    private var playbackSource: Source? = null
    private var paletteJob: Job? = null
    private var detailJob: Job? = null
    private var reloadDetail = true
    private var resolveJob: Job? = null
    private var inForeground = false
    private var playRequested = true
    private var streamAttached = false
    private var playbackFailed = false
    private var resumePositionMs = 0L
    private var resumeDurationMs = 0L

    // 全屏播放相关
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var previewContainer: FrameLayout
    private lateinit var tvPreviewFullscreenHint: TextView
    private var isFullscreen = false
    private var fullscreenReturnFocus: View? = null
    private var suppressFullscreenConfirm = false
    // 全屏控制层视图（由 overlay_fullscreen_controls.xml 统一管理）
    private var fullscreenHudRoot: View? = null
    private var fullscreenTitle: TextView? = null
    private var fullscreenAutoNextStatus: TextView? = null
    private var fullscreenClock: TextView? = null
    private var fullscreenCenterPauseBadge: View? = null
    private var fullscreenPlayStatusIcon: ImageView? = null
    private var fullscreenPositionText: TextView? = null
    private var fullscreenDurationText: TextView? = null
    private var fullscreenProgressBar: ProgressBar? = null
    private var fullscreenUpdateRunnable: Runnable? = null
    private var fullscreenClockUpdateRunnable: Runnable? = null
    // 长按快进/快退
    private var longSeekRunnable: Runnable? = null
    private val playbackSaveHandler = Handler(Looper.getMainLooper())
    private var playbackSaveJob: Job? = null
    private var lastSavedEpisode: ParsedEpisode? = null
    private var lastSavedPosition = -1L
    private var recoveryDialogShowing = false
    private var searchVariants: List<SearchVariantPayload> = emptyList()
    private val attemptedSearchVariants = mutableSetOf<Pair<String, String>>()
    private val periodicPlaybackSave = object : Runnable {
        override fun run() {
            saveCurrentPlaybackPosition()
            playbackSaveHandler.postDelayed(this, PLAYBACK_SAVE_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)

        // 保持屏幕常亮，防止进入屏保
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        sourceId = intent.getStringExtra("source_id")
        vodId = intent.getStringExtra("vod_id")
        contentId = intent.getStringExtra("content_id")
        variantId = intent.getStringExtra("variant_id")
        requestedMediaType = intent.getStringExtra("media_type")
        searchVariants = intent.getStringExtra(EXTRA_SEARCH_VARIANTS)?.let { raw ->
            runCatching { SEARCH_VARIANT_JSON.decodeFromString<List<SearchVariantPayload>>(raw) }
                .getOrDefault(emptyList())
        }.orEmpty()
        val title = intent.getStringExtra("title") ?: ""

        findViewById<TextView>(R.id.tvDetailTitle).text = title

        rvEpisodes = findViewById(R.id.rvEpisodes)
        rvRanges = findViewById(R.id.rvEpisodeRanges)
        llTabs = findViewById(R.id.llTabs)
        playerViewPreview = findViewById(R.id.playerViewPreview)
        previewPlaceholder = findViewById(R.id.previewPlaceholder)
        tvPreviewEpisodeHint = findViewById(R.id.tvPreviewEpisodeHint)
        previewContainer = findViewById(R.id.previewContainer)
        tvPreviewFullscreenHint = findViewById(R.id.tvPreviewFullscreenHint)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        ivDetailBg = findViewById(R.id.ivDetailBg)
        vMainColorBg = findViewById(R.id.vMainColorBg)

        // 预览视频圆角裁剪（与 bg_preview_container.xml 14dp 保持一致）
        val density = resources.displayMetrics.density
        val cornerRadius = 14f * density
        previewContainer.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(
                    0, 0, view.width, view.height, cornerRadius
                )
            }
        }
        previewContainer.clipToOutline = true

        // 按屏幕宽度比例设置封面背景尺寸：从屏幕水平中点开始向右延伸，高度填满
        setupCoverBgSize()

        rvEpisodes.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvRanges.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        // 高频切集只更新高亮，避免 RecyclerView 的换项动画与焦点缩放争用同一视图。
        rvEpisodes.itemAnimator = null
        rvRanges.itemAnimator = null

        val buttonFocusListener = View.OnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.06f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.elevation = if (hasFocus) 8f * density else 0f
        }

        // 全屏播放按钮
        val btnFullscreen = findViewById<Button>(R.id.btnFullscreen)
        setButtonStartIcon(btnFullscreen, R.drawable.ic_play_filled)
        btnFullscreen.onFocusChangeListener = buttonFocusListener
        btnFullscreen.setOnClickListener {
            enterFullscreen(btnFullscreen)
        }

        // 小窗预览统一由外层容器处理点击，避免 PlayerView 与容器重复响应确认键
        previewContainer.setOnClickListener {
            enterFullscreen(previewContainer)
        }
        previewContainer.setOnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.02f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(130).start()
            v.elevation = if (hasFocus) 14f * density else 8f * density
            tvPreviewFullscreenHint.visibility = if (hasFocus && !isFullscreen) View.VISIBLE else View.GONE
        }

        // 小窗预览 D-Pad 确认键进入全屏
        previewContainer.setOnKeyListener { _, keyCode, event ->
            if (
                event.action == KeyEvent.ACTION_UP &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                // 进入全屏会立即切换焦点，防止当前确认键的 UP 事件继续触发暂停
                suppressFullscreenConfirm = true
                enterFullscreen(previewContainer)
                fullscreenContainer.post { suppressFullscreenConfirm = false }
                true
            } else {
                false
            }
        }
        previewContainer.isFocusable = true
        previewContainer.isFocusableInTouchMode = true

        // 收藏按钮
        val btnFavorite = findViewById<Button>(R.id.btnFavorite)
        setButtonStartIcon(btnFavorite, R.drawable.ic_favorite_outline)
        btnFavorite.onFocusChangeListener = buttonFocusListener
        btnFavorite.isEnabled = false
        btnFavorite.setOnClickListener {
            contentId?.let { id ->
                lifecycleScope.launch {
                    isFavorite = !isFavorite
                    TVBoxApplication.repository.setFavorite(id, isFavorite)
                    updateFavoriteButton(btnFavorite)
                }
            }
        }

        // 播完自动下一集开关（默认开启，持久化到 tvbox_prefs，可随时关闭）
        autoPlayNextEpisode = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_AUTO_PLAY_NEXT, true)
        btnAutoNext = findViewById(R.id.btnAutoNext)
        setButtonStartIcon(btnAutoNext, R.drawable.ic_auto_next)
        btnAutoNext.onFocusChangeListener = buttonFocusListener
        updateAutoNextUi()
        btnAutoNext.setOnClickListener {
            toggleAutoPlayNext()
        }

        playRequested = savedInstanceState?.getBoolean("playRequested", true) ?: true

        // 使用 OnBackPressedDispatcher 处理返回键（全屏时先退出全屏）
        onBackPressedDispatcher.addCallback(this) {
            if (isFullscreen) {
                exitFullscreen()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    private fun loadDetail(allowReresolve: Boolean = true) {
        val sid = sourceId ?: run {
            LogUtil.e("loadDetail: sourceId is null")
            showSourceRecoveryDialog()
            return
        }
        val vid = vodId ?: run {
            LogUtil.e("loadDetail: vodId is null")
            return
        }

        LogUtil.d("Loading media details")

        reloadDetail = false
        detailJob = lifecycleScope.launch {
            try {
                val db = AppDatabase.getDatabase(this@DetailActivity)
                val source = db.sourceDao().getById(sid) ?: run {
                    LogUtil.e("loadDetail: source not found in db")
                    if (tryNextSearchVariant(sid, vid)) return@launch
                    variantId?.let { TVBoxApplication.repository.markVariantInvalid(it) }
                    showSourceRecoveryDialog()
                    return@launch
                }

                if (!source.enabled) {
                    if (tryNextSearchVariant(sid, vid)) return@launch
                    showDisabledSource()
                    return@launch
                }

                val item = TVBoxApplication.repository.fetchDetail(source, vid) ?: run {
                    if (!db.sourceDao().isEnabled(sid)) {
                        if (tryNextSearchVariant(sid, vid)) return@launch
                        showDisabledSource()
                        return@launch
                    }
                    LogUtil.e("loadDetail: fetchDetail returned null")
                    if (tryNextSearchVariant(sid, vid)) return@launch
                    val resolved = if (allowReresolve) {
                        variantId?.let { TVBoxApplication.repository.reresolveVariant(it) }
                    } else null
                    if (resolved != null && resolved.sourceId != null) {
                        sourceId = resolved.sourceId
                        vodId = resolved.mediaId
                        variantId = resolved.id
                        loadDetail(false)
                    } else {
                        variantId?.let { TVBoxApplication.repository.markVariantInvalid(it) }
                        showSourceRecoveryDialog()
                    }
                    return@launch
                }

                val detailedItem = if (item.mediaType.isNullOrBlank() && !requestedMediaType.isNullOrBlank()) {
                    item.copy(mediaType = requestedMediaType)
                } else item
                val registered = TVBoxApplication.repository.registerMediaVariant(
                    source = source,
                    item = detailedItem,
                    preferredContentId = contentId
                ) ?: run {
                    if (!tryNextSearchVariant(sid, vid)) showDisabledSource()
                    return@launch
                }
                contentId = registered.contentId
                variantId = registered.variantId
                sourceId = source.id
                vodId = detailedItem.id

                // 填充详情
                detailTitle = item.title
                playGroups = item.playGroups
                val history = TVBoxApplication.repository.latestProgress(registered.variantId)
                val favorite = db.mediaContentDao().getById(registered.contentId)?.favoriteAt != null
                selectedGroupIndex = playGroups.indexOfFirst { it.id == history?.playGroupId }.coerceAtLeast(0)
                val savedIndex = history?.let { resumeIndex(it) }
                previewEpisodeIndex = savedIndex ?: 0
                resumePositionMs = if (savedIndex != null) history.position else 0L
                resumeDurationMs = if (savedIndex != null) history.duration else 0L
                findViewById<TextView>(R.id.tvDetailTitle).text = item.title

                // 年份 · 地区 · 全集数
                detailMeta = listOfNotNull(
                    item.year?.takeIf { it.isNotBlank() },
                    item.area?.takeIf { it.isNotBlank() },
                )
                updateDetailMeta()

                // 影视信息：导演/主演
                val infoText = buildString {
                    item.director?.takeIf { it.isNotBlank() }?.let { append("导演：$it") }
                    item.actor?.takeIf { it.isNotBlank() }?.let {
                        if (isNotEmpty()) append("\n")
                        append("主演：$it")
                    }
                }
                val summaryText = item.summary?.trim().orEmpty()
                val tvInfo = findViewById<TextView>(R.id.tvDetailInfo)
                val tvSummary = findViewById<TextView>(R.id.tvDetailSummary)
                val divider = findViewById<View>(R.id.vDetailInfoDivider)
                val infoBox = findViewById<LinearLayout>(R.id.infoContainer)

                tvInfo.text = infoText
                tvInfo.visibility = if (infoText.isNotEmpty()) View.VISIBLE else View.GONE
                tvSummary.text = summaryText
                tvSummary.visibility = if (summaryText.isNotEmpty()) View.VISIBLE else View.GONE
                divider.visibility = if (infoText.isNotEmpty() && summaryText.isNotEmpty()) View.VISIBLE else View.GONE
                infoBox.visibility = if (infoText.isNotEmpty() || summaryText.isNotEmpty()) View.VISIBLE else View.INVISIBLE

                // 预览占位：黑色背景 + 居中文字提示，不展示影片封面
                // 播放集数需要等待历史记录查询完成后再显示，避免先错误显示第 1 集
                tvPreviewEpisodeHint.text = detailTitle
                previewPlaceholder.visibility = View.VISIBLE

                // 应用沉浸式背景（模糊封面 + 主调色融合）
                applyDetailBackground(SourceCover.from(source.id, item.cover))

                playbackSource = source
                setupTabs()
                setupEpisodes()
                syncEpisodeSelection()
                resumeSelection()
                isFavorite = favorite
                findViewById<Button>(R.id.btnFavorite).let {
                    it.isEnabled = true
                    updateFavoriteButton(it)
                }

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e("Error loading detail", e)
            }
        }
    }

    /**
     * 应用沉浸式背景：
     * - 全局背景：从封面提取主调色并压暗。
     * - 右上角清晰封面：用 FadeEdgeImageView 边缘羽化，自然融入主调色背景。
     */
    private fun applyDetailBackground(cover: SourceCover?) {
        paletteJob?.cancel()
        ivDetailBg.animate().cancel()
        ivDetailBg.alpha = 0f
        ivDetailBg.load(cover) {
            size(ivDetailBg.layoutParams.width, ivDetailBg.layoutParams.height)
            crossfade(false)
            allowHardware(false)
            bitmapConfig(AndroidBitmap.Config.ARGB_8888)
            listener(onSuccess = { _, result ->
                val bitmap = (result.image as? coil3.BitmapImage)?.bitmap ?: return@listener
                ivDetailBg.animate().alpha(1f).setDuration(600).start()
                paletteJob = lifecycleScope.launch {
                    val color = withContext(Dispatchers.Default) {
                        Palette.from(bitmap).resizeBitmapArea(96 * 96).generate()
                            .getDominantColor(0xFF161B26.toInt())
                    }
                    vMainColorBg.setBackgroundColor(ColorUtils.blendARGB(color, Color.BLACK, 0.72f))
                }
            })
        }
    }

    /**
     * 封面背景：从屏幕左侧水平中点开始，向右延伸到屏幕边缘，高度填满
     */
    private fun setupCoverBgSize() {
        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels

        // 封面宽度从屏幕中点到右边缘
        val coverWidth = (screenWidth * 0.5f).toInt()

        ivDetailBg.layoutParams.width = coverWidth
        ivDetailBg.layoutParams.height = metrics.heightPixels
        ivDetailBg.cornerRadius = 0f
        ivDetailBg.requestLayout()
    }

    private fun initPreviewPlayer(): PlaybackManager {
        val player = PlaybackManager(this)
        previewPlayer = player
        player.initPlayer(playerViewPreview)
        player.setOnFirstFrameRenderedListener {
            if (previewPlayer === player) previewPlaceholder.visibility = View.GONE
        }
        player.setOnPlaybackEndedListener {
            if (previewPlayer === player && inForeground) handlePlaybackEnded()
        }
        player.setPlaybackErrorListener { error ->
            if (previewPlayer === player && inForeground) {
                LogUtil.e("Playback failed", error)
                showPlaybackFailure(player.getCurrentPosition())
            }
        }
        return player
    }

    private fun playSelection(position: Long = 0L, duration: Long = 0L) {
        resolveJob?.cancel()
        stopPeriodicPlaybackSave()
        streamAttached = false
        playbackFailed = false
        resumePositionMs = position
        resumeDurationMs = duration
        previewPlayer?.clearStream()
        resumeSelection()
    }

    private fun resumeSelection() {
        if (!inForeground || isFinishing || playbackFailed || resolveJob?.isActive == true) return
        val source = playbackSource ?: return
        val mediaId = vodId ?: return
        val episode = allEpisodes.getOrNull(previewEpisodeIndex) ?: return
        val player = previewPlayer ?: initPreviewPlayer()
        if (streamAttached) {
            if (playRequested && !player.isEnded()) {
                player.resume()
                startPeriodicPlaybackSave()
            }
            return
        }
        previewPlaceholder.visibility = View.VISIBLE
        val label = episode.title ?: "第${episode.index}集"
        tvPreviewEpisodeHint.text = getString(R.string.preview_episode_hint, detailTitle, label)
        resolveJob = lifecycleScope.launch {
            try {
                val stream = TVBoxApplication.repository.resolvePlayStream(source, mediaId, episode)
                ensureActive()
                if (!inForeground || previewPlayer !== player || isFinishing) return@launch
                if (stream == null) {
                    showPlaybackFailure(resumePositionMs)
                    return@launch
                }
                player.play(source.id, stream, resumePositionMs, playRequested)
                streamAttached = true
                if (playRequested) startPeriodicPlaybackSave()
                if (isFullscreen) showFullscreenTitleTemporarily()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                LogUtil.e("Failed to resolve episode", e)
                showPlaybackFailure(resumePositionMs)
            }
        }
    }

    private fun showPlaybackFailure(position: Long) {
        playbackFailed = true
        stopPeriodicPlaybackSave()
        if (isFinishing || isDestroyed || recoveryDialogShowing) return
        recoveryDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle(R.string.episode_failed)
            .setPositiveButton(R.string.retry_episode) { _, _ ->
                recoveryDialogShowing = false
                playSelection(position)
            }
            .setNeutralButton(R.string.other_sources) { _, _ ->
                recoveryDialogShowing = false
                showSourceRecoveryDialog()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> recoveryDialogShowing = false }
            .setOnCancelListener { recoveryDialogShowing = false }
            .show()
    }

    /**
     * 进入全屏播放（复用预览播放器，不重新加载视频）
     * 把 playerViewPreview 从小窗容器移到全屏覆盖层，取消静音
     */
    private fun enterFullscreen(returnFocus: View) {
        if (isFullscreen || allEpisodes.isEmpty()) return
        isFullscreen = true
        fullscreenReturnFocus = returnFocus

        // 记录 playerViewPreview 在小窗容器中的位置（退出时恢复）
        // 先从 previewContainer 移除，加到 fullscreenContainer
        (playerViewPreview.parent as? ViewGroup)?.removeView(playerViewPreview)
        fullscreenContainer.addView(
            playerViewPreview,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 复用 XML 定义的影院级全屏控制蒙版（上下渐变 + 圆角进度条 + 矢量状态图标）
        if (fullscreenHudRoot == null) {
            val hud = LayoutInflater.from(this).inflate(
                R.layout.overlay_fullscreen_controls,
                fullscreenContainer,
                false
            )
            fullscreenHudRoot = hud
            fullscreenTitle = hud.findViewById(R.id.tvFullscreenTitle)
            fullscreenAutoNextStatus = hud.findViewById(R.id.tvFullscreenAutoNextStatus)
            fullscreenAutoNextStatus?.setOnClickListener { toggleAutoPlayNext() }
            fullscreenClock = hud.findViewById(R.id.tvFullscreenClock)
            fullscreenCenterPauseBadge = hud.findViewById(R.id.fullscreenCenterPauseBadge)
            fullscreenPlayStatusIcon = hud.findViewById(R.id.ivFullscreenPlayStatus)
            fullscreenPositionText = hud.findViewById(R.id.tvFullscreenPosition)
            fullscreenDurationText = hud.findViewById(R.id.tvFullscreenDuration)
            fullscreenProgressBar = hud.findViewById(R.id.pbFullscreenProgress)
            fullscreenContainer.addView(hud)
        }
        fullscreenHudRoot?.bringToFront()
        tvPreviewFullscreenHint.visibility = View.GONE
        updateAutoNextUi()
        updateFullscreenTitle()

        // 显示全屏覆盖层
        fullscreenContainer.visibility = View.VISIBLE

        // 显示标题3秒
        showFullscreenTitleTemporarily()

        // 全屏时按键控制
        fullscreenContainer.isFocusable = true
        fullscreenContainer.isFocusableInTouchMode = true
        fullscreenContainer.requestFocus()
        fullscreenContainer.setOnKeyListener { _, keyCode, event ->
            when (keyCode) {
                // 左右快进/快退：短按 10s，长按持续快进
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        startLongSeek(-10000)
                    } else if (event.action == KeyEvent.ACTION_UP) {
                        stopLongSeek()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        startLongSeek(10000)
                    } else if (event.action == KeyEvent.ACTION_UP) {
                        stopLongSeek()
                    }
                    true
                }
                // 上键：显示标题 + 上一集
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (event.action == KeyEvent.ACTION_UP) {
                        stopLongSeek()
                        if (previewEpisodeIndex > 0) {
                            switchToEpisode(previewEpisodeIndex - 1)
                        } else {
                            showFullscreenTitleTemporarily()
                        }
                    }
                    true
                }
                // 下键：下一集
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_UP) {
                        stopLongSeek()
                        if (previewEpisodeIndex < allEpisodes.lastIndex) {
                            switchToEpisode(previewEpisodeIndex + 1)
                        } else {
                            showFullscreenTitleTemporarily()
                        }
                    }
                    true
                }
                // 菜单键：全屏下快捷开关自动连播下一集
                KeyEvent.KEYCODE_MENU -> {
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                        stopLongSeek()
                        toggleAutoPlayNext()
                    }
                    true
                }
                // 确认键：暂停/播放（若已播完则从头重播）
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.action == KeyEvent.ACTION_UP) {
                        stopLongSeek()
                        if (suppressFullscreenConfirm) {
                            suppressFullscreenConfirm = false
                        } else {
                            previewPlayer?.let {
                                if (it.isEnded() || playbackFailed) {
                                    playRequested = true
                                    playSelection()
                                } else {
                                    playRequested = !playRequested
                                    if (playRequested) {
                                        it.resume()
                                        if (streamAttached) startPeriodicPlaybackSave()
                                    } else {
                                        it.pause()
                                        stopPeriodicPlaybackSave()
                                        saveCurrentPlaybackPosition()
                                    }
                                }
                                showFullscreenTitleTemporarily()
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    /**
     * 开始长按快进/快退
     * 短按（快速 UP）只执行一次，长按（按住不放）持续执行
     */
    private fun startLongSeek(deltaMs: Long) {
        // 立即执行一次
        previewPlayer?.seekBy(deltaMs)
        showFullscreenTitleTemporarily()
        // 如果已有 Runnable 在跑，不重复启动
        if (longSeekRunnable != null) return
        longSeekRunnable = object : Runnable {
            override fun run() {
                previewPlayer?.seekBy(deltaMs)
                updateFullscreenProgress()
                fullscreenProgressBar?.postDelayed(this, 300)
            }
        }
        fullscreenProgressBar?.postDelayed(longSeekRunnable!!, 400)
    }

    /**
     * 停止长按快进/快退
     */
    private fun stopLongSeek() {
        longSeekRunnable?.let { fullscreenProgressBar?.removeCallbacks(it) }
        longSeekRunnable = null
    }

    private fun updateFullscreenTitle() {
        fullscreenTitle?.text = buildString {
            append(detailTitle)
            if (playGroups.size > 1) append(" - ").append(playGroups[selectedGroupIndex].name)
            if (allEpisodes.isNotEmpty()) {
                append(" - ")
                append(allEpisodes[previewEpisodeIndex].title ?: "第${allEpisodes[previewEpisodeIndex].index}集")
            }
        }
    }

    private val hideFullscreenTitleRunnable = Runnable {
        fullscreenHudRoot?.visibility = View.GONE
        stopFullscreenProgressUpdate()
        stopFullscreenClockUpdate()
    }

    private fun showFullscreenTitleTemporarily() {
        if (!inForeground) return
        val isPlaying = playRequested && !playbackFailed && previewPlayer?.isEnded() != true
        fullscreenHudRoot?.let { hud ->
            hud.removeCallbacks(hideFullscreenTitleRunnable)
            hud.visibility = View.VISIBLE
            if (isPlaying) {
                hud.postDelayed(hideFullscreenTitleRunnable, 3000)
            }
        }
        fullscreenPlayStatusIcon?.setImageResource(
            if (isPlaying) R.drawable.ic_pause_filled else R.drawable.ic_play_filled
        )
        fullscreenCenterPauseBadge?.visibility = if (isPlaying) View.GONE else View.VISIBLE
        updateFullscreenProgress()
        startFullscreenClockUpdate()
        startFullscreenProgressUpdate()
    }

    private fun startFullscreenClockUpdate() {
        stopFullscreenClockUpdate()
        fullscreenClockUpdateRunnable = object : Runnable {
            override fun run() {
                fullscreenClock?.text = android.text.format.DateFormat
                    .getTimeFormat(this@DetailActivity)
                    .format(Date())
                fullscreenClock?.postDelayed(this, 1000)
            }
        }
        fullscreenClock?.post(fullscreenClockUpdateRunnable!!)
    }

    private fun stopFullscreenClockUpdate() {
        fullscreenClockUpdateRunnable?.let { fullscreenClock?.removeCallbacks(it) }
        fullscreenClockUpdateRunnable = null
    }

    /**
     * 开始定时更新全屏进度条
     */
    private fun startFullscreenProgressUpdate() {
        stopFullscreenProgressUpdate()
        fullscreenUpdateRunnable = object : Runnable {
            override fun run() {
                updateFullscreenProgress()
                fullscreenProgressBar?.postDelayed(this, 200)
            }
        }
        fullscreenProgressBar?.post(fullscreenUpdateRunnable!!)
    }

    private fun stopFullscreenProgressUpdate() {
        fullscreenUpdateRunnable?.let { fullscreenProgressBar?.removeCallbacks(it) }
        fullscreenUpdateRunnable = null
    }

    /**
     * 更新进度条和时间文本
     */
    private fun updateFullscreenProgress() {
        val player = previewPlayer ?: return
        val duration = player.getDuration()
        val position = player.getCurrentPosition()
        if (duration > 0) {
            // 用 1000 级精度，1小时视频每格3.6秒，更精细
            val progress = ((position * 1000 / duration).toInt()).coerceIn(0, 1000)
            fullscreenProgressBar?.progress = progress
            fullscreenPositionText?.text = formatTime(position)
            fullscreenDurationText?.text = formatTime(duration)
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0L)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }

    /**
     * 退出全屏，把 playerViewPreview 移回小窗容器，恢复静音
     */
    private fun exitFullscreen() {
        if (!isFullscreen) return
        isFullscreen = false

        // 停止进度更新和长按
        fullscreenHudRoot?.removeCallbacks(hideFullscreenTitleRunnable)
        fullscreenHudRoot?.visibility = View.GONE
        stopFullscreenProgressUpdate()
        stopFullscreenClockUpdate()
        stopLongSeek()

        // 从全屏容器移除，加回小窗容器
        (playerViewPreview.parent as? ViewGroup)?.removeView(playerViewPreview)
        previewContainer.addView(
            playerViewPreview,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        // 封面图保持在 playerView 之下（封面已隐藏，无需调整）

        // 隐藏全屏覆盖层
        fullscreenContainer.visibility = View.GONE

        // 焦点回到进入全屏前的入口控件
        val returnFocus = fullscreenReturnFocus ?: previewContainer
        fullscreenReturnFocus = null
        returnFocus.requestFocus()
    }

    private fun updateDetailMeta() {
        val meta = if (allEpisodes.isEmpty()) detailMeta else detailMeta + "全${allEpisodes.size}集"
        findViewById<TextView>(R.id.tvDetailMeta).text = meta.joinToString("  ·  ")
    }

    private fun resumeIndex(history: PlaybackProgress): Int? {
        val group = playGroups.getOrNull(selectedGroupIndex) ?: return null
        if (history.episodeId.startsWith("id:")) {
            return group.matchingIndex(history.episodeId.removePrefix("id:"), null)
        }
        if (history.playGroupId != null || group.id != null) {
            val byTitle = group.matchingIndex(null, history.episodeTitle)
            if (byTitle != null || history.episodeTitle != null || history.playGroupId != group.id) return byTitle
        }
        // 兼容旧的单线路历史。index 是原始数组序号，过滤剧集后不一定等于显示位置。
        return allEpisodes.indexOfFirst { it.index == history.episodeIndex }.takeIf { it >= 0 }
    }

    private fun selectGroup(index: Int) {
        if (index == selectedGroupIndex || index !in playGroups.indices) return
        val current = allEpisodes.getOrNull(previewEpisodeIndex) ?: return
        val target = playGroups[index]
        val sourceMatch = playGroups[selectedGroupIndex].matchingIndex(current.id, current.title)
        val sameEpisode = if (sourceMatch == previewEpisodeIndex) {
            target.matchingIndex(current.id, current.title)
        } else null
        saveCurrentPlaybackPosition(force = true)
        val position = if (sameEpisode != null) resumePositionMs else 0L
        val duration = if (sameEpisode != null) resumeDurationMs else 0L
        selectedGroupIndex = index
        previewEpisodeIndex = sameEpisode ?: 0
        for (i in 0 until llTabs.childCount) llTabs.getChildAt(i).isSelected = i == index
        updateDetailMeta()
        setupEpisodes()
        syncEpisodeSelection()
        playSelection(position, duration)
        updateFullscreenTitle()
        if (sameEpisode == null) {
            Toast.makeText(this, R.string.group_episode_missing, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 初始化标签栏
     */
    private fun setupTabs() {
        llTabs.removeAllViews()
        val tabNames = if (playGroups.size > 1) {
            playGroups.map { it.name }
        } else {
            listOf(getString(R.string.episode_list))
        }
        tabNames.forEachIndexed { index, name ->
            val tabView = LayoutInflater.from(this)
                .inflate(R.layout.item_detail_tab, llTabs, false)
            tabView.findViewById<TextView>(R.id.tvDetailTabTitle).text = name
            tabView.isSelected = index == selectedGroupIndex
            tabView.setOnClickListener { selectGroup(index) }
            tabView.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.05f else 1f
                v.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
            }
            llTabs.addView(tabView)
        }
    }

    /**
     * 初始化选集区
     */
    private fun setupEpisodes() {
        if (allEpisodes.isEmpty()) {
            rvEpisodes.adapter = null
            rvRanges.adapter = null
            return
        }

        val rangeCount = (allEpisodes.size + EPISODES_PER_RANGE - 1) / EPISODES_PER_RANGE
        val rangeLabels = (0 until rangeCount).map { i ->
            val start = i * EPISODES_PER_RANGE + 1
            val end = minOf((i + 1) * EPISODES_PER_RANGE, allEpisodes.size)
            if (start == end) "第${start}集" else "${start}-${end}集"
        }

        val adapter = EpisodeRangeAdapter(rangeLabels) { rangeIndex ->
            if (rangeIndex != currentRangeIndex) {
                currentRangeIndex = rangeIndex
                showEpisodesInRange(rangeIndex)
            }
        }
        rangeAdapter = adapter
        rvRanges.adapter = adapter

        currentRangeIndex = previewEpisodeIndex / EPISODES_PER_RANGE
        adapter.setSelectedPosition(currentRangeIndex)
        showEpisodesInRange(currentRangeIndex)
    }

    private fun showEpisodesInRange(rangeIndex: Int) {
        val start = rangeIndex * EPISODES_PER_RANGE
        val end = minOf(start + EPISODES_PER_RANGE, allEpisodes.size)
        val rangeEpisodes = allEpisodes.subList(start, end)

        episodeAdapter = EpisodeAdapter(rangeEpisodes) { episode, position ->
            onEpisodeClick(episode, position)
        }
        rvEpisodes.adapter = episodeAdapter
        // 选中当前播放的集数
        val localIndex = previewEpisodeIndex - start
        if (localIndex in 0 until rangeEpisodes.size) {
            episodeAdapter.setSelectedPosition(localIndex)
        }
    }

    private fun onEpisodeClick(
        @Suppress("UNUSED_PARAMETER") episode: ParsedEpisode,
        position: Int,
    ) {
        val globalIndex = currentRangeIndex * EPISODES_PER_RANGE + position
        switchToEpisode(globalIndex)
    }

    private fun handlePlaybackEnded() {
        if (isFinishing || isDestroyed || allEpisodes.isEmpty()) return
        saveCurrentPlaybackPosition(force = true)
        val nextIndex = resolveNextAutoEpisodeIndex(
            autoPlayEnabled = autoPlayNextEpisode,
            currentIndex = previewEpisodeIndex,
            totalEpisodes = allEpisodes.size
        )
        if (nextIndex != null) {
            switchToEpisode(nextIndex, autoTriggered = true)
        } else {
            playRequested = false
            stopPeriodicPlaybackSave()
            if (autoPlayNextEpisode && allEpisodes.size > 1 && previewEpisodeIndex >= allEpisodes.lastIndex) {
                Toast.makeText(this, R.string.auto_next_last_episode, Toast.LENGTH_SHORT).show()
            }
            if (isFullscreen) {
                showFullscreenTitleTemporarily()
            }
        }
    }

    private fun switchToEpisode(targetIndex: Int, autoTriggered: Boolean = false) {
        if (targetIndex !in allEpisodes.indices) return
        if (!autoTriggered) {
            saveCurrentPlaybackPosition(force = true)
        }
        playRequested = true
        previewEpisodeIndex = targetIndex
        val episode = allEpisodes[targetIndex]
        syncEpisodeSelection()
        playSelection()
        updateFullscreenTitle()
        if (isFullscreen) showFullscreenTitleTemporarily()
        if (autoTriggered) {
            val label = episode.title?.takeIf(String::isNotBlank) ?: "第${episode.index}集"
            Toast.makeText(this, getString(R.string.auto_next_switching, label), Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleAutoPlayNext() {
        autoPlayNextEpisode = !autoPlayNextEpisode
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit {
            putBoolean(KEY_AUTO_PLAY_NEXT, autoPlayNextEpisode)
        }
        updateAutoNextUi()
        if (isFullscreen) {
            showFullscreenTitleTemporarily()
        }
        Toast.makeText(
            this,
            if (autoPlayNextEpisode) R.string.auto_next_toast_on else R.string.auto_next_toast_off,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateAutoNextUi() {
        val labelRes = if (autoPlayNextEpisode) R.string.auto_next_on else R.string.auto_next_off
        if (::btnAutoNext.isInitialized) {
            btnAutoNext.text = getString(labelRes)
            btnAutoNext.isSelected = autoPlayNextEpisode
        }
        fullscreenAutoNextStatus?.apply {
            text = getString(labelRes)
            setBackgroundResource(if (autoPlayNextEpisode) R.drawable.bg_badge_theme else R.drawable.bg_badge_pill)
            alpha = if (autoPlayNextEpisode) 1f else 0.72f
        }
    }

    override fun onStart() {
        super.onStart()
        if (reloadDetail) loadDetail()
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
        resumeSelection()
        if (isFullscreen) showFullscreenTitleTemporarily()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("playRequested", playRequested)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        inForeground = false
        resolveJob?.cancel()
        stopPeriodicPlaybackSave()
        stopLongSeek()
        fullscreenHudRoot?.removeCallbacks(hideFullscreenTitleRunnable)
        stopFullscreenProgressUpdate()
        stopFullscreenClockUpdate()
        previewPlayer?.pause()
        saveCurrentPlaybackPosition(force = true)
        super.onPause()
    }

    override fun onStop() {
        if (detailJob?.isActive == true) {
            reloadDetail = playbackSource == null
            detailJob?.cancel()
        }
        releasePlayer()
        super.onStop()
    }

    private fun releasePlayer() {
        resolveJob?.cancel()
        resolveJob = null
        stopPeriodicPlaybackSave()
        streamAttached = false
        val player = previewPlayer ?: return
        previewPlayer = null
        playerViewPreview.player = null
        player.release()
        previewPlaceholder.visibility = View.VISIBLE
    }

    private fun startPeriodicPlaybackSave() {
        playbackSaveHandler.removeCallbacks(periodicPlaybackSave)
        playbackSaveHandler.postDelayed(periodicPlaybackSave, PLAYBACK_SAVE_INTERVAL_MS)
    }

    private fun stopPeriodicPlaybackSave() {
        playbackSaveHandler.removeCallbacks(periodicPlaybackSave)
    }

    private fun saveCurrentPlaybackPosition(force: Boolean = false) {
        val currentContentId = contentId ?: return
        val currentVariantId = variantId ?: return
        val episode = allEpisodes.getOrNull(previewEpisodeIndex) ?: return
        // 解析未完成时播放器尚无有效时间轴，保留切线或前次暂停的进度。
        if (streamAttached) {
            val player = previewPlayer ?: return
            if (player.getDuration() > 0L) {
                resumePositionMs = player.getCurrentPosition()
                resumeDurationMs = player.getDuration()
            }
        }
        if (resumePositionMs <= 0L || resumeDurationMs <= 0L) return
        if (!force) {
            if (playbackSaveJob?.isActive == true) return
            if (episode == lastSavedEpisode && resumePositionMs == lastSavedPosition) return
        }

        val progress = PlaybackProgress(
            contentId = currentContentId,
            variantId = currentVariantId,
            episodeId = episode.progressId,
            playGroupId = episode.groupId,
            episodeIndex = episode.index,
            episodeTitle = episode.title,
            position = resumePositionMs,
            duration = resumeDurationMs,
            lastPlayed = System.currentTimeMillis()
        )
        playbackSaveJob = TVBoxApplication.repository.saveProgress(progress)
        lastSavedEpisode = episode
        lastSavedPosition = resumePositionMs
    }

    private fun tryNextSearchVariant(failedSourceId: String, failedMediaId: String): Boolean {
        if (searchVariants.isEmpty()) return false
        attemptedSearchVariants += failedSourceId to failedMediaId
        val next = searchVariants.firstOrNull {
            (it.sourceId to it.mediaId) !in attemptedSearchVariants
        } ?: return false
        sourceId = next.sourceId
        vodId = next.mediaId
        requestedMediaType = next.mediaType ?: requestedMediaType
        resetPlayerForReload()
        loadDetail(allowReresolve = false)
        return true
    }

    private fun syncEpisodeSelection() {
        if (allEpisodes.isEmpty()) return
        val rangeIndex = previewEpisodeIndex / EPISODES_PER_RANGE
        val localIndex = previewEpisodeIndex % EPISODES_PER_RANGE
        if (currentRangeIndex != rangeIndex) {
            currentRangeIndex = rangeIndex
            rangeAdapter?.setSelectedPosition(rangeIndex)
            showEpisodesInRange(rangeIndex)
        } else if (::episodeAdapter.isInitialized) {
            episodeAdapter.setSelectedPosition(localIndex)
        }
        rvRanges.scrollToPosition(rangeIndex)
        rvEpisodes.scrollToPosition(localIndex)
    }

    private fun showDisabledSource() {
        Toast.makeText(this, R.string.source_disabled, Toast.LENGTH_LONG).show()
        if (contentId == null) finish() else showSourceRecoveryDialog()
    }

    private fun showSourceRecoveryDialog() {
        val currentContentId = contentId ?: run {
            Toast.makeText(this, "当前来源无法加载", Toast.LENGTH_SHORT).show()
            return
        }
        if (recoveryDialogShowing || isFinishing || isDestroyed) return
        recoveryDialogShowing = true
        lifecycleScope.launch {
            val aggregated = TVBoxApplication.repository.getAggregatedContent(currentContentId)
                ?: run {
                    recoveryDialogShowing = false
                    return@launch
                }
            val enabled = AppDatabase.getDatabase(this@DetailActivity).sourceDao().enabledIds().toSet()
            val variants = aggregated.variants.filter { it.sourceId in enabled }.sortedWith(
                compareBy<com.xiaeer.tvbox.data.model.MediaVariant> { it.invalid }
                    .thenByDescending { it.lastSuccessAt ?: 0L }
            )
            val labels = variants.map {
                if (it.invalid) "${it.sourceName}（线路失效）" else it.sourceName
            } + "查找更多来源"
            AlertDialog.Builder(this@DetailActivity)
                .setTitle("当前来源无法播放")
                .setItems(labels.toTypedArray()) { _, which ->
                    recoveryDialogShowing = false
                    if (which == variants.size) {
                        findMoreSources(currentContentId)
                    } else {
                        val selected = variants[which]
                        sourceId = selected.sourceId
                        vodId = selected.mediaId
                        variantId = selected.id
                        resetPlayerForReload()
                        loadDetail()
                    }
                }
                .setNegativeButton("返回") { _, _ ->
                    recoveryDialogShowing = false
                    finish()
                }
                .setOnCancelListener { recoveryDialogShowing = false }
                .show()
        }
    }

    private fun findMoreSources(currentContentId: String) {
        Toast.makeText(this, "正在查找更多来源…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val found = TVBoxApplication.repository.findMoreVariants(currentContentId)
            Toast.makeText(
                this@DetailActivity,
                if (found.isEmpty()) "没有找到可确认的同影片来源" else "找到 ${found.size} 个新来源",
                Toast.LENGTH_SHORT
            ).show()
            showSourceRecoveryDialog()
        }
    }

    private fun resetPlayerForReload() {
        releasePlayer()
        playbackSource = null
        playbackFailed = false
        resumePositionMs = 0L
        resumeDurationMs = 0L
        playGroups = emptyList()
        lastSavedEpisode = null
        previewPlaceholder.visibility = View.VISIBLE
    }

    private fun updateFavoriteButton(button: Button) {
        button.text = getString(if (isFavorite) R.string.favorited else R.string.favorite)
        button.isSelected = isFavorite
        setButtonStartIcon(
            button,
            if (isFavorite) R.drawable.ic_favorite_filled else R.drawable.ic_favorite_outline
        )
    }

    private fun setButtonStartIcon(button: Button, resId: Int) {
        val drawable = androidx.core.content.ContextCompat.getDrawable(this, resId)?.mutate() ?: return
        val iconSize = (18 * resources.displayMetrics.density).toInt()
        drawable.setBounds(0, 0, iconSize, iconSize)
        button.setCompoundDrawablesRelative(drawable, null, null, null)
    }
}
