package com.xiaeer.tvbox.ui.adapter

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R

/**
 * 集数范围适配器
 *
 * 显示集数范围标签（如 "1-10集"、"11-20集"），点击后切换右侧集数列表内容。
 * 用于集数较多的影视，方便快速跳转。
 */
class EpisodeRangeAdapter(
    private val ranges: List<String>,
    private val onRangeClick: (Int) -> Unit
) : RecyclerView.Adapter<EpisodeRangeAdapter.ViewHolder>() {

    private var selectedPos = 0

    fun setSelectedPosition(pos: Int) {
        if (pos == selectedPos || pos !in ranges.indices) return
        val old = selectedPos
        selectedPos = pos
        if (old >= 0) notifyItemChanged(old)
        notifyItemChanged(pos)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_episode_range, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.tvTitle.text = ranges[position]
        val isActive = position == selectedPos
        holder.itemView.isSelected = isActive
        holder.tvTitle.setTypeface(null, if (isActive) Typeface.BOLD else Typeface.NORMAL)
        if (!holder.itemView.isFocused) {
            holder.itemView.animate().cancel()
            holder.itemView.scaleX = 1f
            holder.itemView.scaleY = 1f
            holder.itemView.elevation = 0f
        }
        holder.itemView.setOnClickListener {
            val adapterPos = holder.bindingAdapterPosition
            if (adapterPos !in ranges.indices) return@setOnClickListener
            setSelectedPosition(adapterPos)
            onRangeClick(adapterPos)
        }
        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            val adapterPos = holder.bindingAdapterPosition
            val highlighted = hasFocus || adapterPos == selectedPos
            holder.itemView.isSelected = highlighted
            holder.tvTitle.setTypeface(null, if (highlighted) Typeface.BOLD else Typeface.NORMAL)
            val scale = if (hasFocus) 1.06f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
            v.elevation = if (hasFocus) 5f * v.resources.displayMetrics.density else 0f
        }
    }

    override fun getItemCount() = ranges.size

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvTitle: TextView = view.findViewById(R.id.tvRangeTitle)
    }
}
