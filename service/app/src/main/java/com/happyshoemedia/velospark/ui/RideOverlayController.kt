package com.happyshoemedia.velospark.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import timber.log.Timber
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Opt-in full-screen pure-black ride metrics overlay across all supported sensor protocols.
 *
 * - Activates whenever `SYSTEM_ALERT_WINDOW` is granted (`appops` or Settings); stays
 *   100% headless when not granted.
 * - Wakes the screen (via VeloSparkService) and auto-appears after 2 consecutive pedaling ticks,
 *   keeps the screen awake while riding, and auto-hides after 30 s of idle (`0 RPM` / `0 W`).
 * - Includes a 1-tap `LAYOUT` toggle (2x3 grid / 6-across bottom bar), `RESET`
 *   (clears ride totals), and `HIDE` (collapses to a top-right live pill).
 */
internal class RideOverlayController(
    private val context: Context,
    private val onVisibilityChanged: ((Boolean) -> Unit)? = null
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val tracker = RideSessionTracker()

    private var fullView: View? = null
    private var miniView: TextView? = null
    private var isFullAttached = false
    private var isMiniAttached = false
    @Volatile
    var isShowing: Boolean = false
        private set
    @Volatile
    var isPendingShow: Boolean = false
        private set
    private var isMinimized = false
    private var isBottomBarLayout = false
    @Volatile
    private var isStopped = false

    // Full-screen view handles (populated once on Main thread)
    private var heroRowView: View? = null
    private var secondaryRowView: View? = null
    private var bottomSixRowView: View? = null
    private var elapsedText: TextView? = null
    private var cadenceValue: TextView? = null
    private var cadenceAvg: TextView? = null
    private var resistanceValue: TextView? = null
    private var resistanceAvg: TextView? = null
    private var outputValue: TextView? = null
    private var outputAvg: TextView? = null
    private var totalOutputValue: TextView? = null
    private var speedValue: TextView? = null
    private var speedAvg: TextView? = null
    private var distanceValue: TextView? = null
    private var countdownText: TextView? = null

    // Bottom-6 bar view handles
    private var barSpeedValue: TextView? = null
    private var barSpeedAvg: TextView? = null
    private var barDistanceValue: TextView? = null
    private var barCadenceValue: TextView? = null
    private var barCadenceAvg: TextView? = null
    private var barPowerValue: TextView? = null
    private var barPowerAvg: TextView? = null
    private var barResistanceValue: TextView? = null
    private var barResistanceAvg: TextView? = null
    private var barTotalOutputValue: TextView? = null

    /**
     * Called at ~1.0 Hz with the latest sensor telemetry. Renders only when [enabled]
     * is true (caller verified `SYSTEM_ALERT_WINDOW`).
     */
    fun onTelemetryTick(
        enabled: Boolean,
        watts: Int,
        rpm: Double,
        resistance: Int,
        speedMph: Double,
        deltaSeconds: Double = 1.0
    ) {
        mainHandler.post {
            if (isStopped) return@post
            if (!enabled) {
                isMinimized = false
                tracker.onOverlayDisabled()
                isPendingShow = false
                hideAllOnMain()
                return@post
            }

            val wasVisible = tracker.isOverlayVisible
            tracker.tick(
                watts = watts,
                rpm = rpm,
                resistance = resistance,
                speedMph = speedMph,
                deltaSeconds = deltaSeconds
            )
            isPendingShow = tracker.isPendingShow

            if (!tracker.isOverlayVisible) {
                if (wasVisible || isFullAttached || isMiniAttached) {
                    isMinimized = false
                    hideAllOnMain()
                }
                return@post
            }

            if (isMinimized) {
                showMiniOnMain()
                updateMiniTextOnMain()
            } else {
                showFullOnMain()
                updateFullTextOnMain()
            }
        }
    }

    fun stop() {
        isStopped = true
        mainHandler.removeCallbacksAndMessages(null)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            teardownOnMain()
        } else {
            mainHandler.post { teardownOnMain() }
        }
    }

    private fun teardownOnMain() {
        isStopped = true
        isMinimized = false
        isPendingShow = false
        hideAllOnMain()
        fullView = null
        miniView = null
        heroRowView = null
        secondaryRowView = null
        bottomSixRowView = null
        elapsedText = null
        cadenceValue = null
        cadenceAvg = null
        resistanceValue = null
        resistanceAvg = null
        outputValue = null
        outputAvg = null
        totalOutputValue = null
        speedValue = null
        speedAvg = null
        distanceValue = null
        countdownText = null
        barSpeedValue = null
        barSpeedAvg = null
        barDistanceValue = null
        barCadenceValue = null
        barCadenceAvg = null
        barPowerValue = null
        barPowerAvg = null
        barResistanceValue = null
        barResistanceAvg = null
        barTotalOutputValue = null
    }

    private fun updateShowingOnMain(showing: Boolean) {
        if (isShowing == showing) return
        isShowing = showing
        if (!isStopped) {
            onVisibilityChanged?.invoke(showing)
        }
    }

    private fun showFullOnMain() {
        detachMiniOnMain(updateShowing = false)
        if (isFullAttached) {
            updateShowingOnMain(true)
            return
        }
        val view = fullView ?: buildFullView().also { fullView = it }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }
        try {
            windowManager.addView(view, params)
            isFullAttached = true
            updateShowingOnMain(true)
            Timber.i("Ride blackout overlay shown")
        } catch (e: Exception) {
            updateShowingOnMain(isFullAttached || isMiniAttached)
            Timber.w(e, "Failed to show full ride overlay")
        }
    }

    private fun showMiniOnMain() {
        detachFullOnMain(updateShowing = false)
        if (isMiniAttached) {
            updateShowingOnMain(true)
            return
        }
        val view = miniView ?: buildMiniView().also { miniView = it }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(48)
            y = topPillOffsetPx()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }
        try {
            windowManager.addView(view, params)
            isMiniAttached = true
            updateShowingOnMain(true)
        } catch (e: Exception) {
            updateShowingOnMain(isFullAttached || isMiniAttached)
            Timber.w(e, "Failed to show minimized ride pill")
        }
    }

    private fun hideAllOnMain() {
        detachFullOnMain(updateShowing = false)
        detachMiniOnMain(updateShowing = false)
        updateShowingOnMain(false)
    }

    private fun detachFullOnMain(updateShowing: Boolean = true) {
        if (!isFullAttached) return
        val view = fullView
        isFullAttached = false
        if (updateShowing) {
            updateShowingOnMain(isMiniAttached)
        }
        if (view != null) {
            try {
                windowManager.removeView(view)
                Timber.i("Ride blackout overlay hidden")
            } catch (e: Exception) {
                Timber.w(e, "Failed to remove full ride overlay")
            }
        }
    }

    private fun detachMiniOnMain(updateShowing: Boolean = true) {
        if (!isMiniAttached) return
        val view = miniView
        isMiniAttached = false
        if (updateShowing) {
            updateShowingOnMain(isFullAttached)
        }
        if (view != null) {
            try {
                windowManager.removeView(view)
            } catch (e: Exception) {
                Timber.w(e, "Failed to remove minimized ride pill")
            }
        }
    }

    private fun updateFullTextOnMain() {
        elapsedText?.text = RideSessionTracker.formatElapsedTime(tracker.elapsedSeconds.roundToLong())
        val rpmStr = tracker.currentRpm.roundToInt().toString()
        val rpmAvgStr = String.format(Locale.US, "AVG %d", tracker.avgRpm.roundToInt())
        val resStr = if (tracker.currentResistance >= 0) tracker.currentResistance.toString() else "--"
        val resAvgStr = if (tracker.avgResistance >= 0.0) {
            String.format(Locale.US, "AVG %d", tracker.avgResistance.roundToInt())
        } else {
            "AVG --"
        }
        val wattsStr = tracker.currentWatts.toString()
        val wattsAvgStr = String.format(Locale.US, "AVG %d", tracker.avgWatts.roundToInt())
        val totalKjStr = tracker.totalOutputKj.roundToInt().toString()
        val speedStr = String.format(Locale.US, "%.1f", tracker.currentSpeedMph)
        val speedAvgStr = String.format(Locale.US, "AVG %.1f", tracker.avgSpeedMph)
        val distStr = String.format(Locale.US, "%.2f", tracker.distanceMiles)

        if (isBottomBarLayout) {
            barSpeedValue?.text = speedStr
            barSpeedAvg?.text = speedAvgStr
            barDistanceValue?.text = distStr
            barCadenceValue?.text = rpmStr
            barCadenceAvg?.text = rpmAvgStr
            barPowerValue?.text = wattsStr
            barPowerAvg?.text = wattsAvgStr
            barResistanceValue?.text = resStr
            barResistanceAvg?.text = resAvgStr
            barTotalOutputValue?.text = totalKjStr
        } else {
            cadenceValue?.text = rpmStr
            cadenceAvg?.text = rpmAvgStr
            resistanceValue?.text = resStr
            resistanceAvg?.text = resAvgStr
            outputValue?.text = wattsStr
            outputAvg?.text = wattsAvgStr
            totalOutputValue?.text = totalKjStr
            speedValue?.text = speedStr
            speedAvg?.text = speedAvgStr
            distanceValue?.text = distStr
        }

        val countdown = tracker.autoHideCountdownSeconds
        if (countdown > 0) {
            countdownText?.text = String.format(Locale.US, "Hiding in %ds", countdown)
            countdownText?.visibility = View.VISIBLE
        } else {
            countdownText?.visibility = View.INVISIBLE
        }
    }

    private fun applyLayoutModeOnMain() {
        heroRowView?.visibility = if (isBottomBarLayout) View.INVISIBLE else View.VISIBLE
        secondaryRowView?.visibility = if (isBottomBarLayout) View.GONE else View.VISIBLE
        bottomSixRowView?.visibility = if (isBottomBarLayout) View.VISIBLE else View.GONE
    }

    private fun updateMiniTextOnMain() {
        val elapsedStr = RideSessionTracker.formatElapsedTime(tracker.elapsedSeconds.roundToLong())
        val resText = if (tracker.currentResistance >= 0) "${tracker.currentResistance}%" else "--%"
        miniView?.text = String.format(
            Locale.US,
            "%s  |  %d RPM  |  %d W  |  %s",
            elapsedStr,
            tracker.currentRpm.roundToInt(),
            tracker.currentWatts,
            resText
        )
    }

    private fun buildFullView(): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(48), topPillOffsetPx(), dp(48), dp(36))
        }

        // Top bar: Elapsed time pill on left, subtle Layout + Reset + Hide pills on right
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            isBaselineAligned = false
        }

        val elapsed = TextView(context).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#E0E0E0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.08f
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1A1A1A"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#2E2E2E"))
            }
        }
        elapsedText = elapsed
        topBar.addView(
            elapsed,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        topBar.addView(
            View(context),
            LinearLayout.LayoutParams(0, 0, 1f)
        )

        val layoutBtn = makeActionPill("LAYOUT") {
            isBottomBarLayout = !isBottomBarLayout
            applyLayoutModeOnMain()
            updateFullTextOnMain()
        }
        val resetBtn = makeActionPill("RESET") {
            tracker.reset()
            updateFullTextOnMain()
        }
        val hideBtn = makeActionPill("HIDE") {
            isMinimized = true
            showMiniOnMain()
            updateMiniTextOnMain()
        }
        topBar.addView(
            layoutBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(14) }
        )
        topBar.addView(
            resetBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(14) }
        )
        topBar.addView(hideBtn)
        root.addView(
            topBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // Hero Row: Cadence | Power | Resistance
        val heroRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        heroRowView = heroRow
        val cadenceCol = makeHeroColumn("CADENCE", "RPM")
        cadenceValue = cadenceCol.value
        cadenceAvg = cadenceCol.avg
        heroRow.addView(cadenceCol.container, equalWeightParams())

        val outputCol = makeHeroColumn("POWER", "WATTS")
        outputValue = outputCol.value
        outputAvg = outputCol.avg
        heroRow.addView(outputCol.container, equalWeightParams())

        val resistanceCol = makeHeroColumn("RESISTANCE", "%")
        resistanceValue = resistanceCol.value
        resistanceAvg = resistanceCol.avg
        heroRow.addView(resistanceCol.container, equalWeightParams())

        root.addView(
            heroRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1.35f
            )
        )

        // Subtle divider
        val divider = View(context).apply {
            setBackgroundColor(Color.parseColor("#1E1E1E"))
        }
        root.addView(
            divider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(8)
                bottomMargin = dp(20)
            }
        )

        // Lower slot: either the 3-metric secondary row (default) or all 6 metrics in one row
        val lowerSlot = FrameLayout(context)

        // Secondary Row: Distance (mi) | Speed (mph) | Total Output (kJ)
        val secondaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            isBaselineAligned = false
        }
        secondaryRowView = secondaryRow
        val distanceCol = makeSecondaryColumn("DISTANCE", "MI", includeAvg = false)
        distanceValue = distanceCol.value
        secondaryRow.addView(distanceCol.container, equalWeightParams())

        val speedCol = makeSecondaryColumn("SPEED", "MPH", includeAvg = true)
        speedValue = speedCol.value
        speedAvg = speedCol.avg
        secondaryRow.addView(speedCol.container, equalWeightParams())

        val totalCol = makeSecondaryColumn("TOTAL OUTPUT", "kJ", includeAvg = false)
        totalOutputValue = totalCol.value
        secondaryRow.addView(totalCol.container, equalWeightParams())

        lowerSlot.addView(
            secondaryRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL
            )
        )

        // Alternate Bottom-6 Row: Speed | Distance | CADENCE | POWER | Resistance | Total Output
        val bottomSixRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            isBaselineAligned = false
            visibility = View.GONE
        }
        bottomSixRowView = bottomSixRow

        val bSpeed = makeBottomBarColumn("SPEED", "MPH", emphasized = false, includeAvg = true)
        barSpeedValue = bSpeed.value
        barSpeedAvg = bSpeed.avg
        bottomSixRow.addView(bSpeed.container, weightedParams(1.0f))

        val bDist = makeBottomBarColumn("DISTANCE", "MI", emphasized = false, includeAvg = false)
        barDistanceValue = bDist.value
        bottomSixRow.addView(bDist.container, weightedParams(1.0f))

        val bCadence = makeBottomBarColumn("CADENCE", "RPM", emphasized = true, includeAvg = true)
        barCadenceValue = bCadence.value
        barCadenceAvg = bCadence.avg
        bottomSixRow.addView(bCadence.container, weightedParams(1.25f))

        val bPower = makeBottomBarColumn("POWER", "W", emphasized = true, includeAvg = true)
        barPowerValue = bPower.value
        barPowerAvg = bPower.avg
        bottomSixRow.addView(bPower.container, weightedParams(1.25f))

        val bRes = makeBottomBarColumn("RESISTANCE", "%", emphasized = false, includeAvg = true)
        barResistanceValue = bRes.value
        barResistanceAvg = bRes.avg
        bottomSixRow.addView(bRes.container, weightedParams(1.0f))

        val bTotal = makeBottomBarColumn("TOTAL OUTPUT", "kJ", emphasized = false, includeAvg = false)
        barTotalOutputValue = bTotal.value
        bottomSixRow.addView(bTotal.container, weightedParams(1.0f))

        lowerSlot.addView(
            bottomSixRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL
            )
        )

        root.addView(
            lowerSlot,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.75f
            )
        )
        applyLayoutModeOnMain()

        val countdown = TextView(context).apply {
            text = "Hiding in 30s"
            setTextColor(Color.parseColor("#777777"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            visibility = View.INVISIBLE
            setPadding(0, dp(8), 0, 0)
        }
        countdownText = countdown
        root.addView(
            countdown,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        return root
    }

    private fun buildMiniView(): TextView {
        return TextView(context).apply {
            setTextColor(Color.parseColor("#E0E0E0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC141414"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#333333"))
            }
            setOnClickListener {
                isMinimized = false
                showFullOnMain()
                updateFullTextOnMain()
            }
        }
    }

    private data class MetricColumn(
        val container: LinearLayout,
        val value: TextView,
        val avg: TextView?
    )

    private fun makeHeroColumn(label: String, unit: String): MetricColumn {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val titleView = TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#888888"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
        }
        val valueView = TextView(context).apply {
            text = "0"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 118f)
            typeface = Typeface.create("sans-serif-light", Typeface.BOLD)
            includeFontPadding = false
            gravity = Gravity.CENTER
        }
        val unitView = TextView(context).apply {
            text = unit
            setTextColor(Color.parseColor("#777777"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            letterSpacing = 0.10f
            gravity = Gravity.CENTER
        }
        val avgView = TextView(context).apply {
            text = "AVG 0"
            setTextColor(Color.parseColor("#555555"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        col.addView(titleView)
        col.addView(valueView)
        col.addView(unitView)
        col.addView(avgView)
        return MetricColumn(col, valueView, avgView)
    }

    private fun makeSecondaryColumn(label: String, unit: String, includeAvg: Boolean): MetricColumn {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }
        val titleView = TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#777777"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
        }
        val valueRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            setPadding(0, dp(4), 0, 0)
        }
        val valueView = TextView(context).apply {
            text = "0"
            setTextColor(Color.parseColor("#E0E0E0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 58f)
            typeface = Typeface.create("sans-serif-light", Typeface.BOLD)
            includeFontPadding = false
        }
        val unitView = TextView(context).apply {
            text = " $unit"
            setTextColor(Color.parseColor("#777777"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(dp(4), 0, 0, dp(8))
        }
        valueRow.addView(valueView)
        valueRow.addView(unitView)
        col.addView(titleView)
        col.addView(valueRow)

        val avgView = TextView(context).apply {
            text = "AVG 0.0"
            setTextColor(Color.parseColor("#555555"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
            visibility = if (includeAvg) View.VISIBLE else View.INVISIBLE
        }
        col.addView(avgView)
        return MetricColumn(col, valueView, if (includeAvg) avgView else null)
    }

    private fun makeActionPill(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#8A8A8A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            letterSpacing = 0.10f
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1A1A1A"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#2E2E2E"))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeBottomBarColumn(
        label: String,
        unit: String,
        emphasized: Boolean,
        includeAvg: Boolean
    ): MetricColumn {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }
        val titleView = TextView(context).apply {
            text = label
            setTextColor(Color.parseColor(if (emphasized) "#999999" else "#777777"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (emphasized) 16f else 14f)
            letterSpacing = 0.10f
            gravity = Gravity.CENTER
        }
        val valueRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            // Compensate for smaller font descent (~5dp) so 44sp and 68sp digits share one visual baseline
            setPadding(0, dp(4), 0, if (emphasized) 0 else dp(5))
        }
        val valueView = TextView(context).apply {
            text = "0"
            setTextColor(if (emphasized) Color.WHITE else Color.parseColor("#E0E0E0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (emphasized) 68f else 44f)
            typeface = Typeface.create("sans-serif-light", Typeface.BOLD)
            includeFontPadding = false
        }
        val unitView = TextView(context).apply {
            text = " $unit"
            setTextColor(Color.parseColor("#777777"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (emphasized) 18f else 16f)
            setPadding(dp(2), 0, 0, dp(if (emphasized) 10 else 6))
        }
        valueRow.addView(valueView)
        valueRow.addView(unitView)
        col.addView(titleView)
        col.addView(valueRow)

        val avgView = TextView(context).apply {
            text = "AVG 0"
            setTextColor(Color.parseColor("#555555"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
            visibility = if (includeAvg) View.VISIBLE else View.INVISIBLE
        }
        col.addView(avgView)
        return MetricColumn(col, valueView, if (includeAvg) avgView else null)
    }

    private fun equalWeightParams(): LinearLayout.LayoutParams {
        return weightedParams(1f)
    }

    private fun weightedParams(weight: Float): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun topPillOffsetPx(): Int = dp(33) + 6

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).roundToInt()
    }
}
