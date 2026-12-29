package dev.rusty.app

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.RadioButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.tabs.TabLayout

/**
 * The shell-owned tabbed settings card
 * (General · Lock screen · Slideshow · Remote Control · Voice · DLNA Player · Spotify ·
 * Home Assistant · Cameras).
 *
 * Replaces the old flat per-feature sheet. The shell ([HomeActivity]) opens this and lands it on
 * the active feature's tab; each tab inflates its own panel layout and binds the controls that used
 * to live in the flat sheet.
 *
 * App-wide tabs (General/Screensaver) are bound inline here because they are not feature-specific.
 * Feature-specific tabs (Spotify, Home Assistant) delegate to the feature's [SettingsPanelProvider]
 * returned from [Feature.settingsPanel] — the shell merely assembles + hosts the panel; it no
 * longer knows each feature's internal controls. DLNA Player is app-wide but panel-owned: the
 * renderer has no fragment, so it has no [Feature] to ask — the shell constructs its provider
 * ([DlnaPlayerSettingsPanel]) directly.
 *
 * Cleanup lifecycle: [currentPanelCleanup] is invoked on BOTH tab-switch AND dialog dismiss so
 * all panel teardown (the HA repo-listener, the DLNA status listener) fires in both cases.
 */
object SettingsSheet {

    /** A tab: its key, its visible label, its icon, and the panel layout it inflates. */
    private data class Tab(val key: SettingsTabKey, val label: String, val iconRes: Int, val layoutRes: Int)

    /** Resolves a tab key to its (label, icon, panel layout). Feature tabs use their provider's layoutRes. */
    private fun shellTabSpecFor(key: SettingsTabKey): Tab = when (key) {
        SettingsTabKey.GENERAL -> Tab(key, "General", R.drawable.ic_mdi_cog, R.layout.settings_panel_general)
        SettingsTabKey.SCREENSAVER -> Tab(key, "Lock screen", R.drawable.ic_mdi_weather_night, R.layout.settings_panel_screensaver)
        SettingsTabKey.SLIDESHOW -> Tab(key, "Slideshow", R.drawable.ic_mdi_image, R.layout.settings_panel_slideshow)
        SettingsTabKey.REMOTE_CONTROL -> Tab(key, "Remote Control", R.drawable.ic_mdi_remote, R.layout.settings_panel_remote_control)
        SettingsTabKey.VOICE -> Tab(key, "Voice", R.drawable.ic_mdi_microphone, R.layout.settings_panel_voice)
        SettingsTabKey.DLNA_PLAYER -> Tab(key, "DLNA Player", R.drawable.ic_mdi_dlna, R.layout.settings_panel_dlna_player)
        SettingsTabKey.SPOTIFY -> Tab(key, "Spotify", R.drawable.ic_music_note, R.layout.settings_panel_spotify)
        SettingsTabKey.HOME_ASSISTANT -> Tab(key, "Home Assistant", R.drawable.ic_mdi_home_assistant, R.layout.settings_panel_home_assistant)
        SettingsTabKey.CAMERA -> Tab(key, "Cameras", R.drawable.ic_mdi_cctv, R.layout.settings_panel_camera)
    }

    fun show(
        activity: HomeActivity,
        host: ShellHost,
        initialTab: SettingsTabKey,
        state: () -> ReceiverDashboardState,
    ) {
        val root = activity.layoutInflater.inflate(R.layout.bottom_sheet_settings, null)
        val dialog = createCardDialog(activity, root)

        val tabs = root.findViewById<TabLayout>(R.id.settingsTabs)
        val container = root.findViewById<android.widget.FrameLayout>(R.id.settingsPanelContainer)

        // The displayed tabs: two app-wide tabs + one per ENABLED feature (ring order).
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        fun currentSpecs(): List<Tab> {
            val featureTabs = FeatureRegistry.enabledIds(prefs).map { FeatureRegistry.byId(it).settingsTab }
            return settingsTabsFor(featureTabs, SlideshowSettings.isEnabled(prefs), ControlSettings.isEnabled(prefs))
                .map { shellTabSpecFor(it) }
        }
        var specs = currentSpecs()

        fun tabFor(spec: Tab): TabLayout.Tab =
            tabs.newTab().setText(spec.label).setIcon(spec.iconRes).setTag(spec.key)

        // Re-syncs the tab strip after a feature toggle on the General tab, so the feature's tab
        // appears/disappears immediately instead of on next open. Incremental (no removeAllTabs):
        // the selected tab — General, where the toggles live — keeps its selection and panel.
        fun resyncTabs() {
            val newSpecs = currentSpecs()
            val ops = settingsTabSyncOps(specs.map { it.key }, newSpecs.map { it.key })
            ops.removals.forEach { tabs.removeTabAt(it) }
            ops.insertions.forEach { (key, position) ->
                tabs.addTab(tabFor(newSpecs.first { it.key == key }), position)
            }
            specs = newSpecs
        }

        // Shell context bundle passed to feature panel providers.
        val panelCtx = SettingsPanelContext(activity, host, state)

        specs.forEach { spec -> tabs.addTab(tabFor(spec)) }

        var currentPanelCleanup: (() -> Unit)? = null

        fun showPanel(spec: Tab) {
            // Invoke cleanup on tab-switch BEFORE swapping the panel.
            currentPanelCleanup?.invoke()
            currentPanelCleanup = null
            container.removeAllViews()

            // Ask the feature for its provider; fall back to shell binders for General/Screensaver.
            val provider: SettingsPanelProvider? = when (spec.key) {
                SettingsTabKey.SPOTIFY -> SpotifyFeature.settingsPanel(panelCtx)
                SettingsTabKey.HOME_ASSISTANT -> HomeAssistantFeature.settingsPanel(panelCtx)
                SettingsTabKey.CAMERA -> CameraFeature.settingsPanel(panelCtx)
                SettingsTabKey.DLNA_PLAYER -> DlnaPlayerSettingsPanel(panelCtx)
                SettingsTabKey.REMOTE_CONTROL -> RemoteControlSettingsPanel(panelCtx)
                SettingsTabKey.VOICE -> VoiceSettingsPanel(panelCtx)
                SettingsTabKey.SLIDESHOW -> SlideshowSettingsPanel(panelCtx)
                SettingsTabKey.GENERAL, SettingsTabKey.SCREENSAVER -> null
            }

            val layoutRes = provider?.layoutRes ?: spec.layoutRes
            val panel = activity.layoutInflater.inflate(layoutRes, container, false)
            container.addView(panel)

            currentPanelCleanup = if (provider != null) {
                provider.bind(panel)
            } else {
                bindShellPanel(spec.key, activity, panel, onFeatureTabsChanged = { resyncTabs() }, onPreview = {
                    dialog.dismiss()
                    activity.showScreensaver()
                })
            }
        }

        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                showPanel(specs.first { it.key == tab.tag })
            }

            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        // Dismissing the card re-hides the system bars if fullscreen is enabled, and refreshes the
        // HA chip bar (the user may have toggled dashboard selections in the HA settings tab).
        dialog.setOnDismissListener {
            // Invoke cleanup on dismiss so the HA repo-listener (Task 15) is removed.
            currentPanelCleanup?.invoke()
            currentPanelCleanup = null
            activity.reassertImmersiveIfEnabled()
            activity.refreshDashboardChips()
        }
        dialog.show()

        val index = specs.indexOfFirst { it.key == initialTab }.takeIf { it >= 0 } ?: 0
        tabs.getTabAt(index)?.select()
        // getTabAt(0).select() is a no-op when index 0 is already selected, so bind it explicitly.
        if (index == 0 && container.childCount == 0) specs.firstOrNull()?.let { showPanel(it) }

        // select() only scrolls the strip once it has been laid out; called this early it leaves a
        // later tab (Spotify, Home Assistant, Cameras) parked off the right edge, so the strip
        // shows no selection at all and looks like it does not belong to the panel below. Posting
        // the scroll runs it after the first layout pass, when the offset is computable.
        tabs.post { tabs.setScrollPosition(index, 0f, true) }

        // Restore D-pad initial focus (posted so layout has completed before traversal).
        container.post {
            if (container.isInTouchMode) return@post
            val panel = if (container.childCount > 0) container.getChildAt(0) else null
            // requestFocus(FOCUS_DOWN) walks into the first focusable descendant and skips GONE
            // subtrees. The previous Spotify special case named a button inside a collapsed
            // section, so it silently failed and left the card with no focused view at all —
            // the ring stayed on the gear behind the dialog and the first D-pad press was spent
            // re-entering the card. Falling back to the selected tab keeps that from recurring
            // if a panel ever inflates with nothing focusable in it.
            if (panel == null || !panel.requestFocus(View.FOCUS_DOWN)) {
                selectedTabView(tabs)?.requestFocus()
            }
        }
    }

    /**
     * The [TabLayout] child view backing the currently selected tab, or null if there is none.
     *
     * TabLayout keeps its tabs in a single strip child; walking it is the public way to reach a
     * tab's view, since TabLayout.Tab.view is library-internal.
     */
    private fun selectedTabView(tabs: TabLayout): View? {
        val strip = tabs.getChildAt(0) as? android.view.ViewGroup ?: return null
        return strip.getChildAt(tabs.selectedTabPosition)
    }

    // ---- Shell-owned binders (General and Screensaver) ----------------------

    /** Binds a shell-owned (non-feature) panel. Returns a cleanup lambda (empty for shell panels). */
    private fun bindShellPanel(
        key: SettingsTabKey,
        activity: HomeActivity,
        panel: View,
        onFeatureTabsChanged: () -> Unit,
        onPreview: () -> Unit,
    ): () -> Unit = when (key) {
        SettingsTabKey.GENERAL -> bindGeneral(activity, panel, onFeatureTabsChanged)
        SettingsTabKey.SCREENSAVER -> bindScreensaver(activity, panel, onPreview)
        else -> ({ })  // Feature tabs handled via SettingsPanelProvider; should not reach here.
    }

    // ---- General binder -----------------------------------------------------

    private fun bindGeneral(
        activity: HomeActivity,
        panel: View,
        onFeatureTabsChanged: () -> Unit,
    ): () -> Unit {
        val fullscreenSwitch = panel.findViewById<SwitchMaterial>(R.id.switchFullscreen)
        fullscreenSwitch.isChecked = activity.isFullscreenEnabled
        fullscreenSwitch.setOnCheckedChangeListener { _, isChecked ->
            activity.setFullscreen(isChecked)
        }

        val keepScreenOnSwitch = panel.findViewById<SwitchMaterial>(R.id.switchKeepScreenOn)
        keepScreenOnSwitch.isChecked = activity.isKeepScreenOnEnabled
        keepScreenOnSwitch.setOnCheckedChangeListener { _, isChecked ->
            activity.setKeepScreenOn(isChecked)
        }

        val bootSwitch = panel.findViewById<SwitchMaterial>(R.id.switchStartOnBoot)
        val bootHelper = panel.findViewById<TextView>(R.id.tvBootSwitchHelper)
        if (!BootStartSupport.isReliable(android.os.Build.VERSION.SDK_INT)) {
            bootSwitch.isEnabled = false
            bootHelper.text = "May not run on Android 15+ (system restriction)"
        } else {
            bootSwitch.isChecked = activity.isStartOnBootEnabled
            bootSwitch.setOnCheckedChangeListener { _, isChecked ->
                activity.setStartOnBootEnabled(isChecked)
            }
        }

        val haSwitch = panel.findViewById<SwitchMaterial>(R.id.switchHomeAssistant)
        haSwitch.isChecked = activity.isHomeAssistantEnabled
        haSwitch.setOnCheckedChangeListener { _, isChecked ->
            activity.setHomeAssistantEnabled(isChecked)
            onFeatureTabsChanged()
        }

        val dlnaSwitch = panel.findViewById<SwitchMaterial>(R.id.switchDlnaPlayer)
        dlnaSwitch.isChecked = activity.isDlnaFeatureEnabled
        dlnaSwitch.setOnCheckedChangeListener { _, isChecked ->
            activity.setDlnaFeatureEnabled(isChecked)
            onFeatureTabsChanged()
        }

        val camerasSwitch = panel.findViewById<SwitchMaterial>(R.id.switchCameras)
        camerasSwitch.isChecked = activity.isCameraFeatureEnabled
        camerasSwitch.setOnCheckedChangeListener { _, isChecked ->
            activity.setCameraFeatureEnabled(isChecked)
            onFeatureTabsChanged()
        }

        val slideshowSwitch = panel.findViewById<SwitchMaterial>(R.id.switchSlideshow)
        slideshowSwitch.isChecked = activity.isSlideshowEnabled
        slideshowSwitch.setOnCheckedChangeListener { _, isChecked ->
            activity.setSlideshowEnabled(isChecked)
            onFeatureTabsChanged()
        }

        // Remote Control: off by default (ControlSettings.KEY_ENABLED). The switch only flips the
        // preference; ControlService.syncFromPrefs is what actually starts/stops the foreground
        // service, mirroring every other feature toggle in this panel.
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val remoteControlSwitch = panel.findViewById<SwitchMaterial>(R.id.switchRemoteControl)
        val remoteControlStatus = panel.findViewById<TextView>(R.id.tvRemoteControlStatus)
        val brightnessPermissionRow = panel.findViewById<View>(R.id.rowBrightnessPermission)

        fun writeSettingsIntent() = Intent(
            Settings.ACTION_MANAGE_WRITE_SETTINGS,
            Uri.parse("package:${activity.packageName}"),
        )

        remoteControlSwitch.isChecked = ControlSettings.isEnabled(prefs)

        // Replays the current state on registration (ControlServerStatus.addListener), so the
        // line is correct immediately even though the service usually started long before this
        // panel was opened.
        val controlStatusListener: (ControlServerStatus.State) -> Unit = { state ->
            remoteControlStatus.text = ControlStatusLine.text(state)
        }
        ControlServerStatus.addListener(controlStatusListener)

        // WRITE_SETTINGS has no request-permission dialog; the only path is the system's
        // "Modify system settings" screen, which the user must back out of by hand — so the row
        // must re-check on return rather than only once at bind time. A window-focus listener
        // (not onResume: this panel lives inside a Dialog, not an Activity) fires exactly when
        // the dialog's window regains focus, which includes coming back from that screen.
        //
        // Gated on the SWITCH as well as the permission: "Modify system settings" is one of
        // Android's scarier-sounding grants, and offering it to a user who has never turned Remote
        // Control on gives them a prompt with no context for why Rusty would want it. It is only
        // meaningful once something can actually ask for a brightness change.
        //
        // The switch itself turns amber in that same state, matching the takeover row's
        // vocabulary for "on, but a grant is missing". Note the difference from that row, which
        // is deliberate and requested: Remote Control does NOT need this permission to work — the
        // page, volume, playback and screen on/off all run without it, and brightness simply dims
        // Rusty's own window instead of the panel. Amber here flags an unclaimed capability, not a
        // broken service, so it will sit amber indefinitely for anyone who never wants system
        // brightness. Do not "fix" it by suppressing the row instead.
        //
        // Skipped entirely where the grant screen does not exist (some TV builds ship no "Modify
        // system settings" activity): amber that no tap can clear is worse than no amber, which is
        // the same call the overlay row makes.
        fun refreshBrightnessPermissionUi() {
            val grantable = writeSettingsIntent()
                .resolveActivity(activity.packageManager) != null
            val relevant = remoteControlSwitch.isChecked &&
                !Settings.System.canWrite(activity) && grantable
            brightnessPermissionRow.visibility = if (relevant) View.VISIBLE else View.GONE
            remoteControlSwitch.trackTintList = ContextCompat.getColorStateList(
                activity,
                if (relevant) R.color.switch_track_tint_warn else R.color.switch_track_tint,
            )
        }
        refreshBrightnessPermissionUi()
        remoteControlSwitch.setOnCheckedChangeListener { _, isChecked ->
            ControlSettings.setEnabled(prefs, isChecked)
            ControlService.syncFromPrefs(activity)
            // Camera share is Remote Control's dependent — mDNS advertising and the snapshot
            // endpoint both live in ControlService — so it follows this switch in BOTH directions.
            // Off is already covered by the share service's own prefs listener; this is what
            // brings a still-switched-on share back when Remote Control returns, without waiting
            // for the app to be backgrounded and reopened.
            CameraShareService.syncFromPrefs(activity)
            refreshBrightnessPermissionUi()
            // The Remote Control and Voice settings tabs exist exactly while the API does.
            onFeatureTabsChanged()
        }
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) refreshBrightnessPermissionUi()
        }
        panel.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)

        brightnessPermissionRow.setOnClickListener {
            // Some TV builds ship no "Modify system settings" screen to send the user to; a
            // missing activity here must degrade to a no-op, not a crash. (refreshBrightnessPermissionUi
            // already hides the row there — this stays as the belt to that braces.)
            runCatching { activity.startActivity(writeSettingsIntent()) }
        }

        return {
            ControlServerStatus.removeListener(controlStatusListener)
            panel.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
        }
    }

    // ---- Screensaver binder -------------------------------------------------

    private fun bindScreensaver(
        activity: HomeActivity,
        panel: View,
        onPreview: () -> Unit,
    ): () -> Unit {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        panel.findViewById<View>(R.id.btnLockScreenPreview).setOnClickListener { onPreview() }

        // Theme selector — a reflowing row of radio buttons (Clock / Canvas / Slideshow),
        // positioned by a ConstraintLayout Flow that wraps only when the width runs out. OLED is
        // not offered here: it is presented as a Clock *style* in the rowClockStyles row below and
        // keeps its stored/wire id. They are NOT inside a RadioGroup (it only auto-manages direct
        // children, and Flow-positioned children are not that), so exclusivity is enforced here:
        // checking one unchecks the others. [suppressThemeCallback] stops the programmatic
        // re-check below (and the sibling unchecks) from looping back into applyScreensaverTheme.
        val themeRadios: List<Pair<RadioButton, ScreensaverThemeId>> = listOf(
            R.id.rbThemeClock to ScreensaverThemeId.CLOCK,
            R.id.rbThemeCanvas to ScreensaverThemeId.CANVAS,
            R.id.rbThemeSlideshow to ScreensaverThemeId.SLIDESHOW,
        ).map { (viewId, themeId) -> panel.findViewById<RadioButton>(viewId) to themeId }
        var suppressThemeCallback = false
        fun checkTheme(themeId: ScreensaverThemeId) {
            suppressThemeCallback = true
            themeRadios.forEach { (radio, id) -> radio.isChecked = id == themeId }
            suppressThemeCallback = false
        }

        val slideshowRadio = themeRadios.first { it.second == ScreensaverThemeId.SLIDESHOW }.first
        slideshowRadio.visibility = if (activity.isSlideshowEnabled) View.VISIBLE else View.GONE
        // A stored Slideshow theme with the feature off would check a GONE radio and leave the row
        // looking empty; heal it through the same disable policy so pref and picker always agree.
        val storedTheme = activity.currentScreensaverThemeId
        val initialTheme = SlideshowDisable.initialTheme(storedTheme, activity.isSlideshowEnabled)
        if (initialTheme != storedTheme) activity.applyScreensaverTheme(initialTheme)
        // The Theme row shows Clock for a stored OLED: pickerTheme maps OLED onto the Clock radio.
        checkTheme(ClockAppearance.pickerTheme(initialTheme))

        // Clock styles — the built-in backdrops, OLED and the user's own style as one exclusive row, each
        // by its [ClockAppearance.styleKey]. OLED is the odd one out: it is a theme id, not a
        // backdrop, so picking it applies that theme; picking any other stores it and pulls a
        // stored OLED back to Clock so the new style is actually visible (OLED only arrives from
        // this row or the remote API, which keeps the wire contract unchanged).
        val oledKey = ScreensaverThemeId.OLED.prefValue
        val customRadio = panel.findViewById<RadioButton>(R.id.rbClockStyleCustom)
        val styleRadios: List<Pair<RadioButton, String>> = listOf(
            R.id.rbBackdropAmbient to ClockBackdrop.AMBIENT.prefValue,
            R.id.rbBackdropMidnight to ClockBackdrop.MIDNIGHT.prefValue,
            R.id.rbBackdropSlate to ClockBackdrop.SLATE.prefValue,
            R.id.rbBackdropEmber to ClockBackdrop.EMBER.prefValue,
            R.id.rbBackdropPaper to ClockBackdrop.PAPER.prefValue,
            R.id.rbBackdropSnowfall to ClockBackdrop.SNOWFALL.prefValue,
            R.id.rbClockStyleOled to oledKey,
        ).map { (viewId, key) -> panel.findViewById<RadioButton>(viewId) to key } +
            (customRadio to CustomClockStyles.SELECTED)
        var clockStyleIsOled = initialTheme == ScreensaverThemeId.OLED
        var suppressStyleCallback = false
        fun checkClockStyles() {
            suppressStyleCallback = true
            val custom = CustomClockStyles.saved(prefs)
            customRadio.text = custom?.name
            customRadio.visibility = if (custom != null) View.VISIBLE else View.GONE
            val current = ClockAppearance.styleKey(prefs, activity.currentScreensaverThemeId)
            styleRadios.forEach { (radio, key) -> radio.isChecked = key == current }
            suppressStyleCallback = false
        }
        checkClockStyles()

        // The style/scrim rows follow the resolved theme: Clock/OLED show the styles, Clock/Canvas
        // the scrim. The trailing divider lives inside clockOptions, so hiding the rows never
        // leaves an orphan double divider above the 24-hour row.
        val rowClockStyles = panel.findViewById<View>(R.id.rowClockStyles)
        val rowClockScrim = panel.findViewById<View>(R.id.rowClockScrim)
        val clockOptions = panel.findViewById<View>(R.id.clockOptions)
        fun refreshClockRows(id: ScreensaverThemeId) {
            val styles = ClockAppearance.showsClockStyles(id)
            val scrim = ClockAppearance.showsScrim(id)
            rowClockStyles.visibility = if (styles) View.VISIBLE else View.GONE
            rowClockScrim.visibility = if (scrim) View.VISIBLE else View.GONE
            clockOptions.visibility = if (styles || scrim) View.VISIBLE else View.GONE
        }
        refreshClockRows(activity.currentScreensaverThemeId)

        fun showClockTheme(theme: ScreensaverThemeId) {
            clockStyleIsOled = theme == ScreensaverThemeId.OLED
            if (activity.currentScreensaverThemeId != theme) activity.applyScreensaverTheme(theme)
            checkClockStyles()
            refreshClockRows(activity.currentScreensaverThemeId)
        }
        styleRadios.forEach { (radio, key) ->
            radio.setOnCheckedChangeListener { _, isChecked ->
                if (!isChecked || suppressStyleCallback) return@setOnCheckedChangeListener
                if (key != oledKey) prefs.edit().putString(ClockAppearance.KEY_BACKDROP, key).apply()
                showClockTheme(if (key == oledKey) ScreensaverThemeId.OLED else ScreensaverThemeId.CLOCK)
            }
        }
        CustomClockStylePanel.bind(activity, panel, prefs) {
            showClockTheme(ScreensaverThemeId.CLOCK)
            checkTheme(ScreensaverThemeId.CLOCK)
        }

        themeRadios.forEach { (radio, themeId) ->
            radio.setOnCheckedChangeListener { _, isChecked ->
                if (!isChecked || suppressThemeCallback) return@setOnCheckedChangeListener
                suppressThemeCallback = true
                themeRadios.forEach { (other, _) -> if (other !== radio) other.isChecked = false }
                suppressThemeCallback = false
                // Remember the selected Clock style while switching to another saver in this sheet.
                val applied = if (themeId == ScreensaverThemeId.CLOCK && clockStyleIsOled) {
                    ScreensaverThemeId.OLED
                } else {
                    themeId
                }
                activity.applyScreensaverTheme(applied)
                checkClockStyles()
                refreshClockRows(activity.currentScreensaverThemeId)
            }
        }

        val scrimSlider = panel.findViewById<Slider>(R.id.sliderClockScrim)
        val scrimValue = panel.findViewById<TextView>(R.id.tvClockScrimValue)
        val initialScrim = ClockAppearance.scrimPercent(prefs)
        scrimSlider.value = initialScrim.toFloat()
        scrimValue.text = "$initialScrim%"
        scrimSlider.addOnChangeListener { _, value, _ ->
            val percent = ClockAppearance.snapScrimPercent(value.toInt())
            scrimValue.text = "$percent%"
            if (percent != ClockAppearance.scrimPercent(prefs)) {
                prefs.edit().putInt(ClockAppearance.KEY_SCRIM_PERCENT, percent).apply()
            }
        }

        // Idle-timeout picker — a stepped slider mirroring the Spotify bitrate control. The slider
        // index is a position into ScreensaverTimeout.ordered; the sub-label echoes the choice.
        val timeoutSlider = panel.findViewById<Slider>(R.id.sliderScreensaverTimeout)
        val timeoutValue = panel.findViewById<TextView>(R.id.tvScreensaverTimeoutValue)
        val timeouts = ScreensaverTimeout.ordered
        timeoutSlider.value =
            timeouts.indexOf(activity.currentScreensaverTimeout).coerceAtLeast(0).toFloat()
        timeoutValue.text = activity.currentScreensaverTimeout.label
        timeoutSlider.addOnChangeListener { _, value, _ ->
            timeoutValue.text = timeouts[value.toInt()].label
        }
        timeoutSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                val selected = timeouts[slider.value.toInt()]
                if (selected != activity.currentScreensaverTimeout) {
                    activity.applyScreensaverTimeout(selected)
                }
            }
        })

        // 24-hour time (unchanged)
        val timeFormatSwitch = panel.findViewById<SwitchMaterial>(R.id.switchTimeFormat)
        timeFormatSwitch.isChecked = activity.currentIs24HourClock
        timeFormatSwitch.setOnCheckedChangeListener { _, isChecked ->
            activity.applyTimeFormat(isChecked)
        }
        return {}
    }

    // ---- Shared helpers -----------------------------------------------------

    /** Builds a centered, rounded popup-card dialog hosting [view]. */
    private fun createCardDialog(activity: HomeActivity, view: View): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        // Rotating with the card open must re-size it: the shell absorbs configuration changes, so
        // nothing here is re-created and a landscape-width card would overflow a portrait screen.
        dialog.followDisplaySize(activity)
        dialog.matchHostSystemBars(activity)
        return dialog
    }

    private const val PREFS_NAME = "spotify_receiver_prefs"
}
