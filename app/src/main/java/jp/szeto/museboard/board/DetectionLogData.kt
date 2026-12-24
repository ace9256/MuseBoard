package jp.szeto.museboard.board

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The wake-word detection event log: a small, always-on,
 * size-capped ring log kept in a file in the app's private
 * storage so false-accept frequency can be reviewed over
 * weeks (the logcat diagnostic output rotates away within
 * minutes and cannot serve as history).
 *
 * One event per line, oldest first:
 *
 *   2026-12-23 17:05:00 SERVICE_START sensitivity=標準
 *   2026-12-23 16:43:44 WAKE score=0.812 sensitivity=標準
 *   2026-12-23 16:43:44 CALL_START source=wake path=video sensitivity=標準
 *   2026-12-23 16:43:56 CALL_END reason=user_hangup durationSec=12
 *   2026-12-23 16:50:03 CALL_END reason=auto_false_accept durationSec=6 maxRms=812
 *
 * Only detection / call lifecycle facts are recorded — never
 * a destination ID, an ICS address, or a token. When the file
 * grows past [MAX_BYTES], the oldest complete lines are
 * dropped; a line is never cut in half.
 */
object DetectionLogPolicy {

    /** Hard cap of the log file: 512 KiB. One line is roughly
     *  60–90 bytes, so the cap holds several thousand events —
     *  months of ordinary use. */
    const val MAX_BYTES = 512 * 1024

    fun formatTimestamp(epochMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(epochMs))

    /** Marker written once per process start, so a reader can
     *  tell the recording itself is alive even in a period
     *  with no detections. */
    fun serviceStartLine(epochMs: Long, sensitivityLabel: String): String =
        "${formatTimestamp(epochMs)} SERVICE_START sensitivity=$sensitivityLabel"

    /** A wake-word detection. [score] is the detector's peak
     *  score for the phrase; [sensitivityLabel] is the wake
     *  sensitivity in effect （低／標準／高）. */
    fun wakeLine(epochMs: Long, score: Float, sensitivityLabel: String): String =
        "${formatTimestamp(epochMs)} WAKE score=${"%.3f".format(Locale.US, score)}" +
            " sensitivity=$sensitivityLabel"

    /** A call actually started. [source] is wake / tap / adb —
     *  how the call was triggered; [path] is video / audio —
     *  the transport the call took. */
    fun callStartLine(epochMs: Long, source: String, path: String, sensitivityLabel: String): String =
        "${formatTimestamp(epochMs)} CALL_START source=$source path=$path" +
            " sensitivity=$sensitivityLabel"

    /** A call ended. [reason] is the hangup reason
     *  (user_hangup, auto_false_accept, finished, ...);
     *  [maxRms] is set only for the false-accept auto-hangup,
     *  where the loudest mic input of the call explains why
     *  the call was judged not to be a person speaking. */
    fun callEndLine(epochMs: Long, reason: String, durationSec: Long, maxRms: Int? = null): String =
        "${formatTimestamp(epochMs)} CALL_END reason=$reason durationSec=$durationSec" +
            (maxRms?.let { " maxRms=$it" } ?: "")

    /**
     * Returns [current] with [line] appended (and a trailing
     * newline), trimmed to at most [maxBytes] UTF-8 bytes by
     * dropping the oldest complete lines. The newest line is
     * always kept, even if it alone exceeded the cap.
     */
    fun appended(current: String, line: String, maxBytes: Int = MAX_BYTES): String {
        val combined = buildString {
            append(current)
            if (current.isNotEmpty() && !current.endsWith("\n")) append('\n')
            append(line)
            append('\n')
        }
        if (combined.toByteArray(Charsets.UTF_8).size <= maxBytes) return combined
        val lines = combined.split('\n').dropLastWhile { it.isEmpty() }
        var total = lines.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 }
        var drop = 0
        while (total > maxBytes && drop < lines.size - 1) {
            total -= lines[drop].toByteArray(Charsets.UTF_8).size + 1
            drop++
        }
        return lines.drop(drop).joinToString(separator = "\n", postfix = "\n")
    }

    /**
     * The on-device viewer's rendering of the file: newest
     * first, so the latest events are visible without
     * scrolling. The file itself (and the download) stays
     * oldest-first.
     */
    fun displayText(fileText: String): String =
        fileText.split('\n').filter { it.isNotEmpty() }.asReversed().joinToString("\n")
}

/**
 * The false-accept watchdog for wake-word-started calls.
 *
 * A false accept (a TV / PC video's speech pattern tripping
 * the detector) starts a call nobody asked for. The user's
 * rule, refined from the 2026-12-23 WakeDiag measurements:
 * if, in the [WINDOW_MS] after the call connects, the mic
 * never once picks up input at the level of a person
 * speaking toward the device, the call is judged a false
 * accept and hung up automatically. Tap-started calls are
 * never subject to this (the user deliberately started
 * those).
 *
 * The judgment is by input LEVEL, not by silence: the audio
 * that causes false accepts keeps playing, but it is far
 * quieter at the mic than a person addressing the device.
 * Measured on 2026-12-23 (WakeDiag, 2-second windows):
 * room audio from a PC playing YouTube peaked at maxRms 927
 * (Echo) / 680 (OPPO), while a real voice at 2 cm measured
 * 16016. [VOICE_RMS_THRESHOLD] sits at roughly twice the
 * loudest observed room audio and about an eighth of the
 * close voice — deliberately biased low, because cutting a
 * real call short is worse than letting one false accept
 * run: a louder room can defeat the check (the call then
 * just stays up, as before), but ordinary speech directed
 * at the device clears the bar with room to spare.
 */
object FalseAcceptPolicy {

    /** How long after the call connects the watchdog waits
     *  for a voice-level input before judging. */
    const val WINDOW_MS = 5_000L

    /** Mic frame RMS at or above this counts as a person
     *  speaking toward the device (see the class doc for the
     *  measured basis). */
    const val VOICE_RMS_THRESHOLD = 2_000.0

    /** One mic level sample, fed to [Probe] as frames arrive. */
    fun isVoiceLevel(rms: Double): Boolean = rms >= VOICE_RMS_THRESHOLD

    /**
     * The watchdog state for one call: feed it the mic RMS of
     * every frame while the call runs, then ask [verdict] at
     * or after [WINDOW_MS] past the connect time.
     */
    class Probe {
        var maxRms: Double = 0.0
            private set

        fun onFrameRms(rms: Double) {
            if (rms > maxRms) maxRms = rms
        }

        val heardVoice: Boolean get() = isVoiceLevel(maxRms)

        /**
         * True when the call should be auto-hung-up: the
         * window has fully elapsed and no frame ever reached
         * voice level. Before the window elapses the verdict
         * is always false, however quiet it has been.
         */
        fun shouldAutoHangup(elapsedSinceConnectMs: Long): Boolean =
            elapsedSinceConnectMs >= WINDOW_MS && !heardVoice
    }
}
