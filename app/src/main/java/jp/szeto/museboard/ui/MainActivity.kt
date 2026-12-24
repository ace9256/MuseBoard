package jp.szeto.museboard.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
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
 * MuseBoard canvas: the standby screen is a full-screen WebView.
 * Muse pushes arbitrary HTML via the `board.show` gadget command;
 * the last layout persists across restarts. A gear button opens
 * minimal settings (SDK token, BLE pairing, wake word). Voice
 * calls (tap button or "Hey Muse") show a simple overlay.
 */
class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var statusBar: TextView
    private lateinit var pinnedBar: TextView
    private lateinit var callOverlay: LinearLayout
    private lateinit var callText: TextView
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
        EchoMuseRuntime.setPhoneMode(true)
        buildUi()
        requestNeededPermissions()
        applyImmersiveFullscreen()
    }

    override fun onResume() {
        super.onResume()
        EchoMuseRuntime.setAppForeground(true)
        EchoMuseRuntime.refreshPermissions()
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
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 1)
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            setBackgroundColor(Color.BLACK)
        }
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))

        pinnedBar = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC1A1A2E.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(24, 16, 24, 16)
            visibility = View.GONE
        }
        root.addView(pinnedBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        statusBar = TextView(this).apply {
            setTextColor(0xFFAAAAAA.toInt())
            setBackgroundColor(0x88000000.toInt())
            textSize = 13f
            setPadding(20, 10, 20, 10)
        }
        root.addView(statusBar, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))

        val gear = Button(this).apply {
            text = "⚙"
            textSize = 20f
            setTextColor(Color.WHITE)
            setBackgroundColor(0x66000000)
            setOnClickListener { toggleSettings(!settingsOpen) }
        }
        root.addView(gear, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END))

        val talk = Button(this).apply {
            text = "🎙 講嘢"
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(0x66224466)
            setOnClickListener { EchoMuseRuntime.startVoiceCall("tap") }
        }
        root.addView(
            talk,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = 8
            },
        )

        callText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        val hangup = Button(this).apply {
            text = "結束通話"
            textSize = 20f
            setOnClickListener { EchoMuseRuntime.hangupCall() }
        }
        callOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xE6101020.toInt())
            visibility = View.GONE
            addView(callText)
            addView(hangup)
        }
        root.addView(callOverlay, FrameLayout.LayoutParams(-1, -1))

        settingsBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
        }
        settingsOverlay = ScrollView(this).apply {
            setBackgroundColor(0xF2141420.toInt())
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
        fun label(text: String, size: Float = 18f) = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 8)
        }
        settingsBody.addView(label("MuseBoard 設定", 26f))
        settingsBody.addView(
            label(
                "狀態：${st.linkStatusText}\n" +
                    "Token：${if (st.hasSdkToken) st.sdkTokenMasked else "未設定"}\n" +
                    "配對：${if (st.isPaired) "已配對 (${st.pairedUsername})" else "未配對"}\n" +
                    "裝置名：${st.bleName}",
                16f,
            ),
        )

        settingsBody.addView(label("SDK Token（gadgets.muse.ai 攞）"))
        val tokenInput = EditText(this).apply {
            hint = "mgst_..."
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF888888.toInt())
        }
        settingsBody.addView(tokenInput)
        settingsBody.addView(Button(this).apply {
            text = "儲存 Token"
            setOnClickListener {
                val r = EchoMuseRuntime.setSdkToken(tokenInput.text.toString())
                tokenInput.setText("")
                statusBar.text = if (r.isSuccess) "Token 已儲存" else "Token 格式唔啱"
                renderSettings(EchoMuseRuntime.state.value)
            }
        })

        settingsBody.addView(label("配對"))
        settingsBody.addView(Button(this).apply {
            text = if (st.pairingWindowOpen) "配對中… ${st.pairingRemainingSec}s（撳取消）" else "開始配對（10分鐘）"
            setOnClickListener {
                if (EchoMuseRuntime.state.value.pairingWindowOpen) {
                    EchoMuseRuntime.stopBlePairing()
                } else {
                    EchoMuseRuntime.startBlePairing()
                }
                renderSettings(EchoMuseRuntime.state.value)
            }
        })
        settingsBody.addView(
            label(
                "手機 Muse app：Settings → Devices → Developer mode → " +
                    "Allow community devices → Add Device → 揀 ${st.bleName}",
                14f,
            ),
        )
        if (st.isPaired) {
            settingsBody.addView(Button(this).apply {
                text = "解除配對"
                setOnClickListener {
                    EchoMuseRuntime.unpairDevice()
                    renderSettings(EchoMuseRuntime.state.value)
                }
            })
        }

        settingsBody.addView(label("Hey Muse 喚醒詞"))
        settingsBody.addView(Switch(this).apply {
            text = "開喚醒詞"
            setTextColor(Color.WHITE)
            isChecked = st.wakeWordEnabled
            setOnCheckedChangeListener { _, checked ->
                EchoMuseRuntime.setWakeWordEnabled(checked)
            }
        })

        settingsBody.addView(label("畫板"))
        settingsBody.addView(Button(this).apply {
            text = "清除畫板（返預設時鐘）"
            setOnClickListener {
                EchoMuseRuntime.showBoard("")
                toggleSettings(false)
            }
        })

        settingsBody.addView(Button(this).apply {
            text = "關閉設定"
            setOnClickListener { toggleSettings(false) }
        })
    }

    private fun render(st: EchoMuseUiState) {
        if (st.boardVersion != shownBoardVersion) {
            shownBoardVersion = st.boardVersion
            val html = st.boardHtml.ifBlank { DEFAULT_BOARD_HTML }
            webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
        }
        pinnedBar.visibility = if (st.pinnedNotice.isBlank()) View.GONE else View.VISIBLE
        pinnedBar.text = st.pinnedNotice
        statusBar.text = when {
            !st.hasSdkToken -> "未設定 Token（撳 ⚙）"
            !st.isPaired -> "未配對（撳 ⚙）"
            st.linkConnected -> "● ${st.museName} 已連接"
            else -> "○ ${st.linkStatusText}"
        }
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
        }
        if (settingsOpen && st.callPhase == CallPhase.IDLE) {
            // Refresh pairing countdown/status without stealing token input focus:
            // only re-render when pairing window state changes are visible via status.
            // (Full re-render on every state tick would clear the token field.)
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
        private val DEFAULT_BOARD_HTML = """
            <!DOCTYPE html><html><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              body{margin:0;background:#0b0b14;color:#fff;font-family:sans-serif;
                   display:flex;flex-direction:column;align-items:center;justify-content:center;
                   height:100vh;text-align:center;overflow:hidden}
              #clock{font-size:34vh;font-weight:200;line-height:1}
              #date{font-size:9vh;color:#9aa;margin-top:2vh}
              #brand{position:fixed;bottom:5vh;font-size:6vh;color:#667;letter-spacing:.3em}
            </style></head><body>
            <div id="clock">--:--</div><div id="date"></div><div id="brand">MUSEBOARD</div>
            <script>
              function tick(){
                var d=new Date();
                document.getElementById('clock').textContent=
                  String(d.getHours()).padStart(2,'0')+':'+String(d.getMinutes()).padStart(2,'0');
                var days=['日','一','二','三','四','五','六'];
                document.getElementById('date').textContent=
                  d.getFullYear()+'年'+(d.getMonth()+1)+'月'+d.getDate()+'日 星期'+days[d.getDay()];
              }
              tick(); setInterval(tick,1000);
            </script></body></html>
        """.trimIndent()
    }
}
