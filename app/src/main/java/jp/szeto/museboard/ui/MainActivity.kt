package jp.szeto.museboard.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.ImageView
import android.widget.TextView
import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import jp.szeto.museboard.CrashActivity
import jp.szeto.museboard.R
import java.io.File
import jp.szeto.museboard.CrashHandler
import jp.szeto.museboard.service.CallPhase
import jp.szeto.museboard.service.EchoMuseRuntime
import jp.szeto.museboard.service.EchoMuseService
import jp.szeto.museboard.service.EchoMuseUiState
import jp.szeto.museboard.board.weatherText
import jp.nuits.muse.wakeword.WakeSensitivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * MuseBoard canvas: standby screen is a full-screen WebView; Muse
 * pushes arbitrary HTML via `board.show`. Native chrome (status,
 * mic meter, talk/gear, call + settings overlays) follows DESIGN.md
 * tokens: live-house stage black, penlight amber as the one accent.
 */
class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var statusBar: TextView
    private lateinit var pinnedBar: TextView
    private lateinit var warnBar: TextView
    private var diagText: TextView? = null
    private lateinit var micMeterFill: View
    private lateinit var micLabel: TextView
    private lateinit var callOverlay: LinearLayout
    private lateinit var callText: TextView
    private lateinit var callMicFill: View
    private lateinit var settingsOverlay: ScrollView
    private lateinit var settingsBody: LinearLayout
    private var collectJob: Job? = null
    private var shownBoardVersion = -1
    private var settingsOpen = false
    private lateinit var leftChrome: LinearLayout
    private lateinit var talkButton: Button
    private lateinit var dimOverlay: View
    // Layout prefs (Szeto-adjustable from settings, persisted locally)
    private val uiPrefs by lazy { getSharedPreferences("museboard_ui", MODE_PRIVATE) }
    private var boardScalePct: Int
        get() = uiPrefs.getInt("board_scale", 100)
        set(v) { uiPrefs.edit().putInt("board_scale", v).apply() }
    private var showMicMeter: Boolean
        get() = uiPrefs.getBoolean("show_mic_meter", true)
        set(v) { uiPrefs.edit().putBoolean("show_mic_meter", v).apply() }
    private var showDestNameplate: Boolean
        get() = uiPrefs.getBoolean("show_dest_nameplate", false)
        set(v) { uiPrefs.edit().putBoolean("show_dest_nameplate", v).apply() }
    private var talkPos: Int // 0 left, 1 centre, 2 right
        get() = uiPrefs.getInt("talk_pos", 1)
        set(v) { uiPrefs.edit().putInt("talk_pos", v).apply() }
    private var talkBig: Boolean
        get() = uiPrefs.getBoolean("talk_big", false)
        set(v) { uiPrefs.edit().putBoolean("talk_big", v).apply() }
    private var showAvatar: Boolean
        get() = uiPrefs.getBoolean("show_avatar", true)
        set(v) { uiPrefs.edit().putBoolean("show_avatar", v).apply() }
    private var avatarWidthPct: Int
        get() = uiPrefs.getInt("avatar_width_pct", 28)
        set(v) { uiPrefs.edit().putInt("avatar_width_pct", v).apply() }
    private lateinit var avatarView: TextureView
    private var avatarPlayer: MediaPlayer? = null
    private var playingAvatarKey: String? = null
    private lateinit var standbyClock: TextView
    private lateinit var standbyDate: TextView
    private lateinit var standbyInfo: TextView
    private lateinit var standbyDest: TextView
    private lateinit var signalFrame: View
    private lateinit var brandView: TextView
    private lateinit var gearButton: Button
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockTick = object : Runnable {
        override fun run() {
            if (::standbyClock.isInitialized) {
                val now = Date()
                standbyClock.text = SimpleDateFormat("HH:mm", Locale.JAPAN).format(now)
                standbyDate.text = SimpleDateFormat("M月d日 EEEE", Locale.JAPAN).format(now)
            }
            clockHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (CrashHandler.hasUnshownCrash(this)) {
            startActivity(Intent(this, CrashActivity::class.java))
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        EchoMuseRuntime.initialize(this)
        EchoMuseService.start(this)
        applyPhoneModeForOrientation()
        buildUi()
        requestNeededPermissions()
        applyImmersiveFullscreen()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyPhoneModeForOrientation()
        applyImmersiveFullscreen()
        applySafeInsets()
        applyLayoutPrefs()
    }

    /** Galaxy S8 Infinity Display: the curved long edges become the
     *  top/bottom edges in landscape. Anything drawn within ~16dp of
     *  them is bent/clipped (v0.1.3 signal frame at 6dp was cut
     *  through on the top edge). Backgrounds bleed to the edge;
     *  frame + controls stay inside the flat area. */
    private fun applySafeInsets() {
        if (!::signalFrame.isInitialized) return
        val dm = resources.displayMetrics
        val landscape = dm.widthPixels > dm.heightPixels
        val curve = dp(16); val flat = dp(12)
        signalFrame.layoutParams = FrameLayout.LayoutParams(-1, -1).apply {
            leftMargin = if (landscape) flat else curve
            rightMargin = if (landscape) flat else curve
            topMargin = if (landscape) curve else flat
            bottomMargin = if (landscape) curve else flat
        }
    }

    /** Fork semantics: phone mode (foreground gate on wake detection)
     *  is for portrait phones. Landscape desk use must NOT set it,
     *  or wake detection pauses whenever foreground state hiccups. */
    private fun applyPhoneModeForOrientation() {
        val dm = resources.displayMetrics
        EchoMuseRuntime.setPhoneMode(dm.heightPixels > dm.widthPixels)
    }

    override fun onResume() {
        super.onResume()
        EchoMuseRuntime.setAppForeground(true)
        EchoMuseRuntime.refreshPermissions()
        EchoMuseRuntime.restartAudioLoopIfSilent()
        applyImmersiveFullscreen()
        collectJob?.cancel()
        collectJob = CoroutineScope(Dispatchers.Main).launch {
            EchoMuseRuntime.state.collect { render(it) }
        }
    }

    override fun onPause() {
        collectJob?.cancel()
        EchoMuseRuntime.setAppForeground(false)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            settingsOpen -> toggleSettings(false)
            EchoMuseRuntime.state.value.callPhase != CallPhase.IDLE ->
                EchoMuseRuntime.hangupCall("back_button")
            else -> { /* desk terminal: stay on canvas */ }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        EchoMuseRuntime.refreshPermissions()
        if (settingsOpen) renderSettings(EchoMuseRuntime.state.value)
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), 1)
        } else {
            EchoMuseRuntime.refreshPermissions()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun pill(bg: Int, radiusDp: Int = 24): GradientDrawable =
        GradientDrawable().apply {
            setColor(bg)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun chromeButton(text: String, primary: Boolean = false): Button =
        Button(this).apply {
            this.text = text
            textSize = 15f
            isAllCaps = false
            minHeight = dp(48)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            if (primary) {
                setTextColor(BASE)
                background = pill(AMBER)
            } else {
                setTextColor(INK)
                background = pill(SURFACE)
            }
        }

    private fun micMeter(): Pair<LinearLayout, View> {
        val fill = View(this).apply { setBackgroundColor(AMBER) }
        val track = FrameLayout(this).apply {
            background = pill(0xFF3A2E24.toInt(), 4)
            addView(fill, FrameLayout.LayoutParams(0, -1))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(track, LinearLayout.LayoutParams(dp(120), dp(8)))
        }
        return row to fill
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(BASE) }

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            setBackgroundColor(BASE)
        }
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))

        // Resident animated avatar: right column in landscape,
        // board HTML keeps the remaining area. Clip comes from SDK
        // avatar sync (idle/waking/working by call phase); bundled
        // idle MP4 is the fallback before first sync.
        avatarView = TextureView(this).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    playingAvatarKey = null
                    render(EchoMuseRuntime.state.value)
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    avatarPlayer?.let { applyAvatarMatrix(it.videoWidth, it.videoHeight) }
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    releaseAvatar(); return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        root.addView(avatarView, FrameLayout.LayoutParams(-2, -1, Gravity.END))

        // echo-muse-identical standby (fork landscape, scaled to
        // S8 2960x1440): lake background, brand+mic top-left, big
        // light clock left, avatar disc right (avatarView column),
        // talk bottom-left, gear bottom-right, signal frame edge.
        val lake = ImageView(this).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        root.addView(lake, 0, FrameLayout.LayoutParams(-1, -1))
        val shade = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x660A1536, 0x9E0A1536.toInt(), 0xBB0B1639.toInt()))
        }
        root.addView(shade, 1, FrameLayout.LayoutParams(-1, -1))
        brandView = TextView(this).apply {
            text = "Echo Muse"; textSize = 20f; setTextColor(0xFF7DE8D4.toInt())
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(brandView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(36); topMargin = dp(28)
        })
        standbyClock = TextView(this).apply {
            textSize = 84f; setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            letterSpacing = -0.04f
        }
        root.addView(standbyClock, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(32); topMargin = dp(52)
        })
        standbyDate = TextView(this).apply { textSize = 20f; setTextColor(Color.WHITE) }
        root.addView(standbyDate, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(36); topMargin = dp(152)
        })
        standbyInfo = TextView(this).apply {
            textSize = 16f; setTextColor(0xFFB4C1DF.toInt())
            background = pill(0x730A1536, 12)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            visibility = View.GONE
        }
        val infoW = minOf(dp(380), resources.displayMetrics.widthPixels - dp(64))
        root.addView(standbyInfo, FrameLayout.LayoutParams(infoW, -2, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(32); topMargin = dp(188)
        })
        standbyDest = TextView(this).apply {
            textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = pill(0xCC1A2138.toInt(), 16)
            setPadding(dp(16), dp(6), dp(16), dp(6))
            visibility = if (showDestNameplate) View.VISIBLE else View.GONE
        }
        root.addView(standbyDest, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(90); bottomMargin = dp(88)
        })
        signalFrame = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(4), 0xFF7DE8D4.toInt())
                cornerRadius = dp(18).toFloat()
            }
            isClickable = false
        }
        root.addView(signalFrame, FrameLayout.LayoutParams(-1, -1))
        applySafeInsets()
        clockHandler.post(clockTick)

        pinnedBar = TextView(this).apply {
            setTextColor(INK)
            setBackgroundColor(0xE6211A16.toInt())
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(12), dp(24), dp(12))
            visibility = View.GONE
        }
        root.addView(pinnedBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        warnBar = TextView(this).apply {
            setTextColor(0xFF14100E.toInt())
            setBackgroundColor(AMBER)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(10), dp(24), dp(10))
            text = "收唔到音：咪可能俾另一個 app 霸住（Echo Muse / muse-gadget-everywhere）。請關閉或解除安裝舊 app，再返嚟試。"
            visibility = View.GONE
        }
        root.addView(warnBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Bottom chrome: status + mic meter left, talk centre, gear right.
        statusBar = TextView(this).apply {
            setTextColor(MUTED)
            textSize = 13f
        }
        micLabel = TextView(this).apply {
            setTextColor(MUTED)
            textSize = 12f
            text = "收音"
        }
        val (meterRow, fill) = micMeter()
        micMeterFill = fill
        leftChrome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
            background = pill(0xCC14100E.toInt(), 12)
            addView(statusBar)
            val micRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(micLabel)
                addView(meterRow, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
            }
            addView(micRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
        }
        root.addView(
            leftChrome,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
                leftMargin = dp(24); bottomMargin = dp(24)
            },
        )

        gearButton = chromeButton("設定").apply {
            setOnClickListener { toggleSettings(!settingsOpen) }
        }
        root.addView(
            gearButton,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(24); bottomMargin = dp(24)
            },
        )

        talkButton = chromeButton("講嘢", primary = true).apply {
            setOnClickListener { EchoMuseRuntime.startVoiceCall("tap") }
        }
        root.addView(talkButton, FrameLayout.LayoutParams(-2, -2))
        dimOverlay = View(this).apply {
            setBackgroundColor(0x99000000.toInt())
            visibility = View.GONE
            isClickable = false
        }
        root.addView(dimOverlay, FrameLayout.LayoutParams(-1, -1))
        applyLayoutPrefs()

        callText = TextView(this).apply {
            setTextColor(INK)
            textSize = 24f
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(16), dp(32), dp(16))
        }
        val (callMeterRow, callFill) = micMeter()
        callMicFill = callFill
        val hangup = chromeButton("結束通話", primary = true).apply {
            setOnClickListener { EchoMuseRuntime.hangupCall() }
        }
        callOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xF214100E.toInt())
            visibility = View.GONE
            addView(callText)
            addView(callMeterRow, LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(24)
            })
            addView(hangup)
        }
        root.addView(callOverlay, FrameLayout.LayoutParams(-1, -1))

        settingsBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), dp(24), dp(32), dp(32))
        }
        settingsOverlay = ScrollView(this).apply {
            setBackgroundColor(BASE)
            visibility = View.GONE
            addView(settingsBody)
        }
        root.addView(settingsOverlay, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
    }

    private fun applyLayoutPrefs() {
        if (!::leftChrome.isInitialized) return
        leftChrome.visibility = if (showMicMeter) View.VISIBLE else View.GONE
        if (::standbyDest.isInitialized) {
            standbyDest.visibility = if (showDestNameplate) View.VISIBLE else View.GONE
        }
        val gravity = Gravity.BOTTOM or when (talkPos) {
            0 -> Gravity.START; 2 -> Gravity.END; else -> Gravity.CENTER_HORIZONTAL
        }
        talkButton.layoutParams = FrameLayout.LayoutParams(-2, -2, gravity).apply {
            bottomMargin = dp(24)
            if (talkPos == 0) leftMargin = dp(24)
            if (talkPos == 2) rightMargin = dp(88)
        }
        talkButton.textSize = if (talkBig) 22f else 15f
        talkButton.minHeight = dp(if (talkBig) 72 else 48)
        talkButton.setPadding(dp(if (talkBig) 36 else 20), dp(8), dp(if (talkBig) 36 else 20), dp(8))
        if (::avatarView.isInitialized) {
            val dm = resources.displayMetrics
            val landscape = dm.widthPixels > dm.heightPixels
            val aw = if (showAvatar) (dm.widthPixels * avatarWidthPct / 100) else 0
            avatarView.visibility = if (showAvatar) View.VISIBLE else View.GONE
            avatarView.layoutParams = if (landscape) {
                FrameLayout.LayoutParams(aw, -1, Gravity.END).apply {
                    topMargin = dp(16); bottomMargin = dp(16); rightMargin = dp(16)
                }
            } else {
                FrameLayout.LayoutParams(-1, (dm.heightPixels * 0.32f).toInt(), Gravity.TOP).apply {
                    leftMargin = dp(16); rightMargin = dp(16); topMargin = dp(16)
                }
            }
            webView.layoutParams = FrameLayout.LayoutParams(-1, -1).apply {
                if (landscape) rightMargin = aw
                else topMargin = if (showAvatar) (dm.heightPixels * 0.32f).toInt() else 0
            }
            if (!showAvatar) releaseAvatar()
        }
    }

    private fun releaseAvatar() {
        avatarPlayer?.release(); avatarPlayer = null; playingAvatarKey = null
    }

    private fun applyAvatarMatrix(videoW: Int, videoH: Int) {
        if (!::avatarView.isInitialized) return
        val vw = avatarView.width.toFloat(); val vh = avatarView.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return
        val va = videoW.toFloat() / videoH.toFloat(); val wa = vw / vh
        val m = Matrix()
        if (va > wa) m.setScale(1f, wa / va, vw / 2f, vh / 2f)
        else m.setScale(va / wa, 1f, vw / 2f, vh / 2f)
        avatarView.setTransform(m)
    }

    private fun showAvatarClip(st: EchoMuseUiState) {
        if (!::avatarView.isInitialized || !showAvatar) return
        val assets = st.avatarAssets
        val file: File? = when (st.callPhase) {
            CallPhase.CONNECTING, CallPhase.WAKING_VM -> assets.wakingClip ?: assets.idleClip
            CallPhase.THINKING -> assets.workingClip ?: assets.idleClip
            else -> assets.idleClip
        }?.takeIf { it.isFile }
        val key = file?.absolutePath ?: "bundled-idle"
        if (playingAvatarKey == key && avatarPlayer != null) return
        val texture = avatarView.surfaceTexture ?: return
        releaseAvatar()
        val player = MediaPlayer(); avatarPlayer = player; playingAvatarKey = key
        try {
            if (file != null) player.setDataSource(file.absolutePath)
            else {
                val afd = resources.openRawResourceFd(R.raw.avatar_idle)
                player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
            }
            val surface = Surface(texture)
            try { player.setSurface(surface) } finally { surface.release() }
            player.setVolume(0f, 0f); player.isLooping = true
            player.setOnVideoSizeChangedListener { mp, w, h ->
                if (mp === avatarPlayer) applyAvatarMatrix(w, h)
            }
            player.setOnPreparedListener { if (it === avatarPlayer) it.start() }
            player.setOnErrorListener { mp, _, _ ->
                if (mp === avatarPlayer) releaseAvatar(); true
            }
            player.prepareAsync()
        } catch (_: Exception) { releaseAvatar() }
    }

    private fun applyBoardScale() {
        if (!::webView.isInitialized) return
        val z = boardScalePct / 100f
        webView.evaluateJavascript(
            "document.body && (document.body.style.zoom='$z')", null)
    }

    private fun toggleSettings(open: Boolean) {
        settingsOpen = open
        settingsOverlay.visibility = if (open) View.VISIBLE else View.GONE
        if (open) renderSettings(EchoMuseRuntime.state.value)
    }

    private fun renderSettings(st: EchoMuseUiState) {
        settingsBody.removeAllViews()
        fun label(text: String, size: Float = 16f, color: Int = INK, bold: Boolean = false) =
            TextView(this).apply {
                this.text = text
                textSize = size
                setTextColor(color)
                if (bold) typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(20), 0, dp(8))
            }
        fun action(text: String, primary: Boolean = false, onClick: () -> Unit) =
            chromeButton(text, primary).apply {
                setOnClickListener { onClick() }
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) }
            }

        settingsBody.addView(label("MuseBoard 設定", 24f, INK, bold = true))
        val micPerm = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        settingsBody.addView(
            label(
                "狀態：${st.linkStatusText}\n" +
                    "咪高峰權限：${if (micPerm) "已允許" else "未允許（收唔到音）"}\n" +
                    "喚醒聆聽：${if (st.wakeListeningActive) "進行中，嗌 Hey Muse" else "未進行"}\n" +
                    "Token：${if (st.hasSdkToken) st.sdkTokenMasked else "未設定"}\n" +
                    "配對：${if (st.isPaired) "已配對 (${st.pairedUsername})" else "未配對"}\n" +
                    "裝置名：${st.bleName}",
                15f, MUTED,
            ),
        )
        if (!micPerm) {
            settingsBody.addView(action("允許咪高峰權限", primary = true) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            })
            settingsBody.addView(action("去系統設定開權限") {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"),
                    ),
                )
            })
        }

        settingsBody.addView(label("SDK Token（gadgets.muse.ai 攞）", bold = true))
        val tokenInput = EditText(this).apply {
            hint = "mgst_..."
            setTextColor(INK)
            setHintTextColor(MUTED)
            background = pill(SURFACE, 8)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        settingsBody.addView(tokenInput)
        settingsBody.addView(action("儲存 Token") {
            val r = EchoMuseRuntime.setSdkToken(tokenInput.text.toString())
            tokenInput.setText("")
            statusBar.text = if (r.isSuccess) "Token 已儲存" else "Token 格式唔啱"
            renderSettings(EchoMuseRuntime.state.value)
        })

        settingsBody.addView(label("配對", bold = true))
        settingsBody.addView(action(
            if (st.pairingWindowOpen) "配對中… ${st.pairingRemainingSec}s（撳取消）" else "開始配對（10分鐘）",
        ) {
            if (EchoMuseRuntime.state.value.pairingWindowOpen) {
                EchoMuseRuntime.stopBlePairing()
            } else {
                EchoMuseRuntime.startBlePairing()
            }
            renderSettings(EchoMuseRuntime.state.value)
        })
        settingsBody.addView(
            label(
                "手機 Muse app：Settings → Devices → Developer mode → " +
                    "Allow community devices → Add Device → 揀 ${st.bleName}",
                14f, MUTED,
            ),
        )
        if (st.isPaired) {
            settingsBody.addView(action("解除配對") {
                EchoMuseRuntime.unpairDevice()
                renderSettings(EchoMuseRuntime.state.value)
            })
        }

        settingsBody.addView(label("Hey Muse 喚醒詞", bold = true))
        settingsBody.addView(Switch(this).apply {
            text = "開喚醒詞"
            setTextColor(INK)
            isChecked = st.wakeWordEnabled
            setOnCheckedChangeListener { _, checked ->
                EchoMuseRuntime.setWakeWordEnabled(checked)
            }
        })

        settingsBody.addView(label("宛先チャット（副聊天室）", bold = true))
        settingsBody.addView(label(
            "而家：${st.destLabel}（已儲存 ${st.destEntryCount} 個）\n" +
                "喺度講嘅嘢會去副聊天室，唔撈主聊天室。副聊天室通話行映像路徑，淨係傳聲。",
            14f, MUTED))
        settingsBody.addView(action("新規作成（整一個新副聊天室）", primary = true) {
            EchoMuseRuntime.generateDestinationWithFixedLabel()
            renderSettings(EchoMuseRuntime.state.value)
        })
        if (st.destEntryCount > 0) {
            settingsBody.addView(action("切替（下一個已儲存）") {
                EchoMuseRuntime.cycleDestination()
                renderSettings(EchoMuseRuntime.state.value)
            })
            settingsBody.addView(action("返主聊天室") {
                EchoMuseRuntime.clearDestination()
                renderSettings(EchoMuseRuntime.state.value)
            })
        }

        settingsBody.addView(label("天氣地區", bold = true))
        settingsBody.addView(label(
            "而家：" + (st.boardRegion?.let { "${it.prefName} ${it.areaName} ${it.cityName}" }
                ?: "未揀（待機唔顯示天氣）") +
                "\n預設板橋区。撳下面逐級切換都道府県／地區／市区町村。",
            14f, MUTED))
        settingsBody.addView(action("都道府県（撳切換）") {
            EchoMuseRuntime.cycleBoardRegionPref()
            renderSettings(EchoMuseRuntime.state.value)
        })
        if (st.boardRegion != null) {
            settingsBody.addView(action("地區（撳切換）") {
                EchoMuseRuntime.cycleBoardRegionArea()
                renderSettings(EchoMuseRuntime.state.value)
            })
            settingsBody.addView(action("市区町村（撳切換）") {
                EchoMuseRuntime.cycleBoardRegionCity()
                renderSettings(EchoMuseRuntime.state.value)
            })
        }

        settingsBody.addView(label("版面調整", bold = true))
        settingsBody.addView(label(
            "主畫面版面由 Muse 推送嘅 HTML 控制；以下調整本機 chrome 同整體縮放。",
            14f, MUTED))
        settingsBody.addView(action("畫板縮放：${boardScalePct}%（撳切換）") {
            boardScalePct = when (boardScalePct) { 80 -> 100; 100 -> 120; 120 -> 140; else -> 80 }
            applyBoardScale(); renderSettings(EchoMuseRuntime.state.value)
        })
        settingsBody.addView(Switch(this).apply {
            text = "顯示收音電平"; setTextColor(INK); isChecked = showMicMeter
            setOnCheckedChangeListener { _, c -> showMicMeter = c; applyLayoutPrefs() }
        })
        settingsBody.addView(Switch(this).apply {
            text = "宛先名牌顯示"; setTextColor(INK); isChecked = showDestNameplate
            setOnCheckedChangeListener { _, c -> showDestNameplate = c; applyLayoutPrefs() }
        })
        settingsBody.addView(action("「講嘢」掣位置：${listOf("左","中","右")[talkPos]}（撳切換）") {
            talkPos = (talkPos + 1) % 3; applyLayoutPrefs()
            renderSettings(EchoMuseRuntime.state.value)
        })
        settingsBody.addView(Switch(this).apply {
            text = "「講嘢」掣加大"; setTextColor(INK); isChecked = talkBig
            setOnCheckedChangeListener { _, c -> talkBig = c; applyLayoutPrefs() }
        })

        settingsBody.addView(Switch(this).apply {
            text = "常駐顯示動畫 Avatar"; setTextColor(INK); isChecked = showAvatar
            setOnCheckedChangeListener { _, c ->
                showAvatar = c; applyLayoutPrefs(); render(EchoMuseRuntime.state.value)
            }
        })
        settingsBody.addView(action("Avatar 闊度：${avatarWidthPct}%（撳切換）") {
            avatarWidthPct = when (avatarWidthPct) { 20 -> 28; 28 -> 36; else -> 20 }
            applyLayoutPrefs(); renderSettings(EchoMuseRuntime.state.value)
        })

        settingsBody.addView(label("通話", bold = true))
        settingsBody.addView(action("喚醒感度：${when (st.wakeSensitivity) {
            WakeSensitivity.LOW -> "低"; WakeSensitivity.DEFAULT -> "標準"; WakeSensitivity.HIGH -> "高"
        }}（撳切換）") {
            EchoMuseRuntime.setWakeSensitivity(when (st.wakeSensitivity) {
                WakeSensitivity.LOW -> WakeSensitivity.DEFAULT
                WakeSensitivity.DEFAULT -> WakeSensitivity.HIGH
                WakeSensitivity.HIGH -> WakeSensitivity.LOW
            }); renderSettings(EchoMuseRuntime.state.value)
        })
        settingsBody.addView(action("通話上限：${st.sessionLimitSec / 60} 分鐘（撳切換）") {
            val choices = listOf(300, 600, 900, 1800, 3600)
            val next = choices[(choices.indexOf(st.sessionLimitSec).coerceAtLeast(0) + 1) % choices.size]
            EchoMuseRuntime.setSessionLimitSec(next)
            renderSettings(EchoMuseRuntime.state.value)
        })
        settingsBody.addView(Switch(this).apply {
            text = "軟件靜音（唔收音）"; setTextColor(INK); isChecked = st.softwareMicMuted
            setOnCheckedChangeListener { _, _ -> EchoMuseRuntime.toggleSoftwareMicMuted() }
        })
        settingsBody.addView(Switch(this).apply {
            text = "夜間減光"; setTextColor(INK); isChecked = st.nightDimEnabled
            setOnCheckedChangeListener { _, _ -> EchoMuseRuntime.toggleNightDim() }
        })
        settingsBody.addView(Switch(this).apply {
            text = "主聊天室用映像路徑"; setTextColor(INK); isChecked = st.videoCallEnabled
            setOnCheckedChangeListener { _, _ -> EchoMuseRuntime.toggleVideoCallMode() }
        })

        settingsBody.addView(label("畫板", bold = true))
        settingsBody.addView(action("清除畫板（返預設時鐘）") {
            EchoMuseRuntime.showBoard("")
            toggleSettings(false)
        })

        settingsBody.addView(label("診斷", bold = true))
        diagText = label(diagString(st), 14f, MUTED)
        settingsBody.addView(diagText)
        settingsBody.addView(action("重開收音（霸咪後復原）") {
            EchoMuseRuntime.restartAudioLoopIfSilent(force = true)
        })

        settingsBody.addView(action("關閉設定", primary = true) { toggleSettings(false) })
    }

    private fun diagString(st: EchoMuseUiState): String =
        "診斷（即時）\n" +
            "服務運行：${st.serviceRunning}　收音迴路：${st.audioLoopRunning}\n" +
            "AudioRecord：${st.audioRecordState.ifBlank { "-" }}　來源：${st.micSource.ifBlank { "-" }}\n" +
            "RMS 而家：${st.micLevelRms}　近排最高：${st.peakRmsRecent}　純靜音幀：${st.zeroFrameCount}\n" +
            "喚醒狀態：${st.wakeBlockReason.ifBlank { "-" }}　聆聽中：${st.wakeListeningActive}　上次喚醒分數：${"%.3f".format(st.lastWakeScore)}\n" +
            "stage：${st.effectiveStage}　phoneMode：${st.phoneMode}　前景：${st.appForeground}\n" +
            "軟件靜音：${st.softwareMicMuted}　硬件靜音(純零)：${st.hardwareMicMuted}\n" +
            "喚醒詞開：${st.wakeWordEnabled}　已配對：${st.isPaired}　通話：${st.callPhase}"

    private fun setMeter(fill: View, rms: Int) {
        // RMS ~0 silence, ~300 quiet room, 1000+ speech close to mic.
        val frac = (rms / 1800f).coerceIn(0f, 1f)
        val w = (dp(120) * frac).toInt()
        val lp = fill.layoutParams
        if (lp.width != w) {
            lp.width = w
            fill.layoutParams = lp
        }
        fill.setBackgroundColor(if (rms > 250) AMBER else 0xFF6B5638.toInt())
    }

    private fun render(st: EchoMuseUiState) {
        // MuseBoard has no setup-step screen. A leftover setup
        // override pins effectiveStage to SETUP, which silently
        // disables wake-word detection (it requires STANDBY).
        if (st.setupOverrideStep != null && st.hasSdkToken && st.isPaired) {
            EchoMuseRuntime.openSetupStep(null)
        }
        if (st.boardVersion != shownBoardVersion) {
            shownBoardVersion = st.boardVersion
            val html = st.boardHtml.ifBlank { DEFAULT_BOARD_HTML }
            webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            webView.postDelayed({ applyBoardScale() }, 300)
        }
        pinnedBar.visibility = if (st.pinnedNotice.isBlank()) View.GONE else View.VISIBLE
        pinnedBar.text = st.pinnedNotice
        statusBar.text = when {
            !st.hasMicPermission -> "咪高峰未允許（撳設定）"
            !st.hasSdkToken -> "未設定 Token（撳設定）"
            !st.isPaired -> "未配對（撳設定）"
            st.linkConnected -> "● ${st.museName} 已連接"
            else -> "○ ${st.linkStatusText}"
        }
        warnBar.visibility =
            if (st.hasMicPermission && st.hardwareMicMuted) View.VISIBLE else View.GONE
        micLabel.text = when {
            !st.hasMicPermission -> "收音 未允許"
            st.hardwareMicMuted -> "收音 純靜音 RMS 0"
            st.wakeListeningActive -> "收音 Hey Muse RMS ${st.micLevelRms}"
            else -> "收音 RMS ${st.micLevelRms}"
        }
        dimOverlay.visibility = if (st.nightDimEnabled) View.VISIBLE else View.GONE
        showAvatarClip(st)
        standbyDest.text = "宛先：" + st.destLabel
        val infoParts = mutableListOf<String>()
        val today = st.board.weekly.firstOrNull()
        if (st.boardRegion != null && (st.board.currentTempC != null || today != null)) {
            val head = mutableListOf(st.boardRegion.cityName.ifBlank { st.boardRegion.areaName })
            st.board.currentTempC?.let { head.add("${it}℃") }
            today?.let { head.add(weatherText(it.weatherCode)) }
            infoParts.add(head.joinToString("　"))
            val sub = mutableListOf<String>()
            today?.tempMax?.let { sub.add("最高 ${it}℃") }
            today?.tempMin?.let { sub.add("最低 ${it}℃") }
            st.board.precipText?.let { sub.add(it) }
            if (sub.isNotEmpty()) infoParts.add(sub.joinToString("　"))
        }
        st.board.warningText?.let { infoParts.add(it) }
        st.calendarEvents.take(if (infoParts.isEmpty()) 3 else 1).forEach { ev ->
            val t = if (ev.allDay) "終日" else
                SimpleDateFormat("M/d HH:mm", Locale.JAPAN).format(Date(ev.startMs))
            infoParts.add("$t　${ev.summary}")
        }
        standbyInfo.text = infoParts.joinToString("\n")
        standbyInfo.visibility = if (infoParts.isEmpty()) View.GONE else View.VISIBLE
        // board.show canvas sits under standby chrome; visible only
        // when Muse pushed a board (default = echo-muse standby).
        webView.visibility = if (st.boardHtml.isBlank()) View.GONE else View.VISIBLE
        val frameColor = when (st.callPhase) {
            CallPhase.LISTENING -> 0xFF7DE8D4.toInt()
            CallPhase.SPEAKING -> 0xFFFFB43A.toInt()
            CallPhase.THINKING, CallPhase.CONNECTING, CallPhase.WAKING_VM -> 0xFFB4C1DF.toInt()
            CallPhase.IDLE -> if (st.wakeListeningActive) 0x667DE8D4 else 0x334A3A2C
        }
        (signalFrame.background as? GradientDrawable)?.setStroke(dp(4), frameColor)
        if (settingsOpen) diagText?.text = diagString(st)
        setMeter(micMeterFill, st.micLevelRms)
        val inCall = st.callPhase != CallPhase.IDLE
        callOverlay.visibility = if (inCall) View.VISIBLE else View.GONE
        if (inCall) {
            val phase = when (st.callPhase) {
                CallPhase.CONNECTING -> "連接中…"
                CallPhase.WAKING_VM -> "喚醒緊…"
                CallPhase.LISTENING -> "聽緊你講"
                CallPhase.THINKING -> "諗緊…"
                CallPhase.SPEAKING -> "講緊"
                CallPhase.IDLE -> ""
            }
            callText.text = phase + if (st.transcriptText.isBlank()) "" else "\n\n${st.transcriptText}"
            setMeter(callMicFill, maxOf(st.micLevelRms, st.micRms))
        }
    }

    private fun applyImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            applyImmersiveApi30()
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    private fun applyImmersiveApi30() {
        window.insetsController?.let { c ->
            c.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    companion object {
        // DESIGN.md tokens. Contrast on BASE: INK 16.3:1, MUTED 9.0:1,
        // AMBER 10.7:1 (computed, WCAG AA pass for body text).
        private val BASE = 0xFF14100E.toInt()    // live-house stage black (warm)
        private val SURFACE = 0xFF211A16.toInt() // raised warm surface
        private val INK = 0xFFF5EDE3.toInt()     // warm paper white
        private val MUTED = 0xFFC4B096.toInt()   // dim house light
        private val AMBER = 0xFFFFB43A.toInt()   // penlight amber, the one accent

        private val DEFAULT_BOARD_HTML = """
            <!DOCTYPE html><html><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              *{box-sizing:border-box}
              body{margin:0;background:#14100E;color:#F5EDE3;
                   font-family:"Noto Sans TC","Noto Sans JP",sans-serif;
                   height:100vh;overflow:hidden}
              main{display:flex;height:100vh;align-items:center;
                   padding:6vh 7vw;gap:6vw}
              #clock{font-size:36vh;font-weight:600;line-height:.95;
                     font-variant-numeric:tabular-nums;letter-spacing:-.01em}
              #rule{width:.55vh;align-self:stretch;background:#4A3A2C;border-radius:1vh}
              #side{display:flex;flex-direction:column;gap:3vh;max-width:32vw}
              #date{font-size:11vh;font-weight:600;line-height:1.15}
              #weekday{font-size:9vh;color:#C4B096}
              #hint{font-size:6vh;line-height:1.4;color:#C4B096;margin-top:4vh}
              #hint b{color:#FFB43A;font-weight:600}
              @media (orientation:portrait){
                main{flex-direction:column;justify-content:center;text-align:center}
                #clock{font-size:24vw}#rule{width:40vw;height:.5vw;align-self:center}
                #date{font-size:8vw}#weekday{font-size:7vw}#hint{font-size:6vw}
              }
            </style></head><body>
            <main>
              <div id="clock">--:--</div>
              <div id="rule"></div>
              <div id="side">
                <div id="date"></div>
                <div id="weekday"></div>
                <div id="hint">嗌 <b>Hey Muse</b> 或者撳「講嘢」</div>
              </div>
            </main>
            <script>
              function tick(){
                var d=new Date();
                document.getElementById('clock').textContent=
                  String(d.getHours()).padStart(2,'0')+':'+String(d.getMinutes()).padStart(2,'0');
                var days=['星期日','星期一','星期二','星期三','星期四','星期五','星期六'];
                document.getElementById('date').textContent=
                  (d.getMonth()+1)+'月'+d.getDate()+'日';
                document.getElementById('weekday').textContent=days[d.getDay()];
              }
              tick(); setInterval(tick,1000);
            </script></body></html>
        """.trimIndent()
    }
}
