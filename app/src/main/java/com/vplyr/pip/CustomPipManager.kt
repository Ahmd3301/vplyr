package com.vplyr.pip

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.*
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.media3.common.C
import androidx.media3.common.Player
import com.vplyr.BuildConfig
import com.vplyr.MainActivity
import com.vplyr.R
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class CustomPipManager private constructor(private val context: Context) {

    companion object {
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: CustomPipManager? = null

        fun getInstance(context: Context): CustomPipManager {
            return instance ?: synchronized(this) {
                instance ?: CustomPipManager(context.applicationContext).also { instance = it }
            }
        }

        private const val TAG = "CustomPip"
        private const val CONTROLS_AUTO_HIDE_MS = 5000L
        private const val CONTROLS_FADE_MS = 200L
        private const val SCRIM_COLOR = 0x4C000000
        private const val BOTTOM_EXTRA_DP = 0
    }

    private val windowManager: WindowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs: SharedPreferences =
        context.getSharedPreferences("vplyr_pip_prefs", Context.MODE_PRIVATE)

    private var player: Player? = null
    private var parentActivity: Activity? = null
    private var pipPlayerListener: Player.Listener? = null

    // Views
    private var windowView: ViewGroup? = null
    private var scaleDetector: ScaleGestureDetector? = null
    private var gestureDetector: GestureDetector? = null
    private var contentFrame: FrameLayout? = null
    private var textureView: TextureView? = null
    private var controlsView: FrameLayout? = null
    private var forwardOverlayView: View? = null
    private var progressView: VideoProgressView? = null
    private var spinnerView: PipSpinnerView? = null

    private var playPauseButton: ImageView? = null
    private var closeButton: ImageView? = null
    private var expandButton: ImageView? = null

    private val videoForwardDrawable = VideoForwardDrawable(context)

    private val windowLayoutParams = WindowManager.LayoutParams()
    private var isWindowAdded = false
    private var isControlsVisible = true

    // Dimensions
    private var pipWidth = 0
    private var pipHeight = 0
    private var pipX = 0f
    private var pipY = 0f
    private var suggestedWidth = 0
    private var suggestedHeight = 0
    private var scaleFactor = 1.0f
    private var maxScaleFactor = 1f

    // Insets
    private var cachedInsets: PipGeometry.Insets? = null
    private var cachedOrientation = 0

    // Surface
    private var savedSurfaceTexture: SurfaceTexture? = null

    // Touch state
    private var startPipX = 0f
    private var startPipY = 0f
    private var isScrolling = false
    private var isScrollDisallowed = false
    private var isDismissing = false
    private var consumingChild: View? = null

    // Springs
    private var pipXSpring: SpringAnimation? = null
    private var pipYSpring: SpringAnimation? = null

    private val pipXProperty = object : FloatPropertyCompat<CustomPipManager>("pipX") {
        override fun getValue(obj: CustomPipManager): Float = obj.pipX
        override fun setValue(obj: CustomPipManager, value: Float) {
            obj.pipX = value
            obj.windowLayoutParams.x = value.roundToInt()
            obj.updateWindowLayout()
        }
    }
    private val pipYProperty = object : FloatPropertyCompat<CustomPipManager>("pipY") {
        override fun getValue(obj: CustomPipManager): Float = obj.pipY
        override fun setValue(obj: CustomPipManager, value: Float) {
            obj.pipY = value
            obj.windowLayoutParams.y = value.roundToInt()
            obj.updateWindowLayout()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable { if (isPausedState()) return@Runnable; setControlsVisible(false, animated = true) }
    private val spinnerHideRunnable = Runnable { updateSpinnerVisibility() }

    private val progressUpdater = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && isWindowAdded) {
                updateProgressNow()
                updatePlayPauseState()
                mainHandler.postDelayed(this, if (p.isPlaying) 300L else 1000L)
            }
        }
    }

    private var configCallback: ComponentCallbacks? = null

    val isShowingPip: Boolean get() = isWindowAdded

    private fun isPausedState(): Boolean {
        val p = player ?: return true
        return !p.playWhenReady || p.playbackState == Player.STATE_ENDED
    }

    // ---------- Insets ----------
    private fun getInsets(): PipGeometry.Insets {
        val orient = context.resources.configuration.orientation
        if (cachedInsets != null && cachedOrientation == orient) return cachedInsets!!
        val inset = computeInsets()
        cachedInsets = inset
        cachedOrientation = orient
        return inset
    }

    private fun computeInsets(): PipGeometry.Insets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val insets = wm.currentWindowMetrics.windowInsets
                val sb = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars())
                val dc = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout())
                val nb = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                val mg = insets.getInsetsIgnoringVisibility(WindowInsets.Type.mandatorySystemGestures())
                return PipGeometry.Insets(
                    left = max(sb.left, dc.left),
                    top = sb.top,
                    right = max(sb.right, dc.right),
                    bottom = max(nb.bottom, mg.bottom) + BOTTOM_EXTRA_DP
                )
            }
        }
        // Pre-30 fallback
        fun resId(name: String): Int = context.resources.getIdentifier(name, "dimen", "android")
        val statusH = resId("status_bar_height").let { if (it > 0) context.resources.getDimensionPixelSize(it) else 0 }
        val navMode = resId("config_navBarInteractionMode").let { if (it > 0) context.resources.getInteger(it) else 0 }
        val navH = if (navMode != 2) {
            resId("navigation_bar_height").let { if (it > 0) context.resources.getDimensionPixelSize(it) else 0 }
        } else 0
        return PipGeometry.Insets(0, statusH, 0, navH + BOTTOM_EXTRA_DP)
    }

    private fun getScreenWidth(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.width()
        } else {
            @Suppress("DEPRECATION")
            val m = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(m)
            m.widthPixels
        }
    }

    private fun getScreenHeight(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val m = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(m)
            m.heightPixels
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics)

    private fun dp(v: Int): Int = dp(v.toFloat()).toInt()

    // ---------- Show / Dismiss ----------
    fun showPip(activity: Activity, activePlayer: Player) {
        if (!PipEnvironment.canDrawOverlays(activity)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    activity.startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${activity.packageName}"))
                            .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    )
                } catch (_: Throwable) {}
            }
            return
        }

        this.parentActivity = activity
        this.player = activePlayer
        cachedInsets = null
        isDismissing = false

        if (isWindowAdded) dismissPip(finishPlayback = false)

        isControlsVisible = true

        calculateDimensions()
        buildViews()
        setupWindowParams()

        controlsView?.alpha = 1f
        controlsView?.visibility = View.VISIBLE

        // Refresh rate before addView
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) context.display else @Suppress("DEPRECATION") windowManager.defaultDisplay
                val currentMode = display?.mode
                val modes = display?.supportedModes ?: emptyArray()
                val best = modes.filter { it.physicalWidth == currentMode?.physicalWidth && it.physicalHeight == currentMode?.physicalHeight }
                    .maxByOrNull { it.refreshRate }
                if (best != null) {
                    windowLayoutParams.preferredDisplayModeId = best.modeId
                    windowLayoutParams.preferredRefreshRate = best.refreshRate
                }
            } catch (_: Exception) {}
        }

        try {
            windowManager.addView(windowView, windowLayoutParams)
            isWindowAdded = true
        } catch (e: Exception) {
            isWindowAdded = false
            return
        }

        // Origin log (once)
        windowView?.post {
            val loc = IntArray(2)
            windowView?.getLocationOnScreen(loc)
            Log.d(TAG, "origin: params.y=${windowLayoutParams.y} loc[1]=${loc[1]} insets=${getInsets()}")
        }

        configCallback = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                cachedInsets = null
                recomputeAndSnap()
            }
            override fun onLowMemory() {}
        }
        context.registerComponentCallbacks(configCallback)

        // Springs created once
        createSprings()

        // Player listener
        pipPlayerListener?.let { player?.removeListener(it) }
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (isPausedState()) {
                    setControlsVisible(true, animated = true)
                    mainHandler.removeCallbacks(hideControlsRunnable)
                } else if (isControlsVisible) {
                    scheduleControlsHide()
                }
                updatePlayPauseState()
                updateSpinnerVisibility()
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (isPausedState()) {
                    setControlsVisible(true, animated = true)
                    mainHandler.removeCallbacks(hideControlsRunnable)
                } else if (isControlsVisible) {
                    scheduleControlsHide()
                }
                updatePlayPauseState()
                updateSpinnerVisibility()
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPausedState()) {
                    setControlsVisible(true, animated = true)
                    mainHandler.removeCallbacks(hideControlsRunnable)
                } else if (isControlsVisible) {
                    scheduleControlsHide()
                }
                updatePlayPauseState()
                updateSpinnerVisibility()
            }
        }
        pipPlayerListener = listener
        player?.addListener(listener)

        // Sync controls/spinner with the player's current state right away:
        // entering PiP while already playing fires no state-change event,
        // so without this the spinner kept its initial visibility.
        updatePlayPauseState()
        updateSpinnerVisibility()
        updateProgressNow()
        windowView?.post { updateProgressNow() }

        mainHandler.post(progressUpdater)
        scheduleControlsHide()
    }

    private fun calculateDimensions() {
        val screenW = getScreenWidth()
        val screenH = getScreenHeight()
        val insets = getInsets()

        val p = player
        val vw = p?.videoSize?.width ?: 0
        val vh = p?.videoSize?.height ?: 0
        val r = if (vw > 0 && vh > 0) (vh.toFloat() / vw.toFloat()).coerceIn(0.42f, 1.8f) else (9f / 16f)

        suggestedWidth = (min(screenW, screenH) * (if (r >= 1f) 0.35f else 0.6f)).toInt()
        suggestedHeight = (suggestedWidth * r).toInt()

        maxScaleFactor = PipGeometry.maxScale(screenW, screenH, insets, suggestedWidth, suggestedHeight, dp(16).toInt(), dp(2).toInt())

        val savedScale = prefs.getFloat("pip_scale", 1.0f).coerceIn(PipGeometry.MIN_SCALE, maxScaleFactor)
        scaleFactor = savedScale
        pipWidth = (suggestedWidth * scaleFactor).roundToInt()
        pipHeight = (suggestedHeight * scaleFactor).roundToInt()

        val usable = PipGeometry.usableRect(screenW, screenH, insets, dp(16).toInt(), dp(2).toInt())
        val savedX = prefs.getFloat("pip_x", -1f)
        val savedY = prefs.getFloat("pip_y", -1f)
        pipX = if (savedX >= 0) PipGeometry.snapX(savedX, pipWidth, screenW, dp(16).toInt(), dp(2).toInt()) else (usable.right - pipWidth).toFloat()
        pipY = if (savedY >= 0) PipGeometry.clampY(savedY, pipHeight, screenH, insets, dp(16).toInt(), dp(2).toInt()) else usable.top.toFloat()
    }

    private fun setupWindowParams() {
        windowLayoutParams.token = null
        windowLayoutParams.gravity = Gravity.TOP or Gravity.START
        windowLayoutParams.format = PixelFormat.TRANSLUCENT

        windowLayoutParams.type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        windowLayoutParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        windowLayoutParams.width = pipWidth
        windowLayoutParams.height = pipHeight
        windowLayoutParams.x = pipX.roundToInt()
        windowLayoutParams.y = pipY.roundToInt()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildViews() {
        windowView = object : ViewGroup(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
                contentFrame?.measure(
                    MeasureSpec.makeMeasureSpec(pipWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(pipHeight, MeasureSpec.EXACTLY)
                )
            }
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                contentFrame?.layout(0, 0, pipWidth, pipHeight)
            }
            override fun draw(canvas: Canvas) {
                val cf = contentFrame
                if (cf != null && cf.width > 0 && cf.height > 0) {
                    canvas.save()
                    canvas.scale(pipWidth / cf.width.toFloat(), pipHeight / cf.height.toFloat())
                    super.draw(canvas)
                    canvas.restore()
                } else {
                    super.draw(canvas)
                }
            }
        }

        contentFrame = object : FrameLayout(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (isDismissing) return false
                val action = ev.actionMasked
                val ending = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_UP

                consumingChild?.let { child ->
                    val ce = MotionEvent.obtain(ev)
                    ce.offsetLocation(-child.x, -child.y)
                    val consumed = child.dispatchTouchEvent(ce)
                    ce.recycle()
                    if (ending) consumingChild = null
                    if (consumed) return true
                }

                val temp = MotionEvent.obtain(ev)
                temp.offsetLocation(ev.rawX - ev.x, ev.rawY - ev.y)
                val s = scaleDetector!!.onTouchEvent(temp)
                temp.recycle()

                val d = if (!scaleDetector!!.isInProgress) gestureDetector!!.onTouchEvent(ev) else false

                if (ending) {
                    isScrolling = false
                    isScrollDisallowed = false
                    if (!pipXSpring!!.isRunning) {
                        pipXSpring!!.setStartValue(pipX)
                        pipXSpring!!.spring.finalPosition = PipGeometry.snapX(pipX, pipWidth, getScreenWidth(), dp(16).toInt(), dp(2).toInt())
                        pipXSpring!!.start()
                    }
                    if (!pipYSpring!!.isRunning) {
                        pipYSpring!!.setStartValue(pipY)
                        pipYSpring!!.spring.finalPosition = PipGeometry.clampY(pipY, pipHeight, getScreenHeight(), getInsets(), dp(16).toInt(), dp(2).toInt())
                        pipYSpring!!.start()
                    }
                }
                return s || d
            }
        }.apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(PipGeometry.CORNER).toFloat())
                }
            }
            clipToOutline = true
            setBackgroundColor(Color.parseColor("#15181F"))
        }

        textureView = TextureView(context).apply {
            keepScreenOn = true
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                    val saved = savedSurfaceTexture
                    if (saved != null && surface !== saved) {
                        try { setSurfaceTexture(saved) } catch (_: Exception) { savedSurfaceTexture = null }
                    } else if (saved == null) {
                        savedSurfaceTexture = surface
                    }
                    player?.setVideoTextureView(this@apply)
                }
                override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    return savedSurfaceTexture == null
                }
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
        contentFrame?.addView(textureView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        videoForwardDrawable.onAnimationEnd = { forwardOverlayView?.invalidate() }
        forwardOverlayView = object : View(context) {
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                if (videoForwardDrawable.isAnimating()) {
                    videoForwardDrawable.setBounds(0, 0, width, height)
                    videoForwardDrawable.draw(canvas)
                    invalidate()
                }
            }
        }
        contentFrame?.addView(forwardOverlayView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        spinnerView = PipSpinnerView(context).apply {
            isClickable = false
            isFocusable = false
        }
        contentFrame?.addView(spinnerView, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER))

        progressView = VideoProgressView(context).apply {
            isClickable = false
            isFocusable = false
        }

        controlsView = FrameLayout(context).apply {
            setBackgroundColor(SCRIM_COLOR)
            isClickable = false
            isFocusable = false
        }

        val btnSize = dp(38)
        val btnPad = dp(8)
        val margin = dp(4)

        closeButton = ImageView(context).apply {
            setImageResource(R.drawable.pip_video_close)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(btnPad, btnPad, btnPad, btnPad)
            setOnClickListener { dismissPip(finishPlayback = true) }
        }
        controlsView?.addView(closeButton, FrameLayout.LayoutParams(btnSize, btnSize, Gravity.TOP or Gravity.END).apply { setMargins(0, margin, margin, 0) })

        expandButton = ImageView(context).apply {
            setImageResource(R.drawable.pip_video_expand)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(btnPad, btnPad, btnPad, btnPad)
            setOnClickListener { expandToApp() }
        }
        controlsView?.addView(expandButton, FrameLayout.LayoutParams(btnSize, btnSize, Gravity.TOP or Gravity.END).apply { setMargins(0, margin, btnSize + margin + dp(6), 0) })

        playPauseButton = ImageView(context).apply {
            setImageResource(R.drawable.pip_pause_large)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setOnClickListener {
                player?.let { p ->
                    if (p.isPlaying) p.pause() else {
                        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
                        p.play()
                    }
                    updatePlayPauseState()
                    updateSpinnerVisibility()
                }
                scheduleControlsHide()
            }
        }
        controlsView?.addView(playPauseButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))

        progressView?.let { pv ->
            controlsView?.addView(pv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16), Gravity.BOTTOM).apply {
                setMargins(dp(12), 0, dp(12), dp(6))
            })
        }

        contentFrame?.addView(controlsView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        windowView?.addView(contentFrame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        setupGestures()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScrolling = false
                isScrollDisallowed = true
                val lp = windowLayoutParams
                lp.width = (suggestedWidth * maxScaleFactor).roundToInt()
                lp.height = (suggestedHeight * maxScaleFactor).roundToInt()
                updateWindowLayout()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(PipGeometry.MIN_SCALE, maxScaleFactor)
                pipWidth = (suggestedWidth * scaleFactor).roundToInt()
                pipHeight = (suggestedHeight * scaleFactor).roundToInt()
                val focusX = detector.focusX
                val focusY = detector.focusY
                val finalX = if (focusX >= getScreenWidth() / 2f) {
                    PipGeometry.snapX(0f, pipWidth, getScreenWidth(), dp(16).toInt(), dp(2).toInt()) // right anchor
                } else {
                    dp(16).toInt().toFloat()
                }
                val finalY = PipGeometry.clampY(focusY - pipHeight / 2f, pipHeight, getScreenHeight(), getInsets(), dp(16).toInt(), dp(2).toInt())
                for (spring in listOf(pipXSpring, pipYSpring)) {
                    // update finalPosition
                }
                if (!pipXSpring!!.isRunning) {
                    pipXSpring!!.setStartValue(pipX)
                }
                pipXSpring!!.spring.finalPosition = finalX
                pipXSpring!!.start()
                if (!pipYSpring!!.isRunning) {
                    pipYSpring!!.setStartValue(pipY)
                }
                pipYSpring!!.spring.finalPosition = finalY
                pipYSpring!!.start()

                windowView?.post {
                    windowView?.invalidate()
                    contentFrame?.requestLayout()
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                prefs.edit().putFloat("pip_scale", scaleFactor).apply()
                if (pipXSpring!!.isRunning || pipYSpring!!.isRunning) {
                    // wait for both to end
                    val endListener = object : DynamicAnimation.OnAnimationEndListener {
                        override fun onAnimationEnd(animation: DynamicAnimation<*>, canceled: Boolean, value: Float, velocity: Float) {
                            animation.removeEndListener(this)
                            if (!pipXSpring!!.isRunning && !pipYSpring!!.isRunning) {
                                updateLayoutAfterScale()
                            }
                        }
                    }
                    pipXSpring!!.addEndListener(endListener)
                    pipYSpring!!.addEndListener(endListener)
                } else {
                    updateLayoutAfterScale()
                }
            }
        }).apply {
            isQuickScaleEnabled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                isStylusScaleEnabled = false
            }
        }

        gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                if (isControlsVisible) {
                    for (i in 1 until (contentFrame?.childCount ?: 0)) {
                        val c = contentFrame?.getChildAt(i)
                        if (c != null) {
                            val ce = MotionEvent.obtain(e)
                            ce.offsetLocation(-c.x, -c.y)
                            if (c.dispatchTouchEvent(ce)) {
                                consumingChild = c
                                ce.recycle()
                                return true
                            }
                            ce.recycle()
                        }
                    }
                }
                startPipX = pipX
                startPipY = pipY
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                toggleControls()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val forward = e.x >= pipWidth * 0.5f
                seekBy(if (forward) 10_000L else -10_000L)
                videoForwardDrawable.setLeftSide(!forward)
                videoForwardDrawable.setTime(10)
                forwardOverlayView?.invalidate()
                if (isControlsVisible) scheduleControlsHide()
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (!isScrolling && !isScrollDisallowed && (abs(distanceX) >= ViewConfiguration.get(context).scaledTouchSlop || abs(distanceY) >= ViewConfiguration.get(context).scaledTouchSlop)) {
                    isScrolling = true
                    pipXSpring?.cancel()
                    pipYSpring?.cancel()
                }
                if (isScrolling && e1 != null) {
                    val newX = startPipX + e2.rawX - e1.rawX
                    pipY = startPipY + e2.rawY - e1.rawY
                    if (pipXSpring!!.isRunning) {
                        pipXSpring!!.spring.finalPosition = newX
                    } else {
                        pipX = newX
                        windowLayoutParams.x = pipX.roundToInt()
                    }
                    windowLayoutParams.y = pipY.roundToInt()
                    updateWindowLayout()
                }
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (isScrolling && !isScrollDisallowed) {
                    pipXSpring!!.setStartVelocity(velocityX)
                    pipXSpring!!.setStartValue(pipX)
                    pipXSpring!!.spring.finalPosition = PipGeometry.flingTargetX(pipX, velocityX, pipWidth, getScreenWidth(), dp(16).toInt(), dp(2).toInt())
                    pipXSpring!!.start()
                    pipYSpring!!.setStartVelocity(velocityY)
                    pipYSpring!!.setStartValue(pipY)
                    pipYSpring!!.spring.finalPosition = PipGeometry.flingTargetY(pipY, velocityY, pipHeight, getScreenHeight(), getInsets(), dp(16).toInt(), dp(2).toInt())
                    pipYSpring!!.start()
                    return true
                }
                return false
            }
        })

        contentFrame?.setOnTouchListener { _, ev ->
            val ending = ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL || ev.actionMasked == MotionEvent.ACTION_POINTER_UP
            // feed scale detector with raw coords
            val temp = MotionEvent.obtain(ev)
            temp.offsetLocation(ev.rawX - ev.x, ev.rawY - ev.y)
            scaleDetector?.onTouchEvent(temp)
            temp.recycle()
            if (scaleDetector?.isInProgress != true) gestureDetector?.onTouchEvent(ev)
            if (ending) {
                isScrolling = false
                isScrollDisallowed = false
                if (!pipXSpring!!.isRunning) {
                    pipXSpring!!.setStartValue(pipX)
                    pipXSpring!!.spring.finalPosition = PipGeometry.snapX(pipX, pipWidth, getScreenWidth(), dp(16).toInt(), dp(2).toInt())
                    pipXSpring!!.start()
                }
                if (!pipYSpring!!.isRunning) {
                    pipYSpring!!.setStartValue(pipY)
                    pipYSpring!!.spring.finalPosition = PipGeometry.clampY(pipY, pipHeight, getScreenHeight(), getInsets(), dp(16).toInt(), dp(2).toInt())
                    pipYSpring!!.start()
                }
            }
            true
        }
    }

    private fun createSprings() {
        val xProp = pipXProperty
        val yProp = pipYProperty
        pipXSpring = SpringAnimation(this, xProp).apply {
            spring = SpringForce().apply { dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY; stiffness = 650f }
            addEndListener { _, _, _, _ -> prefs.edit().putFloat("pip_x", pipX).apply() }
        }
        pipYSpring = SpringAnimation(this, yProp).apply {
            spring = SpringForce().apply { dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY; stiffness = 650f }
            addEndListener { _, _, _, _ -> prefs.edit().putFloat("pip_y", pipY).apply() }
        }
    }

    private fun updateLayoutAfterScale() {
        pipWidth = (suggestedWidth * scaleFactor).roundToInt()
        pipHeight = (suggestedHeight * scaleFactor).roundToInt()
        windowLayoutParams.width = pipWidth
        windowLayoutParams.height = pipHeight
        windowLayoutParams.x = pipX.roundToInt()
        windowLayoutParams.y = pipY.roundToInt()
        updateWindowLayout()
        contentFrame?.requestLayout()
    }

    private fun updateWindowLayout() {
        if (isWindowAdded && windowView != null) {
            try { windowManager.updateViewLayout(windowView, windowLayoutParams) } catch (e: IllegalArgumentException) { pipXSpring?.cancel(); pipYSpring?.cancel() }
        }
    }

    private fun recomputeAndSnap() {
        cachedInsets = null
        val screenW = getScreenWidth()
        val screenH = getScreenHeight()
        val insets = getInsets()
        val p = player
        val vw = p?.videoSize?.width ?: 0
        val vh = p?.videoSize?.height ?: 0
        val r = if (vw > 0 && vh > 0) (vh.toFloat() / vw.toFloat()).coerceIn(0.42f, 1.8f) else (9f / 16f)
        suggestedWidth = (min(screenW, screenH) * (if (r >= 1f) 0.35f else 0.6f)).toInt()
        suggestedHeight = (suggestedWidth * r).toInt()
        maxScaleFactor = PipGeometry.maxScale(screenW, screenH, insets, suggestedWidth, suggestedHeight, dp(16).toInt(), dp(2).toInt())
        scaleFactor = scaleFactor.coerceIn(PipGeometry.MIN_SCALE, maxScaleFactor)
        pipWidth = (suggestedWidth * scaleFactor).roundToInt()
        pipHeight = (suggestedHeight * scaleFactor).roundToInt()
        if (windowLayoutParams.width != pipWidth) windowLayoutParams.width = pipWidth
        if (windowLayoutParams.height != pipHeight) windowLayoutParams.height = pipHeight
        pipX = PipGeometry.snapX(pipX, pipWidth, screenW, dp(16).toInt(), dp(2).toInt())
        pipY = PipGeometry.clampY(pipY, pipHeight, screenH, insets, dp(16).toInt(), dp(2).toInt())
        windowLayoutParams.x = pipX.roundToInt()
        windowLayoutParams.y = pipY.roundToInt()
        updateWindowLayout()
        contentFrame?.requestLayout()
        pipXSpring?.setStartValue(pipX)
        pipXSpring?.spring?.finalPosition = pipX
        pipYSpring?.setStartValue(pipY)
        pipYSpring?.spring?.finalPosition = pipY
    }

    // ---------- Controls ----------
    private fun updatePlayPauseState() {
        val p = player ?: return
        playPauseButton?.setImageResource(
            when {
                p.isPlaying -> R.drawable.pip_pause_large
                p.playbackState == Player.STATE_ENDED -> R.drawable.pip_replay_large
                else -> R.drawable.pip_play_large
            }
        )
    }

    private fun updateSpinnerVisibility() {
        val p = player ?: return
        val buffering = p.playWhenReady && p.playbackState == Player.STATE_BUFFERING
        spinnerView?.setVisible(buffering)
        // play/pause button alpha
        if (spinnerView?.visibility == View.VISIBLE && isControlsVisible) {
            playPauseButton?.alpha = 0f
        } else {
            playPauseButton?.alpha = 1f
        }
    }

    private fun toggleControls() {
        setControlsVisible(!isControlsVisible, animated = true)
    }

    private fun setControlsVisible(visible: Boolean, animated: Boolean) {
        isControlsVisible = visible
        mainHandler.removeCallbacks(hideControlsRunnable)
        controlsView?.let { cv ->
            if (animated) {
                cv.animate().alpha(if (visible) 1f else 0f).setDuration(CONTROLS_FADE_MS)
                    .withStartAction { if (visible) cv.visibility = View.VISIBLE }
                    .withEndAction { if (!visible) cv.visibility = View.GONE }
                    .start()
            } else {
                cv.alpha = if (visible) 1f else 0f
                cv.visibility = if (visible) View.VISIBLE else View.GONE
            }
        }
        if (visible) {
            mainHandler.removeCallbacks(progressUpdater)
            mainHandler.post(progressUpdater)
            scheduleControlsHide()
        }
    }

    private fun scheduleControlsHide() {
        mainHandler.removeCallbacks(hideControlsRunnable)
        if (isPausedState()) return
        mainHandler.postDelayed(hideControlsRunnable, CONTROLS_AUTO_HIDE_MS)
    }

    private fun seekBy(deltaMs: Long) {
        player?.let { p ->
            val dur = p.duration
            val t = p.currentPosition + deltaMs
            val target = if (dur == C.TIME_UNSET) t.coerceAtLeast(0) else t.coerceIn(0, dur)
            p.seekTo(target)
            // No forced spinner: it shows only if the seek actually
            // buffers (state events + periodic sync drive visibility).
            mainHandler.removeCallbacks(spinnerHideRunnable)
            mainHandler.postDelayed(spinnerHideRunnable, 750)
        }
    }

    private fun updateProgressNow() {
        val p = player ?: return
        if (!isWindowAdded) return
        updateSpinnerVisibility()
        val dur = p.duration
        if (dur == C.TIME_UNSET || dur <= 0) {
            progressView?.setLive(true)
        } else {
            progressView?.setLive(false)
            if (controlsView?.visibility == View.VISIBLE) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val buf = p.bufferedPosition.coerceAtLeast(0L)
                progressView?.setProgress((pos.toFloat() / dur).coerceIn(0f, 1f), (buf.toFloat() / dur).coerceIn(0f, 1f))
            }
        }
    }

    // ---------- Expand / Dismiss ----------
    private fun expandToApp() {
        isDismissing = true
        savedSurfaceTexture = textureView?.surfaceTexture ?: savedSurfaceTexture
        textureView?.let { tv -> player?.clearVideoTextureView(tv) }
        pipPlayerListener?.let { player?.removeListener(it); pipPlayerListener = null }
        pipXSpring?.cancel(); pipYSpring?.cancel()
        mainHandler.removeCallbacks(progressUpdater)
        mainHandler.removeCallbacks(hideControlsRunnable)
        configCallback?.let { context.unregisterComponentCallbacks(it); configCallback = null }
        if (isWindowAdded && windowView != null) {
            try { windowManager.removeView(windowView) } catch (_: Exception) {}
            isWindowAdded = false
        }
        windowView = null; contentFrame = null; textureView = null; controlsView = null
        forwardOverlayView = null; progressView = null; spinnerView = null; playPauseButton = null; closeButton = null; expandButton = null
        player?.clearVideoSurface()
        val act = parentActivity
        if (act != null) {
            val intent = Intent(act, act.javaClass).apply {
                action = MainActivity.ACTION_EXPAND_PIP
                flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            act.startActivity(intent)
        }
    }

    fun dismissPip(finishPlayback: Boolean = false) {
        isDismissing = true
        savedSurfaceTexture = textureView?.surfaceTexture ?: savedSurfaceTexture
        textureView?.let { tv -> player?.clearVideoTextureView(tv) }
        pipPlayerListener?.let { player?.removeListener(it); pipPlayerListener = null }
        pipXSpring?.cancel(); pipYSpring?.cancel()
        mainHandler.removeCallbacks(progressUpdater)
        mainHandler.removeCallbacks(hideControlsRunnable)
        if (finishPlayback) player?.pause()
        configCallback?.let { context.unregisterComponentCallbacks(it); configCallback = null }
        if (isWindowAdded && windowView != null) {
            try { windowManager.removeView(windowView) } catch (_: Exception) {}
            isWindowAdded = false
        }
        windowView = null; contentFrame = null; textureView = null; controlsView = null
        forwardOverlayView = null; progressView = null; spinnerView = null; playPauseButton = null; closeButton = null; expandButton = null
    }
}
