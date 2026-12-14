package com.xiaeer.tvbox.ui

import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.TVBoxApplication
import com.xiaeer.tvbox.network.ProxyConfig
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 代理设置页 - 支持 HTTP / SOCKS 代理（分段模式选择，更适配电视遥控器）
 */
class ProxySettingActivity : BaseThemeActivity() {

    private var selectedType: String = "none"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_proxy_setting)

        val btnNone = findViewById<TextView>(R.id.btnProxyTypeNone)
        val btnHttp = findViewById<TextView>(R.id.btnProxyTypeHttp)
        val btnSocks = findViewById<TextView>(R.id.btnProxyTypeSocks)
        val tvModeBadge = findViewById<TextView>(R.id.tvProxyModeBadge)
        val serverFields = findViewById<View>(R.id.proxyServerFields)
        val etHost = findViewById<EditText>(R.id.etProxyHost)
        val etPort = findViewById<EditText>(R.id.etProxyPort)
        val tvTestResult = findViewById<TextView>(R.id.tvTestResult)
        val btnTest = findViewById<Button>(R.id.btnTestProxy)
        val btnSave = findViewById<Button>(R.id.btnSaveProxy)
        val btnClear = findViewById<Button>(R.id.btnClearProxy)

        val density = resources.displayMetrics.density
        val focusAnim = View.OnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.05f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
            v.elevation = if (hasFocus) 8f * density else 0f
        }
        listOf(btnNone, btnHttp, btnSocks, btnSave, btnTest, btnClear).forEach {
            it.onFocusChangeListener = focusAnim
        }

        fun selectProxyType(type: String) {
            selectedType = type
            btnNone.isSelected = type == "none"
            btnHttp.isSelected = type == "http"
            btnSocks.isSelected = type == "socks"
            tvModeBadge.text = when (type) {
                "http" -> "HTTP 代理"
                "socks" -> "SOCKS 代理"
                else -> "直连模式"
            }
            serverFields.alpha = if (type == "none") 0.55f else 1f
        }

        val testUrl = findViewById<EditText>(R.id.etProxyTestUrl)
        var testJob: Job? = null
        fun resetTest() {
            testJob?.cancel()
            tvTestResult.visibility = View.GONE
        }
        etHost.doAfterTextChanged { resetTest() }
        etPort.doAfterTextChanged { resetTest() }
        testUrl.doAfterTextChanged { resetTest() }

        btnNone.setOnClickListener {
            resetTest()
            selectProxyType("none")
        }
        btnHttp.setOnClickListener {
            resetTest()
            selectProxyType("http")
        }
        btnSocks.setOnClickListener {
            resetTest()
            selectProxyType("socks")
        }

        val current = TVBoxApplication.getProxyConfig()
        selectProxyType(current.type)
        etHost.setText(current.host)
        if (current.port > 0) etPort.setText(current.port.toString())
        if (!current.isValid()) {
            tvTestResult.visibility = View.VISIBLE
            tvTestResult.setText(R.string.invalid_saved_proxy)
        }

        fun readConfig(): ProxyConfig? {
            if (selectedType == "none") return ProxyConfig()
            val config = ProxyConfig(
                selectedType,
                etHost.text.toString().trim(),
                etPort.text.toString().trim().toIntOrNull() ?: 0
            )
            if (!config.isValid()) {
                Toast.makeText(this, R.string.invalid_proxy, Toast.LENGTH_SHORT).show()
                return null
            }
            return config
        }

        btnTest.setOnClickListener {
            resetTest()
            val config = readConfig() ?: return@setOnClickListener
            if (config.type == "none") {
                Toast.makeText(this, R.string.select_proxy_first, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val url = testUrl.text.toString().trim().toHttpUrlOrNull()
            if (url == null || url.username.isNotEmpty() || url.password.isNotEmpty()) {
                testUrl.error = getString(R.string.invalid_probe_url)
                return@setOnClickListener
            }
            tvTestResult.visibility = View.VISIBLE
            tvTestResult.setText(R.string.testing_proxy)
            tvTestResult.setTextColor(resolveThemeColor())
            testJob = lifecycleScope.launch {
                val result = TVBoxApplication.networkClient.testConnection(config, url)
                val message = if (result.success) R.string.proxy_test_success else R.string.proxy_test_failed
                val color = if (result.success) R.color.status_success else R.color.status_danger
                tvTestResult.text = getString(message, result.message)
                tvTestResult.setTextColor(ContextCompat.getColor(this@ProxySettingActivity, color))
            }
        }

        fun saveConfig(config: ProxyConfig): Boolean {
            resetTest()
            return try {
                TVBoxApplication.updateProxy(config)
                true
            } catch (e: Exception) {
                LogUtil.e("Proxy update failed", e)
                Toast.makeText(this, R.string.proxy_save_failed, Toast.LENGTH_SHORT).show()
                false
            }
        }

        btnSave.setOnClickListener {
            val config = readConfig() ?: return@setOnClickListener
            if (saveConfig(config)) {
                Toast.makeText(this, R.string.proxy_saved, Toast.LENGTH_SHORT).show()
                finish()
            }
        }

        btnClear.setOnClickListener {
            if (!saveConfig(ProxyConfig())) return@setOnClickListener
            selectProxyType("none")
            etHost.setText("")
            etPort.setText("")
            tvTestResult.visibility = View.VISIBLE
            tvTestResult.setText(R.string.proxy_cleared)
            tvTestResult.setTextColor(ContextCompat.getColor(this, R.color.status_success))
        }
    }

    private fun resolveThemeColor(): Int {
        val value = TypedValue()
        return if (theme.resolveAttribute(R.attr.color_theme, value, true)) {
            value.data
        } else {
            getColor(R.color.color_theme)
        }
    }
}
