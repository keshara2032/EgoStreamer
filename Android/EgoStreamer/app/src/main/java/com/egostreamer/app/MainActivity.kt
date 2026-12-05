package com.egostreamer.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.SurfaceViewRenderer

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "EgoStreamer"
        private const val PREFS_NAME = "egostreamer_prefs"
        private const val KEY_WS_URL = "saved_ws_url"

        /**
         * While streaming, the first tap on Stop arms it and a second tap
         * within [STOP_CONFIRM_WINDOW_MS] stops. Stop is focused on the glasses,
         * so this keeps a stray touchpad brush from ending a session.
         */
        private const val STOP_REQUIRES_CONFIRMATION = true
        private const val STOP_CONFIRM_WINDOW_MS = 3_000L
    }

    private lateinit var rootLayout: ViewGroup
    private lateinit var previewView: SurfaceViewRenderer
    private lateinit var previewDim: View
    private lateinit var hudView: HudView
    private lateinit var idlePanel: View
    private lateinit var stepLabel: TextView
    private lateinit var subtitleText: TextView
    private lateinit var scanButton: TextView
    private lateinit var startButton: TextView
    private lateinit var focusHint: TextView
    private lateinit var serverText: TextView
    private lateinit var errorText: TextView
    private lateinit var stopButton: TextView

    private var webRtcClient: WebRtcClient? = null
    private var signalingClient: SignalingClient? = null
    /** Bumped whenever a session ends; callbacks from older sessions are ignored. */
    private var sessionToken = 0
    private var isStreaming = false
    private var isResumedNow = false
    private var stopArmed = false
    private var startAfterPermission = false
    private var askedPermissionsForPreview = false
    private var appliedScale = 0f
    private var wifiLock: WifiManager.WifiLock? = null
    private var serverUrl = ""
    private val handler = Handler(Looper.getMainLooper())
    private val disarmStop = Runnable { setStopArmed(false) }
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val isGlasses by lazy {
        // Testing on a phone: adb shell am start -S -n com.egostreamer.app/.MainActivity --ez force_glasses true
        DeviceProfile.isSeeThroughGlasses(
            resources.getBoolean(R.bool.force_glasses_mode) || intent.getBooleanExtra("force_glasses", false)
        )
    }
    /** On see-through glasses the wearer sees the world itself: no preview. */
    private val showLocalPreview by lazy {
        resources.getBoolean(R.bool.show_local_camera_preview) && !isGlasses
    }

    private val backWhileStreaming = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = onStopPressed()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result.values.all { it }
        val wantedStart = startAfterPermission
        startAfterPermission = false
        when {
            granted && wantedStart -> startStreaming()
            granted -> startIdlePreview()
            wantedStart -> showError(getString(R.string.permissions_required))
        }
    }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents?.trim().orEmpty()
        if (contents.isEmpty()) return@registerForActivityResult
        if (isValidWebSocketUrl(contents)) {
            setServerUrl(contents, persist = true)
            showError(null)
            refreshIdleTexts()
            startButton.post { startButton.requestFocus() }
        } else {
            showError(getString(R.string.scan_invalid))
            scanButton.post { scanButton.requestFocus() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootLayout = findViewById(R.id.root_layout)
        previewView = findViewById(R.id.preview_view)
        previewDim = findViewById(R.id.preview_dim)
        hudView = findViewById(R.id.hud_view)
        idlePanel = findViewById(R.id.idle_panel)
        stepLabel = findViewById(R.id.step_label)
        subtitleText = findViewById(R.id.subtitle_text)
        scanButton = findViewById(R.id.scan_button)
        startButton = findViewById(R.id.start_button)
        focusHint = findViewById(R.id.focus_hint)
        serverText = findViewById(R.id.server_text)
        errorText = findViewById(R.id.error_text)
        stopButton = findViewById(R.id.stop_button)

        enterImmersiveMode()
        previewView.visibility = if (showLocalPreview) View.VISIBLE else View.INVISIBLE

        // Scale the controls to the screen height (see HudScale) and keep the
        // HUD's box mapping on the video area.
        rootLayout.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) rootLayout.post { applyScale() }
        }
        previewView.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            hudView.setVideoRect(left, top, right, bottom)
        }
        rootLayout.viewTreeObserver.addOnGlobalFocusChangeListener { _, _ -> updateFocusHint() }
        rootLayout.viewTreeObserver.addOnTouchModeChangeListener { updateFocusHint() }

        scanButton.setOnClickListener { startQrScan() }
        startButton.setOnClickListener { startStreaming() }
        stopButton.setOnClickListener { onStopPressed() }
        onBackPressedDispatcher.addCallback(this, backWhileStreaming)

        restoreSavedServerUrl()
        updateUiState(isStreaming = false)
        Log.i(TAG, "Device ${Build.MANUFACTURER} ${Build.MODEL}: glasses=$isGlasses preview=$showLocalPreview")
        if (intent.getBooleanExtra("hud_demo", false)) rootLayout.post { startDemo() }
    }

    /** Scripted HUD preview, no server needed (see HudDemo). */
    private fun startDemo() {
        if (isStreaming) return
        val token = ++sessionToken
        hudView.clearSession()
        hudView.setLink(HudView.Link.LIVE)
        updateUiState(isStreaming = true)
        HudDemo(handler, { token == sessionToken && isStreaming }) { payload -> handleDataMessage(payload) }.start()
    }

    override fun onResume() {
        super.onResume()
        isResumedNow = true
        enterImmersiveMode()
        if (!isStreaming) startIdlePreview()
    }

    override fun onPause() {
        isResumedNow = false
        // Free the camera (e.g. for the QR scanner) unless we're streaming.
        if (!isStreaming) releaseStreamingResources()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        sessionToken++
        releaseStreamingResources()
        setWifiLowLatency(false)
        super.onDestroy()
    }

    /**
     * The glasses' touchpad tap arrives as DPAD_CENTER/ENTER. While streaming,
     * any such key goes to Stop even if focus wandered off it.
     */
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isStreaming && isSelectKey(keyCode)) {
            stopButton.requestFocus()
            onStopPressed()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun isSelectKey(keyCode: Int) = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
        keyCode == KeyEvent.KEYCODE_ENTER ||
        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
        keyCode == KeyEvent.KEYCODE_BUTTON_A

    // ---- screen ---------------------------------------------------------------
    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun applyScale() {
        val height = rootLayout.height
        if (height <= 0) return
        val factor = HudScale.factorFor(rootLayout, height)
        if (factor == appliedScale) return
        appliedScale = factor
        HudScale.apply(idlePanel, factor)
        HudScale.apply(stopButton, factor)
        HudStyle.applyButton(scanButton, factor, HudStyle.Kind.PRIMARY)
        HudStyle.applyButton(startButton, factor, HudStyle.Kind.PRIMARY)
        HudStyle.applyButton(stopButton, factor, HudStyle.Kind.STOP)
    }

    // ---- camera preview on the start page ---------------------------------------
    private fun startIdlePreview() {
        if (!showLocalPreview || isStreaming || webRtcClient != null || !isResumedNow) return
        if (!hasPermissions()) {
            if (!askedPermissionsForPreview) {
                askedPermissionsForPreview = true
                requestPermissions()
            }
            return
        }
        webRtcClient = try {
            WebRtcClient(this, previewView, showLocalPreview = true)
        } catch (exc: Exception) {
            Log.w(TAG, "Camera preview unavailable: ${exc.message}")
            null
        }
    }

    // ---- streaming ------------------------------------------------------------
    private fun startQrScan() {
        val options = ScanOptions().apply {
            setPrompt(getString(R.string.scan_server_prompt))
            setBeepEnabled(true)
            setOrientationLocked(false)
        }
        scanLauncher.launch(options)
    }

    private fun startStreaming() {
        if (isStreaming) return

        val url = serverUrl.trim()
        if (!isValidWebSocketUrl(url)) {
            showError(getString(R.string.scan_required_message))
            scanButton.requestFocus()
            return
        }
        if (!hasPermissions()) {
            startAfterPermission = true
            requestPermissions()
            return
        }

        showError(null)
        val token = ++sessionToken
        val client = webRtcClient?.takeIf { !it.hasSession }
            ?: run {
                releaseStreamingResources()
                WebRtcClient(this, previewView, showLocalPreview).also { webRtcClient = it }
            }
        client.startSession(
            onIceCandidateReady = { candidate -> signalingClient?.sendCandidate(candidate) },
            onDataMessage = { payload -> handleDataMessage(payload) },
            onConnectionState = { state -> runOnUiThread { if (token == sessionToken) onPeerState(state) } }
        )

        signalingClient = SignalingClient(url, SessionListener(token)).also { it.connect() }
        hudView.clearSession()
        hudView.setLink(HudView.Link.CONNECTING)
        updateUiState(isStreaming = true)
    }

    private fun stopStreaming() = endSession(error = null)

    private fun endSession(error: String?) {
        sessionToken++
        releaseStreamingResources()
        hudView.clearSession()
        hudView.setLink(HudView.Link.IDLE)
        updateUiState(isStreaming = false)
        showError(error)
        startIdlePreview()
    }

    private fun onPeerState(state: PeerConnection.PeerConnectionState) {
        if (!isStreaming) return
        when (state) {
            PeerConnection.PeerConnectionState.NEW,
            PeerConnection.PeerConnectionState.CONNECTING -> hudView.setLink(HudView.Link.CONNECTING)
            PeerConnection.PeerConnectionState.CONNECTED -> hudView.setLink(HudView.Link.LIVE)
            PeerConnection.PeerConnectionState.DISCONNECTED -> hudView.setLink(HudView.Link.UNSTABLE)
            PeerConnection.PeerConnectionState.FAILED -> hudView.setLink(HudView.Link.LOST)
            else -> Unit
        }
    }

    /** Signaling callbacks arrive on OkHttp threads; hop to the UI thread and drop stale ones. */
    private inner class SessionListener(private val token: Int) : SignalingClient.Listener {
        private fun current() = token == sessionToken && isStreaming

        override fun onConnected() = runOnUiThread {
            if (!current()) return@runOnUiThread
            webRtcClient?.createOffer { sdp -> signalingClient?.sendOffer(sdp) }
        }

        override fun onAnswerReceived(sdp: String) = runOnUiThread {
            if (current()) webRtcClient?.setRemoteDescription(sdp)
        }

        override fun onCandidateReceived(candidate: IceCandidate) = runOnUiThread {
            if (current()) webRtcClient?.addIceCandidate(candidate)
        }

        override fun onDisconnected() = runOnUiThread {
            if (current()) endSession(getString(R.string.server_closed))
        }

        override fun onError(message: String) = runOnUiThread {
            if (current()) endSession(getString(R.string.connect_failed, message))
        }
    }

    private fun onStopPressed() {
        if (!isStreaming) return
        if (!STOP_REQUIRES_CONFIRMATION || stopArmed) {
            stopStreaming()
        } else {
            setStopArmed(true)
        }
    }

    private fun setStopArmed(armed: Boolean) {
        stopArmed = armed
        handler.removeCallbacks(disarmStop)
        stopButton.isActivated = armed
        stopButton.setText(if (armed) R.string.stop_confirm else R.string.stop_streaming)
        if (armed) handler.postDelayed(disarmStop, STOP_CONFIRM_WINDOW_MS)
    }

    // ---- data channel ---------------------------------------------------------
    /**
     * Messages on the "detections" data channel (WebRTC thread):
     *  - {"type":"bbox","boxes":[{"x","y","w","h","label","score"}]}  (normalized)
     *  - {"type":"feedback","feedback":{"action":"chest_compressions (0.62)",
     *                                   "protocol":"Cardiac Arrest (0.91)",
     *                                   "cpr":{...optional, see below}}}
     *  - {"type":"cpr","cpr":{"rate":112,"depth":5.4}}
     *    rate in compressions/min, depth in cm; either may be omitted.
     *    Optional targets: rate_min, rate_max (default 100–120), depth_min,
     *    depth_max (default 5–6 cm). The panel hides 3 s after the last one.
     */
    private fun handleDataMessage(payload: String) {
        try {
            val json = JSONObject(payload)
            when (json.optString("type")) {
                "bbox" -> {
                    val boxesJson = json.optJSONArray("boxes") ?: return
                    val boxes = ArrayList<HudView.Box>(boxesJson.length())
                    for (i in 0 until boxesJson.length()) {
                        val box = boxesJson.optJSONObject(i) ?: continue
                        boxes.add(
                            HudView.Box(
                                x = box.optDouble("x", 0.0).toFloat(),
                                y = box.optDouble("y", 0.0).toFloat(),
                                w = box.optDouble("w", 0.0).toFloat(),
                                h = box.optDouble("h", 0.0).toFloat(),
                                label = box.optString("label", ""),
                                score = box.optDouble("score", 0.0).toFloat()
                            )
                        )
                    }
                    runOnUiThread { if (isStreaming) hudView.setBoxes(boxes) }
                }
                "feedback" -> {
                    Log.i(TAG, "Feedback: $payload")
                    val feedback = json.optJSONObject("feedback") ?: return
                    val action = if (feedback.has("action")) feedback.optString("action") else null
                    val protocol = if (feedback.has("protocol")) feedback.optString("protocol") else null
                    val cpr = feedback.optJSONObject("cpr")?.let { parseCpr(it) }
                    runOnUiThread {
                        if (!isStreaming) return@runOnUiThread
                        hudView.updateFeedback(action, protocol)
                        cpr?.let { hudView.updateCpr(it) }
                    }
                }
                "cpr" -> {
                    val cpr = parseCpr(json.optJSONObject("cpr") ?: json) ?: return
                    runOnUiThread { if (isStreaming) hudView.updateCpr(cpr) }
                }
            }
        } catch (exc: Exception) {
            Log.w(TAG, "Bad data message: ${exc.message}")
        }
    }

    private fun parseCpr(obj: JSONObject): HudView.Cpr? {
        fun num(vararg keys: String): Float? {
            for (key in keys) {
                val value = obj.optDouble(key, Double.NaN)
                if (!value.isNaN()) return value.toFloat()
            }
            return null
        }
        val rate = num("rate", "rate_cpm")
        val depth = num("depth", "depth_cm")
        if (rate == null && depth == null) return null
        val defaults = HudView.Cpr(null, null)
        return HudView.Cpr(
            rate = rate,
            depth = depth,
            rateMin = num("rate_min") ?: defaults.rateMin,
            rateMax = num("rate_max") ?: defaults.rateMax,
            depthMin = num("depth_min") ?: defaults.depthMin,
            depthMax = num("depth_max") ?: defaults.depthMax
        )
    }

    // ---- UI state -------------------------------------------------------------
    private fun updateUiState(isStreaming: Boolean) {
        this.isStreaming = isStreaming
        if (isStreaming) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        setWifiLowLatency(isStreaming)

        hudView.streaming = isStreaming
        idlePanel.visibility = if (isStreaming) View.GONE else View.VISIBLE
        previewDim.visibility = if (!isStreaming && showLocalPreview) View.VISIBLE else View.GONE
        stopButton.visibility = if (isStreaming) View.VISIBLE else View.GONE
        backWhileStreaming.isEnabled = isStreaming
        setStopArmed(false)
        refreshIdleTexts()
        focusPrimaryAction()
    }

    private fun refreshIdleTexts() {
        val hasServer = isValidWebSocketUrl(serverUrl)
        stepLabel.setText(if (hasServer) R.string.step_start else R.string.step_scan)
        subtitleText.setText(if (hasServer) R.string.idle_subtitle_start else R.string.idle_subtitle_scan)
        serverText.text = if (hasServer) getString(R.string.server_saved, serverUrl) else getString(R.string.server_none)
        startButton.isEnabled = hasServer
    }

    private fun showError(message: String?) {
        errorText.text = message.orEmpty()
        errorText.visibility = if (message.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun updateFocusHint() {
        val show = !isStreaming && !rootLayout.isInTouchMode &&
            (scanButton.isFocused || startButton.isFocused)
        focusHint.visibility = if (show) View.VISIBLE else View.INVISIBLE
    }

    private fun focusPrimaryAction() {
        val target = when {
            isStreaming -> stopButton
            isValidWebSocketUrl(serverUrl) -> startButton
            else -> scanButton
        }
        target.post { target.requestFocus() }
    }

    // ---- helpers --------------------------------------------------------------
    private fun hasPermissions(): Boolean {
        val camera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
        return camera == PackageManager.PERMISSION_GRANTED && mic == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissions() {
        permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    private fun restoreSavedServerUrl() {
        val savedUrl = prefs.getString(KEY_WS_URL, null)?.trim().orEmpty()
        setServerUrl(savedUrl, persist = false)
    }

    private fun setServerUrl(url: String, persist: Boolean) {
        serverUrl = url
        if (persist) {
            prefs.edit().putString(KEY_WS_URL, url).apply()
        }
    }

    private fun isValidWebSocketUrl(url: String): Boolean {
        return url.startsWith("ws://") || url.startsWith("wss://")
    }

    /**
     * Keep Wi-Fi out of power-save while streaming. In power-save the radio
     * batches packets, which reaches the server as bursty, stuttering video.
     * LOW_LATENCY (API 29+) is honoured while the app is foreground with the
     * screen on, which holds during streaming (FLAG_KEEP_SCREEN_ON).
     */
    private fun setWifiLowLatency(enabled: Boolean) {
        if (enabled) {
            if (wifiLock?.isHeld == true) return
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            try {
                wifiLock = wifiManager.createWifiLock(mode, "EgoStreamer:streaming").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                Log.i(TAG, "Wi-Fi low-latency lock acquired (mode=$mode)")
            } catch (exc: Exception) {
                Log.w(TAG, "Failed to acquire Wi-Fi lock: ${exc.message}")
                wifiLock = null
            }
        } else {
            try {
                wifiLock?.takeIf { it.isHeld }?.release()
            } catch (exc: Exception) {
                Log.w(TAG, "Failed to release Wi-Fi lock: ${exc.message}")
            }
            wifiLock = null
        }
    }

    private fun releaseStreamingResources() {
        val signaling = signalingClient
        signalingClient = null
        signaling?.close()

        val rtcClient = webRtcClient
        webRtcClient = null
        rtcClient?.close()
    }
}
