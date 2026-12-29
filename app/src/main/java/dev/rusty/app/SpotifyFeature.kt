package dev.rusty.app

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.RadioButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import dev.rusty.app.renderer.RendererPrefs
import dev.rusty.app.renderer.SharedPrefsRendererStore
import dev.rusty.app.renderer.SpotifyInterruption

/** Spotify Connect: always enabled, always configured. */
object SpotifyFeature : Feature {
    override val id = FeatureId.SPOTIFY
    override val title = "Spotify"
    override val iconRes = R.drawable.ic_music_note
    override fun isEnabled(prefs: SharedPreferences) = true
    override fun createFragment(): Fragment = SpotifyFragment()
    override val settingsTab = SettingsTabKey.SPOTIFY

    override fun settingsPanel(ctx: SettingsPanelContext): SettingsPanelProvider =
        SpotifySettingsPanel(ctx)
}

/**
 * Feature-owned settings panel for Spotify Connect.
 *
 * Owns: device name change, bitrate slider, startup volume, crossfade, service start/stop toggle.
 * Moved verbatim from [SettingsSheet.bindSpotify]; no behavior changes.
 */
private class SpotifySettingsPanel(
    private val ctx: SettingsPanelContext,
) : SettingsPanelProvider {

    override val layoutRes = R.layout.settings_panel_spotify

    override fun bind(panel: View): () -> Unit {
        val activity = ctx.activity
        val host = ctx.host
        val state = ctx.state

        val nameValue = panel.findViewById<TextView>(R.id.tvReceiverNameValue)
        val changeButton = panel.findViewById<MaterialButton>(R.id.btnChangeName)
        val editRow = panel.findViewById<View>(R.id.rowReceiverNameEdit)
        val nameInput = panel.findViewById<TextInputEditText>(R.id.etReceiverName)
        val saveButton = panel.findViewById<MaterialButton>(R.id.btnSaveName)
        val bitrateSlider = panel.findViewById<Slider>(R.id.sliderBitrate)
        val bitrateValue = panel.findViewById<TextView>(R.id.tvBitrateValue)
        val startupVolumeSlider = panel.findViewById<Slider>(R.id.sliderStartupVolume)
        val startupVolumeValue = panel.findViewById<TextView>(R.id.tvStartupVolumeValue)
        val crossfadeSlider = panel.findViewById<Slider>(R.id.sliderCrossfade)
        val crossfadeValue = panel.findViewById<TextView>(R.id.tvCrossfadeValue)
        val feedback = panel.findViewById<TextView>(R.id.tvSettingsFeedback)
        val serviceStatusValue = panel.findViewById<TextView>(R.id.tvReceiverStatusValue)
        val toggleServiceButton = panel.findViewById<MaterialButton>(R.id.btnToggleService)

        nameValue.text = host.currentDeviceName
        nameInput.setText(host.currentDeviceName)
        bitrateSlider.value = bitrateToIndex(host.currentBitrateKbps)
        bitrateValue.text = bitrateLabel(host.currentBitrateKbps)
        startupVolumeSlider.value = host.currentStartupVolumePercent.toFloat()
        startupVolumeValue.text = StartupVolumeSettings.label(host.currentStartupVolumePercent)
        crossfadeSlider.value = host.currentCrossfadeSeconds.toFloat()
        crossfadeValue.text = CrossfadeSettings.label(host.currentCrossfadeSeconds)

        // ---- Collapsible sections ------------------------------------------------
        // Same idiom as the Slideshow/HA panels. The receiver is always configured, so there is no
        // Slideshow-style attention rule — every visit starts fully collapsed, the summaries carry
        // the current values. The message prefs are shared with the announce/DLNA pipeline through
        // RendererPrefs (same store DlnaPlayerSettingsPanel uses for the player name).
        val rendererStore = SharedPrefsRendererStore(
            activity.getSharedPreferences(RENDERER_PREFS_NAME, Context.MODE_PRIVATE),
        )
        val receiverSection = CollapsibleSection(
            panel.findViewById(R.id.headSpReceiver), panel.findViewById(R.id.bodySpReceiver),
            "Receiver", startExpanded = false)
        val displaySection = CollapsibleSection(
            panel.findViewById(R.id.headSpDisplay), panel.findViewById(R.id.bodySpDisplay),
            "Display", startExpanded = false)
        val messagesSection = CollapsibleSection(
            panel.findViewById(R.id.headSpMessages), panel.findViewById(R.id.bodySpMessages),
            "During messages", startExpanded = false)

        fun renderSummaries() {
            receiverSection.setSummary(SpotifySummaries.receiver(
                state().status != "Off", host.currentDeviceName, host.currentBitrateKbps))
            displaySection.setSummary(SpotifySummaries.display(
                activity.isCanvasEnabled,
                activity.isTakeoverPageEnabled,
                activity.isTakeoverShowEnabled))
            messagesSection.setSummary(SpotifySummaries.messages(
                RendererPrefs.mixMode(rendererStore), RendererPrefs.fadeMs(rendererStore)))
        }
        renderSummaries()

        fun renderServiceToggle() {
            val isOff = state().status == "Off"
            toggleServiceButton.text = if (isOff) "Start" else "Stop"
            serviceStatusValue.text =
                if (isOff) "Off" else "Running · listening for Spotify"
            renderSummaries()
        }
        renderServiceToggle()

        fun hideNameKeyboard() {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(nameInput.windowToken, 0)
            nameInput.clearFocus()
        }

        // Reveal the editor AND immediately drop the user into typing: focus the field,
        // place the caret at the end, and pop the soft keyboard. So tapping "Change" goes
        // straight to input — then Done/Enter or Save commits, no extra tap to open the IME.
        fun showNameKeyboard() {
            nameInput.requestFocus()
            nameInput.setSelection(nameInput.text?.length ?: 0)
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(nameInput, InputMethodManager.SHOW_IMPLICIT)
        }

        changeButton.setOnClickListener {
            val reveal = editRow.visibility != View.VISIBLE
            editRow.visibility = if (reveal) View.VISIBLE else View.GONE
            if (reveal) {
                nameInput.setText(host.currentDeviceName)
                // Post so the row is laid out/visible before we request focus + IME.
                nameInput.post { showNameKeyboard() }
            } else {
                hideNameKeyboard()
            }
        }

        // Commit the typed name. Shared by the Save button and the keyboard's Done/Enter
        // action so either path renames AND dismisses the keyboard. The empty case keeps
        // the keyboard up so the user can type a name; the others close the editor.
        fun commitName() {
            val newName = nameInput.text?.toString()?.trim().orEmpty()
            when {
                newName.isEmpty() ->
                    showFeedback(feedback, "Enter a receiver name first.", FEEDBACK_NEUTRAL)
                newName == host.currentDeviceName -> {
                    hideNameKeyboard()
                    showFeedback(feedback, "No change — already “${host.currentDeviceName}”.", FEEDBACK_NEUTRAL)
                }
                else -> {
                    // The shell performs the rename (reconnect-under-new-name if a session is
                    // live, in-place mDNS re-advertise otherwise); the feedback copy mirrors
                    // which path it took, decided the same way the shell does.
                    val sessionActive = state().sessionUser != null
                    host.applyReceiverName(newName)
                    if (sessionActive) {
                        showFeedback(feedback, "✓ Renamed to “$newName” — reconnecting…", FEEDBACK_SUCCESS)
                    } else {
                        showFeedback(feedback, "✓ Renamed to “$newName” — no restart.", FEEDBACK_SUCCESS)
                    }
                    nameValue.text = newName
                    editRow.visibility = View.GONE
                    hideNameKeyboard()
                    renderSummaries()
                }
            }
        }

        saveButton.setOnClickListener { commitName() }
        toggleServiceButton.setOnClickListener {
            if (state().status == "Off") {
                // Re-start: reuses the permission-gated start path. Bypasses the
                // once-per-process auto-start guard, which is intentional — the user
                // explicitly asked to start it again.
                host.startReceiver()
            } else {
                // The shell stops the service (clean teardown via onDestroy, publishes OFF)
                // and renders OFF immediately via the shared snapshot so the sheet/header
                // update without waiting for the broadcast round-trip.
                host.stopReceiver()
            }
            renderServiceToggle()
        }
        // Commit on the IME "Done" action (soft keyboard) and on a hardware/Bluetooth
        // Enter key, which arrives as a KEYCODE_ENTER event with an unspecified action id
        // rather than IME_ACTION_DONE. Gate on ACTION_DOWN so it fires once per press.
        nameInput.setOnEditorActionListener { _, actionId, event ->
            val enterKeyDown = event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || enterKeyDown) {
                commitName()
                true
            } else {
                false
            }
        }

        bitrateSlider.addOnChangeListener { _, value, _ ->
            bitrateValue.text = bitrateLabel(indexToBitrate(value))
        }
        bitrateSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                val selected = indexToBitrate(slider.value)
                if (selected != host.currentBitrateKbps) {
                    host.applyBitrate(selected)
                    showFeedback(feedback, "✓ Switching to ${bitrateLabel(selected)}…", FEEDBACK_SUCCESS)
                    renderSummaries()
                }
            }
        })

        // Startup volume: the label tracks the drag, the value commits on release. Committing is
        // cheap and interrupts nothing — the native side only reads it when the next controller
        // connects — so unlike the bitrate slider there is no reason to gate it behind a restart.
        fun commitStartupVolume(percent: Int) {
            val selected = StartupVolumeSettings.clamp(percent)
            if (selected == host.currentStartupVolumePercent) return
            host.applyStartupVolume(selected)
            showFeedback(
                feedback,
                "✓ New sessions will start at ${StartupVolumeSettings.label(selected)}",
                FEEDBACK_SUCCESS,
            )
        }
        startupVolumeSlider.addOnChangeListener { slider, value, fromUser ->
            startupVolumeValue.text = StartupVolumeSettings.label(value.toInt())
            // A D-pad step never produces a touch event, so onStopTrackingTouch below would never
            // fire on a TV and the change would be silently dropped. `isPressed` skips most of a
            // touch drag (which commits on release); a step that slips through mid-drag is
            // harmless — committing is a pref write plus an atomic store, and interrupts nothing.
            if (fromUser && !slider.isPressed) commitStartupVolume(value.toInt())
        }
        startupVolumeSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                commitStartupVolume(slider.value.toInt())
            }
        })

        // Crossfade: same commit idiom as the startup volume — label tracks the drag, the value
        // commits on release (touch) or per step (D-pad, which never produces a touch event).
        // Committing is a pref write plus a non-blocking command to the native player, so a
        // step that slips through mid-drag costs nothing and interrupts nothing.
        fun commitCrossfade(seconds: Int) {
            val selected = CrossfadeSettings.clamp(seconds)
            if (selected == host.currentCrossfadeSeconds) return
            host.applyCrossfadeSeconds(selected)
            val message = if (selected == 0) "✓ Crossfade off — tracks play gapless"
            else "✓ Crossfade ${CrossfadeSettings.label(selected)} — from the next track change"
            showFeedback(feedback, message, FEEDBACK_SUCCESS)
        }
        crossfadeSlider.addOnChangeListener { slider, value, fromUser ->
            crossfadeValue.text = CrossfadeSettings.label(value.toInt())
            if (fromUser && !slider.isPressed) commitCrossfade(value.toInt())
        }
        crossfadeSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                commitCrossfade(slider.value.toInt())
            }
        })

        val canvasSwitch = panel.findViewById<SwitchMaterial>(R.id.switchCanvas)
        canvasSwitch.isChecked = activity.isCanvasEnabled
        canvasSwitch.setOnCheckedChangeListener { _, isChecked ->
            activity.setCanvasEnabled(isChecked)
            renderSummaries()
        }

        // Now Playing cover size (landscape card only; the portrait card keeps its own width-driven
        // size). Same prefs file SpotifyFragment reads, so a pick resizes a visible Now Playing live.
        val coverSizePrefs = activity.getSharedPreferences(RENDERER_PREFS_NAME, Context.MODE_PRIVATE)
        bindRadioChoice(
            options = listOf(
                panel.findViewById<RadioButton>(R.id.rbCoverSmall) to CoverSize.SMALL,
                panel.findViewById<RadioButton>(R.id.rbCoverMedium) to CoverSize.MEDIUM,
                panel.findViewById<RadioButton>(R.id.rbCoverLarge) to CoverSize.LARGE,
            ),
            selected = CoverSizeSettings.get(coverSizePrefs),
            onSelect = { CoverSizeSettings.set(coverSizePrefs, it) },
        )

        // ---- Playback takeover -------------------------------------------------
        val takeoverPageSwitch = panel.findViewById<SwitchMaterial>(R.id.switchTakeoverPage)
        takeoverPageSwitch.isChecked = activity.isTakeoverPageEnabled
        takeoverPageSwitch.setOnCheckedChangeListener { _, isChecked ->
            activity.setTakeoverPageEnabled(isChecked)
            renderSummaries()
        }

        val takeoverShowSwitch = panel.findViewById<SwitchMaterial>(R.id.switchTakeoverShow)
        val showSubtitle = panel.findViewById<TextView>(R.id.tvTakeoverShowSubtitle)
        val overlayPermissionRow = panel.findViewById<View>(R.id.rowOverlayPermission)

        fun overlayIntent() = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${activity.packageName}"),
        )

        // Three states: granted / grantable-but-not-granted / not grantable at all. Many
        // TV and Fire OS builds ship no "Display over other apps" screen (the manifest
        // <queries> entry makes this resolveActivity reliable under Android 11+ package
        // visibility) — a dead switch there would look broken, so it disables with a why.
        //
        // The middle state stays ON and usable: the user asked for the takeover, it just cannot
        // run yet. Rather than a dead row, the track turns amber (the app's existing "Permission
        // needed" colour) while checked. Colour is reinforcement, never the message — the subtitle
        // and the grant row carry it in words, which is what a D-pad or colour-blind user reads.
        fun refreshOverlayPermissionUi() {
            val granted = Settings.canDrawOverlays(activity)
            val grantable = overlayIntent().resolveActivity(activity.packageManager) != null
            when {
                granted -> {
                    takeoverShowSwitch.isEnabled = true
                    takeoverShowSwitch.trackTintList =
                        ContextCompat.getColorStateList(activity, R.color.switch_track_tint)
                    showSubtitle.text = "Light the screen and open over other apps when a cast starts"
                    overlayPermissionRow.visibility = View.GONE
                }
                grantable -> {
                    takeoverShowSwitch.isEnabled = true
                    takeoverShowSwitch.trackTintList = ContextCompat.getColorStateList(
                        activity,
                        if (takeoverShowSwitch.isChecked) R.color.switch_track_tint_warn
                        else R.color.switch_track_tint,
                    )
                    showSubtitle.text = "Needs the \u201CDisplay over other apps\u201D permission"
                    overlayPermissionRow.visibility =
                        if (takeoverShowSwitch.isChecked) View.VISIBLE else View.GONE
                }
                else -> {
                    takeoverShowSwitch.isEnabled = false
                    takeoverShowSwitch.trackTintList =
                        ContextCompat.getColorStateList(activity, R.color.switch_track_tint)
                    showSubtitle.text = "Unavailable \u2014 this device has no \u201CDisplay over other apps\u201D setting"
                    overlayPermissionRow.visibility = View.GONE
                }
            }
        }

        takeoverShowSwitch.isChecked = activity.isTakeoverShowEnabled
        takeoverShowSwitch.setOnCheckedChangeListener { _, isChecked ->
            activity.setTakeoverShowEnabled(isChecked)
            // Turning it on without the grant goes straight to the system screen — the
            // missing-activity case must degrade to a no-op, not a crash.
            if (isChecked && !Settings.canDrawOverlays(activity)) {
                runCatching { activity.startActivity(overlayIntent()) }
            }
            refreshOverlayPermissionUi()
            renderSummaries()
        }
        overlayPermissionRow.setOnClickListener {
            runCatching { activity.startActivity(overlayIntent()) }
        }
        refreshOverlayPermissionUi()

        // ---- During messages ---------------------------------------------------
        // What Spotify audio does while a message/announcement plays. Moved here from the DLNA
        // Player panel — the prefs stay in RendererPrefs because the announce pipeline reads them.
        // The choices reflow inside a ConstraintLayout Flow, so they are not a RadioGroup's direct
        // children and exclusivity is enforced by bindRadioChoice.
        bindRadioChoice(
            options = listOf(
                panel.findViewById<RadioButton>(R.id.rbMixPause) to SpotifyInterruption.PAUSE,
                panel.findViewById<RadioButton>(R.id.rbMixDuck) to SpotifyInterruption.DUCK,
            ),
            selected = RendererPrefs.mixMode(rendererStore),
            onSelect = {
                RendererPrefs.setMixMode(rendererStore, it)
                renderSummaries()
            },
        )

        // 0.5s (DEFAULT_FADE_MS) is the "medium" choice and also the fallback for any stored value
        // that doesn't match a preset, mirroring the previous RadioGroup mapping exactly.
        bindRadioChoice(
            options = listOf(
                panel.findViewById<RadioButton>(R.id.rbFadeOff) to 0L,
                panel.findViewById<RadioButton>(R.id.rbFadeShort) to 250L,
                panel.findViewById<RadioButton>(R.id.rbFadeMedium) to RendererPrefs.DEFAULT_FADE_MS,
                panel.findViewById<RadioButton>(R.id.rbFadeLong) to 1000L,
            ),
            selected = when (RendererPrefs.fadeMs(rendererStore)) {
                0L -> 0L
                250L -> 250L
                1000L -> 1000L
                else -> RendererPrefs.DEFAULT_FADE_MS
            },
            onSelect = {
                RendererPrefs.setFadeMs(rendererStore, it)
                renderSummaries()
            },
        )

        // The dialog has no onResume; window focus returning (e.g. back from the system
        // grant screen) is the re-check signal — same pattern as the General binder.
        val overlayFocusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) refreshOverlayPermissionUi()
        }
        panel.viewTreeObserver.addOnWindowFocusChangeListener(overlayFocusListener)

        return {
            panel.viewTreeObserver.removeOnWindowFocusChangeListener(overlayFocusListener)
        }
    }

    private fun showFeedback(view: TextView, message: String, color: Int) {
        view.text = message
        view.setTextColor(color)
        view.visibility = View.VISIBLE
    }

    private fun bitrateLabel(value: Int): String = when (value) {
        96 -> "96 kbps · fastest"
        160 -> "160 kbps · balanced"
        320 -> "320 kbps · highest"
        else -> "$value kbps"
    }

    private fun bitrateToIndex(kbps: Int): Float = when (kbps) {
        96 -> 0f
        320 -> 2f
        else -> 1f
    }

    private fun indexToBitrate(index: Float): Int = when (index.toInt()) {
        0 -> 96
        2 -> 320
        else -> 160
    }

    private val FEEDBACK_SUCCESS = 0xFF38EF7D.toInt()
    private val FEEDBACK_NEUTRAL = 0xFF8B949E.toInt()

    private companion object {
        /** Same prefs file the DLNA panel and the announce pipeline use for RendererPrefs. */
        const val RENDERER_PREFS_NAME = "spotify_receiver_prefs"
    }
}
