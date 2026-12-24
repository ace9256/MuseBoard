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
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import jp.szeto.museboard.CrashActivity
import jp.szeto.museboard.CrashHandler
import jp.szeto.museboard.service.CallPhase
import jp.szeto.museboard.service.EchoMuseRuntime
import jp.szeto.museboard.service.EchoMuseService
import jp.szeto.museboard.service.EchoMuseUiState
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
        val leftChrome = LinearLayout(this).apply {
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
                leftMargin = dp(12); bottomMargin = dp(12)
            },
        )

        val gear = chromeButton("設定").apply {
            setOnClickListener { toggleSettings(!settingsOpen) }
        }
        root.addView(
            gear,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(12); bottomMargin = dp(12)
            },
        )

        val talk = chromeButton("講嘢", primary = true).apply {
            setOnClickListener { EchoMuseRuntime.startVoiceCall("tap") }
        }
        root.addView(
            talk,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(12)
            },
        )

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
            "喚醒狀態：${st.wakeBlockReason.ifBlank { "-" }}　聆聽中：${st.wakeListeningActive}\n" +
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
