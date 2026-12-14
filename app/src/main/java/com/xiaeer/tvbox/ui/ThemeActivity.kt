package com.xiaeer.tvbox.ui

import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.edit
import androidx.core.graphics.toColorInt
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R

/**
 * 主题管理页面 — 4×4 对称网格选择全局主题配色
 */
class ThemeActivity : BaseThemeActivity() {

    data class ThemeItem(val name: String, val color: String, val styleResId: Int)

    private val themes = listOf(
        ThemeItem("默认", "#18A2E7", R.style.AppTheme_NoActionBar),
        ThemeItem("Netfx", "#D81F26", R.style.NetfxTheme),
        ThemeItem("Dorae", "#18A2E7", R.style.DoraeTheme),
        ThemeItem("Pepsi", "#004B93", R.style.PepsiTheme),
        ThemeItem("Naruto", "#FF7439", R.style.NarutoTheme),
        ThemeItem("Minion", "#FFD55E", R.style.MinionTheme),
        ThemeItem("Yagami", "#FF2F70", R.style.YagamiTheme),
        ThemeItem("Sakura", "#FD9BDB", R.style.SakuraTheme),
        ThemeItem("Emerald", "#00A86B", R.style.EmeraldTheme),
        ThemeItem("Teal", "#00B8A9", R.style.TealTheme),
        ThemeItem("Cyan", "#00BCD4", R.style.CyanTheme),
        ThemeItem("Indigo", "#5C6BC0", R.style.IndigoTheme),
        ThemeItem("Purple", "#8E44AD", R.style.PurpleTheme),
        ThemeItem("Violet", "#7C4DFF", R.style.VioletTheme),
        ThemeItem("Amber", "#FFB300", R.style.AmberTheme),
        ThemeItem("Wine", "#9C274F", R.style.WineTheme)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_theme)

        val rvThemes = findViewById<RecyclerView>(R.id.rvThemes)
        val prefs = getSharedPreferences("tvbox_prefs", MODE_PRIVATE)
        val currentTheme = prefs.getString("theme", "默认") ?: "默认"

        findViewById<TextView>(R.id.tvCurrentThemeBadge).text = getString(R.string.current_theme, currentTheme)

        rvThemes.layoutManager = GridLayoutManager(this, 4)
        rvThemes.adapter = ThemeAdapter(themes, currentTheme) { item ->
            prefs.edit { putString("theme", item.name) }
            // 重启 MainActivity 应用新主题
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            finish()
        }
    }

    private inner class ThemeAdapter(
        private val items: List<ThemeItem>,
        private val currentTheme: String,
        private val onSelect: (ThemeItem) -> Unit
    ) : RecyclerView.Adapter<ThemeAdapter.ViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_theme, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val density = holder.itemView.resources.displayMetrics.density
            val isCurrent = item.name == currentTheme

            holder.tvName.text = item.name
            holder.tvHex.text = if (isCurrent) "当前使用" else item.color
            holder.ivCheck.visibility = if (isCurrent) View.VISIBLE else View.GONE

            // 圆角色块 + 柔和亮边，取代生硬直角纯色方块
            val swatch = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(item.color.toColorInt())
                setStroke((1.5f * density).toInt(), 0x59FFFFFF)
            }
            holder.vColor.background = swatch

            if (!holder.itemView.isFocused) {
                holder.itemView.animate().cancel()
                holder.itemView.scaleX = 1f
                holder.itemView.scaleY = 1f
                holder.itemView.elevation = 0f
            }

            holder.itemView.setOnClickListener { onSelect(item) }
            holder.itemView.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.05f else 1.0f
                v.animate().scaleX(scale).scaleY(scale).setDuration(130).start()
                v.elevation = if (hasFocus) 10f * density else 0f
            }
        }

        override fun getItemCount() = items.size

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val vColor: View = view.findViewById(R.id.vColorPreview)
            val ivCheck: ImageView = view.findViewById(R.id.ivThemeCheck)
            val tvName: TextView = view.findViewById(R.id.tvThemeName)
            val tvHex: TextView = view.findViewById(R.id.tvThemeHex)
        }
    }
}
