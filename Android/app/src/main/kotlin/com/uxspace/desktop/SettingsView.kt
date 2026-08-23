package com.uxspace.desktop

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.uxspace.glasses.NativeGlasses
import com.uxspace.spatial.Layout
import com.uxspace.spatial.PanoramaCatalogue
import com.uxspace.R
import com.uxspace.spatial.PanoramaLayer
import com.uxspace.spatial.WorkspaceController
import com.uxspace.spatial.WorkspaceRenderer.ViewMode

/**
 * UxSpace's per-slot settings panel — a regular Android view (not a Presentation),
 * embedded as a child of each screen's [DesktopPresentation] alongside the [DrawerView].
 * Same modal model as the drawer: the screen's surface texture contains the panel when
 * visible; sizing always matches the host screen; visibility is driven by the controller
 * via [WorkspaceController.addSettingsStateListener] filtered on the slot index.
 *
 * Tabbed layout: a top tab bar selects which panel to show below. Tabs that aren't fully
 * wired yet are scaffolded with their controls so the visual + interaction model is
 * settled before each panel's storage / behaviour is implemented.
 */
class SettingsView(context: Context) : LinearLayout(context) {

    private val mainHandler = Handler(Looper.getMainLooper())

    private enum class Tab(val label: String) {
        SCREENS("Screens"),
        DESKTOP("Desktop"),
        INPUT("Input"),
        VIEW("View"),
        WINDOWS("Windows"),
        TASKBAR("Taskbar"),
        CAPTURE("Capture"),
        IMMERSION("360° & 3D"),
        PRIVILEGED("Privileged"),
        ABOUT("About"),
    }

    private var activeTab: Tab = Tab.SCREENS
    private val tabButtons = mutableMapOf<Tab, TextView>()
    private lateinit var contentHost: FrameLayout

    // --- Tab content controls (lateinit because each is built inside its tab) ---
    private lateinit var viewModePinned: TextView
    private lateinit var viewModeFree: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var bandValue: TextView
    private lateinit var bandSeek: SeekBar
    private lateinit var recordingButton: TextView

    /**
     * Per-layout rows on the Screens tab — keeps the radio-group buttons alive so we
     * can re-render the active selection when the controller's layout or main-screen
     * choice changes (e.g. cycled from the toolbar).
     */
    private data class ScreenRow(
        val enableCheck: CheckBox,
        val mainGroup: RadioGroup?,
        val mainButtons: Map<Int, RadioButton>,
    )

    private val screenRows = mutableMapOf<Layout, ScreenRow>()

    private val zoomListener: (Float) -> Unit = { z ->
        if (activeTab == Tab.VIEW) mainHandler.post { renderZoom(z) }
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    init {
        orientation = VERTICAL
        setBackgroundColor(PANEL_COLOR)
        setPadding(dp(24), dp(20), dp(24), dp(20))

        val title = TextView(context).apply {
            text = "Settings"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TITLE_COLOR)
        }
        addView(title, LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) })

        addView(buildTabBar(), LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) })

        contentHost = FrameLayout(context)
        addView(contentHost, LayoutParams(MATCH, 0, 1f))
        showTab(activeTab)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        WorkspaceController.addZoomListener(zoomListener)
        com.uxspace.privileged.PrivilegedService.addListener(privilegedListener)
        WorkspaceController.addPanoramaListener(panoramaListener)
        renderAll()
    }

    override fun onDetachedFromWindow() {
        WorkspaceController.removeZoomListener(zoomListener)
        com.uxspace.privileged.PrivilegedService.removeListener(privilegedListener)
        WorkspaceController.removePanoramaListener(panoramaListener)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility == VISIBLE) renderAll()
    }

    private fun renderAll() {
        // Each tab re-renders its own state on display; renderAll just resyncs the
        // currently-shown tab so a toolbar-driven change (zoom, layout cycle, …)
        // appears immediately if the user happens to be looking at this panel.
        when (activeTab) {
            Tab.SCREENS -> renderScreensTab()
            Tab.VIEW -> {
                renderViewMode(WorkspaceController.currentViewMode)
                renderZoom(WorkspaceController.currentZoom())
                renderScreenBand(WorkspaceController.currentScreenBand())
            }
            Tab.CAPTURE -> renderRecording(WorkspaceController.isRecording)
            Tab.IMMERSION -> renderPanoramaStatus()
            else -> Unit
        }
    }

    // region Tab bar

    private fun buildTabBar(): View {
        val row = LinearLayout(context).apply { orientation = HORIZONTAL }
        Tab.values().forEach { tab ->
            val button = tabButton(tab.label) { showTab(tab) }
            tabButtons[tab] = button
            val lp = LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(6) }
            row.addView(button, lp)
        }
        return HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            addView(row, LayoutParams(WRAP, WRAP))
        }
    }

    private fun tabButton(text: String, onClick: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        gravity = Gravity.CENTER
        textSize = 13f
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setOnClickListener { onClick() }
        styleTab(this, active = false)
    }

    private fun styleTab(tv: TextView, active: Boolean) {
        val bg = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(if (active) PILL_ACTIVE_BG else PILL_INACTIVE_BG)
        }
        tv.background = bg
        tv.setTextColor(if (active) PILL_ACTIVE_FG else PILL_INACTIVE_FG)
        tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun showTab(tab: Tab) {
        activeTab = tab
        tabButtons.forEach { (t, btn) -> styleTab(btn, t == tab) }
        contentHost.removeAllViews()
        val body = when (tab) {
            Tab.SCREENS -> buildScreensTab()
            Tab.DESKTOP -> buildDesktopTab()
            Tab.INPUT -> buildInputTab()
            Tab.VIEW -> buildViewTab()
            Tab.WINDOWS -> buildWindowsTab()
            Tab.TASKBAR -> buildTaskbarTab()
            Tab.CAPTURE -> buildCaptureTab()
            Tab.IMMERSION -> buildImmersionTab()
            Tab.PRIVILEGED -> buildPrivilegedTab()
            Tab.ABOUT -> buildAboutTab()
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = OVER_SCROLL_NEVER
            addView(body, LayoutParams(MATCH, WRAP))
        }
        contentHost.addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))
        renderAll()
    }

    // endregion

    // region Screens tab

    private fun buildScreensTab(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        screenRows.clear()
        Layout.values().forEach { layout ->
            addView(buildLayoutRow(layout))
            addView(spacer(dp(14)))
        }
    }

    /**
     * One row per layout: a section header, an enable/disable checkbox, and (for
     * multi-screen layouts) a radio group choosing which slot is the main screen.
     * Placeholder: the "enabled" flag is not yet persisted — toggling shows the
     * intended interaction but the cycle still walks all layouts.
     */
    private fun buildLayoutRow(layout: Layout): View {
        val container = LinearLayout(context).apply { orientation = VERTICAL }
        container.addView(sectionLabel(layout.displayName))
        val enable = CheckBox(context).apply {
            text = "Enabled in unlocked-mode cycle"
            setTextColor(LABEL_COLOR)
            isChecked = WorkspaceSettings.layoutEnabledFor(layout)
            setOnCheckedChangeListener { _, isChecked ->
                // Guard against turning the last enabled layout off — leaves the
                // workspace nowhere to switch to. Revert and toast.
                if (!isChecked && WorkspaceSettings.enabledLayouts().let { it.size == 1 && it.first() == layout }) {
                    this.isChecked = true
                    Toast.makeText(
                        context,
                        "At least one layout must stay enabled",
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@setOnCheckedChangeListener
                }
                WorkspaceSettings.setLayoutEnabledFor(layout, isChecked)
                // Active layout just got disabled → controller switches to the next
                // enabled one. No-op when the change doesn't affect the active layout.
                WorkspaceController.applyEnabledLayoutsChanged()
            }
        }
        container.addView(enable)
        val mainGroup: RadioGroup?
        val mainButtons: Map<Int, RadioButton>
        if (layout.screens.size > 1) {
            container.addView(spacer(dp(8)))
            container.addView(subLabel(context.getString(R.string.ui_main_screen)))
            val rg = RadioGroup(context).apply { orientation = HORIZONTAL }
            val map = mutableMapOf<Int, RadioButton>()
            val current = WorkspaceSettings.mainScreenFor(layout)
            for (i in layout.screens.indices) {
                val rb = RadioButton(context).apply {
                    text = mainScreenLabelFor(layout, i)
                    setTextColor(LABEL_COLOR)
                    id = View.generateViewId()
                    isChecked = i == current
                    layoutParams = RadioGroup.LayoutParams(WRAP, WRAP).apply {
                        marginEnd = dp(12)
                    }
                    setOnClickListener {
                        WorkspaceSettings.setMainScreenFor(layout, i)
                        renderScreensTab()
                    }
                }
                rg.addView(rb)
                map[i] = rb
            }
            container.addView(rg)
            mainGroup = rg
            mainButtons = map
        } else {
            mainGroup = null
            mainButtons = emptyMap()
        }
        screenRows[layout] = ScreenRow(enable, mainGroup, mainButtons)
        return container
    }

    private fun renderScreensTab() {
        screenRows.forEach { (layout, row) ->
            val current = WorkspaceSettings.mainScreenFor(layout)
            row.mainButtons.forEach { (i, rb) -> rb.isChecked = i == current }
            // Reflect any external toggles (e.g. a future reset-defaults action).
            val enabled = WorkspaceSettings.layoutEnabledFor(layout)
            if (row.enableCheck.isChecked != enabled) row.enableCheck.isChecked = enabled
        }
    }

    private fun mainScreenLabelFor(layout: Layout, idx: Int): String = when (layout) {
        Layout.SINGLE, Layout.SINGLE_WIDE -> "Screen"
        Layout.TWO_SBS -> if (idx == 0) "Left" else "Right"
        Layout.THREE_SBS -> when (idx) { 0 -> "Left"; 1 -> "Center"; else -> "Right" }
        Layout.THREE_VHV -> when (idx) { 0 -> "Left (V)"; 1 -> "Center (H)"; else -> "Right (V)" }
        // Named by where you have to turn to face them, which is what you actually
        // think in when the workspace goes all the way round.
        Layout.DOME_SIX -> when (idx) {
            0 -> "Front"
            1 -> "Front right"
            2 -> "Back right"
            3 -> "Behind"
            4 -> "Back left"
            else -> "Front left"
        }
    }

    // endregion

    // region Desktop tab

    /** Per-desktop UI rows on the Desktop tab, kept so we can re-render selections. */
    private data class DesktopRow(
        val deskIdx: Int,
        val thumbs: Map<String, View>,
        val customThumb: View,
        val modeButtons: Map<PlacementMode, TextView>,
    )

    private val desktopRows = mutableListOf<DesktopRow>()

    /**
     * Wallpaper picker per desktop index (0/1/2) + placement mode. Per-desktop, not
     * per-(layout, screen), so the wallpaper follows the desktop the way pinned
     * shortcuts do.
     */
    private fun buildDesktopTab(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        desktopRows.clear()
        for (deskIdx in 0..2) {
            addView(sectionLabel("Desktop ${deskIdx + 1}"))
            addView(buildDesktopRow(deskIdx))
            addView(spacer(dp(16)))
        }
    }

    private fun buildDesktopRow(deskIdx: Int): View {
        val container = LinearLayout(context).apply { orientation = VERTICAL }
        container.addView(subLabel(context.getString(R.string.ui_wallpaper)))

        val thumbStrip = LinearLayout(context).apply { orientation = HORIZONTAL }
        val thumbs = mutableMapOf<String, View>()
        DesktopWallpaperStore.BUNDLED_ASSETS.forEach { asset ->
            val thumb = buildBundledThumbnail(asset) {
                DesktopWallpaperStore.setSource(deskIdx, WallpaperSource.Asset(asset))
                renderDesktopRow(deskIdx)
            }
            val lp = LayoutParams(dp(THUMB_W_DP), dp(THUMB_H_DP)).apply { marginEnd = dp(8) }
            thumbStrip.addView(thumb, lp)
            thumbs[asset] = thumb
        }
        val customThumb = buildCustomThumbnail {
            val hook = WorkspaceController.pickWallpaperFromDevice
            if (hook == null) {
                Toast.makeText(
                    context,
                    "Open the phone app to pick an image",
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                hook(deskIdx)
                Toast.makeText(context, "Pick an image on your phone", Toast.LENGTH_SHORT).show()
            }
        }
        thumbStrip.addView(
            customThumb,
            LayoutParams(dp(THUMB_W_DP), dp(THUMB_H_DP)).apply { marginEnd = dp(8) },
        )
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            addView(thumbStrip, LayoutParams(WRAP, WRAP))
        }
        container.addView(scroll, LayoutParams(MATCH, WRAP))
        container.addView(spacer(dp(10)))

        container.addView(subLabel(context.getString(R.string.ui_placement)))
        val placement = LinearLayout(context).apply { orientation = HORIZONTAL }
        val modeButtons = mutableMapOf<PlacementMode, TextView>()
        PlacementMode.values().forEachIndexed { i, mode ->
            val btn = pillButton(mode.displayName) {
                DesktopWallpaperStore.setMode(deskIdx, mode)
                renderDesktopRow(deskIdx)
            }
            val lp = weightedLp(); if (i > 0) lp.marginStart = dp(6)
            placement.addView(btn, lp)
            modeButtons[mode] = btn
        }
        container.addView(placement)
        desktopRows.add(DesktopRow(deskIdx, thumbs, customThumb, modeButtons))
        renderDesktopRow(deskIdx)
        return container
    }

    /**
     * Re-style the selected thumbnail and the active placement pill for [deskIdx]
     * from the current store state.
     */
    private fun renderDesktopRow(deskIdx: Int) {
        val row = desktopRows.firstOrNull { it.deskIdx == deskIdx } ?: return
        val spec = DesktopWallpaperStore.specFor(deskIdx)
        // Thumbnail selection: highlight the active bundled asset, or the "From device"
        // tile when a URI source is in use.
        row.thumbs.forEach { (asset, view) ->
            val active = spec.source is WallpaperSource.Asset && spec.source.assetPath == asset
            styleThumb(view, active)
        }
        styleThumb(row.customThumb, spec.source is WallpaperSource.Uri)
        row.modeButtons.forEach { (mode, btn) ->
            stylePill(btn, mode == spec.mode)
        }
    }

    private fun buildBundledThumbnail(assetPath: String, onClick: () -> Unit): View =
        FrameLayout(context).apply {
            val iv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                // Decode downsampled — the thumbnail strip shows one bitmap per
                // bundled wallpaper across three desktop rows, so loading each at
                // full 1920x1080 would burn ~8 MB apiece and risk OOM. ~4x down is
                // plenty for a small tile.
                val bitmap = runCatching {
                    context.assets.open(assetPath).use {
                        BitmapFactory.decodeStream(
                            it, null,
                            BitmapFactory.Options().apply { inSampleSize = 4 },
                        )
                    }
                }.getOrNull()
                if (bitmap != null) setImageBitmap(bitmap) else setBackgroundColor(0xFFD7D8DC.toInt())
            }
            addView(iv, FrameLayout.LayoutParams(MATCH, MATCH))
            setOnClickListener { onClick() }
            styleThumb(this, active = false)
        }

    private fun buildCustomThumbnail(onClick: () -> Unit): View = FrameLayout(context).apply {
        val label = TextView(context).apply {
            text = "From\nphone"
            gravity = Gravity.CENTER
            textSize = 11f
            setTextColor(LABEL_COLOR)
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(0xFFD7D8DC.toInt())
        }
        addView(
            label,
            FrameLayout.LayoutParams(MATCH, MATCH).apply { gravity = Gravity.CENTER },
        )
        setOnClickListener { onClick() }
        styleThumb(this, active = false)
    }

    private fun styleThumb(view: View, active: Boolean) {
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setStroke(
                dp(if (active) 3 else 1),
                if (active) PILL_ACTIVE_BG else 0xFF9A9CA3.toInt(),
            )
        }
        view.foreground = ring
    }

    // endregion

    // region Input tab

    /**
     * Trackpad + cursor tuning. Each control writes through [WorkspaceSettings] and the
     * `WorkspaceSettings.addChangeListener` registered in [UxSpaceApp] pushes the new
     * value into [WorkspaceController]'s live volatile fields. So edits take effect on
     * the next cursor / scroll / long-press the renderer or trackpad processes.
     */
    private fun buildInputTab(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(sectionLabel(context.getString(R.string.ui_cursor)))
        addView(
            tunedSliderRow(
                label = context.getString(R.string.ui_sensitivity),
                min = 0.25f, max = 3.0f,
                current = WorkspaceSettings.cursorSensitivity(),
                format = { "${(it * 100).toInt()}%" },
            ) { WorkspaceSettings.setCursorSensitivity(it) },
        )
        addView(
            tunedSliderRow(
                label = context.getString(R.string.ui_idle_hide),
                min = 1f, max = 30f,
                current = WorkspaceSettings.cursorIdleSeconds().toFloat(),
                format = { "${it.toInt()} s" },
            ) { WorkspaceSettings.setCursorIdleSeconds(it.toInt()) },
        )
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_scrolling)))
        addView(
            tunedSliderRow(
                label = context.getString(R.string.ui_scroll_speed),
                min = 2f, max = 36f,
                current = WorkspaceSettings.scrollSensitivity(),
                format = { "${"%.1f".format(it / 12f)}×" },
            ) { WorkspaceSettings.setScrollSensitivity(it) },
        )
        addView(
            tunedSliderRow(
                label = context.getString(R.string.ui_flick_sensitivity),
                min = 0.002f, max = 0.04f,
                current = WorkspaceSettings.flickSensitivity(),
                format = { "${"%.1f".format(it / 0.01f)}×" },
            ) { WorkspaceSettings.setFlickSensitivity(it) },
        )
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_gestures)))
        addView(
            tunedSliderRow(
                label = context.getString(R.string.ui_long_press),
                min = 200f, max = 1500f,
                current = WorkspaceSettings.longPressMs().toFloat(),
                format = { "${it.toInt()} ms" },
            ) { WorkspaceSettings.setLongPressMs(it.toLong()) },
        )
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_two_finger_pinch_zoom),
                current = WorkspaceSettings.pinchEnabled(),
            ) { WorkspaceSettings.setPinchEnabled(it) },
        )
    }

    // endregion

    // region View tab

    /**
     * Camera / projection. Keeps the existing wired controls (view-mode toggle,
     * zoom, render-band) plus a placeholder for the auto-recenter-on-unlock toggle.
     */
    private fun buildViewTab(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        viewModePinned = pillButton("Pinned to head") {
            WorkspaceController.setViewMode(ViewMode.PINNED)
            renderViewMode(ViewMode.PINNED)
        }
        viewModeFree = pillButton("Free in world") {
            WorkspaceController.setViewMode(ViewMode.FREE)
            renderViewMode(ViewMode.FREE)
        }
        val modeRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        modeRow.addView(viewModePinned, weightedLp().apply { marginEnd = dp(8) })
        modeRow.addView(viewModeFree, weightedLp())
        addView(sectionLabel(context.getString(R.string.ui_view_mode)))
        addView(modeRow)
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_workspace_zoom)))
        zoomLabel = TextView(context).apply {
            setTextColor(LABEL_COLOR)
            textSize = 13f
        }
        val minusBtn = pillButton("−") { WorkspaceController.cycleScreenBand() }
        val plusBtn = pillButton("+") {
            // No backward API yet — cycle forward (N − 1) times.
            repeat(ZOOM_BACKWARD_STEPS) { WorkspaceController.cycleScreenBand() }
        }
        val zoomRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(zoomLabel, LayoutParams(0, WRAP, 1f))
            addView(minusBtn, LayoutParams(WRAP, WRAP).apply { marginStart = dp(8); minimumWidth = dp(48) })
            addView(plusBtn, LayoutParams(WRAP, WRAP).apply { marginStart = dp(8); minimumWidth = dp(48) })
        }
        addView(zoomRow)
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_render_band)))
        bandValue = TextView(context).apply {
            setTextColor(LABEL_COLOR)
            textSize = 13f
        }
        bandSeek = SeekBar(context).apply {
            max = BAND_SEEK_MAX
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val fraction = bandFractionFromProgress(value)
                    WorkspaceController.setScreenBand(fraction)
                    renderScreenBand(fraction)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }
        val bandRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(bandSeek, LayoutParams(0, WRAP, 1f))
            addView(bandValue, LayoutParams(WRAP, WRAP).apply { marginStart = dp(12); minimumWidth = dp(56) })
        }
        addView(bandRow)
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_behaviour)))
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_auto_recenter_on_unlock),
                current = WorkspaceSettings.autoRecenterOnUnlock(),
            ) { WorkspaceSettings.setAutoRecenterOnUnlock(it) },
        )
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_6dof_head_tracking_positional_parallax_appli),
                current = WorkspaceSettings.carina6Dof(),
            ) { WorkspaceSettings.setCarina6Dof(it) },
        )
    }

    private fun renderViewMode(mode: ViewMode) {
        if (!::viewModePinned.isInitialized) return
        stylePill(viewModePinned, mode == ViewMode.PINNED)
        stylePill(viewModeFree, mode == ViewMode.FREE)
    }

    private fun renderZoom(zoom: Float) {
        if (::zoomLabel.isInitialized) zoomLabel.text = "${(zoom * 100).toInt()}%"
    }

    private fun renderScreenBand(fraction: Float) {
        if (!::bandSeek.isInitialized) return
        bandSeek.progress = bandProgressFromFraction(fraction)
        bandValue.text = "${(fraction * 100).toInt()}%"
    }

    private fun bandFractionFromProgress(progress: Int): Float =
        BAND_MIN + (progress / BAND_SEEK_MAX.toFloat()) * (BAND_MAX - BAND_MIN)

    private fun bandProgressFromFraction(fraction: Float): Int {
        val clamped = fraction.coerceIn(BAND_MIN, BAND_MAX)
        return (((clamped - BAND_MIN) / (BAND_MAX - BAND_MIN)) * BAND_SEEK_MAX).toInt()
    }

    // endregion

    // region Windows tab

    private fun buildWindowsTab(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(sectionLabel(context.getString(R.string.ui_stacking)))
        addView(
            tunedSliderRow(
                label = context.getString(R.string.ui_max_windows_per_slot),
                min = 1f, max = 10f,
                current = WorkspaceSettings.maxWindowsPerSlot().toFloat(),
                format = { it.toInt().toString() },
            ) { WorkspaceSettings.setMaxWindowsPerSlot(it.toInt()) },
        )
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_app_display)))
        addView(
            tunedSliderRow(
                label = context.getString(R.string.ui_window_dpi),
                min = WorkspaceSettings.APP_DISPLAY_DPI_MIN.toFloat(),
                max = WorkspaceSettings.APP_DISPLAY_DPI_MAX.toFloat(),
                current = WorkspaceSettings.appDisplayDpi().toFloat(),
                format = { snapAppDpi(it).toString() },
            ) { WorkspaceSettings.setAppDisplayDpi(snapAppDpi(it)) },
        )
        addView(
            TextView(context).apply {
                text = "Applies to newly-launched windows. Existing windows keep their DPI."
                textSize = 11f
                setTextColor(SECTION_LABEL)
                layoutParams = LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) }
            },
        )
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_interaction)))
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_snap_zones_drag_to_edge),
                current = WorkspaceSettings.snapZonesEnabled(),
            ) { WorkspaceSettings.setSnapZonesEnabled(it) },
        )
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_resize_handles),
                current = WorkspaceSettings.resizeHandlesEnabled(),
            ) { WorkspaceSettings.setResizeHandlesEnabled(it) },
        )
    }

    /** Snap a raw slider value to the nearest [WorkspaceSettings.APP_DISPLAY_DPI_STEP]. */
    private fun snapAppDpi(v: Float): Int {
        val step = WorkspaceSettings.APP_DISPLAY_DPI_STEP
        return (Math.round(v / step) * step)
            .coerceIn(WorkspaceSettings.APP_DISPLAY_DPI_MIN, WorkspaceSettings.APP_DISPLAY_DPI_MAX)
    }

    // endregion

    // region Taskbar tab

    private fun buildTaskbarTab(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(sectionLabel(context.getString(R.string.ui_behavior)))
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_auto_hide),
                current = WorkspaceSettings.taskbarAutoHide(),
            ) { WorkspaceSettings.setTaskbarAutoHide(it) },
        )
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_tray_indicators)))
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_clock),
                current = WorkspaceSettings.showTaskbarClock(),
            ) { WorkspaceSettings.setShowTaskbarClock(it) },
        )
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_battery),
                current = WorkspaceSettings.showTaskbarBattery(),
            ) { WorkspaceSettings.setShowTaskbarBattery(it) },
        )
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_volume),
                current = WorkspaceSettings.showTaskbarVolume(),
            ) { WorkspaceSettings.setShowTaskbarVolume(it) },
        )
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_clock_format)))
        val clockRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val twelveBtn = pillButton("12h") {
            WorkspaceSettings.setClockUse24h(false)
            renderClockFormat()
        }
        val twentyFourBtn = pillButton("24h") {
            WorkspaceSettings.setClockUse24h(true)
            renderClockFormat()
        }
        clockFormatButtons = mapOf(false to twelveBtn, true to twentyFourBtn)
        clockRow.addView(twelveBtn, weightedLp())
        clockRow.addView(twentyFourBtn, weightedLp().apply { marginStart = dp(6) })
        addView(clockRow)
        addView(spacer(dp(8)))
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_show_date),
                current = WorkspaceSettings.showTaskbarDate(),
            ) { WorkspaceSettings.setShowTaskbarDate(it) },
        )
        renderClockFormat()
    }

    private var clockFormatButtons: Map<Boolean, TextView> = emptyMap()
    private fun renderClockFormat() {
        val use24 = WorkspaceSettings.clockUse24h()
        clockFormatButtons.forEach { (is24, btn) -> stylePill(btn, is24 == use24) }
    }

    // endregion

    // region Capture tab

    private fun buildCaptureTab(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(sectionLabel(context.getString(R.string.ui_snapshot)))
        val snapRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        snapRow.addView(pillButton("Capture now") { WorkspaceController.capture() }, weightedLp().apply { marginEnd = dp(8) })
        recordingButton = pillButton("Record") {
            val nowRecording = WorkspaceController.toggleRecording()
            renderRecording(nowRecording)
        }
        snapRow.addView(recordingButton, weightedLp())
        addView(snapRow)
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_recording)))
        addView(
            tunedSliderRow(
                label = context.getString(R.string.ui_frame_interval),
                min = 1f, max = 60f,
                current = WorkspaceSettings.recordingFrameInterval().toFloat(),
                format = { "every ${it.toInt()}" },
            ) { WorkspaceSettings.setRecordingFrameInterval(it.toInt()) },
        )
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_annotate_captures_with_debug_overlay),
                current = WorkspaceSettings.captureDebugOverlay(),
            ) { WorkspaceSettings.setCaptureDebugOverlay(it) },
        )
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_phone)))
        addView(
            subLabel(
                "The phone's screen never sleeps while the glasses are connected — sleeping " +
                    "would take their display with it. It stays usable as the trackpad and " +
                    "control panel. Blanking it as well saves power on the OLED and costs " +
                    "every control on the front; tap the phone to bring it back.",
            ),
        )
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_also_blank_the_phone_screen_loses_the_trackp),
                current = WorkspaceSettings.blankPhoneScreen(),
            ) { WorkspaceSettings.setBlankPhoneScreen(it) },
        )
    }

    private fun renderRecording(recording: Boolean) {
        if (!::recordingButton.isInitialized) return
        recordingButton.text = if (recording) "Stop recording" else "Record"
        stylePill(recordingButton, recording)
    }

    // endregion

    // region 360° and 3D tab

    private var panoramaStatusLabel: TextView? = null

    private val panoramaListener: () -> Unit = { mainHandler.post { renderPanoramaStatus() } }

    /**
     * The 360° player and the stereo switch.
     *
     * Playing a panorama and rendering in stereo are separate: a 2D 360° film is
     * still worth watching on a flat panel, and the workspace itself gains depth
     * from stereo whether or not a video is open.
     */
    private fun buildImmersionTab(): View = LinearLayout(context).apply {
        orientation = VERTICAL

        addView(sectionLabel(context.getString(R.string.ui_now_playing)))
        val status = TextView(context).apply {
            textSize = 13f
            setTextColor(LABEL_COLOR)
            typeface = Typeface.DEFAULT_BOLD
        }
        panoramaStatusLabel = status
        addView(status)
        addView(spacer(dp(10)))

        val transport = LinearLayout(context).apply { orientation = HORIZONTAL }
        transport.addView(
            pillButton("Play / pause") { WorkspaceController.togglePanoramaPlayback() },
            weightedLp().apply { marginEnd = dp(6) },
        )
        transport.addView(
            pillButton("−10 s") { WorkspaceController.seekPanorama(-10_000) },
            weightedLp().apply { marginEnd = dp(6) },
        )
        transport.addView(
            pillButton("+10 s") { WorkspaceController.seekPanorama(10_000) },
            weightedLp().apply { marginEnd = dp(6) },
        )
        transport.addView(
            pillButton("Stop") { WorkspaceController.closePanorama() },
            weightedLp(),
        )
        addView(transport)
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_view)))
        addView(
            tunedSliderRow(
                label = context.getString(R.string.ui_zoom),
                min = 0.5f, max = 4f,
                current = WorkspaceController.panoramaZoom,
                format = { "%.1f×".format(it) },
            ) {
                WorkspaceController.setPanoramaZoom(it)
                WorkspaceSettings.setPanoramaZoom(it)
            },
        )
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_video_replaces_the_workspace),
                current = WorkspaceController.isPanoramaImmersive,
            ) {
                WorkspaceController.setPanoramaImmersive(it)
                WorkspaceSettings.setPanoramaImmersive(it)
            },
        )
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_stereo_3d)))
        addView(
            subLabel(
                "Renders a separate image per eye and switches the glasses to their " +
                    "side-by-side mode. The picture drops out for a moment while the " +
                    "video link renegotiates.",
            ),
        )
        addView(
            backedToggleRow(
                label = context.getString(R.string.ui_side_by_side_3d),
                current = WorkspaceController.isStereo,
            ) {
                WorkspaceController.setStereo(it)
                WorkspaceSettings.setStereoEnabled(it)
            },
        )
        addView(
            tunedSliderRow(
                label = context.getString(R.string.ui_eye_separation),
                min = 52f, max = 78f,
                current = WorkspaceController.ipdMillimetres,
                format = { "%.0f mm".format(it) },
            ) {
                WorkspaceController.setIpdMillimetres(it)
                WorkspaceSettings.setIpdMillimetres(it)
            },
        )
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_frame_packing)))
        addView(
            subLabel(
                "Guessed from the file name and the frame shape. Override it if a 3D " +
                    "video looks doubled or flat.",
            ),
        )
        val packing = LinearLayout(context).apply { orientation = HORIZONTAL }
        listOf(
            "2D" to NativeGlasses.PANO_MONO,
            "Over-under" to NativeGlasses.PANO_OVER_UNDER,
            "Side-by-side" to NativeGlasses.PANO_SIDE_BY_SIDE,
        ).forEachIndexed { i, (label, value) ->
            packing.addView(
                pillButton(label) { WorkspaceController.setPanoramaStereoLayout(value) },
                weightedLp().apply { if (i < 2) marginEnd = dp(6) },
            )
        }
        addView(packing)
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_coverage)))
        addView(
            subLabel(
                "Most video is an ordinary picture and belongs on a screen. A sphere " +
                    "wraps one frame around the whole room; VR180 covers the front half " +
                    "only, and is where most 3D material comes from — two forward-facing " +
                    "lenses can be set a real distance apart, a full-sphere rig cannot.",
            ),
        )
        val coverage = LinearLayout(context).apply { orientation = HORIZONTAL }
        listOf(
            "Screen" to NativeGlasses.PANO_FLAT,
            "180°" to NativeGlasses.PANO_EQUIRECT_180,
            "360°" to NativeGlasses.PANO_EQUIRECT_360,
        ).forEachIndexed { i, (label, value) ->
            coverage.addView(
                pillButton(label) { WorkspaceController.setPanoramaProjection(value) },
                weightedLp().apply { if (i < 2) marginEnd = dp(6) },
            )
        }
        addView(coverage)
        addView(spacer(dp(14)))

        addView(sectionLabel(context.getString(R.string.ui_library)))
        val local = PanoramaCatalogue.localVideos(context)
        if (local.isEmpty() && !PanoramaCatalogue.canReadLocalVideos(context)) {
            addView(
                subLabel(
                    "UxSpace cannot see the phone's videos. Grant it access to media " +
                        "in Android's app settings to list them here.",
                ),
            )
        } else if (local.isEmpty()) {
            addView(subLabel(context.getString(R.string.ui_no_videos_on_this_phone_yet)))
        }
        (local + PanoramaCatalogue.demos).forEach { source ->
            addView(buildPanoramaRow(source))
        }
    }

    private fun buildPanoramaRow(source: PanoramaLayer.Source): View =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(6) }
            val name = TextView(context).apply {
                text = source.label
                textSize = 12f
                setTextColor(LABEL_COLOR)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            }
            val kind = TextView(context).apply {
                text = "${PanoramaCatalogue.projectionLabel(source.projection)} " +
                    PanoramaCatalogue.layoutLabel(source.layout)
                textSize = 11f
                setTextColor(SECTION_LABEL)
                minWidth = dp(96)
                gravity = Gravity.END
            }
            addView(name, LayoutParams(0, WRAP, 1f))
            addView(kind, LayoutParams(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(pillButton("Play") { WorkspaceController.openPanorama(source) })
        }

    private fun renderPanoramaStatus() {
        val label = panoramaStatusLabel ?: return
        val source = WorkspaceController.panoramaSource
        label.text = when (source) {
            null -> "Nothing playing"
            else -> buildString {
                append(source.label)
                append(" · ")
                append(WorkspaceController.panoramaStatus.name.lowercase())
                append(" · ")
                append(
                    if (WorkspaceController.panoramaUsesFileMesh) {
                        "mesh from file"
                    } else {
                        PanoramaCatalogue.projectionLabel(WorkspaceController.panoramaProjection)
                    },
                )
                append(" ")
                append(PanoramaCatalogue.layoutLabel(WorkspaceController.panoramaStereoLayout))
                append(" (")
                append(WorkspaceController.panoramaStereoLayoutOrigin)
                append(")")
            }
        }
    }

    // endregion

    // region Privileged tab

    private lateinit var helperStatusLabel: TextView

    private val privilegedListener: () -> Unit = {
        mainHandler.post {
            if (::helperStatusLabel.isInitialized) {
                helperStatusLabel.text = com.uxspace.privileged.PrivilegedService.state.name
            }
        }
    }

    private fun buildPrivilegedTab(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(sectionLabel(context.getString(R.string.ui_helper_status)))
        helperStatusLabel = TextView(context).apply {
            text = com.uxspace.privileged.PrivilegedService.state.name
            setTextColor(LABEL_COLOR)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        addView(helperStatusLabel)
        addView(spacer(dp(14)))
        addView(sectionLabel(context.getString(R.string.ui_actions)))
        addView(
            pillButton("Restart helper") {
                // ensureRunning is idempotent — when the helper is already up it just
                // refreshes the state; when it isn't, it kicks off discovery + connect.
                com.uxspace.privileged.PrivilegedService.ensureRunning()
                Toast.makeText(context, "Restarting helper…", Toast.LENGTH_SHORT).show()
            },
        )
        addView(spacer(dp(8)))
        addView(
            pillButton("Re-pair (Wireless Debugging)") {
                runCatching {
                    val intent = android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }.onFailure {
                    Toast.makeText(
                        context, "Open Developer options on the phone", Toast.LENGTH_SHORT,
                    ).show()
                }
            },
        )
    }

    // endregion

    // region About tab

    private fun buildAboutTab(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(sectionLabel(context.getString(R.string.ui_build)))
        addView(
            TextView(context).apply {
                text = aboutText()
                textSize = 12f
                setTextColor(LABEL_COLOR)
            },
        )
        addView(spacer(dp(14)))
        addView(sectionLabel(context.getString(R.string.ui_licences)))
        addView(
            TextView(context).apply {
                text = licenceText()
                textSize = 11f
                setTextColor(LABEL_COLOR)
                setLineSpacing(0f, 1.25f)
            },
        )
        addView(spacer(dp(14)))
        addView(sectionLabel(context.getString(R.string.ui_maintenance)))
        // Two-tap confirm: first tap arms, second tap within ARM_MS commits. Keeps the
        // panel inside its modal box (no popup dialogs).
        var armed = false
        var armResetAt = 0L
        val resetBtn = pillButton("Reset all settings to defaults") {}
        resetBtn.setOnClickListener {
            val now = android.os.SystemClock.uptimeMillis()
            if (armed && now - armResetAt < RESET_CONFIRM_MS) {
                WorkspaceSettings.resetAll()
                armed = false
                resetBtn.text = "Reset all settings to defaults"
                stylePill(resetBtn, active = false)
                Toast.makeText(context, "Settings reset", Toast.LENGTH_SHORT).show()
            } else {
                armed = true
                armResetAt = now
                resetBtn.text = "Tap again to confirm"
                stylePill(resetBtn, active = true)
                resetBtn.postDelayed({
                    if (armed && android.os.SystemClock.uptimeMillis() - armResetAt >= RESET_CONFIRM_MS) {
                        armed = false
                        resetBtn.text = "Reset all settings to defaults"
                        stylePill(resetBtn, active = false)
                    }
                }, RESET_CONFIRM_MS)
            }
        }
        addView(resetBtn)
    }

    private fun aboutText(): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val time = java.text.SimpleDateFormat("MMM d  HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(info.lastUpdateTime))
        // The version, not just the timestamp. A build time answers "is this
        // the one I just installed"; a version answers "which one is this" —
        // which is the question anyone reporting a problem is being asked.
        "UxSpace ${info.versionName} (${versionCodeOf(info)})\n$time"
    }.getOrDefault("UxSpace")

    private fun versionCodeOf(info: android.content.pm.PackageInfo): Long =
        info.longVersionCode

    /**
     * What ships in the APK, and under what terms.
     *
     * Taken from the generated bill of materials rather than from memory —
     * `tools/make_sbom.py` resolves the actual dependency graph of both the
     * Gradle build and the Rust driver. The first version of this list was
     * written by hand and left out the one component that carries an
     * obligation.
     *
     * Two entries needed checking at the source, and both could have gone the
     * other way. sun-security-android declares GPL-2.0, which taken at face
     * value would make the whole application GPL — its source carries the
     * OpenJDK Classpath Exception, which permits linking under any terms.
     * libadb-android is dual licensed and is used here under Apache-2.0.
     *
     * spake2-android is the one with a real obligation: LGPL-3.0, and it is in
     * the APK as `libspake2.so`. It arrives through libadb-android and does the
     * SPAKE2 key exchange that the six-digit pairing code *is* — without it
     * there is no pairing, no helper, and no app. It ships as its own shared
     * library, which is what the LGPL asks for, and the notice below is the
     * rest of what it asks for.
     */
    private fun licenceText(): String = listOf(
        "AndroidX, Media3/ExoPlayer, kotlinx.coroutines — Apache-2.0",
        "OkHttp, Conscrypt, Bouncy Castle — Apache-2.0 / MIT",
        "libadb-android — Apache-2.0 (dual licensed with GPL-3.0-or-later)",
        "sun-security-android — GPL-2.0 with Classpath Exception",
        "spake2-android — LGPL-3.0-only, shipped as libspake2.so;",
        "    source: github.com/MuntashirAkon/spake2-java",
        "glam, miniz_oxide, adler2 — MIT / Apache-2.0 / Zlib / 0BSD",
        "viture-v2 driver — MIT",
        "",
        "Full inventory: uxspace-bom.json (CycloneDX 1.6) and",
        "uxspace-bom.spdx.json (SPDX-2.3), published with each release.",
    ).joinToString("\n")

    // endregion

    // region UI helpers

    private fun sectionLabel(text: String): View = TextView(context).apply {
        this.text = text.uppercase()
        textSize = 11f
        setTextColor(SECTION_LABEL)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
        layoutParams = LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(8) }
    }

    private fun subLabel(text: String): View = TextView(context).apply {
        this.text = text
        textSize = 12f
        setTextColor(LABEL_COLOR)
        layoutParams = LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(6) }
    }

    private fun spacer(height: Int): View = View(context).apply {
        layoutParams = LayoutParams(MATCH, height)
    }

    private fun pillButton(text: String, onClick: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        gravity = Gravity.CENTER
        textSize = 13f
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick() }
        stylePill(this, active = false)
    }

    private fun stylePill(tv: TextView, active: Boolean) {
        val bg = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(if (active) PILL_ACTIVE_BG else PILL_INACTIVE_BG)
        }
        tv.background = bg
        tv.setTextColor(if (active) PILL_ACTIVE_FG else PILL_INACTIVE_FG)
        tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    /**
     * Labelled slider backed by storage. Maps the [min, max] real range onto a
     * 0..100 SeekBar; the current value is the third row item so the user sees
     * the live number. [onChanged] fires on every user-driven change.
     */
    private fun tunedSliderRow(
        label: String,
        min: Float,
        max: Float,
        current: Float,
        format: (Float) -> String,
        onChanged: (Float) -> Unit,
    ): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(4) }
        val name = TextView(context).apply {
            text = label; textSize = 12f; setTextColor(LABEL_COLOR)
        }
        val valueLabel = TextView(context).apply {
            text = format(current); textSize = 12f; setTextColor(LABEL_COLOR)
            minWidth = dp(56)
            gravity = Gravity.END
        }
        val span = max - min
        val seek = SeekBar(context).apply {
            this.max = 100
            progress = (((current - min) / span) * 100f).toInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = min + (value / 100f) * span
                    valueLabel.text = format(v)
                    onChanged(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }
        addView(name, LayoutParams(0, WRAP, 1f))
        addView(seek, LayoutParams(0, WRAP, 1.4f).apply { marginStart = dp(8); marginEnd = dp(8) })
        addView(valueLabel, LayoutParams(WRAP, WRAP))
    }

    /** Boolean toggle backed by storage. */
    private fun backedToggleRow(
        label: String,
        current: Boolean,
        onChanged: (Boolean) -> Unit,
    ): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(4) }
        addView(
            CheckBox(context).apply {
                text = label
                setTextColor(LABEL_COLOR)
                isChecked = current
                setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
            },
            LayoutParams(MATCH, WRAP),
        )
    }

    private fun weightedLp(): LayoutParams = LayoutParams(0, WRAP, 1f)

    // endregion

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        const val PANEL_COLOR = 0xFFECEDEF.toInt()
        const val TITLE_COLOR = 0xFF1A1B1F.toInt()
        const val SECTION_LABEL = 0xFF6A6C73.toInt()
        const val LABEL_COLOR = 0xFF33353B.toInt()
        const val PILL_INACTIVE_BG = 0xFFDDDFE4.toInt()
        const val PILL_ACTIVE_BG = 0xFF1A1B1F.toInt()
        const val PILL_INACTIVE_FG = 0xFF3B3D43.toInt()
        const val PILL_ACTIVE_FG = 0xFFFFFFFF.toInt()

        const val BAND_MIN = 0.60f
        const val BAND_MAX = 1.00f
        const val BAND_SEEK_MAX = 40

        const val ZOOM_BACKWARD_STEPS = 4

        // Wallpaper thumbnail size on the Desktop tab.
        const val THUMB_W_DP = 88
        const val THUMB_H_DP = 56

        /** How long the Reset button stays armed after the first tap. */
        const val RESET_CONFIRM_MS = 3_000L
    }
}
