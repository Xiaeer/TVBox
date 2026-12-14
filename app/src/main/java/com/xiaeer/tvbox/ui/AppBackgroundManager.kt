package com.xiaeer.tvbox.ui

import android.content.Context
import androidx.core.content.edit
import androidx.core.net.toUri
import com.xiaeer.tvbox.util.LogUtil
import java.io.File

enum class BackgroundMode(val key: String, val label: String) {
    THEME("theme", "主题渐变"),
    DYNAMIC("dynamic", "动态封面"),
    CUSTOM("custom", "自定义壁纸");

    companion object {
        fun fromKey(key: String?): BackgroundMode =
            entries.firstOrNull { it.key == key } ?: THEME
    }
}

data class AppBackgroundConfig(
    val mode: BackgroundMode = BackgroundMode.THEME,
    val customSource: String? = null,
    val imageOpacityPercent: Int = DEFAULT_IMAGE_OPACITY,
    val scrimPercent: Int = DEFAULT_SCRIM_PERCENT
) {
    val imageAlpha: Float
        get() = clampImageOpacity(imageOpacityPercent) / 100f

    val scrimAlpha: Float
        get() = clampScrimPercent(scrimPercent) / 100f

    fun normalized(): AppBackgroundConfig = copy(
        customSource = customSource?.trim()?.takeIf { it.isNotEmpty() },
        imageOpacityPercent = clampImageOpacity(imageOpacityPercent),
        scrimPercent = clampScrimPercent(scrimPercent)
    )

    fun resolvedCustomModel(): Any? {
        val raw = customSource?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (raw.startsWith("/")) {
            File(raw).takeIf { it.exists() && it.length() > 0L }
        } else {
            raw
        }
    }

    companion object {
        const val MIN_IMAGE_OPACITY = 15
        const val MAX_IMAGE_OPACITY = 100
        const val DEFAULT_IMAGE_OPACITY = 70

        const val MIN_SCRIM_PERCENT = 0
        const val MAX_SCRIM_PERCENT = 90
        const val DEFAULT_SCRIM_PERCENT = 55

        const val STEP_PERCENT = 5

        fun clampImageOpacity(value: Int): Int =
            value.coerceIn(MIN_IMAGE_OPACITY, MAX_IMAGE_OPACITY)

        fun clampScrimPercent(value: Int): Int =
            value.coerceIn(MIN_SCRIM_PERCENT, MAX_SCRIM_PERCENT)

        fun opacityToProgress(percent: Int): Int =
            ((clampImageOpacity(percent) - MIN_IMAGE_OPACITY) / STEP_PERCENT)

        fun progressToOpacity(progress: Int): Int =
            clampImageOpacity(MIN_IMAGE_OPACITY + progress * STEP_PERCENT)

        fun scrimToProgress(percent: Int): Int =
            ((clampScrimPercent(percent) - MIN_SCRIM_PERCENT) / STEP_PERCENT)

        fun progressToScrim(progress: Int): Int =
            clampScrimPercent(MIN_SCRIM_PERCENT + progress * STEP_PERCENT)
    }
}

/**
 * 全局背景配置读写与本地壁纸持久化（复制至应用私有目录，避免 TV 系统重启后 URI 权限失效）
 */
object AppBackgroundManager {

    private const val PREFS_NAME = "tvbox_prefs"
    private const val KEY_BG_MODE = "bg_mode"
    private const val KEY_BG_CUSTOM_SOURCE = "bg_custom_source"
    private const val KEY_BG_IMAGE_OPACITY = "bg_image_opacity"
    private const val KEY_BG_SCRIM_PERCENT = "bg_scrim_percent"
    const val MAX_WALLPAPER_MIB = 16
    private const val MAX_WALLPAPER_BYTES = MAX_WALLPAPER_MIB * 1024 * 1024
    private const val CUSTOM_BG_PREFIX = "custom_bg_"

    fun load(context: Context): AppBackgroundConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return AppBackgroundConfig(
            mode = BackgroundMode.fromKey(prefs.getString(KEY_BG_MODE, BackgroundMode.THEME.key)),
            customSource = prefs.getString(KEY_BG_CUSTOM_SOURCE, null),
            imageOpacityPercent = prefs.getInt(KEY_BG_IMAGE_OPACITY, AppBackgroundConfig.DEFAULT_IMAGE_OPACITY),
            scrimPercent = prefs.getInt(KEY_BG_SCRIM_PERCENT, AppBackgroundConfig.DEFAULT_SCRIM_PERCENT)
        ).normalized()
    }

    fun save(context: Context, config: AppBackgroundConfig) {
        val clean = config.normalized()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(KEY_BG_MODE, clean.mode.key)
            putString(KEY_BG_CUSTOM_SOURCE, clean.customSource)
            putInt(KEY_BG_IMAGE_OPACITY, clean.imageOpacityPercent)
            putInt(KEY_BG_SCRIM_PERCENT, clean.scrimPercent)
        }
    }

    /**
     * 在 IO 线程将选中的壁纸复制到应用私有目录，返回稳定的本地文件路径；
     * 若已是私有目录文件则直接复用，避免无谓拷贝。
     */
    fun persistCustomWallpaper(context: Context, source: String?): String? {
        val trimmed = source?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val filesDir = context.filesDir
        var target: File? = null
        var complete = false
        try {
            val existing = File(trimmed)
            if (existing.isAbsolute && existing.canonicalFile.parentFile == filesDir.canonicalFile &&
                existing.name.startsWith(CUSTOM_BG_PREFIX) && existing.isFile && existing.length() > 0
            ) return existing.absolutePath

            val input = context.contentResolver.openInputStream(trimmed.toUri()) ?: return null
            input.use {
                val file = File.createTempFile(CUSTOM_BG_PREFIX, ".img", filesDir)
                target = file
                file.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var remaining = MAX_WALLPAPER_BYTES
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0 || count > remaining) return null
                        output.write(buffer, 0, count)
                        remaining -= count
                    }
                    if (remaining == MAX_WALLPAPER_BYTES) return null
                }
            }
            complete = true
            return target?.absolutePath
        } catch (e: Exception) {
            LogUtil.e("Persist custom wallpaper failed", e)
            return null
        } finally {
            if (!complete) target?.delete()
        }
    }

    fun clearCustomWallpapers(context: Context, keepFile: File? = null) {
        context.filesDir.listFiles { file ->
            file.isFile && file.name.startsWith(CUSTOM_BG_PREFIX) && file != keepFile
        }?.forEach { it.delete() }
    }
}
