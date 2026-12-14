package com.xiaeer.tvbox.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import coil3.load
import coil3.request.Disposable
import coil3.request.allowRgb565
import coil3.request.crossfade
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.network.SourceCover

/**
 * 全局背景视图：
 * - 底层：主题联动暗色氛围渐变（@drawable/bg_main_gradient）
 * - 中层：双缓冲壁纸 / 动态封面容器（支持 360ms 无闪烁淡入过渡与可见度调节）
 * - 顶层：影院暗色遮罩层（@drawable/bg_wallpaper_scrim，按浓度保护文字可读性）
 */
class AppBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        private const val DYNAMIC_DEBOUNCE_MS = 220L
        private const val CROSSFADE_DURATION_MS = 360L
        private const val CUSTOM_TARGET_WIDTH = 1280
        private const val CUSTOM_TARGET_HEIGHT = 720
        private const val DYNAMIC_TARGET_WIDTH = 960
        private const val DYNAMIC_TARGET_HEIGHT = 540
    }

    private val baseThemeView: View
    private val imageContainer: FrameLayout
    private val layerA: ImageView
    private val layerB: ImageView
    private val scrimView: View

    private val mainHandler = Handler(Looper.getMainLooper())
    private var showingA = true
    private var currentConfig = AppBackgroundConfig()
    private var dynamicModeAllowed = false
    private var loadedModelKey: String? = null
    private var pendingDynamicKey: String? = null
    private var pendingDynamicRunnable: Runnable? = null
    private var inFlightDisposable: Disposable? = null

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

        baseThemeView = View(context).apply {
            setBackgroundResource(R.drawable.bg_main_gradient)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }

        layerA = createBgImageView(context)
        layerB = createBgImageView(context)
        imageContainer = FrameLayout(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            visibility = GONE
            addView(layerA)
            addView(layerB)
        }

        scrimView = View(context).apply {
            setBackgroundResource(R.drawable.bg_wallpaper_scrim)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            visibility = GONE
        }

        addView(baseThemeView)
        addView(imageContainer)
        addView(scrimView)
    }

    private fun createBgImageView(context: Context): ImageView = ImageView(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        scaleType = ImageView.ScaleType.CENTER_CROP
        alpha = 0f
        isFocusable = false
        isClickable = false
    }

    fun applyConfig(config: AppBackgroundConfig, allowDynamicMode: Boolean) {
        val clean = config.normalized()
        currentConfig = clean
        dynamicModeAllowed = allowDynamicMode

        imageContainer.alpha = clean.imageAlpha
        scrimView.alpha = clean.scrimAlpha

        when {
            clean.mode == BackgroundMode.CUSTOM -> {
                cancelPendingDynamic()
                val model = clean.resolvedCustomModel()
                if (model != null) {
                    val key = "custom:$model"
                    showImageLayers()
                    if (loadedModelKey != key) {
                        loadIntoNextLayer(model, key, CUSTOM_TARGET_WIDTH, CUSTOM_TARGET_HEIGHT, animate = loadedModelKey != null)
                    }
                } else {
                    hideImageLayers()
                }
            }
            clean.mode == BackgroundMode.DYNAMIC && allowDynamicMode -> {
                // 动态模式：如果当前显示的是旧自定义壁纸，先清空，等待首页海报触发
                if (loadedModelKey?.startsWith("custom:") == true) {
                    hideImageLayers()
                } else if (loadedModelKey != null) {
                    showImageLayers()
                }
            }
            else -> {
                cancelPendingDynamic()
                hideImageLayers()
            }
        }
    }

    /**
     * 首页动态封面切换入口（带 220ms 防抖与双缓冲平滑淡入，避免快速按遥控器闪烁或堆叠请求）
     */
    fun setDynamicCover(cover: SourceCover?, immediate: Boolean = false) {
        if (currentConfig.mode != BackgroundMode.DYNAMIC || !dynamicModeAllowed) return
        if (cover == null) return
        val key = cover.cacheKey
        if (loadedModelKey == key && pendingDynamicKey == null) return
        if (pendingDynamicKey == key) return

        cancelPendingDynamic()
        pendingDynamicKey = key

        val loadAction = Runnable {
            pendingDynamicRunnable = null
            pendingDynamicKey = null
            if (currentConfig.mode != BackgroundMode.DYNAMIC || !dynamicModeAllowed) return@Runnable
            if (loadedModelKey == key) return@Runnable
            loadIntoNextLayer(cover, key, DYNAMIC_TARGET_WIDTH, DYNAMIC_TARGET_HEIGHT, animate = true)
        }
        pendingDynamicRunnable = loadAction
        if (immediate) {
            loadAction.run()
        } else {
            mainHandler.postDelayed(loadAction, DYNAMIC_DEBOUNCE_MS)
        }
    }

    private fun loadIntoNextLayer(
        model: Any,
        modelKey: String,
        targetW: Int,
        targetH: Int,
        animate: Boolean
    ) {
        inFlightDisposable?.dispose()
        inFlightDisposable = null

        val incoming = if (showingA) layerB else layerA
        val outgoing = if (showingA) layerA else layerB
        incoming.animate().cancel()
        outgoing.animate().cancel()
        incoming.bringToFront()
        incoming.alpha = 0f

        inFlightDisposable = incoming.load(model) {
            crossfade(false)
            allowRgb565(true)
            size(targetW, targetH)
            listener(
                onSuccess = { _, _ ->
                    loadedModelKey = modelKey
                    showImageLayers()
                    if (animate) {
                        incoming.animate()
                            .alpha(1f)
                            .setDuration(CROSSFADE_DURATION_MS)
                            .withEndAction {
                                outgoing.alpha = 0f
                                outgoing.setImageDrawable(null)
                            }
                            .start()
                    } else {
                        incoming.alpha = 1f
                        outgoing.alpha = 0f
                        outgoing.setImageDrawable(null)
                    }
                    showingA = !showingA
                },
                onError = { _, _ ->
                    incoming.alpha = 0f
                }
            )
        }
    }

    private fun showImageLayers() {
        imageContainer.visibility = VISIBLE
        scrimView.visibility = VISIBLE
        imageContainer.alpha = currentConfig.imageAlpha
        scrimView.alpha = currentConfig.scrimAlpha
    }

    private fun hideImageLayers() {
        inFlightDisposable?.dispose()
        inFlightDisposable = null
        layerA.animate().cancel()
        layerB.animate().cancel()
        layerA.alpha = 0f
        layerB.alpha = 0f
        layerA.setImageDrawable(null)
        layerB.setImageDrawable(null)
        loadedModelKey = null
        imageContainer.visibility = GONE
        scrimView.visibility = GONE
    }

    private fun cancelPendingDynamic() {
        pendingDynamicRunnable?.let(mainHandler::removeCallbacks)
        pendingDynamicRunnable = null
        pendingDynamicKey = null
    }

    fun clearResources() {
        cancelPendingDynamic()
        inFlightDisposable?.dispose()
        inFlightDisposable = null
        layerA.animate().cancel()
        layerB.animate().cancel()
    }

    override fun onDetachedFromWindow() {
        clearResources()
        super.onDetachedFromWindow()
    }
}
