package com.xiaeer.tvbox.ui

import android.app.Dialog
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.drawable.toDrawable
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.TVBoxApplication
import com.xiaeer.tvbox.data.AppDatabase
import com.xiaeer.tvbox.parser.RuleValidator
import com.xiaeer.tvbox.ui.adapter.SourceAdapter
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 源管理页 - 添加/删除/启用禁用源
 */
class SourceManageActivity : BaseThemeActivity() {

    private lateinit var adapter: SourceAdapter
    private lateinit var tvSourceCount: TextView
    private lateinit var tvSourceEmpty: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_source_manage)

        tvSourceCount = findViewById(R.id.tvSourceCount)
        tvSourceEmpty = findViewById(R.id.tvSourceEmpty)
        val rvSources = findViewById<RecyclerView>(R.id.rvSources)
        adapter = SourceAdapter(
            onToggle = { source, enabled ->
                lifecycleScope.launch {
                    try {
                        TVBoxApplication.repository.setSourceEnabled(source.id, enabled)
                        updateCountSummary()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LogUtil.e("Source toggle failed", e)
                        Toast.makeText(this@SourceManageActivity, R.string.source_toggle_failed, Toast.LENGTH_SHORT).show()
                        loadSources()
                    }
                }
            },
            onDelete = { source ->
                lifecycleScope.launch {
                    TVBoxApplication.repository.deleteSource(source.id)
                    loadSources()
                }
            }
        )
        rvSources.layoutManager = LinearLayoutManager(this)
        rvSources.adapter = adapter

        val btnAdd = findViewById<Button>(R.id.btnAddSource)
        ContextCompat.getDrawable(this, R.drawable.ic_add)?.mutate()?.let { icon ->
            val size = (18 * resources.displayMetrics.density).toInt()
            icon.setBounds(0, 0, size, size)
            btnAdd.setCompoundDrawablesRelative(icon, null, null, null)
        }
        btnAdd.setOnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.06f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.elevation = if (hasFocus) 8f * resources.displayMetrics.density else 0f
        }
        btnAdd.setOnClickListener {
            showAddSourceDialog()
        }

        loadSources()
    }

    override fun onResume() {
        super.onResume()
        loadSources()
    }

    private fun loadSources() {
        lifecycleScope.launch {
            try {
                TVBoxApplication.repository.ensureRulesMigrated()
                val db = AppDatabase.getDatabase(this@SourceManageActivity)
                val sources = db.sourceDao().getAllSync()
                adapter.setData(sources)
                renderCountSummary(sources.count { it.enabled }, sources.size)
            } catch (e: Exception) {
                LogUtil.e("Error loading sources", e)
            }
        }
    }

    private fun updateCountSummary() {
        lifecycleScope.launch {
            try {
                val sources = AppDatabase.getDatabase(this@SourceManageActivity).sourceDao().getAllSync()
                renderCountSummary(sources.count { it.enabled }, sources.size)
            } catch (_: Exception) {
            }
        }
    }

    private fun renderCountSummary(enabled: Int, total: Int) {
        tvSourceCount.text = getString(R.string.source_enabled_count, enabled, total)
        tvSourceCount.visibility = if (total > 0) View.VISIBLE else View.GONE
        tvSourceEmpty.visibility = if (total == 0) View.VISIBLE else View.GONE
    }

    private fun showAddSourceDialog() {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_add_source, null)
        val etName = dialogView.findViewById<EditText>(R.id.etSourceName)
        val etRule = dialogView.findViewById<EditText>(R.id.etRuleJson)
        val btnCancel = dialogView.findViewById<Button>(R.id.btnCancel)
        val btnConfirm = dialogView.findViewById<Button>(R.id.btnConfirm)

        val focusListener = View.OnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.05f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
        }
        btnCancel.onFocusChangeListener = focusListener
        btnConfirm.onFocusChangeListener = focusListener

        val dialog = Dialog(this)
        dialog.setContentView(dialogView)

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnConfirm.setOnClickListener {
            val name = etName.text.toString().trim()
            if (etRule.length() > RuleValidator.MAX_RULE_CHARS) {
                etRule.error = getString(R.string.rule_too_large, RuleValidator.MAX_RULE_CHARS)
                return@setOnClickListener
            }
            val ruleJson = etRule.text.toString().trim()
            if (ruleJson.isBlank()) return@setOnClickListener
            btnConfirm.isEnabled = false
            lifecycleScope.launch {
                try {
                    TVBoxApplication.repository.addSource(name, ruleJson)
                    dialog.dismiss()
                    loadSources()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalArgumentException) {
                    etRule.error = e.message
                    etRule.requestFocus()
                } catch (e: Exception) {
                    LogUtil.e("Error adding source", e)
                    Toast.makeText(this@SourceManageActivity, R.string.rule_import_failed, Toast.LENGTH_LONG).show()
                } finally {
                    btnConfirm.isEnabled = true
                }
            }
        }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply { dimAmount = 0.6f }
            setLayout(
                (resources.displayMetrics.widthPixels * 0.68f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
    }
}
