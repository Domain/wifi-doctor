package com.wifidoctor.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** 视觉规范：颜色 token 集中在这里，界面各处只引用语义名。 */
object Palette {
    val BG = 0xFFF2F5F1.toInt()
    val SURFACE = 0xFFFFFFFF.toInt()
    val INK = 0xFF14231E.toInt()
    val INK2 = 0xFF5C6F67.toInt()
    val INK3 = 0xFF8C9C95.toInt()
    val LINE = 0xFFE4EBE6.toInt()
    val SOFT = 0xFFF3F6F3.toInt()

    val PRIMARY = 0xFF0F6B52.toInt()
    val PRIMARY_DARK = 0xFF0B5341.toInt()
    val PRIMARY_SOFT = 0xFFE2F1EA.toInt()
    val MINT = 0xFF8FF2CC.toInt()

    val GOOD = 0xFF1B9468.toInt()
    val GOOD_SOFT = 0xFFE3F4EC.toInt()
    val GOOD_INK = 0xFF0F5B40.toInt()

    val WARN = 0xFFB8730A.toInt()
    val WARN_SOFT = 0xFFFCF0DA.toInt()
    val WARN_INK = 0xFF7A4C00.toInt()

    val BAD = 0xFFC63C33.toInt()
    val BAD_SOFT = 0xFFFAE8E5.toInt()
    val BAD_INK = 0xFF8A221B.toInt()
}

fun white(alpha: Float): Int =
    Color.argb((alpha.coerceIn(0f, 1f) * 255f).toInt(), 255, 255, 255)

fun blend(color: Int, alpha: Float): Int =
    Color.argb((alpha.coerceIn(0f, 1f) * 255f).toInt(), Color.red(color), Color.green(color), Color.blue(color))

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

fun Context.dp(v: Float): Float = v * resources.displayMetrics.density

fun Context.rounded(
    color: Int,
    radiusDp: Float,
    strokeColor: Int = 0,
    strokeDp: Float = 0f
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    setColor(color)
    cornerRadius = dp(radiusDp)
    if (strokeColor != 0 && strokeDp > 0f) setStroke(dp(strokeDp).toInt().coerceAtLeast(1), strokeColor)
}

fun Context.gradient(
    colors: IntArray,
    radiusDp: Float,
    orientation: GradientDrawable.Orientation = GradientDrawable.Orientation.TL_BR
): GradientDrawable = GradientDrawable(orientation, colors).apply {
    cornerRadius = dp(radiusDp)
}

/** 带水波纹的可点击背景 */
fun Context.pressable(bg: Drawable, radiusDp: Float, rippleColor: Int): Drawable =
    RippleDrawable(ColorStateList.valueOf(rippleColor), bg, rounded(Color.WHITE, radiusDp))

fun Context.tv(
    text: String,
    sizeSp: Float,
    color: Int,
    bold: Boolean = false,
    medium: Boolean = false
): TextView = TextView(this).apply {
    this.text = text
    textSize = sizeSp
    setTextColor(color)
    includeFontPadding = false
    setLineSpacing(0f, 1.25f)
    typeface = when {
        bold -> Typeface.create("sans-serif", Typeface.BOLD)
        medium -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
        else -> Typeface.create("sans-serif", Typeface.NORMAL)
    }
}

fun Context.iconBadge(
    res: Int,
    sizeDp: Int,
    bgColor: Int,
    tint: Int,
    iconDp: Int = 0
): FrameLayout {
    val size = dp(sizeDp)
    val box = FrameLayout(this)
    box.layoutParams = LinearLayout.LayoutParams(size, size)
    box.background = rounded(bgColor, sizeDp / 2f)
    val inner = dp(if (iconDp > 0) iconDp else (sizeDp * 0.52f).toInt().coerceAtLeast(10))
    val iv = ImageView(this)
    iv.setImageResource(res)
    iv.setColorFilter(tint)
    box.addView(iv, FrameLayout.LayoutParams(inner, inner, Gravity.CENTER))
    return box
}

/** 首页右上角的环形信号表：270° 弧，中心显示 dBm */
class RingGaugeView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val stroke = 8f * d
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var rssi: Int? = null
    private var trackColor = 0x33FFFFFF
    private var progressColor = 0xFF8FF2CC.toInt()
    private var textColor = Color.WHITE
    private var subColor = 0xB3FFFFFF.toInt()

    fun configure(track: Int, progress: Int, text: Int, sub: Int) {
        trackColor = track
        progressColor = progress
        textColor = text
        subColor = sub
        invalidate()
    }

    fun setRssi(value: Int?) {
        rssi = value
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (92f * d).toInt()
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f - stroke / 2f - 1f * d
        val rect = RectF(cx - r, cy - r, cx + r, cy + r)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = stroke
        paint.color = trackColor
        canvas.drawArc(rect, 135f, 270f, false, paint)
        val v = rssi
        val q = if (v == null) 0f else ((v + 90f) / 50f).coerceIn(0f, 1f)
        if (q > 0.02f) {
            paint.color = progressColor
            canvas.drawArc(rect, 135f, 270f * q, false, paint)
        }
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        paint.textSize = 25f * d
        paint.color = textColor
        canvas.drawText(if (v == null) "--" else v.toString(), cx, cy + 4f * d, paint)
        paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        paint.textSize = 10f * d
        paint.color = subColor
        canvas.drawText("dBm", cx, cy + 20f * d, paint)
    }
}

/** 诊断中的环形进度：中心显示 3/6 */
class RingProgressView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val stroke = 7f * d
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var progress = 0f
    private var main = "1/6"

    fun update(p: Float, m: String) {
        progress = p.coerceIn(0f, 1f)
        main = m
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (74f * d).toInt()
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f - stroke / 2f - 1f * d
        val rect = RectF(cx - r, cy - r, cx + r, cy + r)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = stroke
        paint.color = 0xFFE6EEEA.toInt()
        canvas.drawArc(rect, -90f, 360f, false, paint)
        if (progress > 0.01f) {
            paint.color = Palette.PRIMARY
            canvas.drawArc(rect, -90f, 360f * progress, false, paint)
        }
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        paint.textSize = 16f * d
        paint.color = Palette.INK
        canvas.drawText(main, cx, cy + 2f * d, paint)
        paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        paint.textSize = 9f * d
        paint.color = Palette.INK3
        canvas.drawText("进行中", cx, cy + 14f * d, paint)
    }
}
