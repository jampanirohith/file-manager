package com.personalserver.app

import android.content.Context
import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat
import java.util.concurrent.ConcurrentHashMap

/**
 * The app's typeface, Plus Jakarta Sans (SIL Open Font License 1.1; the licence text is in NOTICES). Every text in the app gets it from the
 * theme; code that builds a view and wants a particular weight asks here instead of naming a system font.
 *
 * Weights: [light] 300 (the big titles), [regular] 400, [medium] 500 (names, buttons), [semibold] 600 (small capsules, badges), [bold] 700.
 * If the font cannot be loaded the system sans-serif is used, so text is never missing.
 */
object UvFont {
    @Volatile private var family: Typeface? = null
    private val weights = ConcurrentHashMap<Int, Typeface>()

    /** Called once when the app starts. Safe to call again. */
    fun install(context: Context) {
        if (family != null) return
        family = try { ResourcesCompat.getFont(context.applicationContext, R.font.uv_sans) } catch (_: Exception) { null }
        weights.clear()
    }

    fun weight(w: Int): Typeface = weights.getOrPut(w) {
        val base = family
        if (base != null) Typeface.create(base, w, false) else Typeface.create("sans-serif", if (w >= 600) Typeface.BOLD else Typeface.NORMAL)
    }

    val light: Typeface get() = weight(300)
    val regular: Typeface get() = weight(400)
    val medium: Typeface get() = weight(500)
    val semibold: Typeface get() = weight(600)
    val bold: Typeface get() = weight(700)
}
