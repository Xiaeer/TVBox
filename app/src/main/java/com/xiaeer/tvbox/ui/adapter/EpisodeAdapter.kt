package com.xiaeer.tvbox.ui.adapter

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.parser.ParsedEpisode

/**
 * 选集适配器
 */
class EpisodeAdapter(
    private val episodes: List<ParsedEpisode>,
    private val onItemClick: (ParsedEpisode, Int) -> Unit
) : RecyclerView.Adapter<EpisodeAdapter.ViewHolder>() {

    private var selectedPos = -1

    fun setSelectedPosition(pos: Int) {
        if (pos == selectedPos || pos !in episodes.indices) return
        val old = selectedPos
        selectedPos = pos
        if (old >= 0) notifyItemChanged(old)
        notifyItemChanged(pos)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_episode, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val ep = episodes[position]
        holder.tvTitle.text = ep.title ?: "第${ep.index}集"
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
            if (adapterPos !in episodes.indices) return@setOnClickListener
            onItemClick(episodes[adapterPos], adapterPos)
        }
        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            val adapterPos = holder.bindingAdapterPosition
            val highlighted = hasFocus || adapterPos == selectedPos
            holder.itemView.isSelected = highlighted
            holder.tvTitle.setTypeface(null, if (highlighted) Typeface.BOLD else Typeface.NORMAL)
            val scale = if (hasFocus) 1.06f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
            v.elevation = if (hasFocus) 6f * v.resources.displayMetrics.density else 0f
        }
    }

    override fun getItemCount() = episodes.size

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvTitle: TextView = view.findViewById(R.id.tvEpisodeTitle)
    }
}
