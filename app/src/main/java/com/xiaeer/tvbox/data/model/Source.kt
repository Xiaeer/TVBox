package com.xiaeer.tvbox.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "sources")
data class Source(
    @PrimaryKey
    val id: String,
    val name: String,
    val url: String = "",
    val ruleJson: String? = null,
    val type: String = "api",       // "api" | "html"
    val priority: Int = 0,          // 排序优先级，越大越靠前
    val searchable: Boolean = true, // 是否参与搜索
    val enabled: Boolean = true
)
