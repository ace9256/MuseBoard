package jp.szeto.museboard.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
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
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.ImageView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import jp.szeto.museboard.CrashActivity
import jp.szeto.museboard.R
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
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
 * MuseBoard canvas: the standby screen itself is HTML in a
 * full-screen WebView (bundled STANDBY_HTML by default, replaced
 * wholesale when Muse pushes a layout via `board.show`, restored
 * by `board.clear`). Layout changes are pushes, never APK
 * installs. Native code keeps only what HTML cannot do: call,
 * wake word, settings, bottom chrome, the lake background behind
 * the transparent page, and feeding live data (weather, schedule,
 * avatar clip, signal-frame colour, nameplate) into the page via
 * `window.__mbData(...)` — see STANDBY_HTML for the contract.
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
    private lateinit var gearButton: Button
    /** Last JSON pushed into the page; render() fires on mic-level
     *  updates too, so identical data must not re-inject. */
    private var lastInjectedData: String? = null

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
        applyLayoutPrefs()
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
            // Standby HTML plays the avatar clip from a local file
            // (bundled idle extracted to filesDir, or the synced
            // idle/waking/working clips) and autoplays it muted.
            @Suppress("DEPRECATION")
            settings.allowFileAccess = true
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = true
            settings.mediaPlaybackRequiresUserGesture = false
            // Transparent: the lake background + shade behind the
            // page show through; pushed boards paint their own bg.
            setBackgroundColor(Color.TRANSPARENT)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    lastInjectedData = null
                    injectData(EchoMuseRuntime.state.value)
                    applyBoardScale()
                }
            }
        }
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))

        // Lake background + shade sit behind the transparent
        // standby page (inserted under the WebView). Everything
        // else on the standby — clock, date, weather card,
        // schedule, avatar disc, signal frame, nameplate — is
        // HTML (STANDBY_HTML), so Muse can restyle it by push.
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
        // Nameplate / avatar prefs live in the page; re-feed data.
        if (::webView.isInitialized) injectData(EchoMuseRuntime.state.value)
    }

    /** Bundled idle clip extracted to filesDir once, so the page
     *  can play it via file:// like the synced clips. */
    private fun bundledAvatarFile(): File {
        val out = File(filesDir, "avatar_idle.mp4")
        val afd = resources.openRawResourceFd(R.raw.avatar_idle)
        try {
            if (!out.isFile || out.length() != afd.length) {
                afd.createInputStream().use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
            }
        } finally { afd.close() }
        return out
    }

    private fun avatarSrcFor(st: EchoMuseUiState): String {
        val assets = st.avatarAssets
        val file: File? = when (st.callPhase) {
            CallPhase.CONNECTING, CallPhase.WAKING_VM -> assets.wakingClip ?: assets.idleClip
            CallPhase.THINKING -> assets.workingClip ?: assets.idleClip
            else -> assets.idleClip
        }?.takeIf { it.isFile }
        val chosen = file ?: bundledAvatarFile()
        return "file://" + chosen.absolutePath
    }

    /** Feed live data into the standby page. Pages without a
     *  __mbData handler (arbitrary pushed boards) ignore this. */
    private fun injectData(st: EchoMuseUiState) {
        if (!::webView.isInitialized) return
        val today = st.board.weekly.firstOrNull()
        val weather = JSONObject().apply {
            put("region", st.boardRegion?.cityName?.ifBlank { st.boardRegion.areaName }
                ?: "板橋区")
            st.board.currentTempC?.let { put("current", it) }
            today?.let { put("condition", weatherText(it.weatherCode)) }
            today?.tempMax?.let { put("high", it) }
            today?.tempMin?.let { put("low", it) }
            st.board.precipText?.let { put("precip", it) }
            st.board.warningText?.let { put("warning", it) }
        }
        val schedule = JSONArray()
        st.calendarEvents.take(2).forEach { ev ->
            val t = if (ev.allDay) "終日" else
                SimpleDateFormat("M/d HH:mm", Locale.JAPAN).format(Date(ev.startMs))
            schedule.put("$t　${ev.summary}")
        }
        val frameColor = when (st.callPhase) {
            CallPhase.LISTENING -> "rgba(125,232,212,.95)"
            CallPhase.SPEAKING -> "rgba(255,180,58,.95)"
            CallPhase.THINKING, CallPhase.CONNECTING, CallPhase.WAKING_VM ->
                "rgba(180,193,223,.9)"
            CallPhase.IDLE -> if (st.wakeListeningActive)
                "rgba(125,232,212,.45)" else "rgba(74,58,44,.5)"
        }
        val data = JSONObject().apply {
            put("frameColor", frameColor)
            put("avatarSrc", avatarSrcFor(st))
            put("avatarVisible", showAvatar)
            put("avatarVw", avatarWidthPct + 4)
            put("weather", weather)
            put("schedule", schedule)
            put("nameplate", JSONObject().apply {
                put("show", showDestNameplate)
                put("text", "宛先：" + st.destLabel)
            })
        }.toString()
        if (data == lastInjectedData) return
        lastInjectedData = data
        webView.evaluateJavascript(
            "window.__mbData && window.__mbData($data)", null)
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
        settingsBody.addView(action("清除畫板（返待機畫面）") {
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
            // Blank board = standby layout. It is HTML either way,
            // so a pushed layout and the default standby behave
            // identically (data injection, clock, avatar).
            val html = st.boardHtml.ifBlank { STANDBY_HTML }
            lastInjectedData = null
            webView.loadDataWithBaseURL(
                "file:///android_asset/", html, "text/html", "utf-8", null)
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
        injectData(st)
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

        private val STANDBY_HTML = """
<!DOCTYPE html><html lang="ja"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
  *{box-sizing:border-box;margin:0;padding:0}
  :root{--frame:rgba(125,232,212,.45);--avatar-vw:32vw}
  html,body{height:100%}
  body{background:transparent;color:#fff;overflow:hidden;
       font-family:"Noto Sans JP","Noto Sans TC",sans-serif}
  /* Signal frame: inside the S8 curved-edge safe area
     (landscape curve = top/bottom edges, ~16dp). */
  #frame{position:fixed;top:5vh;bottom:5vh;left:2.5vw;right:2.5vw;
         border:3px solid var(--frame);border-radius:20px;
         pointer-events:none;z-index:5}
  main{display:flex;height:100vh;align-items:center;gap:4vw;
       /* bottom padding clears the native chrome row
          (status/mic left, talk centre, gear right) */
       padding:8vh 6vw 24vh 6vw}
  #left{flex:1 1 auto;min-width:0}
  #brand{font-size:5vh;font-weight:700;color:#7DE8D4;letter-spacing:.02em}
  #clock{font-size:21vh;font-weight:300;line-height:1.02;
         font-variant-numeric:tabular-nums;letter-spacing:-.02em}
  #date{font-size:5.5vh;margin-top:1vh}
  #weather{margin-top:3.5vh;background:rgba(10,21,54,.58);
           border:1px solid rgba(180,193,223,.28);border-radius:16px;
           padding:2.2vh 2.4vw;max-width:44vw}
  #weatherHead{font-size:5vh;font-weight:600;line-height:1.25}
  #weatherSub{font-size:4vh;color:#B4C1DF;line-height:1.4;margin-top:.6vh}
  #weatherWarn{font-size:4vh;color:#FFB43A;line-height:1.4;margin-top:.6vh;display:none}
  #schedule{margin-top:2.5vh;font-size:4vh;color:#DCE6F7;line-height:1.5;
            text-shadow:0 1px 6px rgba(0,0,0,.6)}
  #right{flex:0 0 auto;display:flex;flex-direction:column;
         align-items:center;gap:2.5vh}
  /* Avatar disc: square, capped by height AND width so it can
     never cross the safe frame or the bottom chrome. */
  #avatarDisc{width:min(var(--avatar-vw),52vh);aspect-ratio:1/1;
              border-radius:50%;overflow:hidden;
              border:2px solid rgba(125,232,212,.55);
              background:rgba(10,21,54,.45)}
  #avatar{width:100%;height:100%;object-fit:cover;display:block}
  #nameplate{display:none;background:rgba(26,33,56,.85);color:#fff;
             font-size:3.6vh;padding:1vh 2.4vw;border-radius:999px}
  @media (orientation:portrait){
    main{flex-direction:column;justify-content:flex-start;gap:3vh;
         padding:6vh 8vw 20vh 8vw;text-align:center}
    #brand{font-size:4vw}#clock{font-size:20vw}#date{font-size:5vw}
    #weather{max-width:none;margin-top:2.5vh;padding:2vh 5vw}
    #weatherHead{font-size:5.5vw}#weatherSub,#weatherWarn,#schedule{font-size:4.5vw}
    #avatarDisc{width:min(62vw,34vh)}
    #nameplate{font-size:4vw}
    #frame{top:3vh;bottom:3vh;left:4vw;right:4vw}
  }
</style></head><body>
<div id="frame"></div>
<main>
  <section id="left">
    <div id="brand">Echo Muse</div>
    <div id="clock">--:--</div>
    <div id="date"></div>
    <div id="weather">
      <div id="weatherHead">板橋区　天気取得中…</div>
      <div id="weatherSub"></div>
      <div id="weatherWarn"></div>
    </div>
    <div id="schedule"></div>
  </section>
  <section id="right">
    <div id="avatarDisc"><video id="avatar" autoplay muted loop playsinline></video></div>
    <div id="nameplate"></div>
  </section>
</main>
<script>
  function tick(){
    var d=new Date();
    document.getElementById('clock').textContent=
      String(d.getHours()).padStart(2,'0')+':'+String(d.getMinutes()).padStart(2,'0');
    var days=['日曜日','月曜日','火曜日','水曜日','木曜日','金曜日','土曜日'];
    document.getElementById('date').textContent=
      (d.getMonth()+1)+'月'+d.getDate()+'日 '+days[d.getDay()];
  }
  tick(); setInterval(tick,1000);

  /* Native -> page data contract. Muse pushes new standby layouts
     as HTML; as long as the page defines window.__mbData and the
     element ids it wants fed, native keeps supplying live data:
     {frameColor, avatarSrc, avatarVisible, avatarVw,
      weather:{region,current,condition,high,low,precip,warning},
      schedule:[string], nameplate:{show,text}}            */
  var lastAvatarSrc='';
  window.__mbData=function(d){
    if(!d) return;
    if(d.frameColor) document.documentElement.style.setProperty('--frame',d.frameColor);
    if(d.avatarVw) document.documentElement.style.setProperty('--avatar-vw',d.avatarVw+'vw');
    var disc=document.getElementById('avatarDisc');
    if(disc) disc.style.display=(d.avatarVisible===false)?'none':'';
    var v=document.getElementById('avatar');
    if(v && d.avatarSrc && d.avatarSrc!==lastAvatarSrc){
      lastAvatarSrc=d.avatarSrc; v.src=d.avatarSrc;
      var p=v.play(); if(p&&p.catch) p.catch(function(){});
    }
    if(d.weather){
      var w=d.weather, head=[w.region||'板橋区'];
      if(w.current!=null) head.push(w.current+'℃');
      if(w.condition) head.push(w.condition);
      if(w.current==null && !w.condition) head.push('天気取得中…');
      document.getElementById('weatherHead').textContent=head.join('　');
      var sub=[];
      if(w.high!=null) sub.push('最高 '+w.high+'℃');
      if(w.low!=null) sub.push('最低 '+w.low+'℃');
      if(w.precip) sub.push(w.precip);
      document.getElementById('weatherSub').textContent=sub.join('　');
      var warn=document.getElementById('weatherWarn');
      warn.textContent=w.warning||'';
      warn.style.display=w.warning?'block':'none';
    }
    if(d.schedule){
      document.getElementById('schedule').innerHTML=
        d.schedule.map(function(s){
          return '<div>'+String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;')+'</div>';
        }).join('');
    }
    if(d.nameplate){
      var np=document.getElementById('nameplate');
      np.textContent=d.nameplate.text||'';
      np.style.display=d.nameplate.show?'block':'none';
    }
  };
</script></body></html>
        """.trimIndent()
    }
}
