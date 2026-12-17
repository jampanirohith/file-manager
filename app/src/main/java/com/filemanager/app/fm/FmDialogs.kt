package com.filemanager.app.fm

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.filemanager.app.UvPalette
import com.filemanager.app.ViewerUi
import com.filemanager.app.ViewerUtils
import com.filemanager.app.storage.ConflictPolicy
import com.filemanager.app.storage.SortKey
import com.filemanager.app.storage.SortSpec

/** The small themed dialogs of the file manager. Each is a normal platform dialog, so it takes the glass look from the app theme. */
object FmDialogs {

    private fun dp(a: Activity, v: Int) = ViewerUtils.dp(a, v)

    /** A one-line text field. OK stays disabled while [validate] returns a message, which is shown under the field. */
    fun prompt(
        activity: Activity, title: String, initial: String, hint: String, confirmLabel: String,
        selectBaseName: Boolean, validate: (String) -> String?, onOk: (String) -> Unit
    ) {
        val p = UvPalette.from(activity)
        val input = EditText(activity).apply {
            setText(initial)
            this.hint = hint
            setTextColor(p.foreground)
            setHintTextColor(p.tertiary)
            textSize = 17f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            backgroundTintList = ColorStateList.valueOf(p.accent)
            highlightColor = p.selection
        }
        val error = TextView(activity).apply { textSize = 13f; setTextColor(0xFFFF8A80.toInt()); visibility = View.GONE }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 24), dp(activity, 8), dp(activity, 24), 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(error, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(activity).setTitle(title).setView(column)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(confirmLabel) { _, _ -> onOk(input.text.toString()) }
            .create()
        fun check() {
            val problem = validate(input.text.toString())
            error.text = problem.orEmpty()
            error.visibility = if (problem == null || input.text.isBlank()) View.GONE else View.VISIBLE
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = problem == null
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = check()
        })
        dialog.setOnShowListener {
            val dot = initial.lastIndexOf('.')
            if (selectBaseName && dot > 0) input.setSelection(0, dot) else input.selectAll()
            input.requestFocus()
            (activity.getSystemService(Activity.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, 0)
            check()
        }
        dialog.show(); tint(dialog)
    }

    /** Makes a dialog's buttons the accent colour whatever the platform theme resolved to, so a button can never end up dark on dark. Call after show(). */
    fun tint(dialog: AlertDialog): AlertDialog {
        val accent = UvPalette.from(dialog.context).accent
        for (which in intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) dialog.getButton(which)?.setTextColor(accent)
        return dialog
    }

    /** A message that says what happened, with an optional action ([actionLabel]); [onClose] runs however the dialog ends. */
    fun notice(
        activity: Activity, title: String, message: String, actionLabel: String? = null,
        onAction: () -> Unit = {}, onClose: () -> Unit = {}
    ) {
        val builder = AlertDialog.Builder(activity).setTitle(title).setMessage(message)
            .setNegativeButton("Close") { _, _ -> onClose() }
            .setOnCancelListener { onClose() }
        if (actionLabel != null) builder.setPositiveButton(actionLabel) { _, _ -> onAction() }
        tint(builder.show())
    }

    /**
     * Long text the person may want to keep: selectable, scrollable, in a monospace font, with Copy and Share. Used for the Drive
     * sign-in help and for Diagnostics.
     */
    fun report(activity: Activity, title: String, text: String, onClose: () -> Unit = {}) {
        val p = UvPalette.from(activity)
        val body = TextView(activity).apply {
            this.text = text; textSize = 12.5f; setTextColor(p.foreground); typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true); setPadding(dp(activity, 20), dp(activity, 8), dp(activity, 20), dp(activity, 8))
        }
        val dialog = AlertDialog.Builder(activity).setTitle(title)
            .setView(android.widget.ScrollView(activity).apply { addView(body) })
            .setPositiveButton("Copy", null)
            .setNeutralButton("Share", null)
            .setNegativeButton("Close") { _, _ -> onClose() }
            .setOnCancelListener { onClose() }
            .create()
        dialog.setOnShowListener {
            // Set here so Copy and Share leave the dialog open.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                (activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText(title, text))
                android.widget.Toast.makeText(activity, "Copied", android.widget.Toast.LENGTH_SHORT).show()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(android.content.Intent.EXTRA_SUBJECT, title).putExtra(android.content.Intent.EXTRA_TEXT, text)
                try { activity.startActivity(android.content.Intent.createChooser(send, title)) } catch (_: Exception) { }
            }
        }
        dialog.show(); tint(dialog)
    }

    fun confirm(activity: Activity, title: String, message: String, confirmLabel: String, onOk: () -> Unit) {
        AlertDialog.Builder(activity).setTitle(title).setMessage(message)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(confirmLabel) { _, _ -> onOk() }
            .show().also { tint(it) }
    }

    /** Asked once per paste, only when some names already exist at the destination. [onChoice] gets null for Cancel. */
    fun conflict(activity: Activity, count: Int, onChoice: (ConflictPolicy?) -> Unit) {
        val what = if (count == 1) "1 item with the same name already exists" else "$count items with the same names already exist"
        ViewerUi.showChoiceDialog(
            activity, what,
            listOf(
                ViewerUi.ChoiceOption("Keep both", detail = "The new one is renamed, e.g. report (1).pdf"),
                ViewerUi.ChoiceOption("Replace", detail = "The existing ones are overwritten"),
                ViewerUi.ChoiceOption("Skip", detail = "Leave the existing ones as they are")
            ), -1
        ) { i -> onChoice(when (i) { 0 -> ConflictPolicy.KEEP_BOTH; 1 -> ConflictPolicy.REPLACE; else -> ConflictPolicy.SKIP }) }
    }

    /** Label / value rows, for Details. */
    fun details(activity: Activity, title: String, rows: List<Pair<String, String>>) {
        val p = UvPalette.from(activity)
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 24), dp(activity, 8), dp(activity, 24), 0)
        }
        for ((k, v) in rows) {
            column.addView(TextView(activity).apply { text = k; textSize = 12.5f; setTextColor(p.secondary) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(activity, 10) })
            column.addView(TextView(activity).apply { text = v; textSize = 16f; setTextColor(p.foreground); setTextIsSelectable(true) })
        }
        AlertDialog.Builder(activity).setTitle(title)
            .setView(android.widget.ScrollView(activity).apply { addView(column) })
            .setPositiveButton("Close", null).show().also { tint(it) }
    }

    private val sortChoices = listOf(
        "Name (A to Z)" to SortSpec(SortKey.NAME, true), "Name (Z to A)" to SortSpec(SortKey.NAME, false),
        "Date (newest first)" to SortSpec(SortKey.DATE, false), "Date (oldest first)" to SortSpec(SortKey.DATE, true),
        "Size (largest first)" to SortSpec(SortKey.SIZE, false), "Size (smallest first)" to SortSpec(SortKey.SIZE, true),
        "Type" to SortSpec(SortKey.TYPE, true)
    )

    /** The short word on the sort button: "Filename", "Date", "Size", "Type". */
    fun sortLabel(spec: SortSpec): String = when (spec.key) {
        SortKey.NAME -> "Filename"; SortKey.DATE -> "Date"; SortKey.SIZE -> "Size"; SortKey.TYPE -> "Type"
    }

    fun sort(activity: Activity, current: SortSpec, onPick: (SortSpec) -> Unit) {
        val selected = sortChoices.indexOfFirst { it.second == current }
        ViewerUi.showChoiceDialog(activity, "Sort by", sortChoices.map { ViewerUi.ChoiceOption(it.first) }, selected) { i -> onPick(sortChoices[i].second) }
    }
}
