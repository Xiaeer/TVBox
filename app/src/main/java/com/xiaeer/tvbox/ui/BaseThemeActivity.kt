package com.xiaeer.tvbox.ui

import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import com.xiaeer.tvbox.R

/**
 * 所有 Activity 的基类 — 统一应用用户选择的主题与全局背景（主题氛围渐变 / 动态封面 / 自定义壁纸）
 */
abstract class BaseThemeActivity : AppCompatActivity() {

    /** 详情页等自带专属封面背景的页面可关闭全局背景层 */
    protected open val enableGlobalBackground: Boolean = true

    /** 仅首页开启“选中海报自动切换动态背景” */
    protected open val supportsDynamicCoverBackground: Boolean = false

    protected var globalBackgroundView: AppBackgroundView? = null
        private set

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        applyUserTheme()
        super.onCreate(savedInstanceState)
    }

    override fun setContentView(layoutResID: Int) {
        super.setContentView(layoutResID)
        installGlobalBackgroundIfNeeded()
    }

    override fun setContentView(view: View?) {
        super.setContentView(view)
        installGlobalBackgroundIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        refreshGlobalBackground()
    }

    override fun onDestroy() {
        globalBackgroundView?.clearResources()
        globalBackgroundView = null
        super.onDestroy()
    }

    protected open fun refreshGlobalBackground() {
        val bgView = globalBackgroundView ?: return
        bgView.applyConfig(AppBackgroundManager.load(this), supportsDynamicCoverBackground)
    }

    private fun installGlobalBackgroundIfNeeded() {
        if (!enableGlobalBackground) return
        val contentRoot = findViewById<ViewGroup>(android.R.id.content) ?: return
        // 清空原 Activity 根布局自带的不透明背景，使下方全局背景层透出
        for (i in 0 until contentRoot.childCount) {
            val child = contentRoot.getChildAt(i)
            if (child !is AppBackgroundView) {
                child.setBackgroundColor(Color.TRANSPARENT)
            }
        }
        val existing = globalBackgroundView
        if (existing != null && existing.parent === contentRoot) {
            refreshGlobalBackground()
            return
        }
        val bgView = AppBackgroundView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        contentRoot.addView(bgView, 0)
        globalBackgroundView = bgView
        refreshGlobalBackground()
    }

    private fun applyUserTheme() {
        val themeName = getSharedPreferences("tvbox_prefs", MODE_PRIVATE)
            .getString("theme", "默认")
        val themeResId = when (themeName) {
            "Netfx" -> R.style.NetfxTheme
            "Dorae" -> R.style.DoraeTheme
            "Pepsi" -> R.style.PepsiTheme
            "Naruto" -> R.style.NarutoTheme
            "Minion" -> R.style.MinionTheme
            "Yagami" -> R.style.YagamiTheme
            "Sakura" -> R.style.SakuraTheme
            "Emerald" -> R.style.EmeraldTheme
            "Teal" -> R.style.TealTheme
            "Cyan" -> R.style.CyanTheme
            "Indigo" -> R.style.IndigoTheme
            "Purple" -> R.style.PurpleTheme
            "Violet" -> R.style.VioletTheme
            "Amber" -> R.style.AmberTheme
            "Wine" -> R.style.WineTheme
            else -> R.style.AppTheme_NoActionBar
        }
        setTheme(themeResId)
    }
}
