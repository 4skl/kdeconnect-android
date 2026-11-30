/*
 * SPDX-FileCopyrightText: 2014 Ahmed I. Khalil <ahmedibrahimkhali@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mousepad

import android.content.Intent
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MenuItem
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AnimationUtils
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.content.getSystemService
import androidx.core.view.OnApplyWindowInsetsListener
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.base.BaseActivity
import org.kde.kdeconnect.ui.PluginSettingsActivity
import org.kde.kdeconnect.ui.compose.components.addDeviceDisconnectedOverlay
import org.kde.kdeconnect_tp.R
import org.kde.kdeconnect_tp.databinding.ActivityMousepadBinding
import kotlin.math.abs
import kotlin.math.pow

class MousePadActivity :
    BaseActivity<ActivityMousepadBinding>(),
    GestureDetector.OnGestureListener,
    GestureDetector.OnDoubleTapListener,
    MousePadGestureDetector.OnGestureListener,
    SensorEventListener,
    SharedPreferences.OnSharedPreferenceChangeListener,
    OnApplyWindowInsetsListener {

    private lateinit var plugin: MousePadPlugin

    private var mPrevX: Float = 0f
    private var mPrevY: Float = 0f
    private var dragging: Boolean = false
    private var maybeDragging: Boolean = false
    private var accumulatedDragDistance2: Float = 0.0f
    private var mCurrentSensitivity: Float = 1.0f
    private var displayDpiMultiplier: Float = 1.0f
    private var mmPerPxX: Float = 25.4f / 240.0f
    private var mmPerPxY: Float = 25.4f / 240.0f

    private var scrollDirection: Int = 1
    private var scrollCoefficient: Double = 1.0
    private var allowGyro: Boolean = false
    private var gyroEnabled: Boolean = false
    private var doubleTapDragEnabled: Boolean = false
    private var gyroscopeSensitivity: Int = 100
    private var isScrolling: Boolean = false
    private var multiTouchActive: Boolean = false
    private var accumulatedDistanceX: Double = 0.0
    private var accumulatedDistanceY: Double = 0.0
    private var pendingShowKeyboard: Boolean = false
    private var keyboardShown: Boolean = false
    private var isScreenSharing: Boolean = false

    // Pinch-to-zoom tracking
    private var pinchStartDistance: Float = 0f
    private var pinchStartZoom: Float = 1.0f
    private var isPinching: Boolean = false
    private var currentZoom: Float = 1.0f
    private var autoSwitchMonitorsEnabled: Boolean = true
    private var pendingNewStreamDetails: Pair<String, Int>? = null

    // Host-reported cursor position (in stream logical coordinates)
    private var currentHostCursorX: Float = 0f
    private var currentHostCursorY: Float = 0f

    private lateinit var mDetector: GestureDetector
    private var mSensorManager: SensorManager? = null
    private lateinit var mMousePadGestureDetector: MousePadGestureDetector
    private lateinit var mPointerAccelerationProfile: PointerAccelerationProfile

    private val mouseDelta = PointerAccelerationProfile.MouseDelta()
    private lateinit var keyListenerView: KeyListenerView
    private var prefsApplied: Boolean = false

    // Keyboard toolbar state
    private var toolbarVisible: Boolean = false
    private var modifierCtrlActive: Boolean = false
    private var modifierShiftActive: Boolean = false
    private var modifierAltActive: Boolean = false
    private var modifierSuperActive: Boolean = false
    private var keyboardHapticEnabled: Boolean = false

    override val binding: ActivityMousepadBinding by lazy {
        ActivityMousepadBinding.inflate(layoutInflater)
    }

    private enum class ClickType {
        LEFT, RIGHT, MIDDLE, NONE;

        companion object {
            fun fromString(s: String?): ClickType = when (s) {
                "left" -> LEFT
                "right" -> RIGHT
                "middle" -> MIDDLE
                else -> NONE
            }
        }
    }

    private var singleTapAction: ClickType = ClickType.NONE
    private var doubleTapAction: ClickType = ClickType.NONE
    private var tripleTapAction: ClickType = ClickType.NONE

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(event: SensorEvent) {
        val values = event.values
        var x = -values[2] * 70 * (gyroscopeSensitivity / 100.0f)
        var y = -values[0] * 70 * (gyroscopeSensitivity / 100.0f)

        x = if (x in -0.25f..0.25f) 0f else x * (gyroscopeSensitivity / 100.0f)
        y = if (y in -0.25f..0.25f) 0f else y * (gyroscopeSensitivity / 100.0f)

        plugin.sendMouseDelta(x, y)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setSupportActionBar(binding.toolbarLayout.toolbar)
        requireNotNull(supportActionBar).setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowHomeEnabled(true)
        binding.mouseClickLeft.setOnClickListener { sendLeftClick() }
        binding.mouseClickMiddle.setOnClickListener { sendMiddleClick() }
        binding.mouseClickRight.setOnClickListener { sendRightClick() }

        plugin = KdeConnect.getInstance().getDevicePlugin<MousePadPlugin>(intent.getStringExtra(EXTRA_DEVICE_ID))
            ?: return finish()
        binding.root.addDeviceDisconnectedOverlay(plugin.device)
        supportActionBar?.subtitle = plugin.device.name

        val metrics = resources.displayMetrics
        val safeXdpi = if (metrics.xdpi > 10f) metrics.xdpi else metrics.densityDpi.toFloat()
        val safeYdpi = if (metrics.ydpi > 10f) metrics.ydpi else metrics.densityDpi.toFloat()
        displayDpiMultiplier = STANDARD_DPI / safeXdpi
        mmPerPxX = MM_PER_INCH / safeXdpi
        mmPerPxY = MM_PER_INCH / safeYdpi

        binding.screenDisplay.addOnLayoutChangeListener { _, left, top, right, bottom, oldL, oldT, oldR, oldB ->
            val w = right - left
            val h = bottom - top
            if (isScreenSharing && w > 0 && h > 0 && (w != oldR - oldL || h != oldB - oldT)) {
                plugin.sendScreenShareViewport(
                    w * mmPerPxX,
                    h * mmPerPxY,
                    w,
                    h
                )
            }
        }

        binding.screenDisplay.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                plugin.setRenderSurface(holder.surface)
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                plugin.setRenderSurface(null)
            }
        })

        plugin.setScreenShareCallbacks { active ->
            if (isFinishing || isDestroyed) return@setScreenShareCallbacks
            if (isScreenSharing != active) {
                setScreenSharingUiState(active)
            }
        }

        plugin.setScreenShareStreamDetailsCallbacks { host, port, cursorX, cursorY ->
            if (isFinishing || isDestroyed) return@setScreenShareStreamDetailsCallbacks
            switchToNewStream(host, port, cursorX, cursorY)
        }

        plugin.setScreenShareCursorPositionCallbacks { cursorX, cursorY ->
            if (isFinishing || isDestroyed) return@setScreenShareCursorPositionCallbacks
            // Update cursor position from host for accurate multiscreen tracking
            currentHostCursorX = cursorX
            currentHostCursorY = cursorY
        }

        window.decorView.isHapticFeedbackEnabled = true

        mDetector = GestureDetector(this, this)
        mMousePadGestureDetector = MousePadGestureDetector(this)
        mDetector.setOnDoubleTapListener(this)
        mSensorManager = getSystemService<SensorManager>()

        keyListenerView = binding.keyListener
        keyListenerView.setDeviceId(plugin.device.deviceId)
        ViewCompat.setOnApplyWindowInsetsListener(keyListenerView, this)

        setupKeyboardToolbar()

        plugin.preferences.registerOnSharedPreferenceChangeListener(this)
        applyPrefs()

        val decorView = window.decorView
        decorView.setOnSystemUiVisibilityChangeListener { visibility ->
            if ((visibility and View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {
                val fullscreenType = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                window.decorView.systemUiVisibility = fullscreenType
            }
        }
    }

    private fun getViewportMetrics(): Quadruple {
        val view = if (binding.screenDisplay.width > 0 && binding.screenDisplay.height > 0) {
            binding.screenDisplay
        } else {
            binding.root
        }
        val w = view.width.coerceAtLeast(1)
        val h = view.height.coerceAtLeast(1)
        return Quadruple(w * mmPerPxX, h * mmPerPxY, w, h)
    }

    private fun getFocusPoint(event: MotionEvent): Pair<Float, Float> {
        if (event.pointerCount == 1) {
            return Pair(event.x, event.y)
        }
        var sumX = 0f
        var sumY = 0f
        for (i in 0 until event.pointerCount) {
            sumX += event.getX(i)
            sumY += event.getY(i)
        }
        return Pair(sumX / event.pointerCount, sumY / event.pointerCount)
    }

    private fun getPointerDistance(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun applyZoom(newZoom: Float) {
        currentZoom = newZoom.coerceIn(0.25f, 5.0f)
        plugin.setZoomLevel(currentZoom)
    }

    private fun getStreamLogicalSize(): Pair<Float, Float> {
        val view = if (binding.screenDisplay.width > 0 && binding.screenDisplay.height > 0) {
            binding.screenDisplay
        } else {
            binding.root
        }
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        return Pair(w, h)
    }

    private data class Quadruple(val wMm: Float, val hMm: Float, val wPx: Int, val hPx: Int)

    private fun setScreenSharingUiState(active: Boolean) {
        isScreenSharing = active
        if (active) {
            binding.mousepadInfo.visibility = View.GONE
            binding.screenDisplay.visibility = View.VISIBLE
            // Show mouse buttons so user can click without needing the keyboard
            binding.mouseButtons.visibility = View.VISIBLE
        } else {
            binding.screenDisplay.visibility = View.GONE
            binding.mousepadInfo.visibility = View.VISIBLE
        }
        invalidateOptionsMenu()
    }

    private fun toggleScreenShare() {
        if (isScreenSharing) {
            setScreenSharingUiState(false)
            plugin.stopScreenShare()
        } else {
            setScreenSharingUiState(true)
            binding.screenDisplay.post {
                val (wMm, hMm, wPx, hPx) = getViewportMetrics()
                plugin.startScreenShare(wMm, hMm, wPx, hPx)
            }
        }
    }

    private fun switchToNewStream(host: String, port: Int, cursorX: Float = 0f, cursorY: Float = 0f) {
        if (host.isEmpty() || port == 0) return
        // Stop the old stream decoder (keeps Surface valid)
        plugin.stopStreamDecoder()
        // Update host cursor position for accurate multiscreen tracking
        if (cursorX >= 0f && cursorY >= 0f) {
            currentHostCursorX = cursorX
            currentHostCursorY = cursorY
        }
        // Connect directly to the pre-warmed stream
        binding.screenDisplay.post {
            val (_, _, wPx, hPx) = getViewportMetrics()
            plugin.startStreamFromDetails(host, port, wPx, hPx)
        }
    }

    override fun onResume() {
        applyPrefs()
        if (allowGyro && !gyroEnabled) {
            mSensorManager?.let {
                it.registerListener(this, it.getDefaultSensor(Sensor.TYPE_GYROSCOPE), SensorManager.SENSOR_DELAY_GAME)
            }
            gyroEnabled = true
        }
        invalidateOptionsMenu()
        super.onResume()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            // Always show the toolbar when the activity starts
            showKeyboardToolbar()
            if (pendingShowKeyboard) {
                showKeyboard()
                pendingShowKeyboard = false
            }
        }
    }

    override fun onPause() {
        if (gyroEnabled) {
            mSensorManager?.unregisterListener(this)
            gyroEnabled = false
        }
        super.onPause()
    }

    override fun onStop() {
        if (gyroEnabled) {
            mSensorManager?.unregisterListener(this)
            gyroEnabled = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (::plugin.isInitialized) {
            plugin.clearScreenShareCallbacks()
            if (isScreenSharing) {
                plugin.stopScreenShare()
                isScreenSharing = false
            }
            plugin.preferences.unregisterOnSharedPreferenceChangeListener(this)
        }
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (!::plugin.isInitialized) return false

        menuInflater.inflate(R.menu.menu_mousepad, menu)

        val mouseButtonsEnabled = plugin.preferences.getBoolean(
            getString(R.string.mousepad_mouse_buttons_enabled_pref), true
        )
        menu.findItem(R.id.menu_right_click).isVisible = !mouseButtonsEnabled
        menu.findItem(R.id.menu_middle_click).isVisible = !mouseButtonsEnabled

        menu.add(Menu.NONE, MENU_ID_SCREEN_SHARE, Menu.NONE, R.string.screen_share)
            .setIcon(R.drawable.screen_share_24px)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)

        menu.add(Menu.NONE, MENU_ID_SWITCH_SCREEN, Menu.NONE, R.string.switch_screen)
            .setVisible(isScreenSharing)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)

        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            MENU_ID_SCREEN_SHARE -> {
                toggleScreenShare()
                true
            }
            MENU_ID_SWITCH_SCREEN -> {
                val (wMm, hMm, wPx, hPx) = getViewportMetrics()
                plugin.switchScreen(wMm, hMm, wPx, hPx)
                true
            }
            R.id.menu_right_click -> {
                sendRightClick()
                true
            }
            R.id.menu_middle_click -> {
                sendMiddleClick()
                true
            }
            R.id.menu_open_mousepad_settings -> {
                val intent = PluginSettingsActivity.createIntent(
                    this, plugin.device.deviceId, MousePadPlugin::class.java.simpleName
                )
                startActivity(intent)
                true
            }
            R.id.menu_show_keyboard -> {
                if (plugin.isKeyboardEnabled) toggleKeyboard()
                else Toast.makeText(this, R.string.mousepad_keyboard_input_not_supported, Toast.LENGTH_SHORT).show()
                true
            }
            R.id.menu_open_compose_send -> {
                if (plugin.isKeyboardEnabled) showCompose()
                else Toast.makeText(this, R.string.mousepad_keyboard_input_not_supported, Toast.LENGTH_SHORT).show()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val actionType = event.actionMasked

        // Handle pinch-to-zoom when screen sharing is active
        // Distinguish between pinch (distance changing) and two-finger drag (scroll)
        // by checking if the distance change exceeds a threshold
        if (isScreenSharing && event.pointerCount >= 2) {
            val distanceThreshold = 15f // minimum distance change to be considered a pinch
            when (actionType) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // Start of pinch gesture - record initial distance and zoom
                    if (!isPinching) {
                        pinchStartDistance = getPointerDistance(event)
                        pinchStartZoom = currentZoom
                        isPinching = true
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isPinching) {
                        val currentDistance = getPointerDistance(event)
                        if (pinchStartDistance > 0) {
                            val distanceChange = kotlin.math.abs(currentDistance - pinchStartDistance)
                            // Only treat as pinch if distance changed significantly
                            if (distanceChange > distanceThreshold) {
                                val zoomFactor = currentDistance / pinchStartDistance
                                val newZoom = (pinchStartZoom * zoomFactor).coerceIn(0.25f, 5.0f)
                                applyZoom(newZoom)
                                return true
                            }
                            // Distance didn't change enough - reset to let gesture detector handle as scroll
                            pinchStartDistance = currentDistance
                            pinchStartZoom = currentZoom
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isPinching) {
                        isPinching = false
                        pinchStartDistance = 0f
                    }
                }
            }
        }

        when (actionType) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) multiTouchActive = true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remainingIdx = if (event.actionIndex == 0) 1 else 0
                if (remainingIdx < event.pointerCount) {
                    mPrevX = event.getX(remainingIdx)
                    mPrevY = event.getY(remainingIdx)
                }
            }
        }

        if (mMousePadGestureDetector.onTouchEvent(event)) {
            return true
        }
        if (mDetector.onTouchEvent(event)) {
            return true
        }

        if (isScrolling || multiTouchActive) {
            if (actionType == MotionEvent.ACTION_UP || actionType == MotionEvent.ACTION_CANCEL) {
                isScrolling = false
                multiTouchActive = false
            }
            return true
        }

        when (actionType) {
            MotionEvent.ACTION_DOWN -> {
                mPrevX = event.x
                mPrevY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1) return true

                val mCurrentX = event.x
                val mCurrentY = event.y
                val rawDxPx = mCurrentX - mPrevX
                val rawDyPx = mCurrentY - mPrevY

                if (maybeDragging) {
                    val deltaX = rawDxPx * displayDpiMultiplier * mCurrentSensitivity
                    val deltaY = rawDyPx * displayDpiMultiplier * mCurrentSensitivity
                    accumulatedDragDistance2 += deltaX * deltaX + deltaY * deltaY
                    if (accumulatedDragDistance2 >= MIN_DRAGGING_DISTANCE_SQUARED) {
                        maybeDragging = false
                        dragging = true
                        accumulatedDragDistance2 = 0.0f
                        plugin.sendSingleHold()
                    }
                } else if (isScreenSharing) {
                    plugin.sendMouseDeltaMm(
                        rawDxPx * mmPerPxX * mCurrentSensitivity,
                        rawDyPx * mmPerPxY * mCurrentSensitivity
                    )
                    // Track cursor position for multiscreen auto-switching
                    if (autoSwitchMonitorsEnabled) {
                        val streamSize = getStreamLogicalSize()
                        // Use host-reported cursor position for accurate boundary detection
                        // The host tracks the actual cursor in stream logical coordinates
                        plugin.setCursorPosition(
                            currentHostCursorX,
                            currentHostCursorY,
                            streamSize.first,
                            streamSize.second
                        )
                    }
                } else {
                    val deltaX = rawDxPx * displayDpiMultiplier * mCurrentSensitivity
                    val deltaY = rawDyPx * displayDpiMultiplier * mCurrentSensitivity
                    mPointerAccelerationProfile.touchMoved(deltaX, deltaY, event.eventTime)
                    mPointerAccelerationProfile.commitAcceleratedMouseDelta(mouseDelta)
                    plugin.sendMouseDelta(mouseDelta.x, mouseDelta.y)
                }

                mPrevX = mCurrentX
                mPrevY = mCurrentY
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (doubleTapDragEnabled && maybeDragging) {
                    maybeDragging = false
                    accumulatedDragDistance2 = 0.0f
                    plugin.sendDoubleClick()
                }
            }
        }
        return true
    }

    override fun onDown(e: MotionEvent): Boolean = false
    override fun onShowPress(e: MotionEvent) {}
    override fun onSingleTapUp(e: MotionEvent): Boolean = false

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_SCROLL) {
            val distanceY = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val distanceX = e.getAxisValue(MotionEvent.AXIS_HSCROLL)

            accumulatedDistanceX += distanceX
            accumulatedDistanceY += distanceY

            if (abs(accumulatedDistanceX) > MIN_DISTANCE_TO_SEND_SCROLL ||
                abs(accumulatedDistanceY) > MIN_DISTANCE_TO_SEND_SCROLL
            ) {
                sendScroll(accumulatedDistanceX, accumulatedDistanceY)
                accumulatedDistanceX = 0.0
                accumulatedDistanceY = 0.0
            }
        }
        return super.onGenericMotionEvent(e)
    }

    override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
        if (e2.pointerCount <= 1) return false

        isScrolling = true

        var filteredDistanceX = distanceX
        var filteredDistanceY = distanceY

        val absX = abs(filteredDistanceX)
        val absY = abs(filteredDistanceY)

        if (absX < absY * DIRECTION_LOCK_RATIO) {
            filteredDistanceX = 0f
        } else if (absY < absX * DIRECTION_LOCK_RATIO) {
            filteredDistanceY = 0f
        }

        accumulatedDistanceX += filteredDistanceX * scrollCoefficient
        accumulatedDistanceY += filteredDistanceY * scrollCoefficient

        if (abs(accumulatedDistanceX) > MIN_DISTANCE_TO_SEND_SCROLL ||
            abs(accumulatedDistanceY) > MIN_DISTANCE_TO_SEND_SCROLL
        ) {
            sendScroll(-scrollDirection * accumulatedDistanceX, scrollDirection * accumulatedDistanceY)
            accumulatedDistanceX = 0.0
            accumulatedDistanceY = 0.0
        }

        return true
    }

    override fun onLongPress(e: MotionEvent) {
        if (!doubleTapDragEnabled && !dragging) {
            window.decorView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            plugin.sendSingleHold()
            dragging = true
        }
    }

    override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean = false

    override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
        when (singleTapAction) {
            ClickType.LEFT -> sendLeftClick()
            ClickType.RIGHT -> sendRightClick()
            ClickType.MIDDLE -> sendMiddleClick()
            ClickType.NONE -> {}
        }
        return true
    }

    override fun onDoubleTap(e: MotionEvent): Boolean {
        if (!dragging) {
            if (doubleTapDragEnabled) {
                maybeDragging = true
            } else {
                plugin.sendDoubleClick()
            }
        }
        return true
    }

    override fun onDoubleTapEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP && maybeDragging) {
            return false
        }
        return true
    }

    override fun onTripleFingerTap(ev: MotionEvent): Boolean {
        when (tripleTapAction) {
            ClickType.LEFT -> sendLeftClick()
            ClickType.RIGHT -> sendRightClick()
            ClickType.MIDDLE -> sendMiddleClick()
            ClickType.NONE -> {}
        }
        return true
    }

    override fun onDoubleFingerTap(ev: MotionEvent): Boolean {
        when (doubleTapAction) {
            ClickType.LEFT -> sendLeftClick()
            ClickType.RIGHT -> sendRightClick()
            ClickType.MIDDLE -> sendMiddleClick()
            ClickType.NONE -> {}
        }
        return true
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        prefsApplied = false
    }

    override fun onApplyWindowInsets(v: View, insets: WindowInsetsCompat): WindowInsetsCompat {
        val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
        keyboardShown = imeInsets.bottom != 0 || imeInsets.top != 0 ||
                imeInsets.left != 0 || imeInsets.right != 0
        return ViewCompat.onApplyWindowInsets(v, insets)
    }

    private fun sendLeftClick() {
        if (dragging) {
            plugin.sendSingleRelease()
            dragging = false
        } else {
            plugin.sendLeftClick()
        }
    }

    private fun sendMiddleClick() = plugin.sendMiddleClick()
    private fun sendRightClick() = plugin.sendRightClick()
    private fun sendScroll(x: Double, y: Double) = plugin.sendScroll(x, y)

    private fun toggleKeyboard() {
        if (keyboardShown) hideKeyboard() else showKeyboard()
    }

    private fun hideKeyboard() {
        val imm = getSystemService<InputMethodManager>()
        if (::keyListenerView.isInitialized) {
            imm?.hideSoftInputFromWindow(keyListenerView.windowToken, 0)
        }
        hideKeyboardToolbar()
    }

    private fun showKeyboard() {
        val imm = getSystemService<InputMethodManager>()
        if (::keyListenerView.isInitialized) {
            keyListenerView.requestFocus()
            imm?.showSoftInput(keyListenerView, 0)
        }
        showKeyboardToolbar()
    }

    private fun showCompose() {
        val intent = Intent(this, ComposeSendActivity::class.java)
        intent.putExtra(ComposeSendActivity.EXTRA_DEVICE_ID, plugin.device.deviceId)
        startActivity(intent)
    }

    private fun setupKeyboardToolbar() {

        // Modifier buttons (toggle behavior)
        binding.keyboardToolbarLayout.keyboardModifierCtrl.setOnClickListener { view ->
            if (keyboardHapticEnabled) view.performHapticFeedback()
            toggleModifier("ctrl", ModifierType.CTRL)
        }
        binding.keyboardToolbarLayout.keyboardModifierShift.setOnClickListener { view ->
            if (keyboardHapticEnabled) view.performHapticFeedback()
            toggleModifier("shift", ModifierType.SHIFT)
        }
        binding.keyboardToolbarLayout.keyboardModifierAlt.setOnClickListener { view ->
            if (keyboardHapticEnabled) view.performHapticFeedback()
            toggleModifier("alt", ModifierType.ALT)
        }
        binding.keyboardToolbarLayout.keyboardModifierSuper.setOnClickListener { view ->
            if (keyboardHapticEnabled) view.performHapticFeedback()
            toggleModifier("super", ModifierType.SUPER)
        }

        // Navigation buttons (momentary press/release)
        val navButtons = mapOf(
            binding.keyboardToolbarLayout.keyboardKeyEscape to KeyEvent.KEYCODE_ESCAPE,
            binding.keyboardToolbarLayout.keyboardKeyBackspace to KeyEvent.KEYCODE_DEL,
            binding.keyboardToolbarLayout.keyboardKeyTab to KeyEvent.KEYCODE_TAB,
            binding.keyboardToolbarLayout.keyboardKeyEnter to KeyEvent.KEYCODE_ENTER,
            binding.keyboardToolbarLayout.keyboardKeyPageup to KeyEvent.KEYCODE_PAGE_UP,
            binding.keyboardToolbarLayout.keyboardKeyHome to KeyEvent.KEYCODE_MOVE_HOME,
            binding.keyboardToolbarLayout.keyboardKeyPagedown to KeyEvent.KEYCODE_PAGE_DOWN,
            binding.keyboardToolbarLayout.keyboardKeyEnd to KeyEvent.KEYCODE_MOVE_END,
            binding.keyboardToolbarLayout.keyboardKeyUp to KeyEvent.KEYCODE_DPAD_UP,
            binding.keyboardToolbarLayout.keyboardKeyLeft to KeyEvent.KEYCODE_DPAD_LEFT,
            binding.keyboardToolbarLayout.keyboardKeyDown to KeyEvent.KEYCODE_DPAD_DOWN,
            binding.keyboardToolbarLayout.keyboardKeyRight to KeyEvent.KEYCODE_DPAD_RIGHT,
            binding.keyboardToolbarLayout.keyboardKeyF1 to KeyEvent.KEYCODE_F1,
            binding.keyboardToolbarLayout.keyboardKeyF2 to KeyEvent.KEYCODE_F2,
            binding.keyboardToolbarLayout.keyboardKeyF3 to KeyEvent.KEYCODE_F3,
            binding.keyboardToolbarLayout.keyboardKeyF4 to KeyEvent.KEYCODE_F4,
            binding.keyboardToolbarLayout.keyboardKeyF5 to KeyEvent.KEYCODE_F5,
            binding.keyboardToolbarLayout.keyboardKeyF6 to KeyEvent.KEYCODE_F6,
            binding.keyboardToolbarLayout.keyboardKeyF7 to KeyEvent.KEYCODE_F7,
            binding.keyboardToolbarLayout.keyboardKeyF8 to KeyEvent.KEYCODE_F8,
            binding.keyboardToolbarLayout.keyboardKeyF9 to KeyEvent.KEYCODE_F9,
            binding.keyboardToolbarLayout.keyboardKeyF10 to KeyEvent.KEYCODE_F10,
            binding.keyboardToolbarLayout.keyboardKeyF11 to KeyEvent.KEYCODE_F11,
            binding.keyboardToolbarLayout.keyboardKeyF12 to KeyEvent.KEYCODE_F12,
        )

        val tapTimeout = ViewConfiguration.getTapTimeout().toLong()

        for ((button, keyCode) in navButtons) {
            var isPressed = false
            var pendingPress: Runnable? = null

            button.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val runnable = Runnable {
                            isPressed = true
                            if (keyboardHapticEnabled) view.performHapticFeedback()
                            plugin.sendNavigationKey(keyCode, true)
                        }
                        pendingPress = runnable
                        view.postDelayed(runnable, tapTimeout)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        pendingPress?.let { view.removeCallbacks(it) }
                        pendingPress = null
                        if (isPressed) {
                            plugin.sendNavigationKey(keyCode, false)
                            isPressed = false
                        } else {
                            // Quick tap before timeout: send full press + release
                            if (keyboardHapticEnabled) view.performHapticFeedback()
                            plugin.sendNavigationKey(keyCode, true)
                            plugin.sendNavigationKey(keyCode, false)
                        }
                        view.performClick()
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        // Scroll intercepted by HorizontalScrollView
                        pendingPress?.let { view.removeCallbacks(it) }
                        pendingPress = null
                        if (isPressed) {
                            plugin.sendNavigationKey(keyCode, false)
                            isPressed = false
                        }
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private enum class ModifierType {
        CTRL, SHIFT, ALT, SUPER
    }

    private fun toggleModifier(modifier: String, type: ModifierType) {
        val isActive = when (type) {
            ModifierType.CTRL -> modifierCtrlActive
            ModifierType.SHIFT -> modifierShiftActive
            ModifierType.ALT -> modifierAltActive
            ModifierType.SUPER -> modifierSuperActive
        }

        if (isActive) {
            // Release modifier
            plugin.sendModifierRelease(modifier)
            when (type) {
                ModifierType.CTRL -> modifierCtrlActive = false
                ModifierType.SHIFT -> modifierShiftActive = false
                ModifierType.ALT -> modifierAltActive = false
                ModifierType.SUPER -> modifierSuperActive = false
            }
            updateModifierButtonAppearance(modifier, false)
        } else {
            // Press modifier
            plugin.sendModifierPress(modifier)
            when (type) {
                ModifierType.CTRL -> modifierCtrlActive = true
                ModifierType.SHIFT -> modifierShiftActive = true
                ModifierType.ALT -> modifierAltActive = true
                ModifierType.SUPER -> modifierSuperActive = true
            }
            updateModifierButtonAppearance(modifier, true)
        }
    }

    private fun android.view.View.performHapticFeedback() {
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
    }

    private fun updateModifierButtonAppearance(modifier: String, active: Boolean) {
        val button = when (modifier) {
            "ctrl" -> binding.keyboardToolbarLayout.keyboardModifierCtrl
            "shift" -> binding.keyboardToolbarLayout.keyboardModifierShift
            "alt" -> binding.keyboardToolbarLayout.keyboardModifierAlt
            "super" -> binding.keyboardToolbarLayout.keyboardModifierSuper
            else -> return
        }
        button.isActivated = active
    }

    private fun showKeyboardToolbar() {
        val toolbar = binding.keyboardToolbarLayout.keyboardToolbar ?: return
        toolbar.visibility = View.VISIBLE
        toolbar.startAnimation(AnimationUtils.loadAnimation(this, R.anim.slide_in_up))
        toolbarVisible = true
    }

    private fun hideKeyboardToolbar() {
        val toolbar = binding.keyboardToolbarLayout.keyboardToolbar ?: return
        // Reset all modifier states when hiding toolbar
        if (modifierCtrlActive) {
            plugin.sendModifierRelease("ctrl")
            modifierCtrlActive = false
            updateModifierButtonAppearance("ctrl", false)
        }
        if (modifierShiftActive) {
            plugin.sendModifierRelease("shift")
            modifierShiftActive = false
            updateModifierButtonAppearance("shift", false)
        }
        if (modifierAltActive) {
            plugin.sendModifierRelease("alt")
            modifierAltActive = false
            updateModifierButtonAppearance("alt", false)
        }
        if (modifierSuperActive) {
            plugin.sendModifierRelease("super")
            modifierSuperActive = false
            updateModifierButtonAppearance("super", false)
        }
        val slideOut = AnimationUtils.loadAnimation(this, R.anim.slide_out_down)
        slideOut.setAnimationListener(object : android.view.animation.Animation.AnimationListener {
            override fun onAnimationStart(animation: android.view.animation.Animation?) {}
            override fun onAnimationEnd(animation: android.view.animation.Animation?) {
                toolbar.visibility = View.GONE
            }
            override fun onAnimationRepeat(animation: android.view.animation.Animation?) {}
        })
        toolbar.startAnimation(slideOut)
        toolbarVisible = false
    }

    private fun applyPrefs() {
        if (prefsApplied) return
        val p = plugin.preferences

        keyboardHapticEnabled = p.getBoolean(getString(R.string.pref_mousepad_keyboard_haptic), false)

        val reverseScroll = p.getBoolean(getString(R.string.mousepad_scroll_direction), false)
        scrollDirection = if (reverseScroll) -1 else 1

        var scrollSensitivity = p.getInt(getString(R.string.mousepad_scroll_sensitivity), 100)
        if (scrollSensitivity == 0) scrollSensitivity = 1
        scrollCoefficient = (scrollSensitivity / 100f).toDouble().pow(1.5)

        allowGyro = isGyroSensorAvailable() && p.getBoolean(getString(R.string.gyro_mouse_enabled), false)
        if (allowGyro) {
            gyroscopeSensitivity = p.getInt(getString(R.string.gyro_mouse_sensitivity), 100)
        }

        val singleTapSetting = p.getString(
            getString(R.string.mousepad_single_tap_key),
            getString(R.string.mousepad_default_single),
        )
        val doubleTapSetting = p.getString(
            getString(R.string.mousepad_double_tap_key),
            getString(R.string.mousepad_default_double),
        )
        val tripleTapSetting = p.getString(
            getString(R.string.mousepad_triple_tap_key),
            getString(R.string.mousepad_default_triple),
        )
        val sensitivitySetting = p.getString(
            getString(R.string.mousepad_sensitivity_key),
            getString(R.string.mousepad_default_sensitivity),
        )
        val accelerationProfileName = p.getString(
            getString(R.string.mousepad_acceleration_profile_key),
            getString(R.string.mousepad_default_acceleration_profile),
        ) ?: getString(R.string.mousepad_default_acceleration_profile)

        mPointerAccelerationProfile = PointerAccelerationProfileFactory.getProfileWithName(accelerationProfileName)

        singleTapAction = ClickType.fromString(singleTapSetting)
        doubleTapAction = ClickType.fromString(doubleTapSetting)
        tripleTapAction = ClickType.fromString(tripleTapSetting)

        mCurrentSensitivity = when (sensitivitySetting) {
            "slowest" -> 0.2f
            "aboveSlowest" -> 0.5f
            "default" -> 1.0f
            "aboveDefault" -> 1.5f
            "fastest" -> 2.0f
            else -> 1.0f
        }

        if (p.getBoolean("pref_mousepad_show_keyboard", true)) {
            if (hasWindowFocus()) showKeyboard() else pendingShowKeyboard = true
        } else {
            hideKeyboard()
        }

        binding.mouseButtons.visibility = if (
            p.getBoolean(getString(R.string.mousepad_mouse_buttons_enabled_pref), true)
        ) View.VISIBLE else View.GONE

        doubleTapDragEnabled = p.getBoolean(getString(R.string.mousepad_doubletap_drag_enabled_pref), true)
        binding.mousepadInfo.setText(
            if (doubleTapDragEnabled) R.string.mousepad_info_double_tap
            else R.string.mousepad_info
        )

        // Read multiscreen auto-switch preference
        autoSwitchMonitorsEnabled = p.getBoolean(
            getString(R.string.mousepad_auto_switch_monitors_key),
            true
        )
        plugin.setAutoSwitchMonitors(autoSwitchMonitorsEnabled)

        prefsApplied = true
    }

    private fun isGyroSensorAvailable(): Boolean {
        return mSensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
    }

    override fun onSupportNavigateUp(): Boolean {
        hideKeyboard()
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    companion object {
        const val EXTRA_DEVICE_ID = "deviceId"

        private const val MENU_ID_SCREEN_SHARE = 1001
        private const val MENU_ID_SWITCH_SCREEN = 1002

        private const val MM_PER_INCH = 25.4f
        private const val MIN_DISTANCE_TO_SEND_SCROLL = 2.5f
        private const val DIRECTION_LOCK_RATIO = 0.5f
        private const val STANDARD_DPI = 240.0f
        private const val MIN_DRAGGING_DISTANCE_SQUARED = 25.0f
    }
}