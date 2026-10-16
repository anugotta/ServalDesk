package com.servaldesk.app.view

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.window.OnBackInvokedDispatcher
import android.graphics.Color
import android.graphics.Rect
import android.provider.Settings
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.SurfaceHolder
import android.view.ViewGroup
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.TextView
import android.util.Log
import android.widget.Toast
import android.view.Gravity
import android.widget.PopupMenu
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import java.io.File
import com.termux.x11.MainActivity as TermuxMainActivity
import com.termux.x11.LorieView
import com.servaldesk.app.MainActivity
import com.servaldesk.app.runtime.LinuxRuntime
import com.servaldesk.app.runtime.ChrootRuntime
import com.servaldesk.app.runtime.XfceMobileProfile
import com.servaldesk.app.service.ServalDeskService
import com.servaldesk.app.x11.X11ServiceClient
import com.servaldesk.app.x11.X11InputController

class DesktopActivity : Activity() {
    private var lorieView: LorieView? = null
    private var connectionRequested = false
    private var isSetupDone = false
    private var shouldStartSession = false
    private var sessionMode = "termux"
    private var desktopEnv = "xfce4"
    private lateinit var linuxRuntime: LinuxRuntime
    private lateinit var chrootRuntime: ChrootRuntime
    private lateinit var placeholder: FrameLayout
    private lateinit var desktopSurface: FrameLayout
    private var statusText: TextView? = null
    private var x11ServiceClient: X11ServiceClient? = null
    private var inputController: X11InputController? = null
    private var shellOverlay: AndroidShellOverlay? = null
    private var surfaceCallback: SurfaceHolder.Callback? = null
    private var x11RetryUsed = false
    private var lastSurfaceW = 0
    private var lastSurfaceH = 0
    private var geometryChangeGeneration = 0
    private var displayModeObserver: FileObserver? = null
    private var lastDisplayMode: String = X11InputController.DISPLAY_MODE_PHONE
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pollDisplayMode = object : Runnable {
        override fun run() {
            applyDisplayModeFromFlag(force = false)
            mainHandler.postDelayed(this, 1500)
        }
    }

    companion object {
        private const val TAG = "DesktopActivity"
        const val EXTRA_DESKTOP_ERROR = "desktopError"
        /** Light inset so rounded corners don't clip panel clock / show-desktop. */
        private const val MIN_SAFE_INSET_DP = 12f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        linuxRuntime = LinuxRuntime(this)
        chrootRuntime = ChrootRuntime(this)
        applyIntentExtras(intent)

        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        registerLinuxBackHandler()

        if (shouldStartSession) {
            startLinuxForegroundService()
        }

        placeholder = FrameLayout(this)
        placeholder.setBackgroundColor(Color.BLACK)
        desktopSurface = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        statusText = TextView(this).apply {
            text = "Starting Linux desktop…"
            setTextColor(Color.LTGRAY)
            textSize = 14f
            gravity = Gravity.CENTER
        }
        placeholder.addView(
            desktopSurface,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        placeholder.addView(
            statusText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        setContentView(placeholder)
        enableImmersiveMode()
        applySafeAreaInsets()

        // Do NOT wait only for window focus — home/boot launch can stay unfocused
        // briefly and previously left users on a permanent black screen.
        placeholder.post { ensureLorieSetup("onCreate-post") }
        placeholder.postDelayed({ ensureLorieSetup("onCreate-delayed") }, 700)

        Log.i(TAG, "DesktopActivity created mode=$sessionMode startSession=$shouldStartSession")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentExtras(intent)
        if (shouldStartSession && LorieView.connected()) {
            startDesktopSessionIfRequested()
        }
    }

    private fun applyIntentExtras(intent: Intent?) {
        if (intent == null) return
        shouldStartSession = intent.getBooleanExtra("startSession", false) || shouldStartSession
        sessionMode = intent.getStringExtra("mode")
            ?: if (chrootRuntime.hasRoot()) "chroot" else "termux"
        desktopEnv = intent.getStringExtra("de") ?: desktopEnv.ifEmpty { "xfce4" }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableImmersiveMode()
            applySafeAreaInsets()
            ensureLorieSetup("window-focus")
        }
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveMode()
        applySafeAreaInsets()
        ensureLorieSetup("onResume")
        maybeApplyExternalDesktopMode()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Log.i(
            TAG,
            "onConfigurationChanged orientation=${newConfig.orientation} " +
                "size=${newConfig.screenWidthDp}x${newConfig.screenHeightDp}",
        )
        handleDisplayGeometryChange("configuration-changed")
    }

    private fun ensureLorieSetup(reason: String) {
        if (isSetupDone || isFinishing) return
        isSetupDone = true
        Log.i(TAG, "Setting up LorieView ($reason)")
        setupLorieView()
    }

    /**
     * Portrait/landscape (and foldable/size) changes: re-apply the black safe
     * border, force LorieView to publish a new X11 root size, then best-effort
     * maximize XFCE windows so they follow the new bounds.
     */
    private fun handleDisplayGeometryChange(reason: String) {
        if (!isSetupDone || isFinishing) return
        val generation = ++geometryChangeGeneration
        Log.i(TAG, "Handling display geometry change ($reason) gen=$generation")
        enableImmersiveMode()
        applySafeAreaInsets()
        desktopSurface.requestLayout()
        lorieView?.requestLayout()
        placeholder.requestLayout()

        // Layout → surface size update can take a frame or two after rotate.
        // Fit only after we can compute the expected X11 root size and pass it
        // into the script so Firefox/etc. don't lock to the pre-rotate geometry.
        desktopSurface.post {
            if (generation != geometryChangeGeneration || isFinishing) return@post
            applySafeAreaInsets()
            refreshX11Viewport("post-layout")
        }
        desktopSurface.postDelayed({
            if (generation != geometryChangeGeneration || isFinishing) return@postDelayed
            applySafeAreaInsets()
            refreshX11Viewport("post-layout-delayed")
            resizeLinuxWindowsToFit()
        }, 500)
        desktopSurface.postDelayed({
            if (generation != geometryChangeGeneration || isFinishing) return@postDelayed
            refreshX11Viewport("post-layout-settle")
            resizeLinuxWindowsToFit()
            maybeApplyExternalDesktopMode()
        }, 1200)
        desktopSurface.postDelayed({
            if (generation != geometryChangeGeneration || isFinishing) return@postDelayed
            resizeLinuxWindowsToFit()
        }, 2200)
    }

    private fun refreshX11Viewport(reason: String) {
        val view = lorieView ?: return
        val w = view.width
        val h = view.height
        Log.i(TAG, "refreshX11Viewport ($reason) view=${w}x${h} connected=${LorieView.connected()}")
        if (w <= 0 || h <= 0) {
            view.requestLayout()
            return
        }
        try {
            // Force measure → updateViewport → sendWindowChange with new geometry.
            view.requestLayout()
            view.triggerCallback()
        } catch (error: Throwable) {
            Log.w(TAG, "triggerCallback failed ($reason)", error)
        }
    }

    /**
     * X root size Lorie will publish for the current view + prefs
     * (mirrors LorieView.getDimensionsFromSettings).
     */
    private fun expectedX11Size(): Pair<Int, Int>? {
        val view = lorieView ?: return null
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0) return null
        return try {
            val prefs = TermuxMainActivity.getPrefs()
            var w = width
            var h = height
            when (prefs.displayResolutionMode.get()) {
                "scaled" -> {
                    val scale = prefs.displayScale.get().coerceAtLeast(1)
                    w = width * 100 / scale
                    h = height * 100 / scale
                }
                "exact" -> {
                    val parts = prefs.displayResolutionExact.get().split("x")
                    w = parts.getOrNull(0)?.toIntOrNull() ?: return null
                    h = parts.getOrNull(1)?.toIntOrNull() ?: return null
                }
                "custom" -> {
                    val parts = prefs.displayResolutionCustom.get().split("x")
                    w = parts.getOrNull(0)?.toIntOrNull() ?: 1280
                    h = parts.getOrNull(1)?.toIntOrNull() ?: 1024
                    if (w <= 0 || h <= 0) {
                        w = 1280
                        h = 1024
                    }
                }
            }
            if (prefs.adjustResolution.get() &&
                ((width < height && w > h) || (width > height && w < h))
            ) {
                val tmp = w
                w = h
                h = tmp
            }
            if (w <= 0 || h <= 0) null else w to h
        } catch (error: Throwable) {
            Log.w(TAG, "expectedX11Size failed", error)
            null
        }
    }

    private fun resizeLinuxWindowsToFit() {
        if (!isSessionRunning()) return
        val expected = expectedX11Size()
        Thread({
            // Do NOT run `xfce4-panel -r` — it triggers GDBus panel dialogs.
            val exportExpected = if (expected != null) {
                "export EXPECTED_W=${expected.first}\nexport EXPECTED_H=${expected.second}\n"
            } else {
                ""
            }
            val script = """
                export DISPLAY=:0
                export PATH="${'$'}HOME/.local/bin:${'$'}PREFIX/bin:/usr/bin:/bin:${'$'}PATH"
                $exportExpected
                ${XfceMobileProfile.fitWindowsScript()}
            """.trimIndent()
            try {
                val result = if (sessionMode == "chroot") {
                    chrootRuntime.executeCommand(script)
                } else {
                    linuxRuntime.executeDetached(script)
                }
                if (result.startsWith("Error:")) {
                    Log.w(TAG, "resizeLinuxWindowsToFit: $result")
                } else {
                    Log.i(
                        TAG,
                        "resizeLinuxWindowsToFit finished expected=${expected?.first}x${expected?.second}",
                    )
                }
            } catch (error: Throwable) {
                Log.w(TAG, "resizeLinuxWindowsToFit failed", error)
            }
        }, "ResizeLinuxWindows").start()
    }

    private fun applyXfceLayout(mode: String) {
        if (!isSessionRunning()) return
        Thread({
            val script = """
                export DISPLAY=:0
                export PATH="${'$'}HOME/.local/bin:${'$'}PREFIX/bin:/usr/bin:/bin:${'$'}PATH"
                ${XfceMobileProfile.applyLayoutScript(mode)}
            """.trimIndent()
            try {
                if (sessionMode == "chroot") {
                    chrootRuntime.executeCommand(script)
                } else {
                    linuxRuntime.executeDetached(script)
                }
                Log.i(TAG, "Applied XFCE layout mode=$mode")
            } catch (error: Throwable) {
                Log.w(TAG, "applyXfceLayout failed", error)
            }
        }, "XfceLayout").start()
    }

    /**
     * When an HDMI/DeX/secondary display is active, prefer the docked XFCE
     * density. Full framebuffer switch stays on VNC share unless we already
     * are in vnc mode.
     */
    private fun maybeApplyExternalDesktopMode() {
        if (isFinishing || lorieView == null) return
        if (lastDisplayMode == X11InputController.DISPLAY_MODE_VNC) {
            applyXfceLayout("docked")
            return
        }
        val external = hasExternalOrDexDisplay()
        if (external) {
            if (lastDisplayMode != X11InputController.DISPLAY_MODE_DOCKED) {
                lastDisplayMode = X11InputController.DISPLAY_MODE_DOCKED
                Log.i(TAG, "External/DeX display detected — docked XFCE layout")
                Toast.makeText(this, "External display: desktop layout", Toast.LENGTH_SHORT).show()
            }
            applyXfceLayout("docked")
        } else if (lastDisplayMode == X11InputController.DISPLAY_MODE_DOCKED) {
            lastDisplayMode = X11InputController.DISPLAY_MODE_PHONE
            applyXfceLayout("phone")
            resizeLinuxWindowsToFit()
        }
    }

    private fun hasExternalOrDexDisplay(): Boolean {
        return try {
            if (com.termux.x11.utils.SamsungDexUtils.checkDeXEnabled(this)) {
                return true
            }
            val dm = getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            dm.displays.any { display ->
                display.displayId != android.view.Display.DEFAULT_DISPLAY &&
                    display.state != android.view.Display.STATE_OFF
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * The manifest opts into the Android 13 back callback. Without a handler,
     * the system gesture finishes this activity and dumps the user off the desktop.
     */
    private fun registerLinuxBackHandler() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) {
                performAndroidBack()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Pre-Android 13. Do not finish the activity.
        performAndroidBack()
    }

    @Suppress("DEPRECATION")
    private fun enableImmersiveMode() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.decorView.windowInsetsController?.apply {
                hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
            )
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    private fun applySafeAreaInsets() {
        val density = resources.displayMetrics.density
        val minInset = (MIN_SAFE_INSET_DP * density).toInt()
        val cutout = Rect()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val insets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                window.decorView.rootWindowInsets
            } else {
                null
            }
            val displayCutout = insets?.displayCutout
            if (displayCutout != null) {
                cutout.set(
                    displayCutout.safeInsetLeft,
                    displayCutout.safeInsetTop,
                    displayCutout.safeInsetRight,
                    displayCutout.safeInsetBottom,
                )
            }
        }
        val left = maxOf(minInset, cutout.left)
        val top = maxOf(minInset, cutout.top)
        val right = maxOf(minInset, cutout.right)
        // Always keep the X11 view above the nav bar, including VNC, so the bar
        // does not cover the pixels the user is trying to tap.
        val navStrip = shellOverlay?.stripHeightPx ?: (56 * density).toInt()
        val bottom = maxOf(cutout.bottom + navStrip, navStrip)

        val lp = desktopSurface.layoutParams as FrameLayout.LayoutParams
        lp.setMargins(left, top, right, bottom)
        desktopSurface.layoutParams = lp
        placeholder.setBackgroundColor(Color.BLACK)
    }

    private fun setupLorieView() {
        try {
            X11InputController.configureDisplayScale()
            TermuxMainActivity.getInstance().initLorieView(this)
            lorieView = TermuxMainActivity.getInstance().lorieView

            lorieView!!.setZOrderOnTop(false)
            desktopSurface.setBackgroundColor(Color.BLACK)

            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            (lorieView!!.parent as? ViewGroup)?.removeView(lorieView)
            desktopSurface.addView(lorieView, params)
            statusText?.text = "Connecting display…"
            Log.i(TAG, "LorieView added to safe-area surface")

            surfaceCallback = object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    Log.i(TAG, "LorieView surfaceCreated")
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    Log.i(TAG, "LorieView surfaceChanged ${width}x${height}")
                    if (width <= 0 || height <= 0) return
                    val sizeChanged = width != lastSurfaceW || height != lastSurfaceH
                    lastSurfaceW = width
                    lastSurfaceH = height
                    synchronized(this@DesktopActivity) {
                        if (!connectionRequested) {
                            connectionRequested = true
                            connectToX11Service()
                        } else if (sizeChanged && LorieView.connected()) {
                            // Rotate / resize after the first connect.
                            refreshX11Viewport("surfaceChanged")
                            resizeLinuxWindowsToFit()
                        }
                    }
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    Log.i(TAG, "LorieView surfaceDestroyed")
                }
            }.also { lorieView!!.holder.addCallback(it) }
        } catch (error: Throwable) {
            Log.e(TAG, "setupLorieView failed", error)
            showX11Error("Failed to create desktop surface", error)
        }
    }

    private fun connectToX11Service() {
        if (LorieView.connected()) {
            attachDesktopInput()
            return
        }

        x11ServiceClient = X11ServiceClient(
            context = this,
            onConnected = { connectionFd, logcatFd ->
                try {
                    LorieView.connect(connectionFd.detachFd())
                    logcatFd?.let { LorieView.startLogcat(it.detachFd()) }
                    Log.i(TAG, "LorieView connected to the :x11 service process")
                    runOnUiThread { statusText?.visibility = View.GONE }
                    attachDesktopInput()
                } catch (error: Throwable) {
                    connectionFd.close()
                    logcatFd?.close()
                    showX11Error("Failed to attach LorieView to the X11 service", error)
                }
            },
            onError = { message, error ->
                if (!x11RetryUsed) {
                    x11RetryUsed = true
                    Log.w(TAG, "X11 connect failed once, retrying: $message", error)
                    runOnUiThread {
                        statusText?.text = "Retrying display…"
                        connectionRequested = false
                        placeholder.postDelayed({
                            if (!LorieView.connected()) connectToX11Service()
                        }, 800)
                    }
                } else {
                    showX11Error(message, error)
                }
            },
        ).also { it.connect() }
    }

    private fun attachDesktopInput() {
        if (inputController == null) {
            inputController = X11InputController(lorieView!!)
        }
        // Rewrite helper scripts / dock Exec lines (fixes Termux #!/bin/sh permission denied).
        Thread({
            try {
                if (sessionMode == "chroot") chrootRuntime.refreshDesktopHelpers()
                else linuxRuntime.refreshDesktopHelpers()
            } catch (error: Throwable) {
                Log.w(TAG, "refreshDesktopHelpers failed", error)
            }
        }, "RefreshDesktopHelpers").start()
        startDisplayModeWatch()
        addDesktopControls()
        applySafeAreaInsets()
        lorieView?.requestFocus()
        startDesktopSessionIfRequested()
    }

    private fun displayModeFile(): File =
        File(filesDir, "home/.cache/${X11InputController.DISPLAY_MODE_FILENAME}")

    private fun startDisplayModeWatch() {
        displayModeFile().parentFile?.mkdirs()
        applyDisplayModeFromFlag(force = true)
        mainHandler.removeCallbacks(pollDisplayMode)
        mainHandler.postDelayed(pollDisplayMode, 1500)

        try {
            @Suppress("DEPRECATION")
            displayModeObserver?.stopWatching()
            val dir = displayModeFile().parentFile ?: return
            displayModeObserver = object : FileObserver(
                dir.path,
                FileObserver.CREATE or FileObserver.MODIFY or FileObserver.MOVED_TO or
                    FileObserver.CLOSE_WRITE or FileObserver.DELETE,
            ) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null || path == X11InputController.DISPLAY_MODE_FILENAME ||
                        event and FileObserver.DELETE != 0
                    ) {
                        mainHandler.post { applyDisplayModeFromFlag(force = false) }
                    }
                }
            }.also { it.startWatching() }
        } catch (error: Throwable) {
            Log.w(TAG, "Display mode FileObserver unavailable; using poll only", error)
        }
    }

    private fun applyDisplayModeFromFlag(force: Boolean) {
        if (isFinishing || lorieView == null) return
        val mode = try {
            val file = displayModeFile()
            if (!file.exists()) X11InputController.DISPLAY_MODE_PHONE
            else file.readText().trim().lowercase().ifEmpty {
                X11InputController.DISPLAY_MODE_PHONE
            }
        } catch (_: Exception) {
            X11InputController.DISPLAY_MODE_PHONE
        }
        val normalized = when {
            mode == X11InputController.DISPLAY_MODE_VNC || mode.startsWith("1920") ->
                X11InputController.DISPLAY_MODE_VNC
            mode == X11InputController.DISPLAY_MODE_DOCKED ->
                X11InputController.DISPLAY_MODE_DOCKED
            else -> X11InputController.DISPLAY_MODE_PHONE
        }
        if (!force && normalized == lastDisplayMode) return
        lastDisplayMode = normalized
        Log.i(TAG, "Applying display mode=$normalized")
        when (normalized) {
            X11InputController.DISPLAY_MODE_VNC -> {
                X11InputController.applyVncDesktopPrefs()
                Toast.makeText(this, "VNC desktop: 1920×1080", Toast.LENGTH_SHORT).show()
                applyXfceLayout("docked")
            }
            X11InputController.DISPLAY_MODE_DOCKED -> {
                X11InputController.applyPhoneDisplayPrefs()
                applyXfceLayout("docked")
            }
            else -> {
                X11InputController.applyPhoneDisplayPrefs()
                applyXfceLayout("phone")
            }
        }
        applySafeAreaInsets()
        refreshX11Viewport("display-mode-$normalized")
        desktopSurface.postDelayed({ resizeLinuxWindowsToFit() }, 500)
        desktopSurface.postDelayed({ resizeLinuxWindowsToFit() }, 1200)
        desktopSurface.postDelayed({ resizeLinuxWindowsToFit() }, 2000)
    }

    private fun addDesktopControls() {
        if (shellOverlay != null) return
        shellOverlay = AndroidShellOverlay(
            activity = this,
            host = placeholder,
            callbacks = object : AndroidShellOverlay.Callbacks {
                override fun onBack() = performAndroidBack()
                override fun onHome() = performAndroidHome()
                override fun onRecents() = showAndroidRecents()
                override fun onKeyboard() {
                    shellOverlay?.dismissRecents()
                    showKeyboard()
                }
                override fun onHomeLongPress(anchor: View) = showShellMenu(anchor)
            },
        ).also { it.attach() }
    }

    private fun linuxEnvPrefix(): String = """
        export DISPLAY=:0
        export PATH="${'$'}HOME/.local/bin:${'$'}PREFIX/bin:/usr/bin:/bin:${'$'}PATH"
    """.trimIndent()

    private var linuxShellGeneration = 0

    private fun runLinux(script: String, onResult: ((String) -> Unit)? = null) {
        if (isFinishing) return
        if (!isSessionRunning()) {
            if (onResult == null) {
                Toast.makeText(this, "Linux desktop is still starting", Toast.LENGTH_SHORT).show()
            }
            onResult?.invoke("")
            return
        }
        Thread({
            val result = try {
                val body = "${linuxEnvPrefix()}\n$script"
                if (sessionMode == "chroot") chrootRuntime.executeCommand(body)
                else linuxRuntime.executeDetached(body)
            } catch (error: Throwable) {
                Log.w(TAG, "runLinux failed", error)
                "Error: ${error.message}"
            }
            if (onResult != null) {
                runOnUiThread {
                    if (!isFinishing) onResult(result)
                }
            }
        }, "LinuxShell").start()
    }

    /** In-app back: close dialogs, go back in browsers/files, otherwise leave the app on the home grid. */
    private fun performAndroidBack() {
        if (shellOverlay?.isRecentsOpen() == true) {
            shellOverlay?.dismissRecents()
            return
        }
        runLinux(XfceMobileProfile.androidBackScript())
    }

    /** Show the Linux home grid without leaving the session. */
    private fun performAndroidHome() {
        shellOverlay?.dismissRecents()
        runLinux(XfceMobileProfile.androidHomeScript())
    }

    private fun showAndroidRecents() {
        if (!isSessionRunning()) {
            Toast.makeText(this, "Linux desktop is still starting", Toast.LENGTH_SHORT).show()
            return
        }
        val generation = ++linuxShellGeneration
        runLinux("wmctrl -lx 2>/dev/null") { output ->
            if (generation != linuxShellGeneration) return@runLinux
            if (output.startsWith("Error:")) {
                Toast.makeText(this, "Could not list open apps", Toast.LENGTH_SHORT).show()
                return@runLinux
            }
            val windows = AndroidShellOverlay.parseWindows(output)
            shellOverlay?.showRecents(
                windows,
                onOpen = { id -> focusLinuxWindow(id) },
                onClose = { id -> closeLinuxWindow(id) },
            )
        }
    }

    private fun focusLinuxWindow(id: String) {
        if (!id.matches(Regex("0x[0-9a-fA-F]+"))) return
        shellOverlay?.dismissRecents()
        // Activate only this window. `wmctrl -k off` would unhide every app.
        runLinux(
            """
            stay="${'$'}HOME/.cache/droiddesk-stay-hidden"
            canon=${'$'}(printf '0x%x' "$id" 2>/dev/null || echo "$id")
            if [ -f "${'$'}stay" ]; then
              grep -vxF "${'$'}canon" "${'$'}stay" > "${'$'}stay.tmp" || true
              mv "${'$'}stay.tmp" "${'$'}stay"
            fi
            wmctrl -ir $id -b remove,hidden >/dev/null 2>&1 || true
            wmctrl -ia $id >/dev/null 2>&1 || true
            wmctrl -ir $id -b add,maximized_vert,maximized_horz >/dev/null 2>&1 || true
            """.trimIndent(),
        )
    }

    private fun closeLinuxWindow(id: String) {
        if (!id.matches(Regex("0x[0-9a-fA-F]+"))) return
        runLinux(
            """
            stay="${'$'}HOME/.cache/droiddesk-stay-hidden"
            canon=${'$'}(printf '0x%x' "$id" 2>/dev/null || echo "$id")
            if [ -f "${'$'}stay" ]; then
              grep -vxF "${'$'}canon" "${'$'}stay" > "${'$'}stay.tmp" || true
              mv "${'$'}stay.tmp" "${'$'}stay"
            fi
            wmctrl -ic $id >/dev/null 2>&1 || true
            """.trimIndent(),
        ) {
            showAndroidRecents()
        }
    }

    private fun showShellMenu(anchor: View) {
        try {
            PopupMenu(this, anchor).apply {
                menu.add(0, 1, 0, "Dashboard")
                menu.add(0, 2, 1, "Android home")
                menu.add(0, 3, 2, "Input: ${inputController?.modeLabel() ?: "Touchscreen"}")
                menu.add(0, 4, 3, "Default home app")
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> openFlutterDashboard()
                        2 -> openAndroidHome()
                        3 -> {
                            inputController?.togglePhoneInput()
                            Toast.makeText(
                                this@DesktopActivity,
                                "Input: ${inputController?.modeLabel() ?: "Touchscreen"}",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        4 -> openHomeSettings()
                    }
                    true
                }
                show()
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Shell menu failed", error)
            Toast.makeText(this, "Could not open the menu", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openFlutterDashboard() {
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            },
        )
    }

    /**
     * Leave the Linux desktop for the phone's stock Android home.
     * A plain CATEGORY_HOME intent would bounce back here while we are the
     * default launcher, so we start another HOME activity explicitly.
     */
    private fun openAndroidHome() {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PackageManager.MATCH_ALL
        } else {
            0
        }
        val others = packageManager.queryIntentActivities(homeIntent, flags)
            .mapNotNull { it.activityInfo }
            .filter { it.packageName != packageName && it.exported }
            .sortedByDescending { info ->
                val system = (info.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (system) 1 else 0
            }

        val target = others.firstOrNull()
        if (target == null) {
            Toast.makeText(
                this,
                "No other Android home app found — long-press Android to change default",
                Toast.LENGTH_LONG,
            ).show()
            openHomeSettings()
            return
        }

        try {
            startActivity(
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    setClassName(target.packageName, target.name)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
                    )
                },
            )
        } catch (error: Throwable) {
            Log.e(TAG, "Failed to open Android home ${target.packageName}/${target.name}", error)
            Toast.makeText(this, "Could not open Android home", Toast.LENGTH_SHORT).show()
            openHomeSettings()
        }
    }

    private fun openHomeSettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val roleManager = getSystemService(RoleManager::class.java)
                if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_HOME)) {
                    startActivity(roleManager.createRequestRoleIntent(RoleManager.ROLE_HOME))
                    return
                }
            }
            startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
        } catch (error: Throwable) {
            Log.e(TAG, "Failed to open home settings", error)
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Throwable) {
                Toast.makeText(this, "Open Settings → Apps → Default home", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showKeyboard() {
        val view = lorieView ?: return
        val inputMethod = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        view.requestFocus()
        inputMethod.restartInput(view)
        view.post {
            inputMethod.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun isSessionRunning(): Boolean {
        return if (sessionMode == "chroot") {
            chrootRuntime.isRunning()
        } else {
            linuxRuntime.isRunning()
        }
    }

    private fun startDesktopSessionIfRequested() {
        if (!shouldStartSession) return
        shouldStartSession = false
        if (isSessionRunning()) {
            Log.i(TAG, "Desktop session already running — skipping restart")
            runOnUiThread { statusText?.visibility = View.GONE }
            return
        }
        Thread({
            Log.i(TAG, "Starting Linux desktop session after X server connection")
            try {
                if (sessionMode == "chroot") {
                    chrootRuntime.startSession(desktopEnv)
                } else {
                    linuxRuntime.startSession(desktopEnv, "x11")
                }
                runOnUiThread { statusText?.visibility = View.GONE }
            } catch (error: Throwable) {
                Log.e(TAG, "Desktop session failed", error)
                fallbackToFlutter("Desktop session failed: ${error.message ?: error.javaClass.simpleName}")
            }
        }, "LinuxDesktopSession").start()
    }

    private fun showX11Error(message: String, error: Throwable?) {
        Log.e(TAG, message, error)
        val detail = if (error != null) "$message (${error.message ?: error.javaClass.simpleName})" else message
        Toast.makeText(this, "X11 Error: $message", Toast.LENGTH_LONG).show()
        fallbackToFlutter(detail)
    }

    private fun fallbackToFlutter(message: String) {
        runOnUiThread {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    putExtra(EXTRA_DESKTOP_ERROR, message)
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
            )
            finish()
        }
    }

    private fun startLinuxForegroundService() {
        try {
            val intent = Intent(this, ServalDeskService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Could not start ServalDeskService", error)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(pollDisplayMode)
        try {
            displayModeObserver?.stopWatching()
        } catch (_: Throwable) {
        }
        displayModeObserver = null
        surfaceCallback?.let { callback -> lorieView?.holder?.removeCallback(callback) }
        surfaceCallback = null
        inputController?.dispose()
        inputController = null
        x11ServiceClient?.disconnect()
        x11ServiceClient = null
        super.onDestroy()
    }
}
