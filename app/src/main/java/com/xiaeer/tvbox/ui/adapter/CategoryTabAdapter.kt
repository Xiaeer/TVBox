package com.xiaeer.tvbox.ui.adapter

import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.xiaeer.tvbox.R
import com.xiaeer.tvbox.parser.ParsedCategory

/**
 * 分类标签适配器
 */
class CategoryTabAdapter(
    private val categories: MutableList<ParsedCategory> = mutableListOf(),
    private val onItemClick: (ParsedCategory, Int) -> Unit,
    private val onItemFocused: () -> Unit,
    private val onDownKeyPressed: (Int) -> Unit,
    private val onMenuRequested: (View, Int) -> Unit
) : RecyclerView.Adapter<CategoryTabAdapter.ViewHolder>() {

    private var selectedPos = 0
    private val switchHandler = Handler(Looper.getMainLooper())
    private var pendingSwitch: Runnable? = null

    fun setData(list: List<ParsedCategory>) {
        cancelPendingSwitch()
        categories.clear()
        categories.addAll(list)
        selectedPos = 0
        notifyDataSetChanged()
    }

    fun setSelectedPosition(pos: Int) {
        if (pos == selectedPos) return
        val old = selectedPos
        selectedPos = pos
        if (old in categories.indices) notifyItemChanged(old)
        if (pos in categories.indices) notifyItemChanged(pos)
    }

    fun getSelectedPosition() = selectedPos

    fun commitPendingSwitch() {
        val runnable = pendingSwitch ?: return
        switchHandler.removeCallbacks(runnable)
        pendingSwitch = null
        runnable.run()
    }

    fun cancelPendingSwitch() {
        pendingSwitch?.let(switchHandler::removeCallbacks)
        pendingSwitch = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_category_tab, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val cat = categories[position]
        holder.tvName.text = cat.name
        val isActive = position == selectedPos
        holder.itemView.isSelected = isActive
        holder.tvName.setTypeface(null, if (isActive) Typeface.BOLD else Typeface.NORMAL)
        if (!holder.itemView.isFocused) {
            holder.itemView.animate().cancel()
            holder.itemView.scaleX = 1f
            holder.itemView.scaleY = 1f
            holder.itemView.elevation = 0f
        }
        holder.itemView.setOnClickListener {
            val currentPosition = holder.bindingAdapterPosition
            if (currentPosition == RecyclerView.NO_POSITION) return@setOnClickListener
            cancelPendingSwitch()
            setSelectedPosition(currentPosition)
            onItemClick(categories[currentPosition], currentPosition)
        }
        holder.itemView.setOnLongClickListener {
            val currentPosition = holder.bindingAdapterPosition
            if (currentPosition == RecyclerView.NO_POSITION) return@setOnLongClickListener false
            onMenuRequested(holder.itemView, currentPosition)
            true
        }
        // TV 焦点处理：获得焦点时自动切换 ViewPager + 平滑缩放动画
        // 防抖：快速划过中间 tab 不触发切页
        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            val currentPosition = holder.bindingAdapterPosition
            val highlighted = hasFocus || currentPosition == selectedPos
            holder.itemView.isSelected = highlighted
            holder.tvName.setTypeface(null, if (highlighted) Typeface.BOLD else Typeface.NORMAL)
            val targetScale = if (hasFocus) 1.07f else 1.0f
            v.animate().scaleX(targetScale).scaleY(targetScale).setDuration(120).start()
            v.elevation = if (hasFocus) 6f * v.resources.displayMetrics.density else 0f
            if (hasFocus) {
                onItemFocused()
                if (currentPosition != RecyclerView.NO_POSITION && currentPosition != selectedPos) {
                    setSelectedPosition(currentPosition)
                    cancelPendingSwitch()
                    val currentCategory = categories[currentPosition]
                    val runnable = Runnable {
                        pendingSwitch = null
                        if (selectedPos == currentPosition && categories.getOrNull(currentPosition) == currentCategory) {
                            onItemClick(currentCategory, currentPosition)
                        }
                    }
                    pendingSwitch = runnable
                    switchHandler.postDelayed(runnable, 120)
                }
            }
        }
        // 拦截左右键，防止焦点循环跳到首尾
        holder.itemView.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_MENU) {
                // 等按键抬起后再显示菜单，避免抬起事件被新菜单接收并立即关闭。
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                    val currentPosition = holder.bindingAdapterPosition
                    if (currentPosition != RecyclerView.NO_POSITION) {
                        onMenuRequested(holder.itemView, currentPosition)
                    }
                }
                true
            } else if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> position == 0
                    KeyEvent.KEYCODE_DPAD_RIGHT -> position == categories.size - 1
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        (holder.itemView.context as? android.app.Activity)
                            ?.findViewById<android.view.View>(R.id.tvWifi)?.requestFocus()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        val currentPosition = holder.bindingAdapterPosition
                        if (currentPosition != RecyclerView.NO_POSITION) {
                            onDownKeyPressed(currentPosition)
                        }
                        true
                    }
                    else -> false
                }
            } else false
        }
    }

    override fun getItemCount() = categories.size

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        cancelPendingSwitch()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tvCategoryName)
    }
}
