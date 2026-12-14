package com.xiaeer.tvbox.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.TVBoxApplication
import com.xiaeer.tvbox.data.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 统一设置页 — 列表展示所有设置项及当前配置摘要
 */
class SettingActivity : BaseThemeActivity() {

    data class SettingItem(
        val iconRes: Int,
        val name: String,
        val description: String,
        val value: String,
        val action: () -> Unit
    )

    private lateinit var adapter: SettingAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setting)

        val rvSettings = findViewById<RecyclerView>(R.id.rvSettings)
        adapter = SettingAdapter()
        rvSettings.layoutManager = LinearLayoutManager(this)
        rvSettings.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        refreshSettingItems()
    }

    private fun refreshSettingItems() {
        val prefs = getSharedPreferences("tvbox_prefs", MODE_PRIVATE)
        val appName = prefs.getString("custom_app_name", null)?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)
        val bgModeLabel = AppBackgroundManager.load(this).mode.label
        val themeName = prefs.getString("theme", "默认") ?: "默认"
        val proxy = TVBoxApplication.getProxyConfig()
        val (proxyType, proxyHost, proxyPort) = proxy
        val proxySummary = when {
            !proxy.isValid() -> getString(R.string.invalid_saved_proxy)
            proxyType == "none" -> "直连"
            else -> "${proxyType.uppercase()} $proxyHost:$proxyPort"
        }

        lifecycleScope.launch {
            val sourceSummary = withContext(Dispatchers.IO) {
                runCatching {
                    val all = AppDatabase.getDatabase(this@SettingActivity).sourceDao().getAllSync()
                    val enabled = all.count { it.enabled }
                    getString(R.string.source_enabled_count, enabled, all.size)
                }.getOrDefault("管理规则")
            }

            adapter.setItems(
                listOf(
                    SettingItem(
                        iconRes = R.drawable.ic_setting_personalize,
                        name = "个性化",
                        description = "自定义品牌图标、名称与全局背景（动态封面 / 自定义壁纸）",
                        value = "$appName · $bgModeLabel"
                    ) { startActivity(Intent(this@SettingActivity, CustomizationActivity::class.java)) },
                    SettingItem(
                        iconRes = R.drawable.ic_setting_source,
                        name = "源管理",
                        description = "添加、启用或删除 JSON 影视规则源",
                        value = sourceSummary
                    ) { startActivity(Intent(this@SettingActivity, SourceManageActivity::class.java)) },
                    SettingItem(
                        iconRes = R.drawable.ic_setting_proxy,
                        name = "代理设置",
                        description = "配置全局 HTTP / SOCKS 网络代理与连通性测试",
                        value = proxySummary
                    ) { startActivity(Intent(this@SettingActivity, ProxySettingActivity::class.java)) },
                    SettingItem(
                        iconRes = R.drawable.ic_setting_theme,
                        name = "主题管理",
                        description = "切换 16 套主题强调色与专属暗色氛围背景",
                        value = themeName
                    ) { startActivity(Intent(this@SettingActivity, ThemeActivity::class.java)) },
                    SettingItem(
                        iconRes = R.drawable.ic_setting_about,
                        name = "关于 TVBox",
                        description = "JSON 规则引擎 · 支持 QuickJS 动态参数",
                        value = "v1.0"
                    ) { showAbout() }
                )
            )
        }
    }

    private fun showAbout() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("关于 TVBox")
            .setMessage("TVBox Android TV\n\n支持 JSON 规则与 QuickJS 动态参数，请仅导入可信规则\n支持多源聚合搜索与 Media3 硬件解码\n\n当前版本：1.0")
            .setPositiveButton("确定", null)
            .show()
    }

    private class SettingAdapter : RecyclerView.Adapter<SettingAdapter.ViewHolder>() {

        private val items = mutableListOf<SettingItem>()

        fun setItems(newItems: List<SettingItem>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_setting, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.ivIcon.setImageResource(item.iconRes)
            holder.tvName.text = item.name
            holder.tvDesc.text = item.description
            holder.tvValue.text = item.value
            holder.tvValue.visibility = if (item.value.isNotBlank()) View.VISIBLE else View.GONE
            if (!holder.itemView.isFocused) {
                holder.itemView.animate().cancel()
                holder.itemView.scaleX = 1f
                holder.itemView.scaleY = 1f
                holder.itemView.elevation = 0f
            }
            holder.itemView.setOnClickListener { item.action() }
            holder.itemView.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.02f else 1.0f
                v.animate().scaleX(scale).scaleY(scale).setDuration(130).start()
                v.elevation = if (hasFocus) 10f * v.resources.displayMetrics.density else 0f
            }
        }

        override fun getItemCount() = items.size

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val ivIcon: ImageView = view.findViewById(R.id.ivSettingIcon)
            val tvName: TextView = view.findViewById(R.id.tvSettingName)
            val tvDesc: TextView = view.findViewById(R.id.tvSettingDesc)
            val tvValue: TextView = view.findViewById(R.id.tvSettingValue)
        }
    }
}
