package com.xiaeer.tvbox.ui.view

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.graphics.createBitmap

/**
 * 边缘淡化 ImageView：按规则对封面背景应用透明度渐变。
 *
 * 规则：
 * - 水平方向（从右到左）：右侧保持 0.2，接近封面左侧开始降到 0.1，继续到左边缘降到 0。
 * - 垂直方向（从上到下）：顶部到接近屏幕中间保持 0.2，接近底部降到 0.1，继续到底部降到 0。
 * - 两个方向相乘，右下角最淡，右上角相对最清晰。
 */
class FadeEdgeImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AppCompatImageView(context, attrs, defStyleAttr) {

    /**
     * 水平方向：从右到左保持 0.2 的区域比例（0~1）。
     */
    var rightClearRatio: Float = 0.6f
        set(value) {
            field = value.coerceIn(0f, 1f)
            shader = null
            invalidate()
        }

    /**
     * 水平方向：从 0.2 降到 0.1 的过渡起点比例（0~1）。
     */
    var horizontalFadeStart: Float = 0.75f
        set(value) {
            field = value.coerceIn(0f, 1f)
            shader = null
            invalidate()
        }

    /**
     * 垂直方向：从上到下保持 0.2 的区域比例（0~1）。
     */
    var topClearRatio: Float = 0.5f
        set(value) {
            field = value.coerceIn(0f, 1f)
            shader = null
            invalidate()
        }

    /**
     * 垂直方向：从 0.2 降到 0.1 的过渡起点比例（0~1）。
     */
    var verticalFadeStart: Float = 0.7f
        set(value) {
            field = value.coerceIn(0f, 1f)
            shader = null
            invalidate()
        }

    /**
     * 圆角半径，单位 px。
     */
    var cornerRadius: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    private val drawRect = RectF()
    private var shader: Shader? = null
    private var shaderBitmap: Bitmap? = null
    private var drawableBitmap: Bitmap? = null
    private var redrawDrawable = true
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    init {
        // 使用软件图层，确保 ComposeShader 和 PorterDuff 正常工作
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clearImageCache()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        if (drawable !== this.drawable) clearImageCache()
        super.setImageDrawable(drawable)
    }

    private fun clearImageCache() {
        shader = null
        shaderBitmap = null
        drawableBitmap = null
        redrawDrawable = true
        paint.shader = null
    }

    override fun onDraw(canvas: Canvas) {
        val drawable = drawable ?: return

        val w = width.toFloat()
        val h = height.toFloat()
        if ((w <= 0) || (h <= 0)) return

        val bitmap = getBitmapFromDrawable(drawable)
        drawRect.set(0f, 0f, w, h)

        if (shader == null || shaderBitmap !== bitmap) {
            shaderBitmap = bitmap
            val bitmapShader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val matrix = android.graphics.Matrix().apply {
                val scale = maxOf(w / bitmap.width, h / bitmap.height)
                setScale(scale, scale)
                val dx = (w - bitmap.width * scale) / 2f
                val dy = (h - bitmap.height * scale) / 2f
                postTranslate(dx, dy)
            }
            bitmapShader.setLocalMatrix(matrix)

            val alphaMask = createAlphaMask(w, h)
            shader = ComposeShader(bitmapShader, alphaMask, PorterDuff.Mode.DST_IN)
            paint.shader = shader
        }

        canvas.drawRoundRect(drawRect, cornerRadius, cornerRadius, paint)
    }

    /**
     * 创建 alpha 蒙版：
     * - 水平方向：右侧 rightClearRatio 区域保持 0.2（约 0x33），
     *   horizontalFadeStart 处降到 0.1（约 0x1A），继续到左边缘降到 0。
     * - 垂直方向：在清晰区域保持不透明（0xFF），只在下方淡出阶段开始降低，
     *   避免与水平方向相乘导致右上角过淡。
     */
    private fun createAlphaMask(w: Float, h: Float): Shader {
        val alphaClear = 0x33000000  // 约 0.2
        val alphaMid = 0x1A000000    // 约 0.1
        val alphaOpaque = 0xFF000000.toInt()

        val horizontal = LinearGradient(
            w, 0f, 0f, 0f,
            intArrayOf(alphaClear, alphaClear, alphaMid, 0x00000000),
            floatArrayOf(
                0f,
                rightClearRatio,
                horizontalFadeStart.coerceAtLeast(rightClearRatio + 0.05f),
                1f,
            ),
            Shader.TileMode.CLAMP,
        )

        val vertical = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(alphaOpaque, alphaOpaque, alphaMid, 0x00000000),
            floatArrayOf(
                0f,
                topClearRatio,
                verticalFadeStart.coerceAtLeast(topClearRatio + 0.05f),
                1f,
            ),
            Shader.TileMode.CLAMP,
        )

        return ComposeShader(horizontal, vertical, PorterDuff.Mode.MULTIPLY)
    }

    override fun invalidateDrawable(dr: Drawable) {
        if (dr === drawable && dr !is BitmapDrawable) redrawDrawable = true
        super.invalidateDrawable(dr)
    }

    private fun getBitmapFromDrawable(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable) return drawable.bitmap
        // 非位图资源按控件尺寸缩小，动画更新只重绘到已有缓冲区。
        val bitmap = drawableBitmap ?: run {
            val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: width
            val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: height
            val scale = minOf(1f, width.toFloat() / w, height.toFloat() / h)
            createBitmap((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
                .also { drawableBitmap = it }
        }
        if (redrawDrawable) {
            bitmap.eraseColor(0)
            val bounds = drawable.copyBounds()
            try {
                drawable.setBounds(0, 0, bitmap.width, bitmap.height)
                drawable.draw(Canvas(bitmap))
            } finally {
                drawable.bounds = bounds
                redrawDrawable = false
            }
        }
        return bitmap
    }
}
