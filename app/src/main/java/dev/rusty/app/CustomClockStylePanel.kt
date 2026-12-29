package dev.rusty.app

import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.Window
import android.widget.EditText
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Add from file…" under the Clock style list. A picked file is checked, stored and used in one step;
 * a bad one says why and changes nothing. Pasting the text is the way in on devices without a working
 * document picker.
 */
object CustomClockStylePanel {

    /** [onAdded] runs after a new style is stored and selected. */
    fun bind(activity: HomeActivity, panel: View, prefs: SharedPreferences, onAdded: () -> Unit) {
        val addButton = panel.findViewById<MaterialButton>(R.id.btnClockStyleAdd)
        val pasteButton = panel.findViewById<MaterialButton>(R.id.btnClockStylePaste)
        val feedback = panel.findViewById<TextView>(R.id.tvClockStyleFeedback)
        fun refresh() {
            addButton.text = if (CustomClockStyles.saved(prefs) == null) "Add from file…" else "Replace from file…"
        }
        fun say(message: String, kind: HaFeedbackKind) = showFeedback(feedback, message, kind)
        fun add(style: CustomClockStyle) {
            CustomClockStyles.add(prefs, style)
            refresh()
            onAdded()
            say("${style.name} added and in use.", HaFeedbackKind.SUCCESS)
        }
        fun paste() = openEditor(activity, (CustomClockStyles.saved(prefs) ?: CustomClockStyles.TEMPLATE).toJson(), ::add)
        refresh()

        pasteButton.setOnClickListener { paste() }
        addButton.setOnClickListener {
            val launched = activity.pickClockStyleFile { uri ->
                if (uri == null) {
                    // Some TVs ship a stand-in picker that opens and closes without offering files,
                    // which looks the same as the user backing out. Offer the other way in.
                    pasteButton.visibility = View.VISIBLE
                    say("No file chosen. You can paste the text instead.", HaFeedbackKind.NEUTRAL)
                    return@pickClockStyleFile
                }
                activity.lifecycleScope.launch {
                    val read = withContext(Dispatchers.IO) {
                        runCatching {
                            val text = activity.contentResolver.openInputStream(uri)?.use(CustomClockStyles::readBounded)
                                ?: throw ClockStyleException("Could not open the file.")
                            CustomClockStyles.parse(text)
                        }
                    }
                    read.fold(
                        onSuccess = ::add,
                        onFailure = {
                            val why = (it as? ClockStyleException)?.message ?: "Could not read the file."
                            say("Not added. $why", HaFeedbackKind.ERROR)
                        },
                    )
                }
            }
            if (!launched) paste()
        }
    }

    /** JSON editor card with preview; [onSave] gets only a style that passed [CustomClockStyles.parse]. */
    private fun openEditor(activity: HomeActivity, initial: String, onSave: (CustomClockStyle) -> Unit) {
        val root = activity.layoutInflater.inflate(R.layout.dialog_custom_clock_style, null)
        val card = CardDialog(activity)
        card.requestWindowFeature(Window.FEATURE_NO_TITLE)
        card.setContentView(root)
        card.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        card.followDisplaySize(activity)
        card.matchHostSystemBars(activity)

        val input = root.findViewById<EditText>(R.id.etClockStyleText)
        val error = root.findViewById<TextView>(R.id.tvClockStyleError)
        val preview = root.findViewById<View>(R.id.clockStylePreview)
        val clock = root.findViewById<TextView>(R.id.tvClockStylePreviewTime)
        val muted = root.findViewById<TextView>(R.id.tvClockStylePreviewMuted)
        val accent = root.findViewById<View>(R.id.viewClockStylePreviewAccent)

        fun validate(): CustomClockStyle? = try {
            CustomClockStyles.parse(input.text?.toString().orEmpty()).also { style ->
                error.visibility = View.GONE
                preview.background = CustomClockStyleViews.background(style)
                clock.setTextColor(style.text)
                clock.typeface = CustomClockStyleViews.typeface(activity, style)
                muted.setTextColor(style.textMuted)
                accent.setBackgroundColor(style.accent)
            }
        } catch (e: ClockStyleException) {
            error.text = e.message
            error.visibility = View.VISIBLE
            null
        }

        input.setText(initial)
        root.findViewById<MaterialButton>(R.id.btnClockStyleTemplate).setOnClickListener {
            input.setText(CustomClockStyles.TEMPLATE.toJson())
            validate()
        }
        root.findViewById<MaterialButton>(R.id.btnClockStylePreview).setOnClickListener { validate() }
        root.findViewById<MaterialButton>(R.id.btnClockStyleCancel).setOnClickListener { card.dismiss() }
        root.findViewById<MaterialButton>(R.id.btnClockStyleSave).setOnClickListener {
            val style = validate() ?: return@setOnClickListener
            onSave(style)
            card.dismiss()
        }
        card.show()
        validate()
    }
}
