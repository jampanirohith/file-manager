package com.personalserver.app.fm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import com.personalserver.app.FileType
import com.personalserver.app.R
import com.personalserver.app.FileClassifier
import com.personalserver.app.ViewerUtils
import com.personalserver.app.storage.Categories
import com.personalserver.app.storage.Category

/** How a file is drawn in a list: the page colour and either a short label ("PDF") or a glyph. Pure data, unit tested. */
data class IconSpec(@param:ColorInt val color: Int, val label: String?, @param:DrawableRes val glyph: Int = 0)

object FileIcons {

    private const val RED = 0xFFE44D42.toInt()
    private const val BLUE = 0xFF2F7BE5.toInt()
    private const val GREEN = 0xFF26BD34.toInt()
    private const val ORANGE = 0xFFF08A24.toInt()
    private const val SLATE = 0xFF76808F.toInt()
    private const val PURPLE = 0xFF6153E6.toInt()
    private const val TEAL = 0xFF13B5A6.toInt()
    private const val GREY = 0xFF4B4B4B.toInt()

    /** The icon of a file by its name. Office files are told apart by family (Word, Excel, PowerPoint). */
    fun specFor(name: String): IconSpec {
        val ext = FileClassifier.extensionOf(name)
        return when (FileClassifier.byName(name)) {
            FileType.PDF -> IconSpec(RED, "PDF")
            FileType.OFFICE -> when (ext) {
                "xls", "xlsx", "xlsm", "xlsb", "xlt", "xltx", "xltm", "ods", "ots" -> IconSpec(GREEN, "XLS")
                "ppt", "pptx", "pptm", "pps", "ppsx", "ppsm", "pot", "potx", "potm", "odp", "otp" -> IconSpec(ORANGE, "PPT")
                else -> IconSpec(BLUE, "DOC")
            }
            FileType.CSV -> IconSpec(GREEN, "CSV")
            FileType.JSON -> IconSpec(SLATE, "JSON")
            FileType.MARKDOWN -> IconSpec(SLATE, "MD")
            FileType.TEXT -> IconSpec(SLATE, "TXT")
            FileType.HTML -> IconSpec(ORANGE, "HTML")
            FileType.CODE -> IconSpec(PURPLE, ext.take(4).uppercase().ifEmpty { "CODE" })
            FileType.IMAGE -> IconSpec(0xFF307FF5.toInt(), null, R.drawable.ic_cat_image)
            FileType.VIDEO -> IconSpec(PURPLE, null, R.drawable.ic_cat_video)
            FileType.AUDIO -> IconSpec(0xFFEB8226.toInt(), null, R.drawable.ic_cat_audio)
            FileType.MODEL_3D -> IconSpec(TEAL, "3D")
            FileType.ZIP, FileType.SEVEN_Z, FileType.ARCHIVE_OTHER, FileType.COMIC -> IconSpec(0xFF9B7A5B.toInt(), null, R.drawable.ic_cat_archive)
            FileType.PACKAGE -> if (ext in Categories.APK_EXTENSIONS) IconSpec(0xFF49BC55.toInt(), null, R.drawable.ic_cat_apk) else IconSpec(TEAL, ext.take(4).uppercase())
            FileType.UNKNOWN, null -> if (Categories.of(name) == Category.APK) IconSpec(0xFF49BC55.toInt(), null, R.drawable.ic_cat_apk) else IconSpec(GREY, "?")
        }
    }

    fun page(context: Context, name: String): Drawable = page(context, specFor(name))

    fun page(context: Context, spec: IconSpec): Drawable =
        PageIcon(context, spec.color, spec.label, if (spec.glyph != 0) context.getDrawable(spec.glyph)?.mutate() else null)

    /** The badge a folder of this name wears: an arrow on Download, a page on Documents, none on any other. */
    fun badgeFor(name: String): FolderIcon.Badge = when (name.lowercase()) {
        "download", "downloads" -> FolderIcon.Badge.DOWNLOAD
        "documents" -> FolderIcon.Badge.DOCUMENT
        else -> FolderIcon.Badge.NONE
    }

    fun folder(context: Context, name: String = ""): Drawable = FolderIcon(context, badgeFor(name))
}

/**
 * A coloured page with a folded corner and a short label or glyph, like the reference list. The outline is worked out once for the size it is
 * given (not on every draw), and nothing is allocated while drawing, so a row that is drawn again while a list scrolls costs a few canvas calls.
 */
class PageIcon(context: Context, @param:ColorInt private val color: Int, private val label: String?, private val glyph: Drawable?) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = this@PageIcon.color }
    private val fold = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = Color.WHITE; alpha = 0xC8 }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.WHITE; typeface = com.personalserver.app.UvFont.semibold; textAlign = Paint.Align.CENTER }
    private val path = Path()
    private val foldPath = Path()
    private val corner = RectF()
    private val width = ViewerUtils.dp(context, 40)
    private val height = ViewerUtils.dp(context, 48)
    /** False until the outline below has been made for the current bounds. */
    private var laidOut = false
    private var labelX = 0f
    private var labelY = 0f

    override fun onBoundsChange(bounds: Rect) { laidOut = false }

    private fun arc(l: Float, t: Float, r: Float, b: Float, start: Float) { corner.set(l, t, r, b); path.arcTo(corner, start, 90f) }

    private fun layOut() {
        val b = bounds
        val h = minOf(b.height().toFloat(), b.width() * 1.32f)
        val w = h / 1.32f
        val l = b.exactCenterX() - w / 2
        val t = b.exactCenterY() - h / 2
        val r = l + w
        val btm = t + h
        val rad = w * 0.1f
        val f = w * 0.34f
        path.reset()
        path.moveTo(l + rad, t)
        path.lineTo(r - f, t)
        path.lineTo(r, t + f)
        path.lineTo(r, btm - rad)
        arc(r - 2 * rad, btm - 2 * rad, r, btm, 0f)
        path.lineTo(l + rad, btm)
        arc(l, btm - 2 * rad, l + 2 * rad, btm, 90f)
        path.lineTo(l, t + rad)
        arc(l, t, l + 2 * rad, t + 2 * rad, 180f)
        path.close()
        foldPath.reset()
        foldPath.moveTo(r - f, t); foldPath.lineTo(r - f, t + f); foldPath.lineTo(r, t + f); foldPath.close()
        if (label != null) {
            val size = when { label.length <= 3 -> w * 0.27f; label.length == 4 -> w * 0.22f; else -> w * 0.18f }
            text.textSize = size
            labelX = l + w / 2
            labelY = t + h * 0.66f + size * 0.33f
        } else if (glyph != null) {
            val g = (w * 0.5f).toInt()
            val cx = (l + w / 2).toInt(); val cy = (t + h * 0.62f).toInt()
            glyph.setBounds(cx - g / 2, cy - g / 2, cx + g / 2, cy + g / 2)
        }
        laidOut = true
    }

    override fun draw(canvas: Canvas) {
        if (!laidOut) layOut()
        canvas.drawPath(path, fill)
        canvas.drawPath(foldPath, fold)
        if (label != null) canvas.drawText(label, labelX, labelY, text) else glyph?.draw(canvas)
    }

    override fun setAlpha(alpha: Int) { fill.alpha = alpha; text.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { fill.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    override fun getIntrinsicWidth() = width
    override fun getIntrinsicHeight() = height
}

/** The light-blue folder of the reference layout, with an optional badge (Download arrow, document). Nothing is allocated while it is drawn. */
class FolderIcon(private val context: Context, private val badge: Badge = Badge.NONE) : Drawable() {
    enum class Badge { NONE, DOWNLOAD, DOCUMENT }

    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.uv_cat_folder_back) }
    private val front = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.uv_cat_folder) }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; alpha = 0x80; strokeCap = Paint.Cap.ROUND; strokeWidth = ViewerUtils.dp(context, 2).toFloat() }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val rect = RectF()
    private val width = ViewerUtils.dp(context, 48)
    private val height = ViewerUtils.dp(context, 40)

    private fun round(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, radius: Float, paint: Paint) { rect.set(l, t, r, b); canvas.drawRoundRect(rect, radius, radius, paint) }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = minOf(b.height().toFloat(), w * 0.84f)
        val l = b.left.toFloat()
        val t = b.exactCenterY() - h / 2
        val r = b.right.toFloat()
        val btm = t + h
        val rad = h * 0.12f
        round(canvas, l, t, l + w * 0.42f, t + h * 0.34f, rad, back)
        round(canvas, l, t + h * 0.1f, r, btm, rad, back)
        round(canvas, l, t + h * 0.26f, r, btm, rad, front)
        when (badge) {
            Badge.NONE -> canvas.drawLine(l + w * 0.14f, t + h * 0.44f, l + w * 0.26f, t + h * 0.44f, dash)
            Badge.DOWNLOAD -> {
                val cx = l + w / 2; val cy = t + h * 0.68f; val rr = h * 0.2f
                badgePaint.color = 0xFF1DC94B.toInt(); canvas.drawCircle(cx, cy, rr, badgePaint)
                glyphPaint.strokeWidth = rr * 0.18f
                canvas.drawLine(cx, cy - rr * 0.45f, cx, cy + rr * 0.3f, glyphPaint)
                canvas.drawLine(cx - rr * 0.32f, cy + rr * 0.02f, cx, cy + rr * 0.34f, glyphPaint)
                canvas.drawLine(cx + rr * 0.32f, cy + rr * 0.02f, cx, cy + rr * 0.34f, glyphPaint)
                canvas.drawLine(cx - rr * 0.42f, cy + rr * 0.55f, cx + rr * 0.42f, cy + rr * 0.55f, glyphPaint)
            }
            Badge.DOCUMENT -> {
                val cx = l + w / 2; val cy = t + h * 0.62f; val pw = h * 0.3f; val ph = h * 0.4f
                badgePaint.color = 0xFF2F5BB7.toInt()
                round(canvas, cx - pw / 2, cy - ph / 2, cx + pw / 2, cy + ph / 2, 2f, badgePaint)
                glyphPaint.strokeWidth = pw * 0.12f
                canvas.drawLine(cx - pw * 0.28f, cy, cx + pw * 0.28f, cy, glyphPaint)
                canvas.drawLine(cx - pw * 0.28f, cy + ph * 0.2f, cx + pw * 0.28f, cy + ph * 0.2f, glyphPaint)
            }
        }
    }

    override fun setAlpha(alpha: Int) { front.alpha = alpha; back.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { front.colorFilter = colorFilter; back.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    override fun getIntrinsicWidth() = width
    override fun getIntrinsicHeight() = height
}
