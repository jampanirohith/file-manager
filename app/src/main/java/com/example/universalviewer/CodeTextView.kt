package com.example.universalviewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.widget.TextView
import android.graphics.Typeface

/**
 * Read-only code surface with painted line numbers. Line numbers are not part of the
 * underlying text, so copying still copies clean source code rather than the gutter.
 */
// Not AppCompatTextView on purpose: this view is read-only and paints its own gutter; it uses none of the compat tint, font or
// auto-size features, so the compat base class would only change how it measures.
@android.annotation.SuppressLint("AppCompatCustomView")
class CodeTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle
) : TextView(context, attrs, defStyleAttr) {

    private val gutterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 12f * resources.displayMetrics.scaledDensity
    }

    /** Number shown for the first line (1 for a whole file). */
    var firstLineNumber = 1

    private var gutterWidthPx = (64 * resources.displayMetrics.density).toInt()
    private var gutterReady = false
    private var digits = 3

    /** The gutter grows with the font and with the number of digits in the largest line number, so it never overlaps the code. */
    private fun updateGutter() {
        if (!gutterReady) return
        val density = resources.displayMetrics.density
        val numberPx = textSize * 0.85f
        val want = (digits * numberPx * 0.62f + 20 * density).toInt().coerceAtLeast((44 * density).toInt())
        if (want != gutterWidthPx) {
            gutterWidthPx = want
            setPadding(gutterWidthPx + (12 * density).toInt(), paddingTop, paddingRight, paddingBottom)
        }
    }

    private fun countDigits(source: CharSequence) {
        var lines = 1
        for (i in 0 until source.length) if (source[i] == '\n') lines++
        digits = (firstLineNumber + lines).toString().length.coerceAtLeast(2)
    }

    override fun setTextSize(unit: Int, size: Float) {
        super.setTextSize(unit, size)
        updateGutter()
    }

    init {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        includeFontPadding = false
        isSingleLine = false
        setHorizontallyScrolling(true)
        setPadding(gutterWidthPx + (12 * resources.displayMetrics.density).toInt(), paddingTop, paddingRight, paddingBottom)
        gutterReady = true
    }

    fun setCode(source: String, extension: String, darkTheme: Boolean, fileName: String = "") {
        countDigits(source)
        text = SyntaxHighlighter.highlight(source, extension, darkTheme, fileName)
        updateGutter()
        requestLayout()
        invalidate()
    }

    /** No highlighting: used for very large files where colouring would make opening slow. */
    fun setPlain(source: String) {
        countDigits(source)
        text = source
        updateGutter()
        requestLayout()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(ViewerUtils.BACKGROUND)

        // Gutter: a faint panel with a hairline edge; numbers scale with the code's text size.
        gutterPaint.color = UvTheme.palette.codeGutter
        canvas.drawRect(0f, 0f, gutterWidthPx.toFloat(), height.toFloat(), gutterPaint)
        gutterPaint.color = ViewerUtils.HAIRLINE
        canvas.drawRect(gutterWidthPx - 1f, 0f, gutterWidthPx.toFloat(), height.toFloat(), gutterPaint)
        gutterPaint.color = ViewerUtils.TERTIARY
        gutterPaint.textSize = textSize * 0.85f

        val layout = layout
        val textValue = text
        if (layout != null && textValue != null) {
            var logicalLine = firstLineNumber - 1
            for (visualLine in 0 until layout.lineCount) {
                val start = layout.getLineStart(visualLine)
                if (start == 0 || (start > 0 && textValue[start - 1] == '\n')) {
                    logicalLine++
                    val number = logicalLine.toString()
                    val x = gutterWidthPx - (8 * resources.displayMetrics.density) - gutterPaint.measureText(number)
                    val y = paddingTop + layout.getLineBaseline(visualLine).toFloat()
                    canvas.drawText(number, x, y, gutterPaint)
                }
            }
        }

        super.onDraw(canvas)
    }
}
