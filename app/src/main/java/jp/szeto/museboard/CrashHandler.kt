package jp.szeto.museboard

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import kotlin.system.exitProcess

/**
 * Safety net for diagnosing crashes on devices without ADB access
 * (e.g. Galaxy S8 / Android 9 port). Writes the stack trace to
 * crash.txt in the app external files dir (visible over USB /
 * file manager: Android/data/jp.szeto.museboard/files/crash.txt)
 * and shows it on screen via [CrashActivity].
 */
object CrashHandler {
    const val CRASH_FILE = "crash.txt"
    const val EXTRA_TRACE = "trace"

    @Volatile
    private var installed = false

    fun crashFile(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, CRASH_FILE)

    /** True if a crash file exists that has not been shown yet. */
    fun hasUnshownCrash(context: Context): Boolean = try {
        val f = crashFile(context)
        f.exists() && f.lastModified() != context
            .getSharedPreferences("crash_handler", Context.MODE_PRIVATE)
            .getLong("shown_mtime", 0L)
    } catch (_: Exception) {
        false
    }

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val trace = buildString {
                    append("MuseBoard crash\n")
                    append("time=").append(System.currentTimeMillis()).append('\n')
                    append("device=").append(Build.MANUFACTURER).append(' ')
                        .append(Build.MODEL).append('\n')
                    append("android=").append(Build.VERSION.RELEASE)
                        .append(" sdk=").append(Build.VERSION.SDK_INT).append('\n')
                    append("thread=").append(thread.name).append('\n')
                    val sw = StringWriter()
                    throwable.printStackTrace(PrintWriter(sw))
                    append(sw.toString())
                }
                try {
                    crashFile(appContext).writeText(trace)
                } catch (_: Exception) {
                }
                try {
                    File(appContext.filesDir, CRASH_FILE).writeText(trace)
                } catch (_: Exception) {
                }
                try {
                    val intent = Intent(appContext, CrashActivity::class.java).apply {
                        putExtra(EXTRA_TRACE, trace)
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TASK,
                        )
                    }
                    appContext.startActivity(intent)
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
            }
            // Give the crash activity a moment to come up, then die
            // so the broken process does not linger.
            try {
                Thread.sleep(300)
            } catch (_: Exception) {
            }
            if (previous != null && previous.javaClass.name.contains("RuntimeInit")) {
                // Let the platform handler finish the job if present.
                try {
                    previous.uncaughtException(thread, throwable)
                    return@setDefaultUncaughtExceptionHandler
                } catch (_: Exception) {
                }
            }
            Process.killProcess(Process.myPid())
            exitProcess(10)
        }
    }
}

class EchoMuseApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashHandler.install(this)
    }
}

class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val trace = intent?.getStringExtra(CrashHandler.EXTRA_TRACE)
            ?: try {
                CrashHandler.crashFile(this).takeIf { it.exists() }?.readText()
            } catch (_: Exception) {
                null
            }
            ?: "No crash log found."
        // Keep crash.txt on disk for USB/file-manager access, but
        // remember we have shown this one so MainActivity does not
        // loop back here on the next launch.
        try {
            val f = CrashHandler.crashFile(this)
            if (f.exists()) {
                getSharedPreferences("crash_handler", MODE_PRIVATE)
                    .edit().putLong("shown_mtime", f.lastModified()).apply()
            }
        } catch (_: Exception) {
        }
        val text = TextView(this).apply {
            text = "MuseBoard crashed. Please send a photo of this screen.\n\n$trace"
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(32, 32, 32, 32)
        }
        setContentView(ScrollView(this).apply { addView(text) })
    }
}
