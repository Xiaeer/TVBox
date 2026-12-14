package com.xiaeer.tvbox.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.data.model.Source

/**
 * 源列表适配器
 */
class SourceAdapter(
    private val sources: MutableList<Source> = mutableListOf(),
    private val onToggle: (Source, Boolean) -> Unit,
    private val onDelete: (Source) -> Unit
) : RecyclerView.Adapter<SourceAdapter.ViewHolder>() {

    fun setData(list: List<Source>) {
        sources.clear()
        sources.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_source, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val source = sources[position]
        val context = holder.itemView.context
        val density = context.resources.displayMetrics.density

        holder.tvName.text = source.name
        holder.tvUrl.text = source.url
        val legacyInvalid = source.type == "legacy_html"
        val invalid = legacyInvalid || source.type == "invalid_v2"
        holder.tvType.text = when {
            legacyInvalid -> "旧版 HTML 需重新导入"
            source.type == "invalid_v2" -> "规则无效"
            else -> "API v2"
        }
        holder.tvType.setTextColor(
            ContextCompat.getColor(
                context,
                if (invalid) R.color.status_danger else R.color.status_success
            )
        )

        fun renderToggle(enabled: Boolean) {
            holder.btnToggle.isSelected = enabled && !invalid
            holder.btnToggle.isEnabled = !invalid
            holder.btnToggle.alpha = if (invalid) 0.45f else 1f
            holder.btnToggle.text = when {
                invalid -> "不可用"
                enabled -> "已启用"
                else -> "已停用"
            }
        }
        renderToggle(source.enabled)

        val focusAnimator = View.OnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.06f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
            v.elevation = if (hasFocus) 6f * density else 0f
        }
        holder.btnToggle.onFocusChangeListener = focusAnimator
        holder.btnDelete.onFocusChangeListener = focusAnimator
        ContextCompat.getDrawable(context, R.drawable.ic_delete)?.mutate()?.let { icon ->
            val size = (15 * density).toInt()
            icon.setBounds(0, 0, size, size)
            holder.btnDelete.compoundDrawablePadding = (5 * density).toInt()
            holder.btnDelete.setCompoundDrawablesRelative(icon, null, null, null)
        }

        holder.btnToggle.setOnClickListener {
            if (invalid) return@setOnClickListener
            val adapterPosition = holder.bindingAdapterPosition
            if (adapterPosition in sources.indices) {
                val current = sources[adapterPosition]
                val nextEnabled = !current.enabled
                sources[adapterPosition] = current.copy(enabled = nextEnabled)
                renderToggle(nextEnabled)
                onToggle(current, nextEnabled)
            }
        }
        holder.btnDelete.setOnClickListener {
            val adapterPosition = holder.bindingAdapterPosition
            if (adapterPosition in sources.indices) {
                onDelete(sources[adapterPosition])
            }
        }
    }

    override fun getItemCount() = sources.size

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tvSourceName)
        val tvUrl: TextView = view.findViewById(R.id.tvSourceUrl)
        val tvType: TextView = view.findViewById(R.id.tvSourceType)
        val btnToggle: TextView = view.findViewById(R.id.btnToggleEnabled)
        val btnDelete: Button = view.findViewById(R.id.btnDelete)
    }
}
