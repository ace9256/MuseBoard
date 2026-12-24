package jp.szeto.museboard.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import jp.szeto.museboard.audio.AndroidMic24kCapture
import jp.szeto.museboard.board.ActiveWarnings
import jp.szeto.museboard.board.AreaMaster
import jp.szeto.museboard.board.BOARD_STALE_MS
import jp.szeto.museboard.board.BoardRegion
import jp.szeto.museboard.board.BoardSnapshot
import jp.szeto.museboard.board.BoardUrls
import jp.szeto.museboard.board.CalEvent
import jp.szeto.museboard.board.CalendarFetchStatus
import jp.szeto.museboard.board.ChatDestination
import jp.szeto.museboard.board.CropAnchor
import jp.szeto.museboard.board.DestinationPolicy
import jp.szeto.museboard.board.DetectionLogPolicy
import jp.szeto.museboard.board.FalseAcceptPolicy
import jp.szeto.museboard.board.IcsFeedPolicy
import jp.szeto.museboard.board.IcsUrlsValidation
import jp.szeto.museboard.board.SlideAddResult
import jp.szeto.museboard.board.SlideEntry
import jp.szeto.museboard.board.SlideTransition
import jp.szeto.museboard.board.SlideshowManifest
import jp.szeto.museboard.board.SlideshowPolicy
import jp.szeto.museboard.board.checkIcsUrl
import jp.szeto.museboard.board.isPublicInetAddress
import jp.szeto.museboard.board.validateCalendarUrlsText
import jp.szeto.museboard.board.RegionOption
import jp.szeto.museboard.board.applyBoardStaleness
import jp.szeto.museboard.board.boardHttpGet
import jp.szeto.museboard.board.buildPrecipText
import jp.szeto.museboard.board.infoIntervalMs
import jp.szeto.museboard.board.parseActiveWarnings
import jp.szeto.museboard.board.parseAmedasDayExtremes
import jp.szeto.museboard.board.parseAmedasStationCode
import jp.szeto.museboard.board.parseCurrentTemp
import jp.szeto.museboard.board.parseIcsEvents
import jp.szeto.museboard.board.parseAreaMaster
import jp.szeto.museboard.board.parseForecastAreas
import jp.szeto.museboard.board.parseGeocode
import jp.szeto.museboard.board.parseTempPoint
import jp.szeto.museboard.board.parseWarningCityCodes
import jp.szeto.museboard.board.parseWeeklyForecast
import jp.szeto.museboard.board.useAmedasActuals
import jp.szeto.museboard.BuildConfig
import jp.szeto.museboard.audio.EarconPlayer
import jp.nuits.muse.audio.AndroidPcm24kTrack
import jp.nuits.muse.audio.AndroidSoundPlayer
import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.audio.soundPlayCommand
import jp.nuits.muse.ble.AndroidBlePairingServer
import jp.nuits.muse.protocol.AuthRejectionGate
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.AvatarSync
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.DeviceDescription
import jp.nuits.muse.protocol.GadgetIdentity
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.MuseApi
import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.NoiseHeader
import jp.nuits.muse.protocol.Parameter
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.SavedPairing
import jp.nuits.muse.protocol.ServerHosts
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.rtc.RealtimeVideoCall
import jp.nuits.muse.rtc.VideoCallEvent
import jp.nuits.muse.video.AndroidH264SurfaceDecoder
import jp.szeto.museboard.ui.MainActivity
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.muse.wakeword.WakeSensitivity
import jp.szeto.museboard.web.DestinationView
import jp.szeto.museboard.web.SlideshowView
import jp.szeto.museboard.web.WebSetupCore
import jp.szeto.museboard.web.WebSetupPolicy
import jp.szeto.museboard.web.WebSetupServer
import jp.szeto.museboard.web.WebSetupSession
import jp.szeto.museboard.web.pickLanIpv4
import jp.nuits.muse.wakeword.WakeWordDetector
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class ScreenStage {
    SETUP,
    STANDBY,
    CALL,
}

enum class CallPhase {
    IDLE,
    CONNECTING,
    WAKING_VM,
    LISTENING,
    THINKING,
    SPEAKING,
}

enum class ErrorSeverity {
    NONE,
    NETWORK_WARNING,
    AUTH_REQUIRED,
}

data class EchoMuseUiState(
    val initialized: Boolean = false,
    val hasMicPermission: Boolean = false,
    val bleName: String = "MuseGadget------",
    val nodeId: String = "gadget-------",
    val hasSdkToken: Boolean = false,
    val sdkTokenFingerprint: String = "未設定",
    val sdkTokenMasked: String = "",
    val isPaired: Boolean = false,
    val pairedOwnerKey: String = "",
    val pairedUsername: String = "",
    val museName: String = "Muse",
    val linkConnected: Boolean = false,
    val linkStatusText: String = "未ペアリング",
    val pairingWindowOpen: Boolean = false,
    val pairingRemainingSec: Int = 0,
    val pairingStatusText: String = "",
    val wakeWordEnabled: Boolean = true,
    val wakeSensitivity: WakeSensitivity = WakeSensitivity.DEFAULT,
    val wakeListeningActive: Boolean = false,
    val hardwareMicMuted: Boolean = false,
    val softwareMicMuted: Boolean = false,
    val micRms: Int = 0,
    /** Standby/call mic level (RMS of latest frames), throttled updates for UI meter. */
    val micLevelRms: Int = 0,
    // Diagnostics (settings screen): why voice may not be heard.
    val audioLoopRunning: Boolean = false,
    val audioRecordState: String = "",
    val micSource: String = "",
    val zeroFrameCount: Int = 0,
    val peakRmsRecent: Int = 0,
    val wakeBlockReason: String = "",
    val serviceRunning: Boolean = false,
    val lastWakeScore: Float = 0f,
    val callPhase: CallPhase = CallPhase.IDLE,
    val transcriptText: String = "",
    val hangupSeconds: Int = 0,
    val sessionLimitSec: Int = 300,
    val callEndsAtElapsedMs: Long = 0L,
    val pinnedNotice: String = "",
    /** MuseBoard canvas: last HTML pushed via board.show (empty = default clock board). */
    val boardHtml: String = "",
    val boardVersion: Int = 0,
    val nightDimEnabled: Boolean = false,
    val kioskEnabled: Boolean = true,
    val wakeDiagLogEnabled: Boolean = true,
    val boardEnabled: Boolean = true,
    /** Selected board region; null = not selected (board stays empty). */
    val boardRegion: BoardRegion? = null,
    val boardPrefOptions: List<RegionOption> = emptyList(),
    val boardAreaOptions: List<RegionOption> = emptyList(),
    val boardCityOptions: List<RegionOption> = emptyList(),
    val board: BoardSnapshot = BoardSnapshot(),
    /** Destination chat for voice calls: the label to show on
     *  the standby screen (メイン while unset — the main chat,
     *  as always). The chat ID itself never enters the UI state;
     *  it stays in the runtime's preferences only, exactly like
     *  the ICS addresses. */
    val destLabel: String = DestinationPolicy.MAIN_LABEL,
    /** How many destination entries are saved (settings row). */
    val destEntryCount: Int = 0,
    /** Standby background slideshow: stored photo count. Zero
     *  means no background photos — the standby looks exactly
     *  as it did before the feature. */
    val slideshowCount: Int = 0,
    /** Bumped on every slideshow change so the UI reloads. */
    val slideshowVersion: Int = 0,
    /** Index of the pinned slideshow photo, or -1 while the
     *  show rotates (or no photos are stored). */
    val slideshowPinnedIndex: Int = -1,
    /** Transition pattern between slideshow photos. */
    val slideshowTransition: SlideTransition = SlideTransition.CROSSFADE,
    /** True when at least one calendar ICS address is configured. */
    val calendarIcsSet: Boolean = false,
    /** Events parsed from the configured ICS feeds (display window:
     *  today and tomorrow). Cleared when unconfigured, and when the
     *  fetch state turns FAILED (never succeeded, or the last
     *  success is over BOARD_STALE_MS old) so stale events are
     *  never shown next to the 取得失敗 row. */
    val calendarEvents: List<CalEvent> = emptyList(),
    /** Fetch state of the calendar feeds; drives the card's
     *  four-way display (hidden when NOT_CONFIGURED or PENDING,
     *  取得失敗 when FAILED, 今日の予定無し or the events when OK).
     *  PENDING lasts only until the first refresh after start or
     *  a settings change resolves to OK or FAILED. */
    val calendarFetchStatus: CalendarFetchStatus = CalendarFetchStatus.NOT_CONFIGURED,
    /** Phone mode (set by MainActivity on portrait phones): the
     *  foreground gate below applies and kiosk pinning is skipped. */
    val phoneMode: Boolean = false,
    /** Whether MainActivity is currently in the foreground. Only
     *  gates wake-word detection in phone mode. */
    val appForeground: Boolean = true,
    /** Wake-word detection suspended via the adb admin broadcast
     *  (ACTION_PAUSE_WAKE). In-memory only; not persisted. */
    val wakeAdminSuspended: Boolean = false,
    /** Web setup page session (see WebSetupServer): active only
     *  while the settings screen's Web設定ページ is open. The PIN
     *  is shown only on that screen — never on the standby — and
     *  is never logged. */
    val webSetupActive: Boolean = false,
    val webSetupPin: String = "",
    val webSetupUrl: String = "",
    /** The detection-log download URL for the running web
     *  setup session, carrying the session's one-purpose
     *  download token. The settings screen shows it as a QR
     *  code only — the URL itself (and its token) is never
     *  printed as text or logged. Empty while no session. */
    val webSetupLogUrl: String = "",
    val webSetupRemainingSec: Int = 0,
    /** Last web setup outcome for the settings row / setup screen
     *  (保存されました etc.); empty while nothing has happened. */
    val webSetupStatusText: String = "",
    /** The 音声/映像 setting: the call path for the main chat.
     *  A call with a destination side chat selected ignores it
     *  and always takes the video path (see callUsesVideo). */
    val videoCallEnabled: Boolean = false,
    /** The transport the current call actually uses, decided
     *  once at call start by DestinationPolicy.useVideoCall and
     *  reset when the call ends. The call screen renders from
     *  this, not from the setting, so a destination call in
     *  "audio" setting still shows as a video call. */
    val callUsesVideo: Boolean = false,
    val avatarAssets: AvatarAssets = AvatarAssets(),
    val liveVideoActive: Boolean = false,
    val liveVideoWidth: Int = 0,
    val liveVideoHeight: Int = 0,
    val videoTransport: String = "",
    val errorSeverity: ErrorSeverity = ErrorSeverity.NONE,
    val errorMessage: String = "",
    val setupOverrideStep: Int? = null, // null = automatic, 1 = Token step, 2 = BLE Pairing step
    val postHangupGuardUntilElapsedMs: Long = 0L,
) {
    val effectiveStage: ScreenStage
        get() = when {
            callPhase != CallPhase.IDLE -> ScreenStage.CALL
            setupOverrideStep != null -> ScreenStage.SETUP
            !hasSdkToken || !isPaired -> ScreenStage.SETUP
            else -> ScreenStage.STANDBY
        }

    val effectiveSetupStep: Int
        get() = setupOverrideStep ?: if (!hasSdkToken) 1 else if (!isPaired) 2 else 3
}

@SuppressLint("StaticFieldLeak")
object EchoMuseRuntime {
    private const val TAG = "EchoMuse"
    private val runtimeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled background coroutine exception", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + runtimeExceptionHandler)
    private val _state = MutableStateFlow(EchoMuseUiState())
    val state: StateFlow<EchoMuseUiState> = _state.asStateFlow()

    private var appContext: Context? = null
    private var store: GadgetStateStore? = null
    private var storeDir: File? = null
    private val soundPlayerLock = Any()
    private var soundPlayer: SoundPlayer? = null
    internal var soundPlayerFactory: () -> SoundPlayer = ::AndroidSoundPlayer
    private var bleServer: AndroidBlePairingServer? = null
    private var pairingCountdownJob: Job? = null
    private var webSetupServer: WebSetupServer? = null
    private var webSetupCountdownJob: Job? = null

    /** AMeDAS actuals (today's column after 17:00): the resolved
     *  station for the region's temperature point, the last try
     *  time (10-minute throttle), and the finished 3-hour blocks
     *  of the current day, cached in memory. */
    private var amedasStationCode: String? = null
    private var amedasStationPointName: String = ""
    @Volatile
    private var amedasLastTryMs: Long = 0L
    private val amedasBlockCache = HashMap<String, String>()
    private var amedasBlockCacheDate: LocalDate? = null
    private val nextControlSessionSeq = AtomicLong(0L)
    private data class OwnedControlSession(
        val ownerKey: String,
        val session: LinkSession,
        val seq: Long,
    )

    private fun GadgetStateStore.matchesPairing(pairingId: String): Boolean =
        loadPairing()?.pairingId == pairingId

    private fun obtainSoundPlayer(): SoundPlayer = synchronized(soundPlayerLock) {
        val current = soundPlayer
        if (current != null && current.state != SoundPlayer.State.CLOSED) {
            current
        } else {
            soundPlayerFactory().also { soundPlayer = it }
        }
    }

    internal val runtimeSoundPlayer: SoundPlayer = object : SoundPlayer {
        override val state: SoundPlayer.State
            get() = synchronized(soundPlayerLock) {
                soundPlayer?.state?.takeIf { it != SoundPlayer.State.CLOSED } ?: SoundPlayer.State.IDLE
            }

        override suspend fun play(mp3: ByteArray, limitMs: Int): Int =
            obtainSoundPlayer().play(mp3, limitMs)
    }

    internal fun closeSoundPlayer() {
        val current = synchronized(soundPlayerLock) {
            soundPlayer.also { soundPlayer = null }
        }
        try {
            (current as? Closeable)?.close()
        } catch (_: Exception) {
        }
    }

    private var linkLoopJob: Job? = null
    private var linkStopDeferred: CompletableDeferred<Unit>? = null
    private val activeControlLink = AtomicReference<OwnedControlSession?>(null)
    @Volatile
    private var activeLinkOwnerKey: String = ""
    @Volatile
    private var avatarSyncOwnerKey: String = ""
    private var tokenRotateJob: Job? = null
    private var audioLoopJob: Job? = null
    private var diagWatchJob: Job? = null
    private var boardJob: Job? = null
    private var boardRefreshJob: Job? = null
    private var calendarRefreshJob: Job? = null
    @Volatile
    private var calendarLastTryMs: Long = 0L
    @Volatile
    private var calendarLastOkMs: Long = 0L

    /** Warning result currently published on the board (mirrors the
     *  warning fields of the state snapshot) and the differing raw
     *  result seen once, awaiting a confirming second sighting
     *  (hysteresis against band flapping). */
    private var publishedWarnings: ActiveWarnings = ActiveWarnings()
    private var pendingWarningSig: String? = null
    @Volatile
    private var areaMasterCache: AreaMaster? = null
    @Volatile
    private var lastRegionOptionsLog: String? = null

    private val callLock = Any()
    private var nextCallGen: Long = 0L
    @Volatile
    private var activeCallGen: Long = 0L
    @Volatile
    private var activeCallOwnerKey: String = ""
    private var activeCallJob: Job? = null
    private var activeCallTrack: AndroidPcm24kTrack? = null

    // ---- Detection event log (see DetectionLogPolicy) ----
    // The wall-clock start of the call the log is waiting to
    // see end, and the false-accept probe of a wake-started
    // call. Both are in-memory only: a call that spans a
    // process death simply never gets its CALL_END line.
    private val detectionLogLock = Any()
    @Volatile
    private var callLogStartMs: Long = 0L
    /** Set by the false-accept watchdog just before it hangs
     *  up, so the CALL_END line can carry the call's loudest
     *  mic input. Consumed (and cleared) by recordCallEnd. */
    @Volatile
    private var callEndMaxRms: Int? = null
    @Volatile
    private var falseAcceptProbe: FalseAcceptPolicy.Probe? = null
    @Volatile
    private var falseAcceptProbeGen: Long = 0L

    private data class PendingEndCall(
        val ownerKey: String,
        val callId: String,
        val bodyBytes: ByteArray,
        val createdAtElapsedMs: Long,
        var attempts: Int = 0,
    )
    private val pendingEndCallsLock = Any()
    private val pendingEndCalls = ArrayDeque<PendingEndCall>()
    private val endCallFlushMutex = Mutex()

    private data class CachedVmTarget(
        val ownerKey: String,
        val vmId: String,
        val vmAuthToken: String,
        val noiseHost: String,
        val apiRoot: String,
        val cachedAtElapsedMs: Long,
    )

    private class PrewarmedVoiceLink(
        val target: CachedVmTarget,
        val session: LinkSession,
        val stopSignal: CompletableDeferred<Unit>,
        val job: Job,
        val createdAtElapsedMs: Long,
    )

    private const val VM_CACHE_MAX_AGE_MS = 25 * 60_000L
    private const val PREWARM_MAX_AGE_MS = 25 * 60_000L
    private const val POST_HANGUP_GUARD_MS = 1_000L
    private const val WAKE_CHIME_MUTE_MS = 340L
    private const val READY_CHIME_MUTE_MS = 190L
    private const val PENDING_END_CALL_TTL_MS = 10 * 60_000L
    private const val AVATAR_SYNC_INTERVAL_MS = 10_000L
    private const val CALL_AVATAR_SYNC_INTERVAL_MS = 2_000L

    private val prewarmLock = Any()
    @Volatile
    private var cachedVmTarget: CachedVmTarget? = null
    private var prewarmedVoiceLink: PrewarmedVoiceLink? = null
    private var prewarmLauncherJob: Job? = null

    @Volatile
    private var currentVoiceCall: RealtimeVoiceCall? = null
    @Volatile
    private var currentVideoCall: RealtimeVideoCall? = null
    private var avatarSyncJob: Job? = null
    private var avatarSyncLoopJob: Job? = null
    private val h264Decoder = AndroidH264SurfaceDecoder(
        onFirstFrameRendered = { w, h ->
            Log.i(TAG, "First live H.264 character frame rendered (${w}x${h})")
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoActive = true, liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
        onVideoSizeChanged = { w, h ->
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
    )
    private val preRollBuffer = PreRollFrameBuffer()
    private val detectorResetRequested = AtomicBoolean(false)

    private val isCallActive: Boolean
        get() = activeCallGen != 0L

    private fun isCallGenActive(gen: Long): Boolean =
        gen != 0L && activeCallGen == gen

    private const val DEVICE_GUIDE_MD = """# Amazon Echo Show 5 (2nd Gen)

A bedside and desk smart display running Echo Muse on LineageOS 18.1 with a 960x480 touchscreen, dual-microphone array, speaker, and local Hey Muse wake-word detection.

- Supports hands-free realtime voice conversations and live captions on screen.
- Supports `echomuse.health` to inspect `sdk_version`, uptime, memory, and wake-word status.
- Supports `board.show` {html} to push an arbitrary HTML layout to the canvas (persists until replaced/cleared) and `board.clear` to return to the default clock board. This is the primary way to show todo lists, live reminders, weather, quota, etc.\n- Supports `display.card` to pin a short note over the canvas.
- Supports `sound.play` to play an MP3 file stored on this VM (up to 512 KiB and 30 seconds)."""

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        var firstInit = false
        synchronized(this) {
            if (appContext == null) {
                appContext = ctx
                val dir = File(ctx.filesDir, "musegadget")
                storeDir = dir
                store = GadgetStateStore(dir)
                firstInit = true
            }
        }
        refreshStateFromDisk()
        loadPersistedPrefs()
        loadPersistedBoard()
        if (firstInit) {
            // Detection log marker: one line per process
            // start, so the log visibly stays alive even in a
            // stretch with no detections at all. Written after
            // the prefs load so it carries the restored
            // sensitivity.
            appendDetectionLog(
                DetectionLogPolicy.serviceStartLine(
                    System.currentTimeMillis(),
                    wakeSensitivityLabel(),
                ),
            )
        }
        ensureBackgroundLoops()
    }

    // Small persisted UI preferences (session limit / wake sensitivity / kiosk),
    // stored in SharedPreferences so they survive process restarts without a rebuild.
    private const val PREFS_NAME = "echomuse_ui_prefs"
    private const val KEY_SESSION_LIMIT_SEC = "session_limit_sec"
    private const val KEY_WAKE_SENSITIVITY = "wake_sensitivity"
    private const val KEY_KIOSK_ENABLED = "kiosk_enabled"
    private const val KEY_DIAG_LOG_ENABLED = "diag_log_enabled"
    private const val KEY_BOARD_ENABLED = "board_enabled"
    private const val KEY_BOARD_PREF_CODE = "board_pref_code"
    private const val KEY_BOARD_PREF_NAME = "board_pref_name"
    private const val KEY_BOARD_AREA_CODE = "board_area_code"
    private const val KEY_BOARD_AREA_NAME = "board_area_name"
    private const val KEY_BOARD_CITY_CODE = "board_city_code"
    private const val KEY_BOARD_CITY_NAME = "board_city_name"
    private const val KEY_BOARD_TEMP_CODE = "board_temp_code"
    private const val KEY_BOARD_TEMP_NAME = "board_temp_name"
    private const val KEY_BOARD_LAT = "board_lat"
    private const val KEY_BOARD_LON = "board_lon"
    private const val KEY_BOARD_GEO_CITY = "board_geo_city"
    private const val KEY_BOARD_REGION_SET = "board_region_set"
    private const val KEY_CALENDAR_ICS_URLS = "calendar_ics_urls"
    private const val KEY_DESTINATION = "destination_chats"
    private const val KEY_SLIDESHOW_MANIFEST = "slideshow_manifest"
    private const val KEY_SLIDESHOW_TRANSITION = "slideshow_transition"
    private const val AREA_MASTER_FILE = "jma_area_master.json"
    private const val AMEDAS_TABLE_FILE = "jma_amedas_table.json"
    private const val SLIDESHOW_DIR = "standby_photos"
    private const val DETECTION_LOG_FILE = "detection_log.txt"
    private val SESSION_LIMIT_CHOICES_SEC = listOf(300, 600, 900, 1800, 3600)

    private fun prefs() = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun loadPersistedPrefs() {
        val p = prefs() ?: return
        val limit = p.getInt(KEY_SESSION_LIMIT_SEC, 300)
            .takeIf { it in SESSION_LIMIT_CHOICES_SEC } ?: 300
        val sensitivity = try {
            WakeSensitivity.valueOf(p.getString(KEY_WAKE_SENSITIVITY, null) ?: WakeSensitivity.HIGH.name)
        } catch (_: Exception) {
            WakeSensitivity.DEFAULT
        }
        val kiosk = p.getBoolean(KEY_KIOSK_ENABLED, true)
        val diagLog = p.getBoolean(KEY_DIAG_LOG_ENABLED, true)
        val board = p.getBoolean(KEY_BOARD_ENABLED, true)
        // Board region: absent keys mean "not selected" (the default);
        // the board shows nothing until the user picks a region.
        val prefCode = p.getString(KEY_BOARD_PREF_CODE, null)
        // MuseBoard default: 板橋区 (Szeto's home) until he picks
        // otherwise; an explicit "not selected" is remembered via
        // KEY_BOARD_REGION_SET and does not resurrect the default.
        // Codes verified against the JMA area master 2026-12-24.
        val region = if (prefCode.isNullOrEmpty()) {
            if (p.getBoolean(KEY_BOARD_REGION_SET, false)) null else BoardRegion(
                prefCode = "130000", prefName = "東京都",
                areaCode = "130010", areaName = "東京地方",
                cityCode = "1311900", cityName = "板橋区",
            )
        } else {
            BoardRegion(
                prefCode = prefCode,
                prefName = p.getString(KEY_BOARD_PREF_NAME, "") ?: "",
                areaCode = p.getString(KEY_BOARD_AREA_CODE, "") ?: "",
                areaName = p.getString(KEY_BOARD_AREA_NAME, "") ?: "",
                cityCode = p.getString(KEY_BOARD_CITY_CODE, "") ?: "",
                cityName = p.getString(KEY_BOARD_CITY_NAME, "") ?: "",
                tempPointCode = p.getString(KEY_BOARD_TEMP_CODE, "") ?: "",
                tempPointName = p.getString(KEY_BOARD_TEMP_NAME, "") ?: "",
                lat = p.getString(KEY_BOARD_LAT, null)?.toDoubleOrNull() ?: 0.0,
                lon = p.getString(KEY_BOARD_LON, null)?.toDoubleOrNull() ?: 0.0,
            )
        }
        val calendarSet = !p.getString(KEY_CALENDAR_ICS_URLS, null).isNullOrBlank()
        _state.update {
            it.copy(sessionLimitSec = limit, wakeSensitivity = sensitivity, kioskEnabled = kiosk, wakeDiagLogEnabled = diagLog, boardEnabled = board, boardRegion = region, calendarIcsSet = calendarSet,
                calendarFetchStatus = if (calendarSet) CalendarFetchStatus.PENDING else CalendarFetchStatus.NOT_CONFIGURED)
        }
        // Destination chats + background slideshow. Only counts
        // and the selected label reach the state; IDs stay in the
        // preferences, photo contents stay in their files.
        val (destEntries, destSelectedId) = DestinationPolicy.parse(p.getString(KEY_DESTINATION, null))
        val destSelected = destEntries.firstOrNull { it.id == destSelectedId }
        val manifest = loadSlideshowManifest()
        val transition = SlideTransition.parse(p.getString(KEY_SLIDESHOW_TRANSITION, null))
        _state.update {
            it.copy(
                destLabel = DestinationPolicy.displayLabel(destSelected),
                destEntryCount = destEntries.size,
                slideshowCount = manifest.entries.size,
                slideshowPinnedIndex = manifest.pinnedIndex(),
                slideshowTransition = transition,
            )
        }
        diagLog(
            "Diag: Destination entries=" + destEntries.size +
                " selected=" + (destSelected != null) +
                ", slideshow photos=" + manifest.entries.size,
        )
        diagLog(
            "Diag: Board region loaded: " + (region?.let {
                "pref=${it.prefCode}(${it.prefName}) area=${it.areaCode}(${it.areaName}) " +
                    "city=${it.cityCode}(${it.cityName})"
            } ?: "not selected")
        )
    }

    private fun persistBoardRegion(region: BoardRegion?) {
        val e = prefs()?.edit() ?: return
        e.putBoolean(KEY_BOARD_REGION_SET, true)
        if (region == null) {
            e.remove(KEY_BOARD_PREF_CODE).remove(KEY_BOARD_PREF_NAME)
                .remove(KEY_BOARD_AREA_CODE).remove(KEY_BOARD_AREA_NAME)
                .remove(KEY_BOARD_CITY_CODE).remove(KEY_BOARD_CITY_NAME)
                .remove(KEY_BOARD_TEMP_CODE).remove(KEY_BOARD_TEMP_NAME)
                .remove(KEY_BOARD_LAT).remove(KEY_BOARD_LON)
                .remove(KEY_BOARD_GEO_CITY)
        } else {
            e.putString(KEY_BOARD_PREF_CODE, region.prefCode)
                .putString(KEY_BOARD_PREF_NAME, region.prefName)
                .putString(KEY_BOARD_AREA_CODE, region.areaCode)
                .putString(KEY_BOARD_AREA_NAME, region.areaName)
                .putString(KEY_BOARD_CITY_CODE, region.cityCode)
                .putString(KEY_BOARD_CITY_NAME, region.cityName)
                .putString(KEY_BOARD_TEMP_CODE, region.tempPointCode)
                .putString(KEY_BOARD_TEMP_NAME, region.tempPointName)
                .putString(KEY_BOARD_LAT, region.lat.toString())
                .putString(KEY_BOARD_LON, region.lon.toString())
        }
        e.apply()
    }

    // ---- MuseBoard canvas ----
    private fun boardFile(): File? = appContext?.let { File(it.filesDir, "board.html") }

    private fun loadPersistedBoard() {
        try {
            val f = boardFile() ?: return
            if (f.exists()) {
                val html = f.readText()
                if (html.isNotBlank()) _state.update { it.copy(boardHtml = html, boardVersion = it.boardVersion + 1) }
            }
        } catch (_: Exception) {}
    }

    /** Push a new canvas layout. Empty html clears back to the default clock board. */
    fun showBoard(html: String) {
        val trimmed = html.take(512 * 1024)
        try {
            val f = boardFile()
            if (trimmed.isBlank()) f?.delete() else f?.writeText(trimmed)
        } catch (_: Exception) {}
        _state.update { it.copy(boardHtml = trimmed, boardVersion = it.boardVersion + 1) }
    }

    fun refreshPermissions() {
        val ctx = appContext ?: return
        val hasMic = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        _state.update { it.copy(hasMicPermission = hasMic) }
        if (hasMic) {
            ensureAudioLoop()
        }
    }

    fun attachVideoSurface(surface: Surface?) {
        h264Decoder.attachSurface(surface)
        if (surface != null) {
            currentVideoCall?.requestKeyframe()
        }
    }

    fun toggleVideoCallMode() {
        _state.update { it.copy(videoCallEnabled = !it.videoCallEnabled) }
    }

    internal fun attachStoreForTest(
        testStore: GadgetStateStore?,
        testStoreDir: File? = null,
        initialState: EchoMuseUiState? = null,
    ) {
        closeSoundPlayer()
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        clearPrewarmedVoiceLink(clearVmCache = true)
        clearPendingEndCalls()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        avatarSyncOwnerKey = ""
        activeCallOwnerKey = ""
        store = testStore
        storeDir = testStoreDir
        if (initialState != null) {
            _state.value = initialState
        }
    }

    fun refreshStateFromDisk() = refreshStateFromDiskInternal(null)

    internal fun refreshStateFromDiskInternal(
        onDuringDiskLoadForTest: (() -> Unit)? = null,
        onBeforeAvatarReconcileForTest: (() -> Unit)? = null,
    ) {
        val st = store ?: return
        val baseDir = storeDir
        val ident = st.loadOrCreateIdentity()
        val token = try { st.loadSdkToken() } catch (_: Exception) { null }
        val initialPairing = st.loadPairing()
        onBeforeAvatarReconcileForTest?.invoke()
        val (reconciledOwner, cachedAvatar) = if (baseDir != null) {
            AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
        } else {
            (st.loadPairing()?.pairingId ?: "") to AvatarAssets()
        }
        val pairing = if ((initialPairing?.pairingId ?: "") == reconciledOwner) {
            initialPairing
        } else {
            st.loadPairing()
        }
        val ownerKey = pairing?.pairingId ?: ""
        val effectiveCachedAvatar = if (cachedAvatar.ownerKey == ownerKey) cachedAvatar else AvatarAssets()
        val hasMic = appContext?.let {
            it.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } ?: _state.value.hasMicPermission
        val masked = if (!token.isNullOrBlank() && token.length >= 16) {
            "${token.take(9)}••••${token.takeLast(4)}"
        } else {
            ""
        }
        onDuringDiskLoadForTest?.invoke()

        _state.update { prev ->
            if ((st.loadPairing()?.pairingId ?: "") != ownerKey) {
                return@update prev
            }
            val sameOwner = ownerKey.isNotEmpty() && prev.pairedOwnerKey == ownerKey
            val hasLiveSession = ownerKey.isNotEmpty() && hasLiveControlSession(ownerKey)
            val effectiveConnected = sameOwner && hasLiveSession && prev.linkConnected
            val effectiveName = if (sameOwner) prev.museName else "Muse"
            prev.copy(
                initialized = true,
                hasMicPermission = hasMic,
                bleName = ident.bleName,
                nodeId = ident.nodeId,
                hasSdkToken = !token.isNullOrBlank(),
                sdkTokenFingerprint = GadgetStateStore.sdkTokenFingerprint(token),
                sdkTokenMasked = masked,
                isPaired = pairing != null,
                pairedOwnerKey = ownerKey,
                pairedUsername = pairing?.username ?: "",
                museName = effectiveName,
                linkConnected = effectiveConnected,
                avatarAssets = if (!sameOwner) {
                    effectiveCachedAvatar
                } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                    prev.avatarAssets
                } else if (effectiveCachedAvatar.hasAnyMedia) {
                    effectiveCachedAvatar
                } else {
                    prev.avatarAssets
                },
                pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                transcriptText = if (sameOwner) prev.transcriptText else "",
                linkStatusText = if (pairing == null) {
                    "未ペアリング"
                } else if (effectiveConnected) {
                    "$effectiveName 接続済み"
                } else {
                    "$effectiveName 接続待機中"
                },
                errorSeverity = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) ErrorSeverity.NONE else prev.errorSeverity,
                errorMessage = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) "" else prev.errorMessage,
            )
        }
    }

    fun setSdkToken(rawToken: String): Result<Unit> {
        val st = store ?: return Result.failure(IllegalStateException("Not initialized"))
        return try {
            st.saveSdkToken(rawToken)
            refreshStateFromDisk()
            _state.update {
                it.copy(
                    setupOverrideStep = if (!it.isPaired) 2 else it.setupOverrideStep,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun openSetupStep(step: Int?) {
        _state.update { it.copy(setupOverrideStep = step) }
        if (step == null && _state.value.pairingWindowOpen) {
            stopBlePairing()
        }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        _state.update { it.copy(wakeWordEnabled = enabled) }
        detectorResetRequested.set(true)
    }

    /** Phone mode is declared by MainActivity when it builds the
     *  portrait (phone) layout. In phone mode the app never pins
     *  itself (no kiosk) and wake-word detection runs only while the
     *  activity is in the foreground, so using the phone normally —
     *  or driving it over adb with the app backgrounded — is never
     *  disturbed by a stray wake-up. On the Echo (landscape) the
     *  activity is resident, so neither gate ever engages there. */
    fun setPhoneMode(enabled: Boolean) {
        if (_state.value.phoneMode == enabled) return
        _state.update { it.copy(phoneMode = enabled) }
        diagLog("Diag: phoneMode -> " + enabled)
    }

    fun setAppForeground(foreground: Boolean) {
        if (_state.value.appForeground == foreground) return
        _state.update { it.copy(appForeground = foreground) }
        diagLog("Diag: appForeground -> " + foreground)
    }

    /** Suspends / resumes wake-word detection from the adb admin
     *  broadcast (ACTION_PAUSE_WAKE / ACTION_RESUME_WAKE), e.g. while
     *  the phone is being driven remotely. In-memory only. */
    fun setWakeAdminSuspended(suspended: Boolean) {
        if (_state.value.wakeAdminSuspended == suspended) return
        _state.update { it.copy(wakeAdminSuspended = suspended) }
        diagLog("Diag: wakeAdminSuspended -> " + suspended)
    }

    // ---- Calendar card (ICS feeds) ----

    /** The configured ICS addresses (one per line in the settings
     *  dialog). The addresses are secrets (anyone holding one can
     *  read that calendar), so they live only in the on-device
     *  preferences and are never logged. Stored values were
     *  validated on the way in; they are re-checked here so an
     *  entry written by an older version (e.g. an http:// address)
     *  is dropped rather than fetched. */
    fun calendarIcsUrls(): List<String> {
        val raw = prefs()?.getString(KEY_CALENDAR_ICS_URLS, null) ?: return emptyList()
        return raw.split('\n').map { it.trim() }
            .filter { it.isNotEmpty() && checkIcsUrl(it) == null }
    }

    /** Raw multi-line text for the settings dialog's editor. */
    fun calendarIcsUrlsText(): String =
        prefs()?.getString(KEY_CALENDAR_ICS_URLS, "") ?: ""

    /**
     * Replaces the configured ICS addresses after validating the
     * whole input against IcsFeedPolicy (count/size limits, https
     * only, no embedded credentials, no non-public literal hosts).
     * An invalid input is rejected as a whole — the stored
     * addresses are left untouched and false is returned; nothing
     * is ever truncated into compliance. An empty input is valid
     * and clears the configuration. Both the settings dialog and
     * the adb broadcast go through here, so the rules cannot drift.
     */
    fun setCalendarIcsUrls(raw: String): Boolean {
        val urls = when (val v = validateCalendarUrlsText(raw)) {
            is IcsUrlsValidation.Ok -> v.urls
            is IcsUrlsValidation.Ng -> {
                diagLog("Diag: Calendar ICS urls rejected: " + v.reason.name)
                return false
            }
        }
        prefs()?.edit()?.putString(KEY_CALENDAR_ICS_URLS, urls.joinToString("\n"))?.apply()
        calendarLastOkMs = 0L
        calendarLastTryMs = 0L
        _state.update {
            it.copy(
                calendarIcsSet = urls.isNotEmpty(),
                calendarEvents = emptyList(),
                calendarFetchStatus = if (urls.isEmpty()) {
                    CalendarFetchStatus.NOT_CONFIGURED
                } else {
                    CalendarFetchStatus.PENDING
                },
            )
        }
        diagLog("Diag: Calendar ICS urls -> " + urls.size + " feed(s)")
        launchCalendarRefresh()
        return true
    }

    // ---- Destination side chat ----
    //
    // Voice calls normally land in the main chat. The user can
    // instead point them at one specific side chat: its ID is
    // stored only in the on-device preferences (the same
    // treatment as the ICS addresses — never in code, logs, or
    // this repository), together with a display label the user
    // picks, and the standby screen shows that label. The ID is
    // handed to the SDK at call start as RealtimeVideoCall's
    // threadId; because the v0.1.0 audio call cannot carry one,
    // a call with a destination selected always takes the video
    // path (DestinationPolicy.useVideoCall). Unset selection =
    // the main chat, whose calls follow the 音声/映像 setting.

    private fun loadDestination(): Pair<List<ChatDestination>, String?> =
        DestinationPolicy.parse(prefs()?.getString(KEY_DESTINATION, null))

    /** The currently selected destination, or null for the main
     *  chat. Runtime-internal: the ID must not leak into the UI
     *  state, pages other than the authenticated editor, or logs. */
    internal fun selectedDestination(): ChatDestination? {
        val (entries, selectedId) = loadDestination()
        return entries.firstOrNull { it.id == selectedId }
    }

    /** Saved destination entries (settings dialog / web editor). */
    fun destinationEntries(): List<ChatDestination> = loadDestination().first

    /** The selected destination's ID for the settings dialog's
     *  editor (empty while unset). */
    fun destinationIdText(): String = selectedDestination()?.id ?: ""

    /** The selected destination's label (empty while unset). */
    fun destinationLabelText(): String = selectedDestination()?.label ?: ""

    private fun persistDestination(entries: List<ChatDestination>, selectedId: String?) {
        prefs()?.edit()
            ?.putString(KEY_DESTINATION, DestinationPolicy.serialize(entries, selectedId))
            ?.apply()
        val selected = entries.firstOrNull { it.id == selectedId }
        _state.update {
            it.copy(
                destLabel = DestinationPolicy.displayLabel(selected),
                destEntryCount = entries.size,
            )
        }
    }

    /**
     * Saves (or updates) a destination entry and selects it.
     * Both the ID and the label go through DestinationPolicy;
     * an invalid pair is rejected as a whole and nothing is
     * stored. Every surface (settings dialog, web page, adb)
     * funnels through here.
     */
    fun setDestination(rawId: String, rawLabel: String): Boolean {
        val id = DestinationPolicy.validateId(rawId) ?: return false
        val label = DestinationPolicy.cleanLabel(rawLabel) ?: return false
        val (entries, _) = loadDestination()
        val next = entries.filter { it.id != id } + ChatDestination(id, label)
        persistDestination(next, id)
        diagLog("Diag: Destination saved (entries=" + next.size + ")")
        return true
    }

    /** Creates a destination with a fresh app-generated ID and
     *  the fixed generated label (see DestinationPolicy), and
     *  selects it. Backs the settings row's create button: no
     *  name input on the device — the chat itself is named
     *  later in the Muse app. */
    fun generateDestinationWithFixedLabel(): Boolean =
        generateDestination(DestinationPolicy.nextGeneratedLabel(loadDestination().first))

    /** Creates a destination with a fresh app-generated ID (for
     *  a brand-new reception chat) and selects it. */
    fun generateDestination(rawLabel: String): Boolean {
        val label = DestinationPolicy.cleanLabel(rawLabel) ?: return false
        val (entries, _) = loadDestination()
        val entry = ChatDestination(DestinationPolicy.newId(), label)
        persistDestination(entries + entry, entry.id)
        diagLog("Diag: Destination generated (entries=" + (entries.size + 1) + ")")
        return true
    }

    /** Selects a saved entry by ID; null selects the main chat.
     *  An ID that is not saved is ignored. */
    fun selectDestination(id: String?) {
        val (entries, _) = loadDestination()
        val next = id?.takeIf { sel -> entries.any { it.id == sel } }
        persistDestination(entries, next)
    }

    /** Back to the main chat; the saved entries are kept. */
    fun clearDestination() = selectDestination(null)

    /** Cycles the selection: main → each saved entry in order →
     *  main. Used by the settings row's switch button. */
    fun cycleDestination() {
        val (entries, selectedId) = loadDestination()
        if (entries.isEmpty()) return
        val idx = entries.indexOfFirst { it.id == selectedId }
        val next = when {
            idx < 0 -> entries.first().id
            idx == entries.lastIndex -> null
            else -> entries[idx + 1].id
        }
        persistDestination(entries, next)
    }

    // ---- Standby background slideshow ----
    //
    // Photos uploaded through the web setup page, cropped to the
    // screen aspect and re-encoded at intake (the originals are
    // never kept), stored only under the app's private files.
    // Nothing about a photo — content, uploaded file name — is
    // logged; the diagnostics below carry counts only.

    private fun slideshowDir(): File? =
        appContext?.let { File(it.filesDir, SLIDESHOW_DIR) }

    /** The stored manifest, reconciled with the files actually
     *  on disk (an entry whose file vanished is dropped, and a
     *  pin pointing at it is cleared). */
    private fun loadSlideshowManifest(): SlideshowManifest {
        val raw = SlideshowManifest.parse(prefs()?.getString(KEY_SLIDESHOW_MANIFEST, null))
        val dir = slideshowDir() ?: return raw
        val existing = raw.entries.filter { File(dir, it.file).isFile }
        val pinConsistent = raw.pinnedFile == null || raw.pinnedIndex() >= 0
        if (existing.size == raw.entries.size && pinConsistent) return raw
        return SlideshowManifest(
            existing,
            raw.pinnedFile?.takeIf { name -> existing.any { it.file == name } },
        )
    }

    private fun persistSlideshow(manifest: SlideshowManifest) {
        prefs()?.edit()
            ?.putString(KEY_SLIDESHOW_MANIFEST, manifest.serialize())
            ?.apply()
        _state.update {
            it.copy(
                slideshowCount = manifest.entries.size,
                slideshowVersion = it.slideshowVersion + 1,
                slideshowPinnedIndex = manifest.pinnedIndex(),
            )
        }
    }

    /** Stored sizes of the slideshow photos, in order (the
     *  settings dialogs label photos by number + size only). */
    fun slideshowEntrySizes(): List<Long> =
        loadSlideshowManifest().entries.map { it.bytes }

    /** The stored photo file for the UI's bitmap decode. */
    fun slideshowPhotoFile(index: Int): File? {
        val entry = loadSlideshowManifest().entries.getOrNull(index) ?: return null
        val file = slideshowDir()?.let { File(it, entry.file) } ?: return null
        return file.takeIf { it.isFile }
    }

    /**
     * Takes one uploaded photo into the slideshow: format sniff,
     * bounds check, portrait refusal, cover-crop to the screen
     * aspect at the chosen anchor, downscale to the stored edge,
     * JPEG re-encode, then the count/total caps judged on the
     * stored size. The outcome is a [SlideAddResult]; the photo's
     * bytes and the uploader's file name are never logged.
     */
    fun addSlideshowPhoto(raw: ByteArray, anchor: CropAnchor): SlideAddResult {
        if (SlideshowPolicy.sniffFormat(raw) == null) return SlideAddResult.BAD_FORMAT
        val dir = slideshowDir() ?: return SlideAddResult.DECODE_FAILED
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return SlideAddResult.DECODE_FAILED
        if (srcW > SlideshowPolicy.MAX_SOURCE_EDGE_PX || srcH > SlideshowPolicy.MAX_SOURCE_EDGE_PX) {
            return SlideAddResult.DECODE_FAILED
        }
        if (SlideshowPolicy.isPortrait(srcW, srcH)) return SlideAddResult.PORTRAIT
        // Decode at a sample size that keeps the crop source at
        // most about twice the stored edge (memory on the Echo
        // is tight; the crop math runs on the decoded size).
        var sample = 1
        while (srcW / (sample * 2) >= SlideshowPolicy.MAX_EDGE_PX * 2 &&
            srcH / (sample * 2) >= SlideshowPolicy.MAX_EDGE_PX * 2
        ) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            raw, 0, raw.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return SlideAddResult.DECODE_FAILED
        return try {
            val dm = appContext?.resources?.displayMetrics
            val targetW = dm?.widthPixels?.takeIf { it > 0 } ?: decoded.width
            val targetH = dm?.heightPixels?.takeIf { it > 0 } ?: decoded.height
            val rect = SlideshowPolicy.coverCrop(decoded.width, decoded.height, targetW, targetH, anchor)
            val cropped = Bitmap.createBitmap(decoded, rect.x, rect.y, rect.width, rect.height)
            val (scaledW, scaledH) = SlideshowPolicy.scaledSize(cropped.width, cropped.height)
            val scaled = if (scaledW != cropped.width || scaledH != cropped.height) {
                Bitmap.createScaledBitmap(cropped, scaledW, scaledH, true)
            } else {
                cropped
            }
            val out = ByteArrayOutputStream()
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, SlideshowPolicy.JPEG_QUALITY, out)) {
                return SlideAddResult.DECODE_FAILED
            }
            val encoded = out.toByteArray()
            val manifest = loadSlideshowManifest()
            if (manifest.entries.size >= SlideshowPolicy.MAX_PHOTOS) {
                return SlideAddResult.TOO_MANY
            }
            if (!SlideshowPolicy.canAccept(manifest.entries.size, manifest.totalBytes, encoded.size)) {
                return SlideAddResult.TOTAL_TOO_LARGE
            }
            dir.mkdirs()
            val name = "p_" + UUID.randomUUID().toString().replace("-", "").take(16) + ".jpg"
            File(dir, name).writeBytes(encoded)
            persistSlideshow(
                SlideshowManifest(manifest.entries + SlideEntry(name, encoded.size.toLong()), manifest.pinnedFile),
            )
            diagLog("Diag: Slideshow photo added (count=" + (manifest.entries.size + 1) + ")")
            SlideAddResult.OK
        } catch (e: Exception) {
            Log.w(TAG, "Slideshow photo intake failed", e)
            SlideAddResult.DECODE_FAILED
        }
    }

    /** Deletes the photos at [indices] (invalid ones are
     *  ignored). Deleting the pinned photo clears the pin (see
     *  SlideshowManifest.without). */
    fun deleteSlideshowPhotos(indices: List<Int>) {
        val dir = slideshowDir() ?: return
        val manifest = loadSlideshowManifest()
        val files = indices.mapNotNull { manifest.entries.getOrNull(it)?.file }.toSet()
        if (files.isEmpty()) return
        for (name in files) {
            try {
                File(dir, name).delete()
            } catch (_: Exception) {
            }
        }
        val next = manifest.without(files)
        persistSlideshow(next)
        diagLog("Diag: Slideshow photos deleted (count=" + next.entries.size + ")")
    }

    /** Pins the photo at [index] (the show stops on it), or
     *  unpins with null (the show resumes). */
    fun setSlideshowPinned(index: Int?) {
        val manifest = loadSlideshowManifest()
        val file = index?.let { manifest.entries.getOrNull(it)?.file }
        if (index != null && file == null) return
        persistSlideshow(manifest.copy(pinnedFile = file))
        diagLog("Diag: Slideshow pin -> " + (file != null))
    }

    /** Sets the slideshow transition pattern (settings row). */
    fun setSlideshowTransition(transition: SlideTransition) {
        prefs()?.edit()?.putString(KEY_SLIDESHOW_TRANSITION, transition.name)?.apply()
        _state.update { it.copy(slideshowTransition = transition) }
    }

    /** Cycles the transition pattern through all choices,
     *  including RANDOM. */
    fun cycleSlideshowTransition() {
        val all = SlideTransition.entries
        val next = all[(all.indexOf(_state.value.slideshowTransition) + 1) % all.size]
        setSlideshowTransition(next)
    }

    private fun launchCalendarRefresh() {
        calendarRefreshJob?.cancel()
        calendarRefreshJob = scope.launch {
            try {
                refreshCalendar(force = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Calendar refresh failed", e)
            }
        }
    }

    // ---- Web setup page (ICS addresses over the LAN) ----

    /**
     * Starts the short-lived web setup page (see WebSetupServer):
     * a fresh PIN and session are generated, the server listens
     * on the LAN for at most WebSetupPolicy.SESSION_MS, and the
     * state carries the PIN/URL/remaining seconds for the setup
     * screen. The PIN is never written to the log. Saving through
     * the page goes through setCalendarIcsUrls, so the IcsFeedPolicy
     * validation applies exactly as for the dialog and adb paths.
     */
    fun startWebSetup() {
        stopWebSetup()
        val session = WebSetupSession.create(System.currentTimeMillis())
        val url = "http://" + pickLanIpv4Address() + ":" + WebSetupPolicy.PORT + "/"
        val core = WebSetupCore(
            session = session,
            nowMs = { System.currentTimeMillis() },
            currentUrlsText = { calendarIcsUrlsText() },
            saveUrls = { raw -> setCalendarIcsUrls(raw) },
            currentDestination = {
                val entries = destinationEntries()
                DestinationView(
                    selectedLabel = selectedDestination()?.label,
                    entries = entries.map { it.id to it.label },
                )
            },
            saveDestination = { id, label -> setDestination(id, label) },
            generateDestination = { label -> generateDestination(label) },
            clearDestination = { clearDestination() },
            slideshowInfo = {
                val manifest = loadSlideshowManifest()
                SlideshowView(
                    sizesBytes = manifest.entries.map { it.bytes },
                    pinnedIndex = manifest.pinnedIndex(),
                )
            },
            addPhoto = { bytes, anchor -> addSlideshowPhoto(bytes, anchor) },
            deletePhotos = { indices -> deleteSlideshowPhotos(indices) },
            pinPhoto = { index -> setSlideshowPinned(index) },
            detectionLogText = { detectionLogText() },
        )
        val server = WebSetupServer(core) { reason -> onWebSetupClosed(reason) }
        webSetupServer = server
        _state.update {
            it.copy(
                webSetupActive = true,
                webSetupPin = session.pin,
                webSetupUrl = url,
                webSetupLogUrl = url + "detection-log?t=" + session.downloadToken,
                webSetupRemainingSec = (WebSetupPolicy.SESSION_MS / 1000L).toInt(),
                webSetupStatusText = "受付中",
            )
        }
        server.start()
        webSetupCountdownJob?.cancel()
        webSetupCountdownJob = scope.launch {
            // Remaining time is recomputed from the session's
            // effective expiry every second, so the photo-work
            // extension (5 -> 10 minutes) shows up on the device
            // screen as soon as it applies.
            while (isActive && _state.value.webSetupActive) {
                delay(1000L)
                val rem = ((core.expiresAtMs - System.currentTimeMillis()) / 1000L).toInt()
                if (rem <= 0) {
                    stopWebSetup()
                    break
                }
                _state.update { s ->
                    if (s.webSetupActive) s.copy(webSetupRemainingSec = rem) else s
                }
            }
        }
        diagLog("Diag: WebSetup started (port " + WebSetupPolicy.PORT + ")")
    }

    /** Stops the web setup page now (screen closed, or the
     *  countdown reached zero). The server thread's onClosed also
     *  fires; both paths are idempotent. */
    fun stopWebSetup() {
        webSetupCountdownJob?.cancel()
        val server = webSetupServer
        webSetupServer = null
        server?.stop()
        _state.update {
            if (it.webSetupActive) {
                it.copy(
                    webSetupActive = false,
                    webSetupRemainingSec = 0,
                    webSetupStatusText = "",
                )
            } else {
                it
            }
        }
    }

    private fun onWebSetupClosed(reason: String) {
        webSetupCountdownJob?.cancel()
        webSetupServer = null
        val text = when (reason) {
            "saved" -> "保存されました"
            "expired" -> "時間切れで終了しました"
            "attempts" -> "PINの試行上限で終了しました"
            "error" -> "開始できませんでした"
            else -> null
        }
        _state.update {
            it.copy(
                webSetupActive = false,
                webSetupRemainingSec = 0,
                webSetupStatusText = text ?: it.webSetupStatusText,
            )
        }
        diagLog("Diag: WebSetup closed: " + reason)
    }

    /** The device's LAN IPv4 address for the setup page URL:
     *  wlan interfaces win; loopback and public addresses are
     *  never used (see pickLanIpv4). */
    private fun pickLanIpv4Address(): String {
        val candidates = ArrayList<Pair<String, String>>()
        try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is java.net.Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { candidates += iface.name to it }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "WebSetup address enumeration failed", e)
        }
        return pickLanIpv4(candidates) ?: "127.0.0.1"
    }

    /**
     * Fetches and re-parses the configured ICS feeds. Runs on the
     * board loop's cadence (and on demand after a settings change).
     * A successful fetch replaces the event list even when it is
     * empty and marks the state OK. On failure the previous list
     * and the OK state are kept only while the last success is
     * within BOARD_STALE_MS; past that — or when no fetch has ever
     * succeeded — the state becomes FAILED and the list is cleared,
     * so the card shows 取得失敗 instead of stale events (unlike
     * the weather board, whose fail-safe is to hide). With no feeds
     * configured the state is NOT_CONFIGURED and nothing is fetched.
     */
    /**
     * Fetches one ICS feed under the IcsFeedPolicy safety rules:
     * the address is re-validated, the host's resolved addresses
     * must all be public (a feed must never steer the fetch at the
     * home LAN or the device itself), redirects are followed
     * manually with the scheme and the resolved addresses
     * re-checked at every hop, and the body is capped at
     * IcsFeedPolicy.MAX_BODY_BYTES. Returns null on any failure.
     * Kept separate from boardHttpGet: the weather board's public
     * endpoints do not need this treatment, the user-supplied
     * calendar addresses do.
     */
    private fun fetchIcsBody(initialUrl: String): String? {
        var current = initialUrl
        var redirects = 0
        while (true) {
            if (checkIcsUrl(current) != null) return null
            val uri = try {
                java.net.URI(current)
            } catch (e: Exception) {
                return null
            }
            val host = uri.host ?: return null
            val addresses = try {
                java.net.InetAddress.getAllByName(host)
            } catch (e: Exception) {
                return null
            }
            if (addresses.isEmpty() || addresses.any { !isPublicInetAddress(it) }) {
                diagLog("Diag: Calendar fetch blocked: non-public resolution")
                return null
            }
            val conn = try {
                (java.net.URL(current).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = IcsFeedPolicy.CONNECT_TIMEOUT_MS
                    readTimeout = IcsFeedPolicy.READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", BoardUrls.BOARD_UA)
                }
            } catch (e: Exception) {
                return null
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return null
                    redirects++
                    if (redirects > IcsFeedPolicy.MAX_REDIRECTS) {
                        diagLog("Diag: Calendar fetch failed: too many redirects")
                        return null
                    }
                    current = try {
                        uri.resolve(location).toString()
                    } catch (e: Exception) {
                        return null
                    }
                    continue
                }
                if (code != 200) return null
                return conn.inputStream.use { input ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    var total = 0
                    var overflow = false
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        total += n
                        if (total > IcsFeedPolicy.MAX_BODY_BYTES) {
                            overflow = true
                            break
                        }
                        buf.write(chunk, 0, n)
                    }
                    if (overflow) null else String(buf.toByteArray(), Charsets.UTF_8)
                }
            } catch (e: Exception) {
                return null
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun refreshCalendar(force: Boolean = false) {
        val urls = calendarIcsUrls()
        if (urls.isEmpty()) {
            if (_state.value.calendarEvents.isNotEmpty() || _state.value.calendarIcsSet ||
                _state.value.calendarFetchStatus != CalendarFetchStatus.NOT_CONFIGURED
            ) {
                _state.update {
                    it.copy(
                        calendarEvents = emptyList(),
                        calendarIcsSet = false,
                        calendarFetchStatus = CalendarFetchStatus.NOT_CONFIGURED,
                    )
                }
            }
            return
        }
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - calendarLastTryMs < 10 * 60_000L) return
        calendarLastTryMs = nowMs
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val windowStart = today.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val windowEnd = today.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
        val merged = ArrayList<CalEvent>()
        var anyOk = false
        for (url in urls) {
            val body = fetchIcsBody(url) ?: continue
            if (!body.contains("BEGIN:VCALENDAR")) {
                // Not an ICS payload (an error page, a login wall,
                // ...): counts as a failed fetch for this feed.
                diagLog("Diag: Calendar fetch failed: not an ICS body")
                continue
            }
            try {
                merged += parseIcsEvents(body, windowStart, windowEnd, zone)
                anyOk = true
            } catch (e: Exception) {
                Log.w(TAG, "Calendar ICS parse failed", e)
            }
        }
        if (anyOk) {
            calendarLastOkMs = nowMs
            val sorted = merged.sortedWith(compareBy({ it.startMs }, { it.summary }))
            if (sorted != _state.value.calendarEvents ||
                _state.value.calendarFetchStatus != CalendarFetchStatus.OK
            ) {
                _state.update {
                    it.copy(calendarEvents = sorted, calendarFetchStatus = CalendarFetchStatus.OK)
                }
            }
            diagLog("Diag: Calendar updated events=" + sorted.size)
        } else if (calendarLastOkMs == 0L ||
            nowMs - calendarLastOkMs > BOARD_STALE_MS
        ) {
            if (_state.value.calendarEvents.isNotEmpty() ||
                _state.value.calendarFetchStatus != CalendarFetchStatus.FAILED
            ) {
                _state.update {
                    it.copy(
                        calendarEvents = emptyList(),
                        calendarFetchStatus = CalendarFetchStatus.FAILED,
                    )
                }
            }
            diagLog("Diag: Calendar fetch failed: card shows failure")
        }
    }

    fun setWakeSensitivity(next: WakeSensitivity) {
        if (_state.value.wakeSensitivity == next) return
        _state.update { it.copy(wakeSensitivity = next) }
        prefs()?.edit()?.putString(KEY_WAKE_SENSITIVITY, next.name)?.apply()
        restartAudioLoop()
    }

    fun setSessionLimitSec(sec: Int) {
        if (sec !in SESSION_LIMIT_CHOICES_SEC) return
        if (_state.value.sessionLimitSec == sec) return
        _state.update { it.copy(sessionLimitSec = sec) }
        prefs()?.edit()?.putInt(KEY_SESSION_LIMIT_SEC, sec)?.apply()
    }

    fun toggleSoftwareMicMuted() {
        _state.update { it.copy(softwareMicMuted = !it.softwareMicMuted) }
        diagLog("Diag: softwareMicMuted -> " + _state.value.softwareMicMuted)
    }

    fun setKioskEnabled(enabled: Boolean) {
        if (_state.value.kioskEnabled == enabled) return
        _state.update { it.copy(kioskEnabled = enabled) }
        prefs()?.edit()?.putBoolean(KEY_KIOSK_ENABLED, enabled)?.apply()
    }

    fun setWakeDiagLogEnabled(enabled: Boolean) {
        if (_state.value.wakeDiagLogEnabled == enabled) return
        _state.update { it.copy(wakeDiagLogEnabled = enabled) }
        prefs()?.edit()?.putBoolean(KEY_DIAG_LOG_ENABLED, enabled)?.apply()
    }

    fun setBoardEnabled(enabled: Boolean) {
        if (_state.value.boardEnabled == enabled) return
        _state.update { it.copy(boardEnabled = enabled) }
        prefs()?.edit()?.putBoolean(KEY_BOARD_ENABLED, enabled)?.apply()
        diagLog("Diag: Board enabled -> " + enabled)
        if (enabled) {
            launchBoardRefresh()
        }
    }

    /** One-shot board refresh (cancels any in-flight event refresh). */
    private fun launchBoardRefresh() {
        boardRefreshJob?.cancel()
        boardRefreshJob = scope.launch {
            try {
                refreshBoard()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Board refresh failed", e)
            }
        }
    }

    // ---- Board region selection (settings cycles) ----

    /** Applies a new region: persist, drop the old region's data, refresh. */
    private fun applyBoardRegion(region: BoardRegion?) {
        _state.update { it.copy(boardRegion = region, board = BoardSnapshot()) }
        publishedWarnings = ActiveWarnings()
        pendingWarningSig = null
        persistBoardRegion(region)
        diagLog(
            "Diag: Board region -> " + (region?.let {
                "pref=${it.prefCode}(${it.prefName}) area=${it.areaCode}(${it.areaName}) " +
                    "city=${it.cityCode}(${it.cityName})"
            } ?: "not selected")
        )
        launchBoardRefresh()
    }

    fun cycleBoardRegionPref() {
        val options = _state.value.boardPrefOptions
        if (options.isEmpty()) {
            diagLog("Diag: Board region pref cycle ignored (options not loaded)")
            launchBoardRefresh()
            return
        }
        val current = _state.value.boardRegion
        val idx = options.indexOfFirst { it.code == current?.prefCode }
        // Cycle order: not selected -> options[0] -> ... -> last -> not selected.
        val next: RegionOption? = when {
            idx < 0 && current == null -> options.first()
            idx < 0 -> options.first()
            idx + 1 < options.size -> options[idx + 1]
            else -> null
        }
        if (next == null) {
            if (current != null) applyBoardRegion(null)
            return
        }
        val master = areaMasterCache
        val areas = master?.officeAreas?.get(next.code).orEmpty()
        val area = areas.firstOrNull() ?: RegionOption(next.code, next.name)
        val cities = master?.areaCities?.get(area.code).orEmpty()
        val city = cities.firstOrNull() ?: RegionOption("", "")
        applyBoardRegion(
            BoardRegion(
                prefCode = next.code,
                prefName = next.name,
                areaCode = area.code,
                areaName = area.name,
                cityCode = city.code,
                cityName = city.name,
            )
        )
    }

    fun cycleBoardRegionArea() {
        val current = _state.value.boardRegion ?: return
        val options = _state.value.boardAreaOptions.ifEmpty {
            areaMasterCache?.officeAreas?.get(current.prefCode).orEmpty()
        }
        if (options.size < 2) return
        val idx = options.indexOfFirst { it.code == current.areaCode }
        val next = options[(idx + 1) % options.size]
        val cities = areaMasterCache?.areaCities?.get(next.code).orEmpty()
        val city = cities.firstOrNull() ?: RegionOption("", "")
        applyBoardRegion(
            current.copy(
                areaCode = next.code,
                areaName = next.name,
                cityCode = city.code,
                cityName = city.name,
                lat = 0.0,
                lon = 0.0,
            )
        )
    }

    fun cycleBoardRegionCity() {
        val current = _state.value.boardRegion ?: return
        val options = _state.value.boardCityOptions
        if (options.size < 2) return
        val idx = options.indexOfFirst { it.code == current.cityCode }
        val next = options[(idx + 1) % options.size]
        applyBoardRegion(
            current.copy(
                cityCode = next.code,
                cityName = next.name,
                lat = 0.0,
                lon = 0.0,
            )
        )
    }

    // Diagnostic logging helper. Event/transition points only;
    // unconditional error logs do not go through here. (The
    // persisted wakeDiagLogEnabled flag still gates it; the
    // settings toggle that used to flip it was replaced by the
    // detection log viewer, and the flag defaults to on.)
    fun diagLog(message: String) {
        if (!_state.value.wakeDiagLogEnabled) return
        try {
            Log.i(TAG, message)
        } catch (_: Exception) {
        }
    }

    // ---- Detection event log ----
    // Always-on ring recording of wake-word detections and
    // call starts/ends into a small file (see
    // DetectionLogPolicy for the format and the cap). This is
    // the persistent counterpart of the logcat Diag output
    // above: logcat rotates within minutes, this file is what
    // the settings viewer and the web download serve.

    private fun detectionLogFile(): File? =
        appContext?.let { File(it.filesDir, DETECTION_LOG_FILE) }

    private fun wakeSensitivityLabel(): String = when (_state.value.wakeSensitivity) {
        WakeSensitivity.LOW -> "低"
        WakeSensitivity.HIGH -> "高"
        else -> "標準"
    }

    /** Appends one line to the detection log (with the cap
     *  trim). Event-rate only — a few lines per call — and
     *  fully guarded: a logging failure must never disturb
     *  detection or a call. */
    private fun appendDetectionLog(line: String) {
        try {
            synchronized(detectionLogLock) {
                val file = detectionLogFile() ?: return
                val current = if (file.isFile) file.readText() else ""
                file.writeText(DetectionLogPolicy.appended(current, line))
            }
        } catch (_: Exception) {
        }
    }

    /** The whole detection log, oldest first ("" while
     *  nothing has been recorded yet). */
    fun detectionLogText(): String = try {
        synchronized(detectionLogLock) {
            val file = detectionLogFile()
            if (file != null && file.isFile) file.readText() else ""
        }
    } catch (_: Exception) {
        ""
    }

    fun detectionLogSizeBytes(): Long = try {
        detectionLogFile()?.takeIf { it.isFile }?.length() ?: 0L
    } catch (_: Exception) {
        0L
    }

    private fun recordCallStart(source: String, callVideo: Boolean) {
        callLogStartMs = System.currentTimeMillis()
        appendDetectionLog(
            DetectionLogPolicy.callStartLine(
                callLogStartMs,
                source,
                if (callVideo) "video" else "audio",
                wakeSensitivityLabel(),
            ),
        )
    }

    /** Writes the CALL_END line for the call [recordCallStart]
     *  opened, if any. [maxRms] is passed only by the
     *  false-accept watchdog, whose end line carries the
     *  loudest input the call ever saw. */
    private fun recordCallEnd(reason: String, maxRms: Int? = null) {
        val startMs = callLogStartMs
        if (startMs <= 0L) return
        callLogStartMs = 0L
        val nowMs = System.currentTimeMillis()
        appendDetectionLog(
            DetectionLogPolicy.callEndLine(
                nowMs,
                reason,
                ((nowMs - startMs) / 1000L).coerceAtLeast(0L),
                maxRms,
            ),
        )
    }

    fun toggleNightDim() {
        _state.update { it.copy(nightDimEnabled = !it.nightDimEnabled) }
    }

    fun startBlePairing(timeoutSec: Int = 600) {
        val ctx = appContext ?: return
        val st = store ?: return
        stopBlePairing()

        val server = AndroidBlePairingServer(
            context = ctx,
            store = st,
            onStatusUpdate = { msg ->
                _state.update { it.copy(pairingStatusText = msg) }
            },
            onProvisionCommitted = {
                handleProvisionCommitted()
            },
            onPairedSuccess = { saved ->
                handlePairingCompleted(expectedOwnerKey = saved.pairingId)
            },
            onClosed = ::handleBleServerClosed,
        )
        try {
            val ident: GadgetIdentity = server.start(timeoutSec)
            bleServer = server
            _state.update {
                it.copy(
                    bleName = ident.bleName,
                    pairingWindowOpen = true,
                    pairingRemainingSec = timeoutSec,
                    pairingStatusText = "BLEアドバタイズ開始中...",
                )
            }
            pairingCountdownJob?.cancel()
            pairingCountdownJob = scope.launch {
                var rem = timeoutSec
                while (rem > 0 && isActive && _state.value.pairingWindowOpen) {
                    delay(1000L)
                    rem -= 1
                    _state.update { s -> if (s.pairingWindowOpen) s.copy(pairingRemainingSec = rem) else s }
                }
            }
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    pairingWindowOpen = false,
                    pairingStatusText = "BLE開始エラー: ${e.message}",
                )
            }
        }
    }

    internal fun handleBleServerClosed(reason: String) {
        pairingCountdownJob?.cancel()
        _state.update {
            it.copy(
                pairingWindowOpen = false,
                pairingRemainingSec = 0,
                pairingStatusText = if (reason.isNotEmpty()) reason else it.pairingStatusText,
            )
        }
    }

    fun stopBlePairing() {
        pairingCountdownJob?.cancel()
        bleServer?.stop()
        bleServer = null
        _state.update { it.copy(pairingWindowOpen = false, pairingRemainingSec = 0) }
    }

    private fun prunePendingEndCallsLocked(now: Long = SystemClock.elapsedRealtime()): String {
        val st = store
        if (st != null) {
            val liveOwner = st.loadPairing()?.pairingId ?: ""
            if (liveOwner.isEmpty()) {
                pendingEndCalls.clear()
            } else {
                pendingEndCalls.removeIf {
                    now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS || it.ownerKey != liveOwner
                }
            }
            return liveOwner
        }
        pendingEndCalls.removeIf { now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS }
        return ""
    }

    internal fun pendingEndCallCountForTest(ownerKey: String? = null): Int =
        synchronized(pendingEndCallsLock) {
            if (ownerKey == null) pendingEndCalls.size
            else pendingEndCalls.count { it.ownerKey == ownerKey }
        }

    private fun evictStaleOwnerResources(newOwnerKey: String) {
        if (newOwnerKey.isEmpty() || (activeLinkOwnerKey.isNotEmpty() && activeLinkOwnerKey != newOwnerKey)) {
            closeSoundPlayer()
        }
        if (newOwnerKey.isEmpty() || (avatarSyncOwnerKey.isNotEmpty() && avatarSyncOwnerKey != newOwnerKey)) {
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
        }
        if (isCallActive && activeCallOwnerKey != newOwnerKey) {
            hangupCall("owner_switched")
        }
        synchronized(pendingEndCallsLock) {
            if (store != null) {
                prunePendingEndCallsLocked()
            } else if (newOwnerKey.isEmpty()) {
                pendingEndCalls.clear()
            } else {
                pendingEndCalls.removeIf { it.ownerKey != newOwnerKey }
            }
        }
        val liveOwner = store?.loadPairing()?.pairingId ?: newOwnerKey
        val cachedOwner = cachedVmTarget?.ownerKey
        val prewarmOwner = synchronized(prewarmLock) { prewarmedVoiceLink?.target?.ownerKey }
        if (liveOwner.isEmpty() ||
            (cachedOwner != null && cachedOwner != liveOwner) ||
            (prewarmOwner != null && prewarmOwner != liveOwner)
        ) {
            clearPrewarmedVoiceLink(clearVmCache = true)
        }
    }

    private fun hasLiveControlSession(ownerKey: String? = null): Boolean {
        val cur = activeControlLink.get() ?: return false
        if (!cur.session.isReadyAndOpen) {
            activeControlLink.compareAndSet(cur, null)
            return false
        }
        return ownerKey == null || cur.ownerKey == ownerKey
    }

    internal fun handleProvisionCommitted() {
        val ownerKey = store?.loadPairing()?.pairingId ?: return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = store?.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDisk()
        if (store?.matchesPairing(ownerKey) != true) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    internal fun handlePairingCompleted(
        expectedOwnerKey: String? = null,
        onDuringDiskLoadForTest: (() -> Unit)? = null,
    ) {
        val st = store
        val current = st?.loadPairing() ?: return
        val ownerKey = current.pairingId
        if (ownerKey.isEmpty() || (expectedOwnerKey != null && expectedOwnerKey != ownerKey)) return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = st.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDiskInternal(onDuringDiskLoadForTest)
        if (!st.matchesPairing(ownerKey)) return
        _state.update { prev ->
            if (!prev.isPaired || prev.pairedOwnerKey != ownerKey || !st.matchesPairing(ownerKey)) {
                prev
            } else {
                prev.copy(
                    pairingWindowOpen = false,
                    pairingRemainingSec = 0,
                    setupOverrideStep = null, // MuseBoard: no setup-step screen; non-null would pin stage=SETUP and disable wake detection
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        if (!st.matchesPairing(ownerKey)) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    fun unpairDevice() {
        hangupCall("unpair")
        stopBlePairing()
        closeSoundPlayer()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        avatarSyncOwnerKey = ""
        val st = store
        st?.unpair()
        val baseDir = storeDir ?: appContext?.let { File(it.filesDir, "musegadget") }
        if (st != null) {
            synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
            if (baseDir != null) {
                AvatarSync.reconcileAndLoadCache(baseDir) { st.loadPairing()?.pairingId ?: "" }
            }
        } else {
            clearPendingEndCalls()
            if (baseDir != null) AvatarSync.clearCache(baseDir)
        }
        clearPrewarmedVoiceLink(clearVmCache = true)
        refreshStateFromDisk()
        _state.update { prev ->
            if (st != null && st.loadPairing() != null) prev
            else prev.copy(
                isPaired = false,
                pairedOwnerKey = "",
                pairedUsername = "",
                linkConnected = false,
                linkStatusText = "未ペアリング",
                museName = "Muse",
                avatarAssets = AvatarAssets(),
                pinnedNotice = "",
                transcriptText = "",
                setupOverrideStep = 2,
            )
        }
    }

    fun reconnectNow() {
        _state.update { it.copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "") }
        restartLinkLoop()
    }

    fun applyUiPreview(mode: String) {
        when (mode) {
            "standby" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        hasSdkToken = true,
                        isPaired = true,
                        linkConnected = true,
                        linkStatusText = "Muse 接続済み",
                        wakeWordEnabled = true,
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                    )
                }
            }
            "speaking" -> _state.update {
                it.copy(
                    callPhase = CallPhase.SPEAKING,
                    transcriptText = "おはようございます。今日の東京は晴れで最高気温は14度です。午前10時から設計レビューの予定が入っています。準備しておきたい資料や確認事項はありますか？",
                )
            }
            "listening" -> _state.update {
                it.copy(
                    callPhase = CallPhase.LISTENING,
                    transcriptText = "",
                    micRms = 1100,
                )
            }
            "reset" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        transcriptText = "",
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                        errorMessage = "",
                    )
                }
                refreshStateFromDisk()
            }
        }
    }

    /** Starts a call. [source] is how it was triggered —
     *  "wake" (wake word), "tap" (the on-screen button) or
     *  "adb" (the admin broadcast) — and is what the
     *  detection log records; only wake-started calls are
     *  subject to the false-accept watchdog. */
    fun startVoiceCall(source: String = "tap") {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed < _state.value.postHangupGuardUntilElapsedMs) {
            return
        }
        val st = store ?: return
        val pairing = st.loadPairing()
        if (pairing == null) {
            _state.update { it.copy(setupOverrideStep = if (it.hasSdkToken) 2 else 1) }
            return
        }
        if (!_state.value.hasMicPermission) {
            _state.update {
                it.copy(
                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                    errorMessage = "マイク権限が許可されていません",
                )
            }
            return
        }

        val callGen: Long
        synchronized(callLock) {
            if (activeCallGen != 0L) {
                return
            }
            if (SystemClock.elapsedRealtime() < _state.value.postHangupGuardUntilElapsedMs) {
                return
            }
            callGen = ++nextCallGen
            activeCallGen = callGen
            activeCallOwnerKey = pairing.pairingId
        }

        closeSoundPlayer()

        // Discard pre-wake audio so the spoken "Hey Muse" wake phrase (and local wake chime)
        // is never transmitted to Muse as a user chat utterance.
        preRollBuffer.startCapture(
            includePreRoll = false,
            muteUntilElapsedMs = SystemClock.elapsedRealtime() + WAKE_CHIME_MUTE_MS,
        )
        detectorResetRequested.set(true)
        wakeDisplayAndBringToFront()
        EarconPlayer.playWakeChime()

        // The transport for this call, decided once here: a
        // selected destination forces the video path (the only
        // one that can carry the thread ID in SDK v0.1.0); the
        // main chat follows the 音声/映像 setting. Kept in the
        // state as callUsesVideo so the call screen renders the
        // path actually used. The destination ID itself is
        // never logged — only that one is set.
        val destSelected = selectedDestination() != null
        val callVideo = DestinationPolicy.useVideoCall(destSelected, _state.value.videoCallEnabled)

        _state.update { s ->
            if (isCallGenActive(callGen)) {
                s.copy(
                    callPhase = CallPhase.CONNECTING,
                    hangupSeconds = 0,
                    callEndsAtElapsedMs = SystemClock.elapsedRealtime() + s.sessionLimitSec * 1000L,
                    transcriptText = "",
                    callUsesVideo = callVideo,
                    liveVideoActive = false,
                    videoTransport = "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            } else s
        }
        diagLog("Diag: Call start sessionLimitSec=" + _state.value.sessionLimitSec)
        diagLog(
            "Diag: Call path: " + when {
                callVideo && destSelected -> "video (destination set; the video path carries the thread_id)"
                callVideo -> "video (main chat, video setting)"
                else -> "audio (main chat, audio setting)"
            },
        )
        recordCallStart(source, callVideo)
        if (source == "wake") {
            // False-accept watchdog (wake-started calls
            // only): once the call connects, if the mic never
            // picks up a person speaking toward the device
            // within FalseAcceptPolicy.WINDOW_MS, the wake is
            // judged a false accept and the call is hung up.
            // The audio loop feeds the probe frame by frame.
            val probe = FalseAcceptPolicy.Probe()
            falseAcceptProbe = probe
            falseAcceptProbeGen = callGen
            scope.launch {
                var connectedAtMs = 0L
                var waitedMs = 0L
                while (isCallGenActive(callGen) && waitedMs < 20_000L) {
                    val phase = _state.value.callPhase
                    if (phase != CallPhase.CONNECTING && phase != CallPhase.WAKING_VM &&
                        phase != CallPhase.IDLE
                    ) {
                        connectedAtMs = SystemClock.elapsedRealtime()
                        break
                    }
                    delay(100L)
                    waitedMs += 100L
                }
                if (connectedAtMs == 0L) return@launch
                while (isCallGenActive(callGen)) {
                    if (probe.heardVoice) return@launch
                    val elapsed = SystemClock.elapsedRealtime() - connectedAtMs
                    if (probe.shouldAutoHangup(elapsed)) {
                        diagLog(
                            "Diag: False-accept watchdog: no voice-level input" +
                                " (maxRms=" + probe.maxRms.toInt() + "), auto hangup",
                        )
                        callEndMaxRms = probe.maxRms.toInt()
                        hangupCall("auto_false_accept")
                        return@launch
                    }
                    delay(200L)
                }
            }
        }

        val launchedJob = scope.launch {
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "echomuse:voicecall")?.apply {
                acquire()
            }
            @Suppress("DEPRECATION")
            val screenWl = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:callscreen",
            )?.apply {
                acquire()
            }
            var track: AndroidPcm24kTrack? = null
            var voiceLinkStop: CompletableDeferred<Unit>? = null
            val callStartMs = SystemClock.elapsedRealtime()
            try {
                val ownerKey = pairing.pairingId
                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                flushPendingEndCalls(ownerKey)

                suspend fun openFreshVoiceSession(allowCache: Boolean): Pair<LinkSession, CompletableDeferred<Unit>>? {
                    if (!isCallGenActive(callGen)) return null
                    var targetVmId = ""
                    var targetToken = ""
                    var targetNoiseHost = ServerHosts.noiseHost(pairing.noiseHost)

                    val cached = cachedVmTarget
                    if (allowCache &&
                        cached != null &&
                        cached.ownerKey == ownerKey &&
                        (SystemClock.elapsedRealtime() - cached.cachedAtElapsedMs) < VM_CACHE_MAX_AGE_MS
                    ) {
                        targetVmId = cached.vmId
                        targetToken = cached.vmAuthToken
                        targetNoiseHost = cached.noiseHost
                        Log.i(TAG, "startVoiceCall: using cached VM target $targetVmId (skip GET /vms)")
                    } else {
                        var (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                        if (!isCallGenActive(callGen)) return null
                        if (status == 401) {
                            val (updated, _) = rotateDeviceTokenWithStatus(pairing)
                            if (!isCallGenActive(callGen) || !st.matchesPairing(ownerKey)) return null
                            if (!updated) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen)) s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = "トークンを更新できませんでした。しばらくして再試行してください。",
                                    ) else s
                                }
                                return null
                            }
                            val refreshed = st.loadPairing()?.takeIf { it.pairingId == ownerKey } ?: return null
                            val retry = MuseApi.fetchVmsWithStatus(refreshed.accessToken, apiRoot)
                            vms = retry.first
                            status = retry.second
                        }
                        if (!isCallGenActive(callGen)) return null
                        if (vms.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = if (isNetworkOnline()) "Muse VM一覧を取得できませんでした (HTTP ${status ?: "接続失敗"})" else "Wi-Fiが切断されています",
                                    )
                                } else s
                            }
                            return null
                        }
                        val targetVm: MuseVmEntry = MuseApi.selectVm(vms, pairing.preferredVmId) ?: vms.first()
                        targetVmId = MuseApi.vmSessionId(targetVm)
                        targetToken = targetVm.vmAuthToken
                        if (targetVmId.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = "接続先Muse VM IDが解決できませんでした",
                                    )
                                } else s
                            }
                            return null
                        }
                        cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                    }

                    val dummyDesc = buildDeviceDescription(pairing.nodeId)
                    for (attempt in 1..2) {
                        if (!isCallGenActive(callGen)) return null
                        val stopDef = CompletableDeferred<Unit>()
                        val candidate = LinkSession(
                            noiseHost = targetNoiseHost,
                            vmId = targetVmId,
                            vmAuthToken = targetToken,
                            device = dummyDesc,
                            registerDevice = false,
                            appId = "hatch-web",
                            ownerGuard = { st.matchesPairing(ownerKey) },
                        )
                        val sessJob = launch {
                            val outcome = candidate.run(stopDef)
                            if (outcome == LinkOutcome.UNREACHABLE && attempt == 1 && isCallGenActive(callGen)) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                st.wake(pairing, targetVmId)
                            }
                        }
                        try {
                            candidate.waitTransportReady(20_000L)
                            if (!isCallGenActive(callGen)) {
                                stopDef.complete(Unit)
                                sessJob.cancel()
                                return null
                            }
                            return candidate to stopDef
                        } catch (e: CancellationException) {
                            stopDef.complete(Unit)
                            sessJob.cancel()
                            throw e
                        } catch (_: Exception) {
                            stopDef.complete(Unit)
                            sessJob.join()
                            if (!isCallGenActive(callGen)) return null
                            if (attempt == 1) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                delay(4000L)
                                if (!isCallGenActive(callGen)) return null
                                val latestAccess = st.loadPairing()?.takeIf { it.pairingId == ownerKey }?.accessToken ?: return null
                                val refreshedVms = MuseApi.fetchVmsWithStatus(latestAccess, apiRoot).first
                                val updated = MuseApi.selectVm(refreshedVms, targetVmId)
                                if (updated != null) {
                                    targetVmId = MuseApi.vmSessionId(updated).ifEmpty { targetVmId }
                                    targetToken = updated.vmAuthToken
                                    cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                                }
                            }
                        }
                    }
                    _state.update { s ->
                        if (isCallGenActive(callGen)) {
                            s.copy(
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = "Muse VMへの接続がタイムアウトしました。しばらくして再試行してください。",
                            )
                        } else s
                    }
                    return null
                }

                if (!isCallGenActive(callGen)) return@launch
                val createdTrack = AndroidPcm24kTrack()
                synchronized(callLock) {
                    if (!isCallGenActive(callGen)) {
                        createdTrack.close()
                        return@launch
                    }
                    track = createdTrack
                    activeCallTrack = createdTrack
                }

                val pcmSource = object : VoicePcmSource {
                    override suspend fun nextFrame(): ByteArray? {
                        while (isCallGenActive(callGen)) {
                            val frame = preRollBuffer.pollTriggeredFrame()
                            if (frame != null) return frame
                            delay(10L)
                        }
                        return null
                    }

                    override fun backlogBytes(): Int? {
                        val b = preRollBuffer.backlogBytes()
                        return if (b > RealtimeVoiceCall.FRAME_BYTES) b else null
                    }
                }

                val silenceTimer = CallSilenceTimer { seconds ->
                    if (isCallGenActive(callGen)) {
                        _state.update { if (isCallGenActive(callGen)) it.copy(hangupSeconds = seconds) else it }
                        Log.i(TAG, "Silence countdown: $seconds")
                    }
                }
                var activeRespId: String? = null
                val transcriptBuilder = StringBuilder()
                var readyReceived = false

                fun buildCall(session: LinkSession, usedPrewarmed: Boolean): RealtimeVoiceCall =
                    RealtimeVoiceCall(
                        session = session,
                        deviceId = pairing.nodeId,
                        screen = true,
                        halfDuplex = true,
                        silenceTimer = silenceTimer,
                        overallTimeoutSec = _state.value.sessionLimitSec.toDouble(),
                        onRemoteCleanupFailed = { failedCallId, bodyBytes ->
                            enqueuePendingEndCall(ownerKey, failedCallId, bodyBytes)
                        },
                        onEvent = { ev ->
                            if (!isCallGenActive(callGen)) return@RealtimeVoiceCall
                            when (ev) {
                                is VoiceCallEvent.Ready -> {
                                    readyReceived = true
                                    val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                    Log.i(TAG, "VoiceCall READY in ${elapsed}ms (prewarmed=$usedPrewarmed)")
                                    preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + READY_CHIME_MUTE_MS)
                                    EarconPlayer.playReadyChime()
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.LISTENING)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.WorkingChanged -> {
                                    _state.update { s ->
                                        if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                        else if (ev.working && s.callPhase != CallPhase.SPEAKING) s.copy(callPhase = CallPhase.THINKING)
                                        else if (!ev.working && s.callPhase == CallPhase.THINKING) s.copy(callPhase = CallPhase.LISTENING)
                                        else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDelta -> {
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (ev.responseId != activeRespId) {
                                        activeRespId = ev.responseId
                                        if (transcriptBuilder.isNotEmpty()) transcriptBuilder.append("\n\n")
                                    }
                                    transcriptBuilder.append(cleaned)
                                    silenceTimer.reply(transcriptBuilder.takeLast(32).toString())
                                    val textNow = transcriptBuilder.toString().takeLast(2400)
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.SPEAKING, transcriptText = textNow)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDone -> {
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (cleaned.isNotEmpty()) {
                                        silenceTimer.reply(cleaned)
                                        if (transcriptBuilder.isEmpty()) {
                                            transcriptBuilder.append(cleaned)
                                        }
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                                s.copy(transcriptText = transcriptBuilder.toString().takeLast(2400))
                                            } else s
                                        }
                                    }
                                }
                                is VoiceCallEvent.AudioLevel -> {
                                    _state.update { s ->
                                        if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                        else {
                                            val nextPhase = when {
                                                ev.speaking -> CallPhase.SPEAKING
                                                s.callPhase == CallPhase.SPEAKING -> CallPhase.LISTENING
                                                else -> s.callPhase
                                            }
                                            s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                        }
                                    }
                                }
                                is VoiceCallEvent.PlaybackFlushed -> {
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.LISTENING)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.InputSuppressed -> Unit
                            }
                        },
                    )

                val useVideoCall = callVideo
                h264Decoder.resetSession()

                suspend fun runOnSession(session: LinkSession, usedPrewarmed: Boolean) {
                    if (!isCallGenActive(callGen)) return
                    if (useVideoCall) {
                        val vcall = RealtimeVideoCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            videoSink = h264Decoder,
                            // Destination side chat: the SDK's
                            // video call carries the thread ID
                            // into the join (see docs/
                            // destination-chat.md). The ID value
                            // itself is never logged.
                            threadId = selectedDestination()?.id,
                            halfDuplex = true,
                            silenceTimer = silenceTimer,
                            overallTimeoutSec = _state.value.sessionLimitSec.toDouble(),
                            onRemoteCleanupFailed = { failedCallId, bodyBytes ->
                                enqueuePendingEndCall(ownerKey, failedCallId, bodyBytes)
                            },
                            onEvent = { ev ->
                                if (!isCallGenActive(callGen)) return@RealtimeVideoCall
                                when (ev) {
                                    is VideoCallEvent.Connected -> {
                                        readyReceived = true
                                        val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                        Log.i(TAG, "VideoCall READY in ${elapsed}ms via ${ev.transport} (prewarmed=$usedPrewarmed)")
                                        preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + READY_CHIME_MUTE_MS)
                                        EarconPlayer.playReadyChime()
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                                s.copy(callPhase = CallPhase.LISTENING, videoTransport = ev.transport)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.VideoFrame -> {
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) &&
                                                s.callPhase != CallPhase.IDLE &&
                                                (s.liveVideoWidth != ev.width || s.liveVideoHeight != ev.height)
                                            ) {
                                                s.copy(liveVideoWidth = ev.width, liveVideoHeight = ev.height)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.AudioLevel -> {
                                        _state.update { s ->
                                            if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                            else {
                                                val nextPhase = if (ev.speaking) CallPhase.SPEAKING else CallPhase.LISTENING
                                                s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                            }
                                        }
                                    }
                                }
                            },
                        )
                        synchronized(callLock) {
                            if (!isCallGenActive(callGen)) return
                            currentVideoCall = vcall
                        }
                        val reason = vcall.run(pcmSource, track!!)
                        Log.i(TAG, "Call finished: $reason")
                    } else {
                        val vcall = buildCall(session, usedPrewarmed)
                        synchronized(callLock) {
                            if (!isCallGenActive(callGen)) return
                            currentVoiceCall = vcall
                        }
                        val reason = vcall.run(pcmSource, track!!)
                        Log.i(TAG, "Call finished: $reason")
                    }
                }

                val prewarmed = takePrewarmedVoiceLink(ownerKey)
                if (prewarmed != null) {
                    voiceLinkStop = prewarmed.stopSignal
                    Log.i(TAG, "startVoiceCall: fast-path prewarmed Noise session (${SystemClock.elapsedRealtime() - callStartMs}ms, video=$useVideoCall)")
                    try {
                        runOnSession(prewarmed.session, usedPrewarmed = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (readyReceived || !isCallGenActive(callGen)) throw e
                        Log.w(TAG, "Prewarmed session failed before Ready (${e.message}); retrying with fresh session")
                        synchronized(callLock) {
                            if (isCallGenActive(callGen)) {
                                currentVoiceCall = null
                                currentVideoCall = null
                            }
                        }
                        voiceLinkStop?.complete(Unit)
                        voiceLinkStop = null
                        cachedVmTarget = null
                        val fresh = openFreshVoiceSession(allowCache = false) ?: return@launch
                        voiceLinkStop = fresh.second
                        runOnSession(fresh.first, usedPrewarmed = false)
                    }
                } else {
                    val fresh = openFreshVoiceSession(allowCache = true) ?: return@launch
                    voiceLinkStop = fresh.second
                    Log.i(TAG, "startVoiceCall: fresh Noise transport ready in ${SystemClock.elapsedRealtime() - callStartMs}ms (video=$useVideoCall)")
                    runOnSession(fresh.first, usedPrewarmed = false)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                if (isCallGenActive(callGen)) {
                    _state.update {
                        it.copy(
                            errorSeverity = ErrorSeverity.NETWORK_WARNING,
                            errorMessage = "通話エラー: ${e.message ?: "切断されました"}",
                        )
                    }
                }
            } finally {
                var endedAsActiveCall = false
                synchronized(callLock) {
                    if (activeCallGen == callGen) {
                        endedAsActiveCall = true
                        activeCallGen = 0L
                        activeCallOwnerKey = ""
                        activeCallJob = null
                        currentVoiceCall = null
                        currentVideoCall = null
                        activeCallTrack = null
                    }
                }
                voiceLinkStop?.complete(Unit)
                try {
                    track?.close()
                } catch (_: Exception) {
                }
                if (endedAsActiveCall) {
                    h264Decoder.resetSession()
                    preRollBuffer.reset()
                    detectorResetRequested.set(true)
                    EarconPlayer.playEndChime()
                    _state.update {
                        it.copy(
                            callPhase = CallPhase.IDLE,
                            hangupSeconds = 0,
                            callEndsAtElapsedMs = 0L,
                            micRms = 0,
                            callUsesVideo = false,
                            liveVideoActive = false,
                            videoTransport = "",
                            postHangupGuardUntilElapsedMs = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS,
                        )
                    }
                    if (_state.value.isPaired && _state.value.linkConnected) {
                        ensurePrewarmedVoiceLink(delayMs = 500L)
                        triggerAvatarSync(delayMs = 1_500L)
                    }
                    recordCallEnd("finished", callEndMaxRms)
                    callEndMaxRms = null
                    falseAcceptProbe = null
                    falseAcceptProbeGen = 0L
                    diagLog("Diag: Call end (call job finished)")
                }
                try {
                    if (screenWl?.isHeld == true) screenWl.release()
                } catch (_: Exception) {
                }
                try {
                    if (wl?.isHeld == true) wl.release()
                } catch (_: Exception) {
                }
            }
        }
        synchronized(callLock) {
            if (activeCallGen == callGen) {
                activeCallJob = launchedJob
            } else {
                launchedJob.cancel()
            }
        }
    }

    private fun wakeDisplayAndBringToFront() {
        val ctx = appContext ?: return
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val pulse = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:wakeword_wakeup",
            )
            pulse?.acquire(10_000L)
        } catch (_: Exception) {
        }
        try {
            val launch = Intent(ctx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            ctx.startActivity(launch)
        } catch (_: Exception) {
        }
    }

    fun bargeInCall() {
        val voice = currentVoiceCall
        val video = currentVideoCall
        if (voice == null && video == null) return
        scope.launch {
            try {
                voice?.bargeIn()
                video?.bargeIn()
            } catch (_: Exception) {
            }
        }
    }

    fun hangupCall(reason: String = "user_hangup") {
        diagLog("Diag: hangupCall reason=" + reason)
        var jobToCancel: Job? = null
        var voiceToStop: RealtimeVoiceCall? = null
        var videoToStop: RealtimeVideoCall? = null
        var trackToRelease: AndroidPcm24kTrack? = null
        var wasActive = false
        val guardUntil = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS

        synchronized(callLock) {
            if (activeCallGen != 0L || _state.value.callPhase != CallPhase.IDLE) {
                wasActive = true
                activeCallGen = 0L
                activeCallOwnerKey = ""
                jobToCancel = activeCallJob
                activeCallJob = null
                voiceToStop = currentVoiceCall
                currentVoiceCall = null
                videoToStop = currentVideoCall
                currentVideoCall = null
                trackToRelease = activeCallTrack
                activeCallTrack = null
            }
        }

        preRollBuffer.reset()
        detectorResetRequested.set(true)
        h264Decoder.resetSession()

        _state.update {
            it.copy(
                callPhase = CallPhase.IDLE,
                hangupSeconds = 0,
                callEndsAtElapsedMs = 0L,
                micRms = 0,
                callUsesVideo = false,
                liveVideoActive = false,
                videoTransport = "",
                postHangupGuardUntilElapsedMs = guardUntil,
            )
        }

        if (wasActive) {
            recordCallEnd(reason, callEndMaxRms)
            callEndMaxRms = null
            falseAcceptProbe = null
            falseAcceptProbeGen = 0L
            EarconPlayer.playEndChime()
        }

        val tr = trackToRelease
        if (tr != null) {
            scope.launch {
                try {
                    tr.close()
                } catch (_: Exception) {
                }
            }
        }
        voiceToStop?.requestHangup(reason)
        videoToStop?.requestHangup(reason)
        jobToCancel?.cancel()

        if (wasActive && _state.value.isPaired && _state.value.linkConnected) {
            ensurePrewarmedVoiceLink(delayMs = 700L)
            triggerAvatarSync(delayMs = 1_500L)
        }
    }

    private fun clearPendingEndCalls() {
        synchronized(pendingEndCallsLock) {
            pendingEndCalls.clear()
        }
    }

    internal fun enqueuePendingEndCall(
        ownerKey: String,
        callId: String,
        bodyBytes: ByteArray,
        autoFlush: Boolean = true,
    ) {
        if (ownerKey.isEmpty()) return
        val st = store
        if (st != null && !st.matchesPairing(ownerKey)) return
        val now = SystemClock.elapsedRealtime()
        val queued = synchronized(pendingEndCallsLock) {
            if (st != null && !st.matchesPairing(ownerKey)) {
                pendingEndCalls.removeIf { it.ownerKey != (st.loadPairing()?.pairingId ?: "") }
                false
            } else {
                pendingEndCalls.removeIf {
                    now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS ||
                        it.ownerKey != ownerKey ||
                        it.callId == callId
                }
                while (pendingEndCalls.size >= 4) {
                    pendingEndCalls.removeFirst()
                }
                pendingEndCalls.addLast(
                    PendingEndCall(
                        ownerKey = ownerKey,
                        callId = callId,
                        bodyBytes = bodyBytes,
                        createdAtElapsedMs = now,
                    )
                )
                true
            }
        }
        if (!queued) return
        Log.w(TAG, "Queued fallback /voice/end-call cleanup for call_id=$callId")
        if (autoFlush) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
    }

    internal suspend fun flushPendingEndCalls(
        ownerKey: String,
        onBeforeSnapshotLockForTest: (() -> Unit)? = null,
        requestTimeoutMs: Long = 5_000L,
    ) = endCallFlushMutex.withLock {
        if (ownerKey.isEmpty()) return@withLock
        val st = store
        if (st != null && !st.matchesPairing(ownerKey)) {
            synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
            return@withLock
        }
        val link = activeControlLink.get() ?: return@withLock
        if (link.ownerKey != ownerKey) return@withLock
        val ctrlSession = link.session
        if (!ctrlSession.isReadyAndOpen) return@withLock
        onBeforeSnapshotLockForTest?.invoke()
        val now = SystemClock.elapsedRealtime()
        val snapshot = synchronized(pendingEndCallsLock) {
            val liveOwner = prunePendingEndCallsLocked(now)
            if (st != null && liveOwner != ownerKey) {
                emptyList()
            } else {
                pendingEndCalls.filter { it.ownerKey == ownerKey }
            }
        }
        for (item in snapshot) {
            if (item.ownerKey != link.ownerKey) continue
            if (st != null && !st.matchesPairing(ownerKey)) break
            if (activeControlLink.get() !== link || !ctrlSession.isReadyAndOpen) break
            var done = false
            try {
                val (status, resp) = ctrlSession.request(
                    method = "POST",
                    path = "/voice/end-call",
                    body = item.bodyBytes,
                    headers = listOf(NoiseHeader("Content-Type", "application/json")),
                    timeoutMs = requestTimeoutMs,
                )
                if (status in 200..299) {
                    val json = runCatching { JSONObject(String(resp, Charsets.UTF_8)) }.getOrNull()
                    val res = json?.optJSONObject("result")
                    if (json?.optBoolean("ok", false) == true && res?.optBoolean("ok", false) == true) {
                        done = true
                        Log.i(TAG, "Fallback /voice/end-call acknowledged for call_id=${item.callId}")
                    }
                } else if (status in 400..499) {
                    done = true
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Fallback /voice/end-call timed out for call_id=${item.callId}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Fallback /voice/end-call retry failed for call_id=${item.callId}: ${e.message}")
            }
            synchronized(pendingEndCallsLock) {
                prunePendingEndCallsLocked()
                val match = pendingEndCalls.firstOrNull { it.callId == item.callId && it.ownerKey == ownerKey }
                if (match != null) {
                    if (done || match.attempts + 1 >= 3) {
                        pendingEndCalls.remove(match)
                    } else {
                        match.attempts += 1
                    }
                }
            }
        }
    }

    private fun sanitizeDisplayText(raw: String): String =
        buildString(raw.length) {
            for (ch in raw) {
                if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
            }
        }

    private fun ensureBackgroundLoops() {
        ensureLinkLoop()
        ensureTokenRotationLoop()
        ensureAvatarSyncLoop()
        ensureDiagWatch()
        ensureBoardLoop()
        if (_state.value.hasMicPermission) {
            ensureAudioLoop()
        }
    }

    // Diag: watch link / pairing-window state transitions and log them once per change.
    private fun ensureDiagWatch() {
        if (diagWatchJob?.isActive == true) return
        diagWatchJob = scope.launch {
            var prevLink: Boolean? = null
            var prevPairing: Boolean? = null
            _state.collect { st ->
                val pl = prevLink
                if (pl != null && pl != st.linkConnected) {
                    diagLog("Diag: linkConnected -> " + st.linkConnected + " (" + st.linkStatusText + ")")
                }
                prevLink = st.linkConnected
                val pp = prevPairing
                if (pp != null && pp != st.pairingWindowOpen) {
                    diagLog("Diag: pairingWindow -> " + if (st.pairingWindowOpen) "open" else "closed")
                }
                prevPairing = st.pairingWindowOpen
            }
        }
    }

    // Standby board (weather / warnings). Fetching follows the tablet
    // boards' cadence: warnings and the precipitation sentence ride the
    // info cadence (15 min from 04:30 to 10:00, hourly otherwise); the
    // forecast refreshes hourly. Fetches are skipped while a call is
    // active; failures keep the last values, but only for up to
    // BOARD_STALE_MS (3h) — past that the element is hidden rather
    // than shown stale. With no region selected, only the region
    // candidate lists are maintained and the board itself stays empty.
    private fun ensureBoardLoop() {
        if (boardJob?.isActive == true) return
        boardJob = scope.launch {
            while (isActive) {
                val cycleMs = infoIntervalMs(LocalDateTime.now())
                try {
                    if (_state.value.boardEnabled && _state.value.callPhase == CallPhase.IDLE) {
                        refreshBoard()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Board refresh failed", e)
                }
                try {
                    refreshCalendar()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Calendar refresh failed", e)
                }
                delay(cycleMs)
            }
        }
    }

    /** JMA area master: memory -> disk cache -> network (and re-cache). */
    private fun loadAreaMaster(): AreaMaster? {
        areaMasterCache?.let { return it }
        val ctx = appContext ?: return null
        val file = File(ctx.filesDir, AREA_MASTER_FILE)
        if (file.isFile) {
            try {
                val parsed = parseAreaMaster(file.readText(Charsets.UTF_8))
                areaMasterCache = parsed
                return parsed
            } catch (e: Exception) {
                Log.w(TAG, "Board area master cache parse failed", e)
            }
        }
        val body = boardHttpGet(BoardUrls.JMA_AREA_MASTER, 20_000, BoardUrls.BOARD_UA)
            ?: return null
        return try {
            val parsed = parseAreaMaster(body)
            areaMasterCache = parsed
            try {
                file.writeText(body, Charsets.UTF_8)
            } catch (_: Exception) {
            }
            diagLog("Diag: Board area master loaded offices=" + parsed.offices.size)
            parsed
        } catch (e: Exception) {
            Log.w(TAG, "Board area master parse failed", e)
            null
        }
    }

    /** True while [region] is still the selected one (same pref/area/city). */
    private fun regionStillCurrent(region: BoardRegion): Boolean {
        val cur = _state.value.boardRegion ?: return false
        return cur.prefCode == region.prefCode &&
            cur.areaCode == region.areaCode &&
            cur.cityCode == region.cityCode
    }

    private fun updateRegionOptions(
        prefOptions: List<RegionOption>,
        areaOptions: List<RegionOption>,
        cityOptions: List<RegionOption>,
    ) {
        val st = _state.value
        if (st.boardPrefOptions == prefOptions &&
            st.boardAreaOptions == areaOptions &&
            st.boardCityOptions == cityOptions
        ) {
            return
        }
        _state.update {
            it.copy(
                boardPrefOptions = prefOptions,
                boardAreaOptions = areaOptions,
                boardCityOptions = cityOptions,
            )
        }
        val sig = "prefs=${prefOptions.size} areas=${areaOptions.size} cities=${cityOptions.size}"
        if (sig != lastRegionOptionsLog) {
            lastRegionOptionsLog = sig
            diagLog("Diag: Board region options $sig")
        }
    }

    /** Identity of a warning result for the publish hysteresis. */
    private fun warningSignature(w: ActiveWarnings): String =
        w.codes.joinToString(",") + "|" + w.level + "|" + w.special + "|" + (w.text ?: "")

    private fun refreshBoard() {
        val master = loadAreaMaster()
        val prefOptions = master?.offices ?: _state.value.boardPrefOptions
        val region = _state.value.boardRegion
        if (region == null) {
            updateRegionOptions(prefOptions, emptyList(), emptyList())
            if (_state.value.board != BoardSnapshot()) {
                _state.update { it.copy(board = BoardSnapshot()) }
            }
            return
        }
        var areaOptions = _state.value.boardAreaOptions
        var cityOptions = _state.value.boardCityOptions

        // Freshness: hide elements whose source has not been refreshed
        // successfully for over BOARD_STALE_MS instead of showing stale
        // data (e.g. during a JMA outage or after a feed format
        // change). A success later in this same pass brings them back.
        val stale = applyBoardStaleness(_state.value.board, System.currentTimeMillis())
        if (stale.hidWeekly || stale.hidPrecip || stale.hidWarnings) {
            _state.update { it.copy(board = stale.board) }
            if (stale.hidWarnings) {
                publishedWarnings = ActiveWarnings()
                pendingWarningSig = null
            }
            if (stale.hidWeekly) diagLog("Diag: Board stale: weekly forecast hidden")
            if (stale.hidPrecip) diagLog("Diag: Board stale: precip hidden")
            if (stale.hidWarnings) diagLog("Diag: Board stale: warnings hidden")
        }

        val nowMs = System.currentTimeMillis()
        if (nowMs - _state.value.board.forecastFetchedAtMs >= 55 * 60_000L) {
            val body = boardHttpGet(region.forecastUrl, 15_000, BoardUrls.BOARD_UA)
            if (body != null && regionStillCurrent(region)) {
                try {
                    // The feed's temperature point drives the heading;
                    // adopt it before parsing so temps resolve at once.
                    var effective = region
                    val point = parseTempPoint(body)
                    if (point != null &&
                        (point.code != region.tempPointCode || point.name != region.tempPointName)
                    ) {
                        effective = region.copy(
                            tempPointCode = point.code,
                            tempPointName = point.name,
                        )
                        _state.update { it.copy(boardRegion = effective) }
                        persistBoardRegion(effective)
                        diagLog("Diag: Board temp point -> " + point.code + "(" + point.name + ")")
                    }
                    val days = parseWeeklyForecast(body, LocalDate.now(), effective)
                    if (days.isNotEmpty() && regionStillCurrent(effective)) {
                        _state.update {
                            it.copy(
                                board = it.board.copy(
                                    weekly = days,
                                    forecastFetchedAtMs = System.currentTimeMillis(),
                                )
                            )
                        }
                        diagLog("Diag: Board forecast updated days=" + days.size)
                    }
                    if (master != null) {
                        val valid = master.officeAreas[region.prefCode]
                            .orEmpty().map { it.code }.toSet() + region.prefCode
                        val feedAreas = parseForecastAreas(body, region.prefCode, valid)
                        if (feedAreas.isNotEmpty()) areaOptions = feedAreas
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Board forecast parse failed", e)
                }
            }
        }
        // AMeDAS actuals for today's column: from 17:00 the
        // short-term forecast no longer carries today's
        // temperatures, so the day's observed extremes at the
        // region's temperature point take their place (rendered
        // in light orange via BoardDay.tempsActual). Any failure
        // leaves the forecast-parsed values untouched — after
        // 17:00 those are null, so the column shows "—" rather
        // than anything stale, per the board's fail-safe rule.
        if (useAmedasActuals(LocalDateTime.now()) && region.tempPointName.isNotEmpty()) {
            val weeklyNow = _state.value.board.weekly
            if (weeklyNow.isNotEmpty() && nowMs - amedasLastTryMs >= 10 * 60_000L) {
                amedasLastTryMs = nowMs
                val extremes = fetchAmedasTodayExtremes(region.tempPointName)
                if (extremes != null && regionStillCurrent(region)) {
                    _state.update { s ->
                        val days = s.board.weekly
                        if (days.isEmpty()) {
                            s
                        } else {
                            val first = days[0].copy(
                                tempMax = extremes.first,
                                tempMin = extremes.second,
                                tempsActual = true,
                            )
                            s.copy(board = s.board.copy(weekly = listOf(first) + days.drop(1)))
                        }
                    }
                    diagLog("Diag: Board AMeDAS actuals applied to today's column")
                }
            }
        }
        val warnBody = boardHttpGet(region.warningUrl, 15_000, BoardUrls.BOARD_UA)
        if (warnBody != null && regionStillCurrent(region)) {
            try {
                val w = parseActiveWarnings(
                    warnBody, region.cityCode, region.areaCode, region.cityName,
                )
                // Hysteresis: a raw result that differs from the
                // published one is published only after the same raw
                // result is seen twice in a row, so a transient feed
                // reordering cannot flap the band. The fetch itself
                // succeeded either way, so the info timestamp (the
                // freshness clock for the band) always advances.
                val rawSig = warningSignature(w)
                val publish = when {
                    rawSig == warningSignature(publishedWarnings) -> {
                        pendingWarningSig = null
                        false
                    }
                    rawSig == pendingWarningSig -> {
                        publishedWarnings = w
                        pendingWarningSig = null
                        true
                    }
                    else -> {
                        pendingWarningSig = rawSig
                        false
                    }
                }
                _state.update {
                    var b = it.board.copy(
                        infoFetchedAtMs = System.currentTimeMillis(),
                    )
                    if (publish) {
                        b = b.copy(
                            warningText = w.text,
                            warningLevel = w.level,
                            specialWarning = w.special,
                        )
                    }
                    it.copy(board = b)
                }
                diagLog(
                    "Diag: Board warnings raw level=" + w.level + " codes=" + w.codes +
                        " published level=" + publishedWarnings.level +
                        " codes=" + publishedWarnings.codes +
                        when {
                            publish -> " (published)"
                            pendingWarningSig != null -> " (change pending)"
                            else -> ""
                        }
                )
            } catch (e: Exception) {
                Log.w(TAG, "Board warning parse failed", e)
            }
            if (master != null) {
                val feedCodes = parseWarningCityCodes(warnBody).toSet()
                val masterCities = master.areaCities[region.areaCode].orEmpty()
                val filtered = masterCities.filter { it.code in feedCodes }
                cityOptions = filtered.ifEmpty { masterCities }
            }
        }
        // Resolve the municipality coordinates (for the precipitation
        // sentence) whenever they are missing or belong to another city.
        var effectiveRegion = _state.value.boardRegion
        if (effectiveRegion != null && regionStillCurrent(region) &&
            (effectiveRegion.lat == 0.0 && effectiveRegion.lon == 0.0 ||
                prefs()?.getString(KEY_BOARD_GEO_CITY, null) != effectiveRegion.cityCode) &&
            effectiveRegion.cityName.isNotEmpty()
        ) {
            val geoBody = boardHttpGet(
                BoardUrls.geocodeUrl(effectiveRegion.cityName), 15_000, BoardUrls.BOARD_UA,
            )
            val coords = geoBody?.let {
                try {
                    parseGeocode(it, effectiveRegion.prefName)
                } catch (e: Exception) {
                    Log.w(TAG, "Board geocode parse failed", e)
                    null
                }
            }
            if (coords != null && regionStillCurrent(region)) {
                val updated = effectiveRegion.copy(lat = coords.first, lon = coords.second)
                _state.update { it.copy(boardRegion = updated) }
                persistBoardRegion(updated)
                prefs()?.edit()?.putString(KEY_BOARD_GEO_CITY, updated.cityCode)?.apply()
                diagLog(
                    "Diag: Board geocode " + updated.cityName +
                        " -> " + coords.first + "," + coords.second
                )
                effectiveRegion = updated
            }
        }
        val meteoRegion = effectiveRegion
        if (meteoRegion != null && regionStillCurrent(region) &&
            !(meteoRegion.lat == 0.0 && meteoRegion.lon == 0.0)
        ) {
            val meteoBody = boardHttpGet(
                BoardUrls.openMeteoUrl(meteoRegion.lat, meteoRegion.lon),
                15_000, BoardUrls.BOARD_UA,
            )
            if (meteoBody != null && regionStillCurrent(region)) {
                try {
                    val tempC = try {
                        parseCurrentTemp(meteoBody)
                    } catch (_: Exception) {
                        null
                    }
                    if (tempC != null && tempC != _state.value.board.currentTempC) {
                        _state.update {
                            it.copy(board = it.board.copy(currentTempC = tempC))
                        }
                    }
                    val text = buildPrecipText(meteoBody, LocalDateTime.now())
                    if (text != null) {
                        // The fetch succeeded: advance the freshness
                        // clock even when the sentence is unchanged.
                        val changed = text != _state.value.board.precipText
                        _state.update {
                            it.copy(
                                board = it.board.copy(
                                    precipText = text,
                                    precipFetchedAtMs = System.currentTimeMillis(),
                                )
                            )
                        }
                        if (changed) diagLog("Diag: Board precip: " + text)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Board precip parse failed", e)
                }
            }
        }
        updateRegionOptions(prefOptions, areaOptions, cityOptions)
    }

    /** Resolves (and caches) the AMeDAS station code for a
     *  temperature point name. The station table is cached on
     *  disk like the area master and only fetched when the point
     *  is unknown; a name with no temperature-observing station
     *  resolves to null and is retried on the next board pass. */
    private fun resolveAmedasStationCode(pointName: String): String? {
        if (amedasStationCode != null && amedasStationPointName == pointName) {
            return amedasStationCode
        }
        val ctx = appContext ?: return null
        val file = File(ctx.filesDir, AMEDAS_TABLE_FILE)
        if (file.isFile) {
            try {
                val code = parseAmedasStationCode(file.readText(Charsets.UTF_8), pointName)
                if (code != null) {
                    amedasStationCode = code
                    amedasStationPointName = pointName
                    return code
                }
            } catch (e: Exception) {
                Log.w(TAG, "AMeDAS table cache parse failed", e)
            }
        }
        val body = boardHttpGet(BoardUrls.JMA_AMEDAS_TABLE, 20_000, BoardUrls.BOARD_UA)
            ?: return null
        val code = try {
            parseAmedasStationCode(body, pointName)
        } catch (e: Exception) {
            Log.w(TAG, "AMeDAS table parse failed", e)
            null
        } ?: return null
        try {
            file.writeText(body, Charsets.UTF_8)
        } catch (_: Exception) {
        }
        amedasStationCode = code
        amedasStationPointName = pointName
        diagLog("Diag: Board AMeDAS station resolved for the temperature point")
        return code
    }

    /**
     * Today's AMeDAS temperature extremes at the region's
     * temperature point, or null on any failure (unknown point,
     * fetch failure, no usable records). Finished 3-hour blocks
     * are cached in memory for the day; the block still in
     * progress is always refetched so the extremes stay current.
     */
    private fun fetchAmedasTodayExtremes(pointName: String): Pair<Int, Int>? {
        val code = resolveAmedasStationCode(pointName) ?: return null
        val now = LocalDateTime.now()
        val today = now.toLocalDate()
        if (amedasBlockCacheDate != today) {
            amedasBlockCache.clear()
            amedasBlockCacheDate = today
        }
        val bodies = ArrayList<String>()
        for (blockHour in listOf(0, 3, 6, 9, 12, 15, 18, 21)) {
            if (blockHour > now.hour) break
            val key = "$today/$blockHour"
            // The block covering [blockHour, blockHour+3) is
            // complete once the clock passes its end.
            val complete = now.hour >= blockHour + 3
            val cached = if (complete) amedasBlockCache[key] else null
            if (cached != null) {
                bodies += cached
                continue
            }
            val body = boardHttpGet(
                BoardUrls.amedasPointUrl(code, today, blockHour), 15_000, BoardUrls.BOARD_UA,
            ) ?: continue
            if (complete) amedasBlockCache[key] = body
            bodies += body
        }
        if (bodies.isEmpty()) return null
        return try {
            parseAmedasDayExtremes(bodies)
        } catch (e: Exception) {
            Log.w(TAG, "AMeDAS extremes parse failed", e)
            null
        }
    }

    private fun ensureAvatarSyncLoop() {
        if (avatarSyncLoopJob?.isActive == true) return
        avatarSyncLoopJob = scope.launch {
            // Interrupt the standby delay on call entry, not on every mic level or phase change.
            state.map { it.callPhase != CallPhase.IDLE }.distinctUntilChanged().collectLatest { inCall ->
                val interval = if (inCall) CALL_AVATAR_SYNC_INTERVAL_MS else AVATAR_SYNC_INTERVAL_MS
                while (isActive) {
                    delay(interval)
                    val current = state.value
                    if (current.isPaired && current.linkConnected) triggerAvatarSync()
                }
            }
        }
    }

    @Synchronized
    private fun triggerAvatarSync(delayMs: Long = 0L) {
        val st = store ?: return
        val baseDir = storeDir ?: return
        if (appContext == null) return
        if (avatarSyncJob?.isActive == true) return
        avatarSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val pairing = st.loadPairing() ?: return@launch
            val link = activeControlLink.get() ?: return@launch
            val ownerKey = pairing.pairingId
            val session = link.session
            if (link.ownerKey != ownerKey || !session.isReadyAndOpen) return@launch
            avatarSyncOwnerKey = ownerKey
            val synced = AvatarSync.sync(session, baseDir, ownerKey) { updated ->
                if (st.matchesPairing(ownerKey)) {
                    _state.update { s ->
                        if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = updated) else s
                    }
                }
            }
            if (st.matchesPairing(ownerKey) && _state.value.avatarAssets != synced) {
                _state.update { s ->
                    if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = synced) else s
                }
            }
        }
    }

    private fun restartLinkLoop(forOwnerKey: String = store?.loadPairing()?.pairingId ?: "", clearVmCache: Boolean = false) {
        clearPrewarmedVoiceLink(clearVmCache = clearVmCache)
        val oldStop = linkStopDeferred
        linkStopDeferred = null
        oldStop?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        activeControlLink.set(null)
        _state.update { s ->
            if (s.isPaired && s.linkConnected) {
                s.copy(
                    linkConnected = false,
                    linkStatusText = "${s.museName} 再接続中...",
                )
            } else {
                s
            }
        }
        activeLinkOwnerKey = forOwnerKey
        ensureLinkLoop()
    }

    private fun cacheVmTarget(
        ownerKey: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        apiRoot: String,
    ) {
        cachedVmTarget = CachedVmTarget(
            ownerKey = ownerKey,
            vmId = vmId,
            vmAuthToken = vmAuthToken,
            noiseHost = noiseHost,
            apiRoot = apiRoot,
            cachedAtElapsedMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun clearPrewarmedVoiceLink(clearVmCache: Boolean) {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            prewarmedVoiceLink?.let { link ->
                link.stopSignal.complete(Unit)
                link.job.cancel()
            }
            prewarmedVoiceLink = null
            if (clearVmCache) {
                cachedVmTarget = null
            }
        }
    }

    private fun takePrewarmedVoiceLink(ownerKey: String): PrewarmedVoiceLink? {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            val existing = prewarmedVoiceLink ?: return null
            prewarmedVoiceLink = null
            val ageMs = SystemClock.elapsedRealtime() - existing.createdAtElapsedMs
            if (existing.target.ownerKey == ownerKey &&
                ageMs < PREWARM_MAX_AGE_MS &&
                existing.session.isReadyAndOpen
            ) {
                return existing
            }
            existing.stopSignal.complete(Unit)
            existing.job.cancel()
            return null
        }
    }

    private fun ensurePrewarmedVoiceLink(delayMs: Long = 0L) {
        val st = store ?: return
        val pairing = st.loadPairing() ?: return
        val target = cachedVmTarget ?: return
        if (isCallActive || !isNetworkOnline()) return
        if (target.ownerKey != pairing.pairingId) return

        synchronized(prewarmLock) {
            val existing = prewarmedVoiceLink
            if (existing != null &&
                existing.target.ownerKey == target.ownerKey &&
                existing.target.vmId == target.vmId &&
                existing.job.isActive &&
                (SystemClock.elapsedRealtime() - existing.createdAtElapsedMs) < PREWARM_MAX_AGE_MS
            ) {
                return
            }
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                if (isCallActive || !isNetworkOnline()) return@launch
                val curTarget = cachedVmTarget ?: return@launch
                val curPairing = st.loadPairing() ?: return@launch
                val ownerKey = curPairing.pairingId
                if (curTarget.ownerKey != ownerKey) return@launch

                val stopDef = CompletableDeferred<Unit>()
                val candidate = LinkSession(
                    noiseHost = curTarget.noiseHost,
                    vmId = curTarget.vmId,
                    vmAuthToken = curTarget.vmAuthToken,
                    device = buildDeviceDescription(curPairing.nodeId),
                    registerDevice = false,
                    appId = "hatch-web",
                    ownerGuard = { st.matchesPairing(ownerKey) },
                )
                val startedAt = SystemClock.elapsedRealtime()
                lateinit var holder: PrewarmedVoiceLink
                val runJob = scope.launch(start = CoroutineStart.LAZY) {
                    val outcome = candidate.run(stopDef)
                    var shouldRewarm = false
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                            shouldRewarm = outcome == LinkOutcome.CLOSED &&
                                _state.value.linkConnected &&
                                !isCallActive &&
                                (SystemClock.elapsedRealtime() - startedAt) >= 15_000L
                        }
                    }
                    if (shouldRewarm) {
                        ensurePrewarmedVoiceLink(delayMs = 5_000L)
                    }
                }
                holder = PrewarmedVoiceLink(
                    target = curTarget,
                    session = candidate,
                    stopSignal = stopDef,
                    job = runJob,
                    createdAtElapsedMs = startedAt,
                )
                synchronized(prewarmLock) {
                    prewarmedVoiceLink?.let { prev ->
                        prev.stopSignal.complete(Unit)
                        prev.job.cancel()
                    }
                    prewarmedVoiceLink = holder
                }
                runJob.start()
                try {
                    candidate.waitTransportReady(20_000L)
                    Log.i(TAG, "Voice Noise session prewarmed in ${SystemClock.elapsedRealtime() - startedAt}ms (vm=${curTarget.vmId})")
                } catch (e: CancellationException) {
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                    }
                    stopDef.complete(Unit)
                    runJob.cancel()
                    throw e
                } catch (_: Exception) {
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                    }
                    stopDef.complete(Unit)
                    runJob.cancel()
                }
            }
        }
    }

    internal fun handleControlRegistered(
        ownerKey: String,
        pairingUsername: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        apiRoot: String,
        session: LinkSession,
        resolvedMuseName: String?,
        sessionSeq: Long = nextControlSessionSeq.incrementAndGet(),
    ) {
        val st = store
        if (ownerKey.isEmpty() || !session.isReadyAndOpen) return
        if (st != null && !st.matchesPairing(ownerKey)) return
        val link = activeControlLink.updateAndGet { cur ->
            when {
                cur == null -> OwnedControlSession(ownerKey, session, sessionSeq)
                cur.ownerKey == ownerKey && cur.session === session -> cur
                cur.ownerKey == ownerKey && cur.session.isReadyAndOpen && cur.seq > sessionSeq -> cur
                else -> OwnedControlSession(ownerKey, session, sessionSeq)
            }
        }
        if (link == null || link.session !== session || !session.isReadyAndOpen) {
            if (link?.session === session && !session.isReadyAndOpen) {
                activeControlLink.compareAndSet(link, null)
            }
            return
        }
        if (st != null && !st.matchesPairing(ownerKey)) {
            activeControlLink.compareAndSet(link, null)
            return
        }
        cacheVmTarget(ownerKey, vmId, vmAuthToken, noiseHost, apiRoot)
        val baseDir = storeDir
        val diskAvatar = if (st != null && baseDir != null) {
            val (liveOwner, loaded) = AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
            if (liveOwner == ownerKey) loaded else return
        } else {
            AvatarAssets()
        }
        val name = resolvedMuseName?.takeIf { it.isNotBlank() } ?: "Muse"
        _state.update { prev ->
            if (activeControlLink.get() !== link || !session.isReadyAndOpen || (st != null && !st.matchesPairing(ownerKey))) {
                prev
            } else {
                val sameOwner = prev.pairedOwnerKey == ownerKey
                prev.copy(
                    isPaired = true,
                    pairedOwnerKey = ownerKey,
                    pairedUsername = pairingUsername,
                    museName = name,
                    linkConnected = true,
                    linkStatusText = "$name 接続済み",
                    avatarAssets = if (!sameOwner) {
                        diskAvatar
                    } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                        prev.avatarAssets
                    } else {
                        diskAvatar
                    },
                    pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                    transcriptText = if (sameOwner) prev.transcriptText else "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        val hasPendingEndCalls = synchronized(pendingEndCallsLock) {
            pendingEndCalls.any { it.ownerKey == ownerKey }
        }
        if (hasPendingEndCalls) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
        if (!isCallActive) ensurePrewarmedVoiceLink()
        triggerAvatarSync()
    }

    private fun ensureLinkLoop() {
        if (appContext == null) return
        if (linkLoopJob?.isActive == true) return
        linkLoopJob = scope.launch {
            var backoffMs = 2000L
            val authGate = AuthRejectionGate()
            while (isActive) {
                val st = store
                val pairing = st?.loadPairing()
                if (st == null || pairing == null) {
                    activeLinkOwnerKey = ""
                    _state.update { it.copy(linkConnected = false, linkStatusText = "未ペアリング") }
                    delay(3000L)
                    continue
                }
                val ownerKey = pairing.pairingId
                activeLinkOwnerKey = ownerKey
                if (!isNetworkOnline()) {
                    if (st.matchesPairing(ownerKey)) {
                        _state.update {
                            it.copy(
                                linkConnected = false,
                                linkStatusText = "Wi-Fi未接続",
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = "Wi-Fiが切断されています",
                            )
                        }
                    }
                    delay(4000L)
                    continue
                }

                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                val (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                if (!isActive || !st.matchesPairing(ownerKey)) continue
                if (authGate.onFetchStatus(ownerKey, status)) {
                    val rotResult = rotateDeviceTokenWithStatus(pairing)
                    val waitMs = authGate.delayAfterRefreshMs(ownerKey, rotResult.first, rotResult.second)
                    if (isActive && waitMs > 0L && st.matchesPairing(ownerKey)) {
                        _state.update {
                            it.copy(
                                linkConnected = false,
                                linkStatusText = "認証更新待機中",
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = if (rotResult.first) {
                                    "サーバーでトークンが拒否されました。しばらくして再試行します。"
                                } else {
                                    "トークン更新に一時失敗しました。再試行します。"
                                },
                            )
                        }
                        delay(waitMs)
                    }
                    continue
                }
                val chosen = MuseApi.selectVm(vms, pairing.preferredVmId)
                val vmId = chosen?.let { MuseApi.vmSessionId(it) } ?: ""
                if (chosen == null || vmId.isEmpty()) {
                    if (st.matchesPairing(ownerKey)) {
                        _state.update { it.copy(linkConnected = false, linkStatusText = "VM取得待機中") }
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                    continue
                }

                val stopDef = CompletableDeferred<Unit>()
                linkStopDeferred = stopDef
                val noiseHost = ServerHosts.noiseHost(pairing.noiseHost)
                val sessionStartMs = SystemClock.elapsedRealtime()
                val sessionSeq = nextControlSessionSeq.incrementAndGet()
                lateinit var session: LinkSession
                session = LinkSession(
                    noiseHost = noiseHost,
                    vmId = vmId,
                    vmAuthToken = chosen.vmAuthToken,
                    device = buildDeviceDescription(pairing.nodeId),
                    registerDevice = true,
                    ownerGuard = { st.matchesPairing(ownerKey) },
                    onRegistered = { resolvedMuseName ->
                        handleControlRegistered(
                            ownerKey = ownerKey,
                            pairingUsername = pairing.username,
                            vmId = vmId,
                            vmAuthToken = chosen.vmAuthToken,
                            noiseHost = noiseHost,
                            apiRoot = apiRoot,
                            session = session,
                            resolvedMuseName = resolvedMuseName,
                            sessionSeq = sessionSeq,
                        )
                    },
                    commands = { buildDeviceCommands(this, ownerKey, runtimeSoundPlayer) },
                    crashReports = st.crashReports,
                )

                val outcome = runControlSession(ownerKey, session, stopDef)
                if (!isActive) break
                if (!st.matchesPairing(ownerKey)) continue

                when (outcome) {
                    LinkOutcome.UNPAIRED -> {
                        if (st.unpairIfOwner(ownerKey)) {
                            handleAuthUnpaired("remote_unpair", "Muse側からペアリングが解除されました")
                        }
                    }
                    LinkOutcome.UNREACHABLE -> {
                        st.wake(pairing, vmId)
                        delay(5000L)
                    }
                    LinkOutcome.STOPPED -> delay(500L)
                    else -> {
                        val livedMs = SystemClock.elapsedRealtime() - sessionStartMs
                        backoffMs = if (livedMs >= 30_000L) 1500L else (backoffMs * 2).coerceAtMost(60_000L)
                        delay(backoffMs)
                    }
                }
            }
        }
    }

    private fun ensureTokenRotationLoop() {
        if (tokenRotateJob?.isActive == true) return
        tokenRotateJob = scope.launch {
            while (isActive) {
                delay(60_000L)
                val pairing = store?.loadPairing() ?: continue
                val ageSec = (System.currentTimeMillis() / 1000L) - pairing.accessTokenSavedAt
                if (ageSec >= 3 * 3600L && isNetworkOnline()) {
                    rotateDeviceTokenWithStatus(pairing)
                }
            }
        }
    }

    internal suspend fun runControlSession(
        ownerKey: String,
        session: LinkSession,
        stopDef: CompletableDeferred<Unit>,
    ): LinkOutcome {
        val st = store
        val outcome = try {
            session.run(stopDef)
        } finally {
            closeSoundPlayer()
            activeControlLink.updateAndGet { cur ->
                if (cur != null && (cur.session === session || !cur.session.isReadyAndOpen)) null else cur
            }
        }
        if (!currentCoroutineContext().isActive) return outcome
        if (st != null && !st.matchesPairing(ownerKey)) return outcome
        _state.update { s ->
            if (hasLiveControlSession(ownerKey)) s
            else s.copy(
                linkConnected = false,
                linkStatusText = if (s.isPaired) "${s.museName} 再接続中..." else "未ペアリング",
            )
        }
        return outcome
    }

    internal fun handleAuthUnpaired(hangupReason: String, message: String) {
        val st = store
        val stillPaired = st?.loadPairing() != null
        if (!stillPaired) {
            stopBlePairing()
            closeSoundPlayer()
            linkStopDeferred?.complete(Unit)
            activeControlLink.set(null)
            val baseDir = storeDir ?: appContext?.let { File(it.filesDir, "musegadget") }
            if (st != null) {
                synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
                if (baseDir != null) {
                    AvatarSync.reconcileAndLoadCache(baseDir) { st.loadPairing()?.pairingId ?: "" }
                }
            } else {
                clearPendingEndCalls()
                if (baseDir != null) AvatarSync.clearCache(baseDir)
            }
            clearPrewarmedVoiceLink(clearVmCache = true)
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
            hangupCall(hangupReason)
        }
        refreshStateFromDisk()
        _state.update { s ->
            if (s.isPaired || st?.loadPairing() != null) s else s.copy(
                pairedOwnerKey = "",
                pairedUsername = "",
                linkConnected = false,
                linkStatusText = "未ペアリング",
                avatarAssets = AvatarAssets(),
                museName = "Muse",
                pinnedNotice = "",
                transcriptText = "",
                setupOverrideStep = if (s.hasSdkToken) 2 else 1,
                errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                pairingStatusText = message,
                errorMessage = message,
            )
        }
    }

    private suspend fun rotateDeviceTokenWithStatus(pairing: SavedPairing): Pair<Boolean, Int?> {
        val st = store ?: return false to null
        val result = st.refresh(pairing)
        if (result.first || result.second == 401) clearPrewarmedVoiceLink(clearVmCache = true)
        if (result.second == 401 && st.loadPairing() == null) {
            handleAuthUnpaired("refresh_rejected", "デバイストークンが拒否されました。再ペアリングしてください。")
        }
        return result
    }

    /** Identity presented to Muse when this device registers. */
    internal data class DeviceIdentity(
        val displayName: String,
        val modelId: String,
        val modelName: String,
    )

    /**
     * Resolve the registration identity from the device's Build values.
     * Echo Show 5 hardware (checkers / cronos) keeps the long-standing
     * Echo identity; anything else (smartphones) presents itself with its
     * own manufacturer + model so paired devices stay distinguishable in
     * the Muse app's device list.
     */
    internal fun deviceIdentity(manufacturer: String?, model: String?, device: String?): DeviceIdentity {
        val maker = manufacturer?.trim().orEmpty()
        val modelTrim = model?.trim().orEmpty()
        val deviceTrim = device?.trim().orEmpty()
        if (deviceTrim == "checkers" || deviceTrim == "cronos" || modelTrim == "Echo Show 5") {
            return DeviceIdentity(
                displayName = "Echo Show 5",
                modelId = "echo-show-5-cronos",
                modelName = "Amazon Echo Show 5 2nd Gen",
            )
        }
        val name = when {
            modelTrim.isEmpty() -> maker
            maker.isEmpty() || modelTrim.startsWith(maker, ignoreCase = true) -> modelTrim
            else -> "$maker $modelTrim"
        }.ifEmpty { "Android Device" }
        val id = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
            .ifEmpty { "android-device" }
        return DeviceIdentity(displayName = name, modelId = id, modelName = name)
    }

    internal fun deviceGuide(identity: DeviceIdentity): String =
        if (identity.modelId == "echo-show-5-cronos") {
            DEVICE_GUIDE_MD
        } else {
            """# ${identity.modelName}

An Android smartphone running MuseBoard: a canvas desk terminal. The standby screen is a full-screen WebView whose layout Muse controls.

- Supports hands-free realtime voice conversations and live captions on screen.
- Supports `echomuse.health` to inspect `sdk_version`, uptime, memory, and wake-word status.
- Supports `board.show` {html} to push an arbitrary HTML layout to the canvas (persists until replaced/cleared) and `board.clear` to return to the default clock board. This is the primary way to show todo lists, live reminders, weather, quota, etc.\n- Supports `display.card` to pin a short note over the canvas.
- Supports `sound.play` to play an MP3 file stored on this VM (up to 512 KiB and 30 seconds)."""
        }

    internal fun buildDeviceDescription(nodeId: String): DeviceDescription =
        buildDeviceDescription(
            nodeId,
            deviceIdentity(Build.MANUFACTURER, Build.MODEL, Build.DEVICE),
        )

    internal fun buildDeviceDescription(nodeId: String, identity: DeviceIdentity): DeviceDescription =
        DeviceDescription(
            nodeId = nodeId,
            displayName = identity.displayName,
            version = MuseApi.APP_VERSION,
            modelId = identity.modelId,
            modelName = identity.modelName,
            guide = deviceGuide(identity),
        )

    internal fun buildDeviceCommands(
        session: LinkSession,
        ownerKey: String,
        player: SoundPlayer,
    ): List<Command> {
        suspend fun invokeGuarded(cmdName: String, params: JSONObject): JSONObject {
            if (store?.matchesPairing(ownerKey) != true) {
                throw CommandFailure("unpaired", "unpaired")
            }
            return executeDeviceCommand(cmdName, params, ownerKey)
        }
        return listOf(
            session.soundPlayCommand(player),
            Command(
                name = "echomuse.health",
                description = "Report muse-gadget-android sdk_version, uptime, JVM memory usage, and Hey Muse wake-word status.",
            ) { params -> invokeGuarded("echomuse.health", params) },
            Command(
                name = "display.card",
                description = "Show or clear a short text note pinned over the MuseBoard canvas.",
                required = mapOf(
                    "text" to Parameter(JsonType.STRING, "Note text to pin on screen, or empty string to clear."),
                ),
            ) { params -> invokeGuarded("display.card", params) },
            Command(
                name = "board.show",
                description = "Push an arbitrary HTML layout to the MuseBoard canvas (full-screen WebView standby). The HTML persists across restarts until replaced or cleared. Use inline CSS/JS only; viewport is the phone screen, portrait or landscape.",
                required = mapOf(
                    "html" to Parameter(JsonType.STRING, "Complete HTML document or fragment to render full-screen on the canvas."),
                ),
            ) { params -> invokeGuarded("board.show", params) },
            Command(
                name = "board.clear",
                description = "Clear the MuseBoard canvas back to the default clock board.",
            ) { params -> invokeGuarded("board.clear", params) },
        )
    }

    internal fun executeDeviceCommand(
        name: String,
        params: JSONObject,
        ownerKey: String? = null,
        onBeforeStateUpdateForTest: (() -> Unit)? = null,
    ): JSONObject {
        return when (name) {
            "echomuse.health" -> {
                val rt = Runtime.getRuntime()
                val s = _state.value
                JSONObject()
                    .put("sdk_version", BuildConfig.MUSE_GADGET_SDK_VERSION)
                    .put("uptime_seconds", SystemClock.elapsedRealtime() / 1000L)
                    .put("jvm_used_mb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
                    .put("wake_word_enabled", s.wakeWordEnabled)
                    .put("wake_listening_active", s.wakeListeningActive)
                    .put("hardware_mic_muted", s.hardwareMicMuted)
            }
            "display.card" -> {
                val st = store
                if (ownerKey != null && st != null && !st.matchesPairing(ownerKey)) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val text = sanitizeDisplayText(params.optString("text", "")).trim().take(200)
                onBeforeStateUpdateForTest?.invoke()
                var accepted = true
                _state.update { prev ->
                    val ownerValid = ownerKey == null ||
                        ((st == null || st.matchesPairing(ownerKey)) &&
                            (prev.pairedOwnerKey == ownerKey || (st == null && prev.pairedOwnerKey.isEmpty())))
                    if (!ownerValid) {
                        accepted = false
                        prev
                    } else {
                        prev.copy(pinnedNotice = text)
                    }
                }
                if (!accepted) {
                    throw CommandFailure("unpaired", "unpaired")
                } else {
                    JSONObject().put("pinned", text)
                }
            }
            "board.show" -> {
                val html = params.optString("html", "")
                if (html.isBlank()) throw CommandFailure("invalid_params", "html is empty")
                showBoard(html)
                JSONObject().put("shown", true).put("bytes", html.toByteArray().size)
            }
            "board.clear" -> {
                showBoard("")
                JSONObject().put("cleared", true)
            }
            else -> throw CommandFailure("unsupported", "unknown command: $name")
        }
    }

    /** If capture is pure digital silence (another app holding the
     *  mic, e.g. echo-muse / muse-gadget-everywhere still installed
     *  and resident), reopen AudioRecord so we recover once the
     *  other app releases it. Real mics never produce exact zeros. */
    fun setServiceRunning(running: Boolean) {
        _state.update { it.copy(serviceRunning = running) }
    }

    fun restartAudioLoopIfSilent(force: Boolean = false) {
        if (force || _state.value.hardwareMicMuted) restartAudioLoop()
    }

    private fun restartAudioLoop() {
        diagLog("Diag: AudioLoop restart requested")
        val prev = audioLoopJob
        audioLoopJob = null
        ensureAudioLoop(waitForPrevious = prev)
    }

    private fun ensureAudioLoop(waitForPrevious: Job? = null) {
        if (audioLoopJob?.isActive == true) return
        audioLoopJob = scope.launch {
            if (waitForPrevious != null) {
                try {
                    waitForPrevious.cancelAndJoin()
                } catch (_: Exception) {
                }
            }
            while (isActive) {
                if (!_state.value.hasMicPermission) {
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(2000L)
                    continue
                }
                var record: AudioRecord? = null
                var detector: WakeWordDetector? = null
                try {
                    val sensitivity = _state.value.wakeSensitivity
                    detector = WakeWordDetector(sensitivity)
                    val capture = AndroidMic24kCapture()
                    record = capture.openRecord()
                    record.startRecording()
                    _state.update { it.copy(audioLoopRunning = true,
                        audioRecordState = "state=" + record.state + " recordingState=" + record.recordingState,
                        micSource = capture.lastSourceName) }
                    diagLog("Diag: AudioLoop start sensitivity=" + sensitivity)

                    val frameShorts = ShortArray(RealtimeVoiceCall.FRAME_SAMPLES) // 960 samples @ 24 kHz = 40 ms
                    // Wake-only adaptive gain: S8 far-field speech can sit
                    // well below the level the wake model expects. Boost
                    // quiet speech toward RMS ~2200 (max x5, slow smoothing,
                    // soft clip) for the detector feed only; call uplink
                    // keeps the raw frame. Loud input -> gain 1, unchanged.
                    val boostedShorts = ShortArray(RealtimeVoiceCall.FRAME_SAMPLES)
                    var wakeGain = 1.0
                    var zeroFrames = 0
                    var consecutiveReadErrors = 0
                    // WakeDiag: diagnostic-only accumulators (no effect on detection behavior).
                    var lastDiagLogMs = 0L
                    var lastMicLevelMs = 0L
                    var diagMaxRms = 0.0

                    while (isActive && _state.value.hasMicPermission) {
                        var readTotal = 0
                        var readErr = 0
                        while (readTotal < frameShorts.size && isActive) {
                            val n = record.read(frameShorts, readTotal, frameShorts.size - readTotal)
                            if (n < 0) {
                                readErr = n
                                break
                            }
                            if (n == 0) {
                                delay(10L)
                                break
                            }
                            readTotal += n
                        }
                        if (readErr < 0) {
                            consecutiveReadErrors += 1
                            if (consecutiveReadErrors >= 5 || readErr == AudioRecord.ERROR_DEAD_OBJECT) {
                                throw IllegalStateException("AudioRecord read failed ($readErr)")
                            }
                            delay(20L)
                            continue
                        }
                        consecutiveReadErrors = 0
                        if (readTotal <= 0) continue

                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (AndroidMic24kCapture.isPureDigitalSilence(frameShorts, readTotal)) {
                            zeroFrames = (zeroFrames + 1).coerceAtMost(1000)
                        } else {
                            zeroFrames = 0
                        }
                        val hwMuted = zeroFrames >= 15 // >= 0.6s pure zero samples from privacy FPGA gate
                        if (zeroFrames >= 375) {
                            // 15s of exact zeros: capture is dead or
                            // another resident app (echo-muse /
                            // muse-gadget-everywhere) holds the mic.
                            // Reopen AudioRecord; if the other app has
                            // released it we recover without reinstall.
                            throw IllegalStateException("pure digital silence 15s, reopening mic (another app may hold it)")
                        }

                        // WakeDiag: track the loudest frame RMS inside the current log window.
                        try {
                            var sumSq = 0.0
                            for (i in 0 until readTotal) {
                                val v = frameShorts[i].toDouble()
                                sumSq += v * v
                            }
                            val rms = kotlin.math.sqrt(sumSq / readTotal)
                            if (rms > diagMaxRms) diagMaxRms = rms
                            if (nowElapsed - lastMicLevelMs >= 150L) {
                                lastMicLevelMs = nowElapsed
                                val lvl = rms.toInt()
                                _state.update { it.copy(micLevelRms = lvl,
                                    zeroFrameCount = zeroFrames,
                                    peakRmsRecent = diagMaxRms.toInt()) }
                            }
                            // False-accept probe: while a
                            // wake-started call runs, feed every
                            // frame's level to its watchdog.
                            val probe = falseAcceptProbe
                            if (probe != null && isCallActive &&
                                falseAcceptProbeGen == activeCallGen
                            ) {
                                probe.onFrameRms(rms)
                            }
                        } catch (_: Exception) {
                        }

                        val callActive = isCallActive
                        if (callActive) {
                            val rawBytes = AndroidMic24kCapture.shortsToLittleEndianBytes(frameShorts, readTotal)
                            // Software mute: replace the uplink PCM with silence.
                            val pcmBytes = if (_state.value.softwareMicMuted) ByteArray(rawBytes.size) else rawBytes
                            preRollBuffer.pushFrame(pcmBytes, nowElapsed)
                        }

                        if (detectorResetRequested.compareAndSet(true, false)) {
                            detector.reset()
                            diagLog("Diag: Detector reset (requested)")
                        }

                        val inCooldown = nowElapsed < _state.value.postHangupGuardUntilElapsedMs
                        val curState = _state.value
                        // Phone mode only: detection pauses while the
                        // activity is not in the foreground (the user
                        // is operating the phone, or it is being
                        // driven over adb with the app backgrounded).
                        val fgGateOk = !curState.phoneMode || curState.appForeground
                        val shouldDetect = !callActive &&
                            !inCooldown &&
                            curState.wakeWordEnabled &&
                            !curState.wakeAdminSuspended &&
                            fgGateOk &&
                            !curState.softwareMicMuted &&
                            curState.isPaired &&
                            curState.effectiveStage == ScreenStage.STANDBY &&
                            !hwMuted

                        var woke = false
                        if (shouldDetect) {
                            var sumSq = 0.0
                            for (i in 0 until readTotal) {
                                val v = frameShorts[i].toDouble()
                                sumSq += v * v
                            }
                            val frameRms = kotlin.math.sqrt(sumSq / readTotal)
                            if (frameRms > 120.0) {
                                val target = (2200.0 / frameRms).coerceIn(1.0, 5.0)
                                wakeGain += (target - wakeGain) * 0.08
                            }
                            woke = if (wakeGain > 1.05) {
                                for (i in 0 until readTotal) {
                                    val v = frameShorts[i] * wakeGain
                                    boostedShorts[i] =
                                        (32767.0 * kotlin.math.tanh(v / 32767.0)).toInt().toShort()
                                }
                                detector.feed24k(boostedShorts, readTotal)
                            } else {
                                detector.feed24k(frameShorts, readTotal)
                            }
                        }

                        val cur = _state.value
                        if (cur.hardwareMicMuted != hwMuted) {
                            diagLog("Diag: hwMuted -> " + hwMuted + " zeroFrames=" + zeroFrames)
                        }
                        var wakeScore = 0f
                        if (woke || cur.wakeListeningActive != shouldDetect || cur.hardwareMicMuted != hwMuted) {
                            val score = if (woke) detector.takePeakScore() else 0f
                            if (woke) wakeScore = score
                            _state.update { s ->
                                s.copy(
                                    wakeListeningActive = shouldDetect,
                                    hardwareMicMuted = hwMuted,
                                    lastWakeScore = if (score > 0f) score else s.lastWakeScore,
                                )
                            }
                        }

                        // WakeDiag: once every ~2 s, log why detection is (not) running.
                        // Gated by the persisted setting; read fresh each time so the
                        // settings toggle takes effect without restarting this loop.
                        try {
                            if (nowElapsed - lastDiagLogMs >= 2000L) {
                                val reason = when {
                                    shouldDetect -> "聆聽中"
                                    callActive -> "通話中"
                                    hwMuted -> "純靜音（咪可能俾另一個app霸住）"
                                    !curState.isPaired -> "未配對"
                                    curState.effectiveStage != ScreenStage.STANDBY -> "stage=" + curState.effectiveStage
                                    !curState.wakeWordEnabled -> "喚醒詞關咗"
                                    curState.softwareMicMuted -> "軟件靜音"
                                    !fgGateOk -> "phoneMode前景gate"
                                    inCooldown -> "掛線冷卻"
                                    curState.wakeAdminSuspended -> "admin暫停"
                                    else -> "未知"
                                }
                                if (_state.value.wakeBlockReason != reason) {
                                    _state.update { it.copy(wakeBlockReason = reason) }
                                }
                            }
                            if (curState.wakeDiagLogEnabled && nowElapsed - lastDiagLogMs >= 2000L) {
                                lastDiagLogMs = nowElapsed
                                Log.i(
                                    TAG,
                                    "Diag: WakeDiag: shouldDetect=" + shouldDetect +
                                        " callActive=" + callActive +
                                        " inCooldown=" + inCooldown +
                                        " wakeWordEnabled=" + curState.wakeWordEnabled +
                                        " adminSuspended=" + curState.wakeAdminSuspended +
                                        " fgGateOk=" + fgGateOk +
                                        " softwareMicMuted=" + curState.softwareMicMuted +
                                        " isPaired=" + curState.isPaired +
                                        " stage=" + curState.effectiveStage +
                                        " hwMuted=" + hwMuted +
                                        " zeroFrames=" + zeroFrames +
                                        " maxRms=" + diagMaxRms.toInt() +
                                        " wakeGain=" + String.format("%.2f", wakeGain) +
                                        " peakScore=" + (detector?.takePeakScore() ?: 0f),
                                )
                                diagMaxRms = 0.0
                            }
                        } catch (_: Exception) {
                        }

                        if (woke && !isCallActive) {
                            detector.reset()
                            diagLog("Diag: Detector reset (wake detected)")
                            appendDetectionLog(
                                DetectionLogPolicy.wakeLine(
                                    System.currentTimeMillis(),
                                    wakeScore,
                                    wakeSensitivityLabel(),
                                ),
                            )
                            startVoiceCall("wake")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Audio capture loop restarting after error: ${e.message}")
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(1500L)
                } finally {
                    _state.update { it.copy(audioLoopRunning = false, wakeListeningActive = false) }
                    try {
                        record?.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        record?.release()
                    } catch (_: Exception) {
                    }
                    try {
                        detector?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun isNetworkOnline(): Boolean {
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

class EchoMuseService : Service() {
    companion object {
        const val CHANNEL_ID = "echomuse_resident"
        const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, EchoMuseService::class.java)
            context.startForegroundService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        EchoMuseRuntime.setServiceRunning(true)
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        EchoMuseRuntime.initialize(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        EchoMuseRuntime.initialize(this)
        EchoMuseRuntime.refreshPermissions()
        return START_STICKY
    }

    override fun onDestroy() {
        EchoMuseRuntime.setServiceRunning(false)
        EchoMuseRuntime.closeSoundPlayer()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Echo Muse 常駐サービス",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Hey Muse ウェイクワード待受と Muse 接続を維持します"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Echo Muse")
            .setContentText("Muse スマートディスプレイ待受中")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}

class AdminCommandReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_SET_TOKEN = "jp.szeto.museboard.ACTION_SET_TOKEN"
        const val ACTION_START_PAIRING = "jp.szeto.museboard.ACTION_START_PAIRING"
        const val ACTION_STOP_PAIRING = "jp.szeto.museboard.ACTION_STOP_PAIRING"
        const val ACTION_START_CALL = "jp.szeto.museboard.ACTION_START_CALL"
        const val ACTION_HANGUP = "jp.szeto.museboard.ACTION_HANGUP"
        const val ACTION_TOGGLE_WAKEWORD = "jp.szeto.museboard.ACTION_TOGGLE_WAKEWORD"
        const val ACTION_PAUSE_WAKE = "jp.szeto.museboard.ACTION_PAUSE_WAKE"
        const val ACTION_RESUME_WAKE = "jp.szeto.museboard.ACTION_RESUME_WAKE"
        const val ACTION_SET_CALENDAR_URLS = "jp.szeto.museboard.ACTION_SET_CALENDAR_URLS"
        const val ACTION_CLEAR_CALENDAR_URLS = "jp.szeto.museboard.ACTION_CLEAR_CALENDAR_URLS"
        const val ACTION_SET_DESTINATION = "jp.szeto.museboard.ACTION_SET_DESTINATION"
        const val ACTION_CLEAR_DESTINATION = "jp.szeto.museboard.ACTION_CLEAR_DESTINATION"
        const val ACTION_GENERATE_DESTINATION = "jp.szeto.museboard.ACTION_GENERATE_DESTINATION"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        EchoMuseRuntime.initialize(context)
        when (act) {
            ACTION_SET_TOKEN -> {
                val tok = intent.getStringExtra("token") ?: ""
                val res = EchoMuseRuntime.setSdkToken(tok)
                resultCode = if (res.isSuccess) 0 else 1
                resultData = if (res.isSuccess) {
                    "OK: ${EchoMuseRuntime.state.value.sdkTokenFingerprint}"
                } else {
                    "ERROR: ${res.exceptionOrNull()?.message}"
                }
            }
            ACTION_START_PAIRING -> {
                EchoMuseRuntime.openSetupStep(2)
                EchoMuseRuntime.startBlePairing()
                resultCode = 0
                resultData = "OK: BLE advertising as ${EchoMuseRuntime.state.value.bleName}"
            }
            ACTION_STOP_PAIRING -> {
                EchoMuseRuntime.stopBlePairing()
                resultCode = 0
                resultData = "OK: stopped"
            }
            ACTION_START_CALL -> {
                EchoMuseRuntime.startVoiceCall("adb")
                resultCode = 0
                resultData = "OK: starting call"
            }
            ACTION_HANGUP -> {
                EchoMuseRuntime.hangupCall()
                resultCode = 0
                resultData = "OK: hangup"
            }
            ACTION_TOGGLE_WAKEWORD -> {
                val next = !EchoMuseRuntime.state.value.wakeWordEnabled
                EchoMuseRuntime.setWakeWordEnabled(next)
                resultCode = 0
                resultData = "OK: wakeWordEnabled=$next"
            }
            ACTION_PAUSE_WAKE -> {
                EchoMuseRuntime.setWakeAdminSuspended(true)
                resultCode = 0
                resultData = "OK: wakeAdminSuspended=true"
            }
            ACTION_RESUME_WAKE -> {
                EchoMuseRuntime.setWakeAdminSuspended(false)
                resultCode = 0
                resultData = "OK: wakeAdminSuspended=false"
            }
            ACTION_SET_CALENDAR_URLS -> {
                // Sets the standby calendar card's ICS addresses
                // (extra "urls": one address per line), saved to the
                // same preferences entry as the settings dialog and
                // fetched immediately. The addresses are secrets —
                // anyone holding one can read that calendar — so,
                // exactly like the SDK token, the values are never
                // logged and never echoed back; only the count is.
                val raw = intent.getStringExtra("urls") ?: ""
                val accepted = EchoMuseRuntime.setCalendarIcsUrls(raw)
                val n = EchoMuseRuntime.calendarIcsUrls().size
                resultCode = if (accepted && n > 0) 0 else 1
                resultData = if (accepted && n > 0) {
                    "OK: $n calendar feed(s) set"
                } else {
                    "ERROR: ICS addresses rejected"
                }
            }
            ACTION_CLEAR_CALENDAR_URLS -> {
                // Back to unconfigured: the calendar card hides.
                EchoMuseRuntime.setCalendarIcsUrls("")
                resultCode = 0
                resultData = "OK: calendar feeds cleared"
            }
            ACTION_SET_DESTINATION -> {
                // Sets the voice-call destination side chat
                // (extras "id" and "label"). The ID is a secret
                // of the same class as the ICS addresses: it is
                // never logged and never echoed back — only the
                // entry count and success/failure are reported.
                val id = intent.getStringExtra("id") ?: ""
                val label = intent.getStringExtra("label") ?: ""
                val accepted = EchoMuseRuntime.setDestination(id, label)
                val n = EchoMuseRuntime.destinationEntries().size
                resultCode = if (accepted) 0 else 1
                resultData = if (accepted) {
                    "OK: destination set (entries=$n)"
                } else {
                    "ERROR: destination rejected"
                }
            }
            ACTION_CLEAR_DESTINATION -> {
                // Back to the main chat; saved entries are kept.
                EchoMuseRuntime.clearDestination()
                resultCode = 0
                resultData = "OK: destination cleared"
            }
            ACTION_GENERATE_DESTINATION -> {
                // Creates a destination with an app-generated ID
                // for a brand-new reception chat (extra "label").
                // The generated ID is deliberately NOT returned:
                // it can be read back only on the device itself
                // (settings dialog / authenticated web editor).
                val label = intent.getStringExtra("label") ?: ""
                val accepted = EchoMuseRuntime.generateDestination(label)
                val n = EchoMuseRuntime.destinationEntries().size
                resultCode = if (accepted) 0 else 1
                resultData = if (accepted) {
                    "OK: destination generated (entries=$n)"
                } else {
                    "ERROR: destination label rejected"
                }
            }
            "jp.szeto.museboard.ACTION_PREVIEW_UI" -> {
                val mode = intent.getStringExtra("mode") ?: "reset"
                EchoMuseRuntime.applyUiPreview(mode)
                resultCode = 0
                resultData = "OK: preview=$mode"
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            EchoMuseService.start(context)
            try {
                context.startActivity(
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }
}
