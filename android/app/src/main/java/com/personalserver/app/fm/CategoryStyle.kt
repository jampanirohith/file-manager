package com.personalserver.app.fm

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import com.personalserver.app.R
import com.personalserver.app.ViewerUtils
import com.personalserver.app.storage.Category

/** Colour and glyph of each Home category: a small rounded colour tile with a white glyph, as in the reference layout. */
object CategoryStyle {

    @ColorRes fun colorRes(c: Category): Int = when (c) {
        Category.GALLERY -> R.color.uv_cat_gallery
        Category.IMAGES -> R.color.uv_cat_images
        Category.VIDEOS -> R.color.uv_cat_videos
        Category.AUDIO -> R.color.uv_cat_audio
        Category.DOCUMENTS -> R.color.uv_cat_documents
        Category.DOWNLOADS -> R.color.uv_cat_downloads
        Category.ARCHIVES -> R.color.uv_cat_archives
        Category.APK -> R.color.uv_cat_apk
        Category.OTHER -> R.color.uv_cat_other
    }

    @DrawableRes fun glyphRes(c: Category): Int = when (c) {
        Category.GALLERY -> R.drawable.ic_cat_gallery
        Category.IMAGES -> R.drawable.ic_cat_image
        Category.VIDEOS -> R.drawable.ic_cat_video
        Category.AUDIO -> R.drawable.ic_cat_audio
        Category.DOCUMENTS -> R.drawable.ic_cat_doc
        Category.DOWNLOADS -> R.drawable.ic_cat_download
        Category.ARCHIVES -> R.drawable.ic_cat_archive
        Category.APK -> R.drawable.ic_cat_apk
        Category.OTHER -> R.drawable.ic_cat_other
    }

    /** The rounded colour tile with its white glyph. */
    fun tile(context: Context, c: Category, sizeDp: Int = 30, glyphDp: Int = 18): View {
        val size = ViewerUtils.dp(context, sizeDp)
        return FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = size * 0.27f
                setColor(context.getColor(colorRes(c)))
            }
            addView(ImageView(context).apply {
                setImageResource(glyphRes(c))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(ViewerUtils.dp(context, glyphDp), ViewerUtils.dp(context, glyphDp), Gravity.CENTER))
            layoutParams = FrameLayout.LayoutParams(size, size)
        }
    }
}
