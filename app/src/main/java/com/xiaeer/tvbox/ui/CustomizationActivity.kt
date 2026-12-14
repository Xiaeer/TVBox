package com.xiaeer.tvbox.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Outline
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import coil3.load
import coil3.request.allowRgb565
import coil3.request.crossfade
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.network.SourceCover
import com.xiaeer.tvbox.network.sourceCover
import com.xiaeer.tvbox.data.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 个性化设置页 — 自定义品牌图标/名称 + 全局背景模式（主题渐变 / 动态封面 / 自定义壁纸）与亮度/暗色层调节
 */
class CustomizationActivity : BaseThemeActivity() {

    override val supportsDynamicCoverBackground: Boolean = true

    override fun refreshGlobalBackground() {
        if (!::optBgTheme.isInitialized) {
            super.refreshGlobalBackground()
            return
        }
        applyLiveWindowBackground()
    }

    companion object {
        private const val PICK_LOGO_IMAGE = 100
        private const val PICK_WALLPAPER_IMAGE = 101
        private const val PREFS = "tvbox_prefs"
        private const val KEY_APP_NAME = "custom_app_name"
        private const val KEY_APP_LOGO = "custom_app_logo"
    }

    private var selectedLogoUri: String? = null
    private var selectedMode: BackgroundMode = BackgroundMode.THEME
    private var selectedWallpaperSource: String? = null
    private var selectedImageOpacity: Int = AppBackgroundConfig.DEFAULT_IMAGE_OPACITY
    private var selectedScrimPercent: Int = AppBackgroundConfig.DEFAULT_SCRIM_PERCENT
    private var sampleDynamicCover: SourceCover? = null

    private lateinit var ivPreview: ImageView
    private lateinit var ivPreviewBarLogo: ImageView
    private lateinit var tvPreviewBarName: TextView

    private lateinit var optBgTheme: TextView
    private lateinit var optBgDynamic: TextView
    private lateinit var optBgCustom: TextView
    private lateinit var layoutCustomWallpaper: LinearLayout
    private lateinit var layoutBackgroundTuning: LinearLayout
    private lateinit var tvWallpaperStatus: TextView
    private lateinit var tvImageOpacityValue: TextView
    private lateinit var tvScrimStrengthValue: TextView
    private lateinit var sbImageOpacity: SeekBar
    private lateinit var sbScrimStrength: SeekBar

    private lateinit var tvPreviewModeBadge: TextView
    private lateinit var tvPreviewSummary: TextView
    private lateinit var ivPreviewBgImage: ImageView
    private lateinit var vPreviewBgScrim: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_customization)

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val savedBg = AppBackgroundManager.load(this)
        selectedMode = savedBg.mode
        selectedWallpaperSource = savedBg.customSource
        selectedImageOpacity = savedBg.imageOpacityPercent
        selectedScrimPercent = savedBg.scrimPercent

        bindViews()
        setupRoundedOutlines()
        setupBackgroundControls()
        setupBrandControls(prefs)
        loadSampleDynamicCover()
        renderBackgroundUi()
    }

    private fun bindViews() {
        ivPreview = findViewById(R.id.ivLogoPreview)
        ivPreviewBarLogo = findViewById(R.id.ivPreviewBarLogo)
        tvPreviewBarName = findViewById(R.id.tvPreviewBarName)

        optBgTheme = findViewById(R.id.optBgTheme)
        optBgDynamic = findViewById(R.id.optBgDynamic)
        optBgCustom = findViewById(R.id.optBgCustom)
        layoutCustomWallpaper = findViewById(R.id.layoutCustomWallpaper)
        layoutBackgroundTuning = findViewById(R.id.layoutBackgroundTuning)
        tvWallpaperStatus = findViewById(R.id.tvWallpaperStatus)
        tvImageOpacityValue = findViewById(R.id.tvImageOpacityValue)
        tvScrimStrengthValue = findViewById(R.id.tvScrimStrengthValue)
        sbImageOpacity = findViewById(R.id.sbImageOpacity)
        sbScrimStrength = findViewById(R.id.sbScrimStrength)

        tvPreviewModeBadge = findViewById(R.id.tvPreviewModeBadge)
        tvPreviewSummary = findViewById(R.id.tvPreviewSummary)
        ivPreviewBgImage = findViewById(R.id.ivPreviewBgImage)
        vPreviewBgScrim = findViewById(R.id.vPreviewBgScrim)
    }

    private fun setupRoundedOutlines() {
        val density = resources.displayMetrics.density
        val logoRadius = 14f * density
        ivPreview.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, logoRadius)
            }
        }
        ivPreview.clipToOutline = true

        val flHomePreview = findViewById<FrameLayout>(R.id.flHomePreview)
        val previewRadius = 14f * density
        flHomePreview.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, previewRadius)
            }
        }
        flHomePreview.clipToOutline = true
    }

    private fun setupBackgroundControls() {
        val density = resources.displayMetrics.density
        val optionFocus = View.OnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.04f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.elevation = if (hasFocus) 8f * density else 0f
        }
        listOf(optBgTheme, optBgDynamic, optBgCustom).forEach { opt ->
            opt.onFocusChangeListener = optionFocus
        }

        optBgTheme.setOnClickListener {
            selectedMode = BackgroundMode.THEME
            renderBackgroundUi()
        }
        optBgDynamic.setOnClickListener {
            selectedMode = BackgroundMode.DYNAMIC
            renderBackgroundUi()
        }
        optBgCustom.setOnClickListener {
            selectedMode = BackgroundMode.CUSTOM
            renderBackgroundUi()
        }

        val btnSelectWallpaper = findViewById<Button>(R.id.btnSelectWallpaper)
        val btnClearWallpaper = findViewById<Button>(R.id.btnClearWallpaper)
        val btnResetBgTuning = findViewById<Button>(R.id.btnResetBgTuning)
        val buttonFocus = View.OnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.05f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.elevation = if (hasFocus) 8f * density else 0f
        }
        btnSelectWallpaper.onFocusChangeListener = buttonFocus
        btnClearWallpaper.onFocusChangeListener = buttonFocus
        btnResetBgTuning.onFocusChangeListener = buttonFocus

        btnSelectWallpaper.setOnClickListener { openImagePicker(PICK_WALLPAPER_IMAGE) }
        btnClearWallpaper.setOnClickListener {
            selectedWallpaperSource = null
            renderBackgroundUi()
        }
        btnResetBgTuning.setOnClickListener {
            selectedImageOpacity = AppBackgroundConfig.DEFAULT_IMAGE_OPACITY
            selectedScrimPercent = AppBackgroundConfig.DEFAULT_SCRIM_PERCENT
            renderBackgroundUi()
            Toast.makeText(this, "已恢复默认可见度与暗色层参数", Toast.LENGTH_SHORT).show()
        }

        // TV 遥控器左右键步进调节 + 触摸/鼠标直接拖动
        val rowImageOpacity = findViewById<LinearLayout>(R.id.rowImageOpacity)
        val rowScrimStrength = findViewById<LinearLayout>(R.id.rowScrimStrength)
        setupSliderRow(
            row = rowImageOpacity,
            seekBar = sbImageOpacity,
            onStep = { delta ->
                val next = AppBackgroundConfig.clampImageOpacity(
                    selectedImageOpacity + delta * AppBackgroundConfig.STEP_PERCENT
                )
                if (next != selectedImageOpacity) {
                    selectedImageOpacity = next
                    renderBackgroundUi()
                }
            },
            onProgressChanged = { progress ->
                val next = AppBackgroundConfig.progressToOpacity(progress)
                if (next != selectedImageOpacity) {
                    selectedImageOpacity = next
                    renderBackgroundUi()
                }
            }
        )
        setupSliderRow(
            row = rowScrimStrength,
            seekBar = sbScrimStrength,
            onStep = { delta ->
                val next = AppBackgroundConfig.clampScrimPercent(
                    selectedScrimPercent + delta * AppBackgroundConfig.STEP_PERCENT
                )
                if (next != selectedScrimPercent) {
                    selectedScrimPercent = next
                    renderBackgroundUi()
                }
            },
            onProgressChanged = { progress ->
                val next = AppBackgroundConfig.progressToScrim(progress)
                if (next != selectedScrimPercent) {
                    selectedScrimPercent = next
                    renderBackgroundUi()
                }
            }
        )
    }

    private fun setupSliderRow(
        row: View,
        seekBar: SeekBar,
        onStep: (Int) -> Unit,
        onProgressChanged: (Int) -> Unit
    ) {
        val density = resources.displayMetrics.density
        row.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.02f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
            v.elevation = if (hasFocus) 6f * density else 0f
        }
        row.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    onStep(-1)
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    onStep(1)
                    true
                }
                else -> false
            }
        }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onProgressChanged(progress)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
    }

    private fun setupBrandControls(prefs: android.content.SharedPreferences) {
        val density = resources.displayMetrics.density
        val etName = findViewById<EditText>(R.id.etAppName)
        val btnSelectLogo = findViewById<Button>(R.id.btnSelectLogo)
        val btnResetLogo = findViewById<Button>(R.id.btnResetLogo)
        val btnSave = findViewById<Button>(R.id.btnSave)

        val buttonFocus = View.OnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.05f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.elevation = if (hasFocus) 8f * density else 0f
        }
        btnSelectLogo.onFocusChangeListener = buttonFocus
        btnResetLogo.onFocusChangeListener = buttonFocus
        btnSave.onFocusChangeListener = buttonFocus

        val savedName = prefs.getString(KEY_APP_NAME, "") ?: ""
        etName.setText(savedName)
        tvPreviewBarName.text = savedName.ifBlank { getString(R.string.app_name) }

        selectedLogoUri = prefs.getString(KEY_APP_LOGO, null)?.takeIf { it.isNotBlank() }
        renderLogoPreviews(selectedLogoUri)

        etName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val value = s?.toString()?.trim().orEmpty()
                tvPreviewBarName.text = value.ifBlank { getString(R.string.app_name) }
            }
        })

        btnSelectLogo.setOnClickListener { openImagePicker(PICK_LOGO_IMAGE) }
        btnResetLogo.setOnClickListener {
            selectedLogoUri = null
            renderLogoPreviews(null)
        }

        btnSave.setOnClickListener {
            btnSave.isEnabled = false
            val name = etName.text.toString().trim()
            val rawWallpaper = selectedWallpaperSource
            val targetMode = if (selectedMode == BackgroundMode.CUSTOM && rawWallpaper.isNullOrBlank()) {
                Toast.makeText(this, "尚未选择壁纸，已自动保持主题渐变", Toast.LENGTH_SHORT).show()
                BackgroundMode.THEME
            } else {
                selectedMode
            }

            lifecycleScope.launch {
                val config = AppBackgroundConfig(
                    mode = targetMode,
                    imageOpacityPercent = selectedImageOpacity,
                    scrimPercent = selectedScrimPercent
                )
                val saved = withContext(Dispatchers.IO) {
                    val context = applicationContext
                    val path = if (rawWallpaper.isNullOrBlank()) null else {
                        AppBackgroundManager.persistCustomWallpaper(context, rawWallpaper)
                            ?: return@withContext false
                    }
                    AppBackgroundManager.save(context, config.copy(customSource = path))
                    AppBackgroundManager.clearCustomWallpapers(context, keepFile = path?.let(::File))
                    true
                }
                if (!saved) {
                    btnSave.isEnabled = true
                    val message = getString(R.string.wallpaper_save_failed, AppBackgroundManager.MAX_WALLPAPER_MIB)
                    Toast.makeText(this@CustomizationActivity, message, Toast.LENGTH_LONG).show()
                    return@launch
                }
                prefs.edit {
                    putString(KEY_APP_NAME, if (name.isBlank()) null else name)
                    putString(KEY_APP_LOGO, selectedLogoUri)
                }
                Toast.makeText(this@CustomizationActivity, "已保存并立即生效", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private fun openImagePicker(requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, requestCode)
    }

    /** 尝试读取一条本地历史/收藏封面作为「动态封面」模式的真实预览底图 */
    private fun loadSampleDynamicCover() {
        lifecycleScope.launch {
            val cover = withContext(Dispatchers.IO) {
                runCatching {
                    val dao = AppDatabase.getDatabase(this@CustomizationActivity).mediaContentDao()
                    dao.latestHistoryCover()?.sourceCover ?: dao.latestFavoriteCover()?.sourceCover
                }.getOrNull()
            }
            if (cover != null) {
                sampleDynamicCover = cover
                if (selectedMode == BackgroundMode.DYNAMIC) {
                    renderPreviewBackdrop()
                    globalBackgroundView?.setDynamicCover(cover, immediate = true)
                }
            }
        }
    }

    private fun renderBackgroundUi() {
        optBgTheme.isSelected = selectedMode == BackgroundMode.THEME
        optBgDynamic.isSelected = selectedMode == BackgroundMode.DYNAMIC
        optBgCustom.isSelected = selectedMode == BackgroundMode.CUSTOM

        layoutCustomWallpaper.visibility = if (selectedMode == BackgroundMode.CUSTOM) View.VISIBLE else View.GONE
        layoutBackgroundTuning.visibility = if (selectedMode == BackgroundMode.THEME) View.GONE else View.VISIBLE

        val hasWallpaper = !selectedWallpaperSource.isNullOrBlank()
        tvWallpaperStatus.text = when {
            !hasWallpaper -> "尚未选择本地壁纸"
            selectedWallpaperSource!!.startsWith("/") -> "已选本地壁纸（重启后持久有效）"
            else -> "已选择新壁纸，点击保存生效"
        }

        tvImageOpacityValue.text = getString(R.string.percent_value, selectedImageOpacity)
        tvScrimStrengthValue.text = getString(R.string.percent_value, selectedScrimPercent)
        val opacityProg = AppBackgroundConfig.opacityToProgress(selectedImageOpacity)
        if (sbImageOpacity.progress != opacityProg) sbImageOpacity.progress = opacityProg
        val scrimProg = AppBackgroundConfig.scrimToProgress(selectedScrimPercent)
        if (sbScrimStrength.progress != scrimProg) sbScrimStrength.progress = scrimProg

        tvPreviewModeBadge.text = selectedMode.label
        tvPreviewSummary.text = when (selectedMode) {
            BackgroundMode.THEME ->
                "16 套主题各自联动专属暗色氛围渐变，可在「主题管理」中切换。"
            BackgroundMode.DYNAMIC ->
                "首页选中哪部影片，封面就会自动平滑切换为背景 · 可见度 ${selectedImageOpacity}% · 暗色层 ${selectedScrimPercent}%。"
            BackgroundMode.CUSTOM ->
                if (hasWallpaper) {
                    "全局展示自定义壁纸 · 可见度 ${selectedImageOpacity}% · 暗色层 ${selectedScrimPercent}%，保存后立即生效。"
                } else {
                    "请点击左侧「选择壁纸」挑选一张本地图片，再微调可见度与暗色层。"
                }
        }

        renderPreviewBackdrop()
        applyLiveWindowBackground()
    }

    private fun applyLiveWindowBackground() {
        // 实时同步当前设置页自身背景，让电视大屏直观感受整体氛围
        val liveConfig = AppBackgroundConfig(
            mode = selectedMode,
            customSource = selectedWallpaperSource,
            imageOpacityPercent = selectedImageOpacity,
            scrimPercent = selectedScrimPercent
        )
        globalBackgroundView?.applyConfig(liveConfig, allowDynamicMode = true)
        if (selectedMode == BackgroundMode.DYNAMIC && sampleDynamicCover != null) {
            globalBackgroundView?.setDynamicCover(sampleDynamicCover, immediate = true)
        }
    }

    private fun renderPreviewBackdrop() {
        val imageAlpha = AppBackgroundConfig.clampImageOpacity(selectedImageOpacity) / 100f
        val scrimAlpha = AppBackgroundConfig.clampScrimPercent(selectedScrimPercent) / 100f

        when (selectedMode) {
            BackgroundMode.THEME -> {
                ivPreviewBgImage.visibility = View.GONE
                vPreviewBgScrim.visibility = View.GONE
            }
            BackgroundMode.DYNAMIC -> {
                ivPreviewBgImage.visibility = View.VISIBLE
                vPreviewBgScrim.visibility = View.VISIBLE
                ivPreviewBgImage.alpha = imageAlpha
                vPreviewBgScrim.alpha = scrimAlpha
                val cover = sampleDynamicCover
                if (cover != null) {
                    ivPreviewBgImage.load(cover) {
                        crossfade(true)
                        allowRgb565(true)
                        size(640, 360)
                    }
                } else {
                    ivPreviewBgImage.setImageResource(R.drawable.bg_preview_dynamic_sample)
                }
            }
            BackgroundMode.CUSTOM -> {
                val model = resolvePreviewModel(selectedWallpaperSource)
                if (model != null) {
                    ivPreviewBgImage.visibility = View.VISIBLE
                    vPreviewBgScrim.visibility = View.VISIBLE
                    ivPreviewBgImage.alpha = imageAlpha
                    vPreviewBgScrim.alpha = scrimAlpha
                    ivPreviewBgImage.load(model) {
                        crossfade(true)
                        allowRgb565(true)
                        size(640, 360)
                    }
                } else {
                    ivPreviewBgImage.visibility = View.GONE
                    vPreviewBgScrim.visibility = View.GONE
                }
            }
        }
    }

    private fun resolvePreviewModel(raw: String?): Any? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed.startsWith("/")) File(trimmed).takeIf { it.exists() } else trimmed
    }

    private fun renderLogoPreviews(uri: String?) {
        val pad = if (uri.isNullOrBlank()) (8 * resources.displayMetrics.density).toInt() else 0
        ivPreview.setPadding(pad, pad, pad, pad)
        if (!uri.isNullOrBlank()) {
            ivPreview.load(uri) { crossfade(true) }
            ivPreviewBarLogo.load(uri) { crossfade(true) }
        } else {
            ivPreview.load(R.mipmap.app_icon) { crossfade(true) }
            ivPreviewBarLogo.load(R.mipmap.app_icon) { crossfade(true) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
        }
        when (requestCode) {
            PICK_LOGO_IMAGE -> {
                selectedLogoUri = uri.toString()
                renderLogoPreviews(selectedLogoUri)
            }
            PICK_WALLPAPER_IMAGE -> {
                selectedWallpaperSource = uri.toString()
                selectedMode = BackgroundMode.CUSTOM
                renderBackgroundUi()
            }
        }
    }
}
