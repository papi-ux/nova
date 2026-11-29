package com.papi.nova.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.text.LineBreaker
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.res.ResourcesCompat
import com.papi.nova.R
import kotlin.math.roundToInt

/** A missing game cover is laid out at its actual size, using the player's original title. */
internal class PolarisGamePoster(context: Context, title: String) : NovaTitleCardDrawable(title) {
    private val field = Paint().apply { color = 0xff2a2840.toInt() }
    private val rule = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff7c73ff.toInt() }
    private val mark = AppCompatResources.getDrawable(context, R.drawable.polaris_cover_mark)!!.mutate()
    private val ink = TextPaint(coverPaint(context))
    private var nameLayout: StaticLayout? = null

    override fun onBoundsChange(bounds: Rect) {
        if (bounds.isEmpty) return
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val brandWidth = w * 0.28f
        val brandHeight = brandWidth * 649.6f / 713.3f
        val brandTop = bounds.top + h * (56f / 600f)
        val nameWidth = (w * 0.8f).roundToInt().coerceAtLeast(1)
        // Reserve a line of clear space below the brand even for a long edition name.
        val available = (h * 0.775f - (brandTop - bounds.top + brandHeight) - h * 0.07f).coerceAtLeast(1f)
        ink.textSize = (w * 0.13f).coerceAtLeast(1f)
        var layout = layoutName(nameWidth)
        while (layout.height > available && ink.textSize > 1f) {
            ink.textSize = (ink.textSize * 0.94f).coerceAtLeast(1f)
            layout = layoutName(nameWidth)
        }
        nameLayout = layout
        val brandLeft = bounds.left + w * 0.1f
        mark.setBounds(brandLeft.roundToInt(), brandTop.roundToInt(),
            (brandLeft + brandWidth).roundToInt(), (brandTop + brandHeight).roundToInt())
    }

    private fun layoutName(width: Int): StaticLayout {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return StaticLayout.Builder.obtain(title, 0, title.length, ink, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false)
                .setBreakStrategy(LineBreaker.BREAK_STRATEGY_HIGH_QUALITY).build()
        }
        @Suppress("DEPRECATION")
        return StaticLayout(title, ink, width, Layout.Alignment.ALIGN_NORMAL, 1f, 0f, false)
    }

    override fun draw(canvas: Canvas) {
        val layout = nameLayout ?: return
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        canvas.drawRect(bounds, field)
        mark.draw(canvas)
        if (title.isBlank()) return
        val nameTop = bounds.top + h * 0.775f - layout.height
        val ruleBottom = nameTop - h * (22f / 600f)
        val left = bounds.left + w * 0.1f
        val ruleLeft = if (layout.getParagraphDirection(0) < 0) bounds.right - w * 0.19f else left
        canvas.drawRect(ruleLeft, ruleBottom - h * 0.005f, ruleLeft + w * 0.09f, ruleBottom, rule)
        canvas.save()
        canvas.translate(left, nameTop)
        layout.draw(canvas)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        field.alpha = alpha
        ink.alpha = alpha
        rule.alpha = alpha
        mark.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(filter: ColorFilter?) {
        field.colorFilter = filter
        ink.colorFilter = filter
        rule.colorFilter = filter
        mark.colorFilter = filter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = if (field.alpha == 255) PixelFormat.OPAQUE else PixelFormat.TRANSLUCENT

    private companion object {
        private var template: TextPaint? = null

        // TextView sets native letter spacing on its paint on every supported API.
        // Only the paint is retained; each drawable fits its own mutable copy.
        fun coverPaint(context: Context): TextPaint = template ?: TextPaint(TextView(context).apply {
            typeface = ResourcesCompat.getFont(context, R.font.polaris_cover_bold)
            letterSpacing = -0.025f
        }.paint).apply {
            color = 0xffc8d6e5.toInt()
            isAntiAlias = true
            template = this
        }
    }
}
