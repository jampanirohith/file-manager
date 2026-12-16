package com.example.universalviewer

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.Spannable
import android.text.SpannableString
import android.text.method.ArrowKeyMovementMethod
import android.text.style.ClickableSpan
import android.text.util.Linkify
import android.text.style.URLSpan
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast

/**
 * Clickable URLs inside selectable text. Nothing opens until the user taps a link and confirms.
 * Selection keeps working (a plain LinkMovementMethod would disable it).
 */
object LinkSupport {

    fun linkify(text: CharSequence, context: Context): Spannable {
        val spannable = SpannableString(text)
        Linkify.addLinks(spannable, Linkify.WEB_URLS)
        for (span in spannable.getSpans(0, spannable.length, URLSpan::class.java)) {
            val start = spannable.getSpanStart(span)
            val end = spannable.getSpanEnd(span)
            val url = span.url
            spannable.removeSpan(span)
            spannable.setSpan(ConfirmedLink(url), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return spannable
    }

    /**
     * Makes the web links already inside [spannable] tappable, in place and without disturbing its other spans (colours, search
     * highlights). Same behaviour as [linkify]: tapping asks before anything opens.
     */
    fun addLinks(spannable: Spannable) {
        Linkify.addLinks(spannable, Linkify.WEB_URLS)
        for (span in spannable.getSpans(0, spannable.length, URLSpan::class.java)) {
            val start = spannable.getSpanStart(span)
            val end = spannable.getSpanEnd(span)
            val url = span.url
            spannable.removeSpan(span)
            spannable.setSpan(ConfirmedLink(url), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /** A tappable span for a link from a rendered document; it asks before opening, exactly like linkified text. */
    fun confirmedSpan(url: String): ClickableSpan = ConfirmedLink(url)

    private val OPENABLE_SCHEMES = setOf("http", "https", "mailto", "tel")

    /** Only web, mail and phone links can be opened; file:, content:, intent: and other schemes never leave the viewer. */
    fun isOpenable(url: String): Boolean =
        runCatching { Uri.parse(url.trim()).scheme?.lowercase() in OPENABLE_SCHEMES }.getOrDefault(false)

    fun confirmAndOpen(context: Context, url: String) {
        if (!isOpenable(url)) {
            Toast.makeText(context, "This kind of link can't be opened from the viewer", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(context)
            .setTitle("Open link?")
            .setMessage(url)
            .setPositiveButton("Open") { _, _ ->
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                } catch (_: Exception) {
                    Toast.makeText(context, "No app can open this link", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private class ConfirmedLink(private val url: String) : ClickableSpan() {
        override fun onClick(widget: View) = confirmAndOpen(widget.context, url)
        override fun updateDrawState(ds: android.text.TextPaint) {
            ds.color = ViewerUtils.LINK
            ds.isUnderlineText = true
        }
    }

    /** Selection-friendly movement method that still lets a tap on a link span through. */
    object SelectableLinks : ArrowKeyMovementMethod() {
        override fun onTouchEvent(widget: TextView, buffer: Spannable, event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP) {
                val layout = widget.layout
                if (layout != null) {
                    val x = (event.x - widget.totalPaddingLeft + widget.scrollX)
                    val y = (event.y - widget.totalPaddingTop + widget.scrollY).toInt()
                    val line = layout.getLineForVertical(y)
                    if (x >= layout.getLineLeft(line) && x <= layout.getLineRight(line)) {
                        val offset = layout.getOffsetForHorizontal(line, x)
                        val spans = buffer.getSpans(offset, offset, ClickableSpan::class.java)
                        if (spans.isNotEmpty() && widget.selectionStart == widget.selectionEnd) {
                            spans[0].onClick(widget)
                            return true
                        }
                    }
                }
            }
            return super.onTouchEvent(widget, buffer, event)
        }
    }
}
