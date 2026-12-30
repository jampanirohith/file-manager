package com.personalserver.app

import android.app.Activity
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * The one themed password dialog for protected documents. The typed text goes into the callback and the field is cleared straight
 * away; the field is kept out of autofill and suggestions and nothing is logged. Dismissing the dialog without pressing the
 * positive button calls [onCancel], so the screen behind it can offer another way forward.
 */
object PasswordPrompt {

    fun show(
        activity: Activity,
        title: String,
        explanation: String?,
        wrong: Boolean,
        wrongMessage: String,
        positiveLabel: String = "Open",
        onSubmit: (String) -> Unit,
        onCancel: () -> Unit
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val field = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            hint = "Password"
            setSingleLine()
            setTextColor(ViewerUtils.FOREGROUND)
            setHintTextColor(ViewerUtils.SECONDARY)
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            if (!explanation.isNullOrBlank()) addView(TextView(activity).apply {
                text = explanation
                textSize = 14f
                setTextColor(ViewerUtils.SECONDARY)
                setPadding(0, 0, 0, dp(8))
            })
            if (wrong) addView(TextView(activity).apply {
                text = wrongMessage
                textSize = 13f
                setTextColor(activity.resources.getColor(R.color.uv_error, activity.theme))
                setPadding(0, 0, 0, dp(8))
            })
            addView(field, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        var submitted = false
        return AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(positiveLabel) { _, _ ->
                submitted = true
                val typed = field.text.toString()
                field.text.clear()
                onSubmit(typed)
            }
            .setNegativeButton("Cancel") { _, _ -> field.text.clear() }
            .setOnDismissListener { field.text.clear(); if (!submitted) onCancel() }
            .show()
    }
}
