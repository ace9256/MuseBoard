package jp.szeto.museboard.board

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Calendar events for the standby "予定" card, fed by user-supplied
 * iCalendar (ICS) feeds. The user pastes one or more ICS addresses
 * (e.g. a calendar's secret iCal URL) into the settings screen; the
 * addresses live only in the on-device preferences and never in the
 * source tree. Events from all feeds are merged.
 *
 * The card's display follows the fetch state, so the user can
 * tell the situations apart at a glance: no feed configured hides
 * the card completely; a failed fetch (never succeeded, or the
 * last success is over BOARD_STALE_MS old) shows an explicit
 * 取得失敗 row instead of stale events; a successful fetch with
 * nothing today shows 今日の予定無し; otherwise today's and
 * tomorrow's events are listed.
 *
 * Parser scope (deliberately small, no external library): VEVENT
 * blocks with DTSTART / DTEND / DURATION / SUMMARY; date-time forms
 * are UTC ("...Z"), TZID-qualified and floating (taken as local
 * time); all-day events use VALUE=DATE. Recurrence (RRULE) is NOT
 * expanded — a recurring event appears only at its DTSTART instance.
 * All parse functions are pure and unit-tested; fetching is separate.
 */

data class CalEvent(
    /** Start instant, epoch milliseconds. */
    val startMs: Long,
    /** End instant, epoch milliseconds (exclusive, iCalendar style). */
    val endMs: Long,
    val summary: String,
    val allDay: Boolean,
)

/** One display group of the calendar card: a day bucket with events. */
data class CalDayGroup(
    /** "今日" or "明日". */
    val dayLabel: String,
    /** The bucket's local date (used for time labels). */
    val date: LocalDate,
    val events: List<CalEvent>,
)

private val ICS_UTC_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneId.of("UTC"))
private val ICS_LOCAL_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
private val ICS_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")

/** Splits an ICS body into unfolded content lines. */
fun unfoldIcsLines(body: String): List<String> {
    val out = ArrayList<String>()
    for (raw in body.split(Regex("\r\n|\r|\n"))) {
        if ((raw.startsWith(" ") || raw.startsWith("\t")) && out.isNotEmpty()) {
            out[out.size - 1] = out[out.size - 1] + raw.substring(1)
        } else if (raw.isNotEmpty()) {
            out += raw
        }
    }
    return out
}

/** Unescapes an iCalendar TEXT value for single-line display. */
fun unescapeIcsText(value: String): String {
    val sb = StringBuilder()
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '\\' && i + 1 < value.length) {
            when (value[i + 1]) {
                'n', 'N' -> sb.append(' ')
                ',' -> sb.append(',')
                ';' -> sb.append(';')
                '\\' -> sb.append('\\')
                else -> sb.append(value[i + 1])
            }
            i += 2
        } else {
            sb.append(c)
            i++
        }
    }
    return sb.toString().trim()
}

private data class IcsDateTime(
    val startMs: Long,
    val allDay: Boolean,
    /** For all-day values: the plain date (end-date math needs it). */
    val date: LocalDate?,
)

/** Parses one DTSTART/DTEND property value with its parameters. */
private fun parseIcsDateTime(
    params: Map<String, String>,
    value: String,
    zone: ZoneId,
): IcsDateTime? {
    val v = value.trim()
    return try {
        if (params["VALUE"] == "DATE" || (v.length == 8 && v.all { it.isDigit() })) {
            val date = LocalDate.parse(v, ICS_DATE_FMT)
            IcsDateTime(date.atStartOfDay(zone).toInstant().toEpochMilli(), true, date)
        } else if (v.endsWith("Z")) {
            IcsDateTime(Instant.from(ICS_UTC_FMT.parse(v)).toEpochMilli(), false, null)
        } else {
            val tz = params["TZID"]?.let {
                try {
                    ZoneId.of(it)
                } catch (_: Exception) {
                    zone
                }
            } ?: zone
            val ldt = LocalDateTime.parse(v, ICS_LOCAL_FMT)
            IcsDateTime(ZonedDateTime.of(ldt, tz).toInstant().toEpochMilli(), false, null)
        }
    } catch (_: Exception) {
        null
    }
}

/** Parses a simple ISO-8601 duration (PnDTnHnMnS / PTnH...) to ms. */
fun parseIcsDurationMs(value: String): Long? {
    val m = Regex("""^([+-])?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$""")
        .matchEntire(value.trim()) ?: return null
    val sign = if (m.groupValues[1] == "-") -1L else 1L
    val weeks = m.groupValues[2].toLongOrNull() ?: 0L
    val days = m.groupValues[3].toLongOrNull() ?: 0L
    val hours = m.groupValues[4].toLongOrNull() ?: 0L
    val mins = m.groupValues[5].toLongOrNull() ?: 0L
    val secs = m.groupValues[6].toLongOrNull() ?: 0L
    return sign * (((weeks * 7 + days) * 24 + hours) * 3600 + mins * 60 + secs) * 1000L
}

/**
 * Parses the VEVENTs of one ICS body and keeps those overlapping
 * [windowStartMs, windowEndMs). Malformed events are skipped.
 * Results are sorted by start time (then summary).
 */
fun parseIcsEvents(
    body: String,
    windowStartMs: Long,
    windowEndMs: Long,
    zone: ZoneId,
): List<CalEvent> {
    val out = ArrayList<CalEvent>()
    var inEvent = false
    var dtStart: String? = null
    var dtStartParams: Map<String, String> = emptyMap()
    var dtEnd: String? = null
    var dtEndParams: Map<String, String> = emptyMap()
    var duration: String? = null
    var summary = ""

    fun flush() {
        val startRaw = dtStart ?: return
        val start = parseIcsDateTime(dtStartParams, startRaw, zone) ?: return
        val endMs: Long = when {
            dtEnd != null -> parseIcsDateTime(dtEndParams, dtEnd!!, zone)?.startMs
                ?: return
            duration != null -> start.startMs + (parseIcsDurationMs(duration!!) ?: return)
            start.allDay -> start.startMs + 24 * 3600_000L
            else -> start.startMs + 3600_000L
        }
        if (endMs > windowStartMs && start.startMs < windowEndMs) {
            out += CalEvent(
                startMs = start.startMs,
                endMs = maxOf(endMs, start.startMs),
                summary = summary,
                allDay = start.allDay,
            )
        }
    }

    for (line in unfoldIcsLines(body)) {
        val colon = line.indexOf(':')
        if (colon < 0) continue
        val headParts = line.substring(0, colon).split(';')
        val name = headParts[0].uppercase()
        val value = line.substring(colon + 1)
        when (name) {
            "BEGIN" -> if (value.trim().equals("VEVENT", ignoreCase = true)) {
                inEvent = true
                dtStart = null
                dtEnd = null
                duration = null
                summary = ""
            }
            "END" -> if (value.trim().equals("VEVENT", ignoreCase = true) && inEvent) {
                flush()
                inEvent = false
            }
            else -> if (inEvent) {
                val params = HashMap<String, String>()
                for (p in headParts.drop(1)) {
                    val eq = p.indexOf('=')
                    if (eq > 0) params[p.substring(0, eq).uppercase()] = p.substring(eq + 1)
                }
                when (name) {
                    "DTSTART" -> {
                        dtStart = value
                        dtStartParams = params
                    }
                    "DTEND" -> {
                        dtEnd = value
                        dtEndParams = params
                    }
                    "DURATION" -> duration = value
                    "SUMMARY" -> summary = unescapeIcsText(value)
                }
            }
        }
    }
    return out.sortedWith(compareBy({ it.startMs }, { it.summary }))
}

/**
 * Groups events into the card's "今日" / "明日" buckets. Today's
 * bucket holds events overlapping today that have not ended yet
 * (all-day events count for the whole day); tomorrow's holds events
 * overlapping tomorrow that are not already in today's bucket.
 * Groups with no events are omitted entirely.
 */
fun bucketizeCalendarEvents(
    events: List<CalEvent>,
    now: LocalDateTime,
    zone: ZoneId,
): List<CalDayGroup> {
    val today = now.toLocalDate()
    val tomorrow = today.plusDays(1)
    val todayStartMs = today.atStartOfDay(zone).toInstant().toEpochMilli()
    val todayEndMs = tomorrow.atStartOfDay(zone).toInstant().toEpochMilli()
    val tomorrowEndMs = tomorrow.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val nowMs = now.atZone(zone).toInstant().toEpochMilli()

    val todayEvents = events.filter {
        it.endMs > todayStartMs && it.startMs < todayEndMs &&
            (it.allDay || it.endMs > nowMs)
    }
    val todaySet = todayEvents.toSet()
    val tomorrowEvents = events.filter {
        it !in todaySet && it.endMs > todayEndMs && it.startMs < tomorrowEndMs
    }
    val groups = ArrayList<CalDayGroup>()
    if (todayEvents.isNotEmpty()) groups += CalDayGroup("今日", today, todayEvents)
    if (tomorrowEvents.isNotEmpty()) groups += CalDayGroup("明日", tomorrow, tomorrowEvents)
    return groups
}

/**
 * Time-span label of [event] inside the bucket starting at
 * [dayStartMs]: both bounds are shown ("10:47–12:00"). An end
 * exactly at midnight reads as the start day's "24:00" (iCalendar
 * ends are exclusive), an end on the following day is prefixed
 * with 翌, and an event carried over from before the bucket day
 * reads "前日〜" plus its end.
 */
fun calendarTimeLabel(event: CalEvent, dayStartMs: Long, zone: ZoneId): String {
    if (event.allDay) return "終日"
    val start = Instant.ofEpochMilli(event.startMs).atZone(zone)
    val end = Instant.ofEpochMilli(event.endMs).atZone(zone)
    val endAtMidnight = end.toLocalTime() == LocalTime.MIDNIGHT && event.endMs > event.startMs
    val endDate = if (endAtMidnight) end.toLocalDate().minusDays(1) else end.toLocalDate()
    val endTime = if (endAtMidnight) {
        "24:00"
    } else {
        "%d:%02d".format(end.hour, end.minute)
    }
    // The end label is relative to the displayed day, not the start
    // date: an event carried over from the previous day ends "today"
    // on the day it is displayed, so it must not gain a 翌 prefix.
    val dayDate = Instant.ofEpochMilli(dayStartMs).atZone(zone).toLocalDate()
    val endLabel = when {
        endDate == dayDate -> endTime
        endDate == dayDate.plusDays(1) -> "翌" + endTime
        else -> "%d/%d %s".format(endDate.monthValue, endDate.dayOfMonth, endTime)
    }
    return if (event.startMs < dayStartMs) {
        "前日〜" + endLabel
    } else {
        "%d:%02d".format(start.hour, start.minute) + "–" + endLabel
    }
}

/** Fetch state of the configured ICS feeds. */
enum class CalendarFetchStatus {
    /** No ICS address configured: the card is completely hidden. */
    NOT_CONFIGURED,

    /** Configured, but no fetch has resolved yet in this process
     *  (just started, or the addresses were just changed): the
     *  card stays hidden until the first result arrives. */
    PENDING,

    /** The latest fetch succeeded within the freshness window
     *  (BOARD_STALE_MS since the last success): show the events,
     *  or the explicit empty-today row when there are none. */
    OK,

    /** Fetching failed: never succeeded, or the last success is
     *  older than the freshness window. The card shows 取得失敗
     *  and never keeps stale events on display. */
    FAILED,
}

/** What the standby calendar card should render. The card shows
 *  ONE day at a time — today by default, tomorrow behind a tab in
 *  the card header — so this decides only the frame-level state;
 *  which rows the selected day shows is calendarTabDisplay's job. */
sealed interface CalendarCardDisplay {
    /** No frame at all (not configured, or fetch not resolved yet). */
    data object Hidden : CalendarCardDisplay

    /** The frame with a single 取得失敗 row. */
    data object FetchFailed : CalendarCardDisplay

    /** The frame with the selected day's tab content. */
    data class Events(
        val groups: List<CalDayGroup>,
    ) : CalendarCardDisplay
}

/**
 * The card's display decision, as a pure function of the fetch
 * status and today's/tomorrow's buckets: only the unconfigured
 * (and briefly the unresolved) state hides the card; failure is
 * shown as failure; a fresh fetch shows the selected day.
 */
fun calendarCardDisplay(
    status: CalendarFetchStatus,
    groups: List<CalDayGroup>,
    today: LocalDate,
): CalendarCardDisplay = when (status) {
    CalendarFetchStatus.NOT_CONFIGURED, CalendarFetchStatus.PENDING ->
        CalendarCardDisplay.Hidden
    CalendarFetchStatus.FAILED -> CalendarCardDisplay.FetchFailed
    CalendarFetchStatus.OK -> CalendarCardDisplay.Events(groups = groups)
}

/**
 * What the selected day tab of the calendar card shows: that
 * day's events, or the day's empty label （今日の予定無し /
 * 明日の予定無し）. The selection defaults to today and the UI
 * resets it to today when the date rolls over.
 */
sealed interface CalendarTabDisplay {
    data class Events(val group: CalDayGroup) : CalendarTabDisplay
    data class Empty(val label: String) : CalendarTabDisplay
}

fun calendarTabDisplay(
    groups: List<CalDayGroup>,
    selected: LocalDate,
    today: LocalDate,
): CalendarTabDisplay {
    val group = groups.firstOrNull { it.date == selected }
    return if (group != null && group.events.isNotEmpty()) {
        CalendarTabDisplay.Events(group)
    } else {
        CalendarTabDisplay.Empty(
            if (selected == today) "今日の予定無し" else "明日の予定無し",
        )
    }
}

// ---- ICS feed address policy (limits + URL safety) ----

/**
 * Limits and safety constants for the ICS feed addresses and the
 * fetches they cause. One definition site: the settings dialog,
 * the adb broadcast receiver, the (future) web settings page and
 * the fetcher all read these values, so the surfaces cannot drift
 * apart.
 */
object IcsFeedPolicy {
    /** At most this many feed addresses. */
    const val MAX_URL_LINES = 10

    /** At most this many characters in one feed address. */
    const val MAX_URL_LINE_CHARS = 2048

    /** At most this many characters across all addresses. */
    const val MAX_URL_TOTAL_CHARS = 8000

    /** Redirects followed per fetch before giving up. */
    const val MAX_REDIRECTS = 5

    /** Response body size cap per fetch (2 MiB). */
    const val MAX_BODY_BYTES = 2 * 1024 * 1024

    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 15_000
}

/** Why an ICS address, or the whole address list, was rejected. */
enum class IcsUrlReject {
    /** Scheme is not https (http, file:, schemeless, ...). */
    NOT_HTTPS,

    /** The URL embeds credentials (user:pass@host). */
    HAS_USER_INFO,

    /** Not a parseable absolute URL with a host. */
    MALFORMED,

    /** The host is a literal non-public IP address. */
    NON_PUBLIC_HOST,
    TOO_MANY_LINES,
    LINE_TOO_LONG,
    TOTAL_TOO_LONG,
}

/** Result of validating a whole multi-line ICS address input. */
sealed interface IcsUrlsValidation {
    /** Every line passed; [urls] are the trimmed, non-blank lines. */
    data class Ok(val urls: List<String>) : IcsUrlsValidation

    /** The input is rejected as a whole (never truncated). */
    data class Ng(val reason: IcsUrlReject) : IcsUrlsValidation
}

/**
 * Classifies an IPv4 dotted-quad host, or returns null when [host]
 * is not one. Deliberately strict (plain decimal octets only), so
 * oddball forms (hex, single-integer) fall through to the DNS-name
 * path, whose resolved addresses are classified at fetch time.
 */
internal fun ipv4LiteralBytes(host: String): ByteArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val out = ByteArray(4)
    for (i in 0..3) {
        val p = parts[i]
        if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
        val n = p.toInt()
        if (n > 255) return null
        out[i] = n.toByte()
    }
    return out
}

/**
 * True when the address is a public, globally routable one. Loop-
 * back, private, link-local, CGNAT, benchmarking, multicast and
 * reserved ranges are all non-public: an ICS fetch must never be
 * steered at the home LAN or the device itself (SSRF guard). Pure
 * byte math, so it is unit-testable without DNS.
 */
fun isPublicIpBytes(b: ByteArray): Boolean {
    return when (b.size) {
        4 -> {
            val a = b[0].toInt() and 0xFF
            val c = b[1].toInt() and 0xFF
            when {
                a == 0 -> false // 0.0.0.0/8 "this host"
                a == 10 -> false // private
                a == 127 -> false // loopback
                a == 169 && c == 254 -> false // link-local
                a == 172 && c in 16..31 -> false // private
                a == 192 && c == 168 -> false // private
                a == 192 && c == 0 -> false // 192.0.0.0/24 IETF reserved
                a == 100 && c in 64..127 -> false // CGNAT shared space
                a == 198 && (c == 18 || c == 19) -> false // benchmarking
                a in 224..239 -> false // multicast
                a >= 240 -> false // reserved / broadcast
                else -> true
            }
        }
        16 -> {
            val v4Mapped = (0..9).all { b[it] == 0.toByte() } &&
                b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
            if (v4Mapped) {
                return isPublicIpBytes(byteArrayOf(b[12], b[13], b[14], b[15]))
            }
            val first = b[0].toInt() and 0xFF
            val second = b[1].toInt() and 0xFF
            when {
                b.all { it == 0.toByte() } -> false // :: unspecified
                (0..14).all { b[it] == 0.toByte() } && b[15] == 1.toByte() -> false // ::1
                first == 0xFE && (second and 0xC0) == 0x80 -> false // fe80::/10 link-local
                (first and 0xFE) == 0xFC -> false // fc00::/7 unique-local
                first == 0xFF -> false // multicast
                else -> true
            }
        }
        else -> false
    }
}

/** [isPublicIpBytes] for a resolved address (fetch-time guard). */
fun isPublicInetAddress(addr: java.net.InetAddress): Boolean = isPublicIpBytes(addr.address)

/**
 * Validates one ICS feed address. Returns null when acceptable,
 * or the rejection reason. https only, no embedded credentials,
 * and a literal IP host must be public. DNS names pass here and
 * are re-checked against their resolved addresses at fetch time.
 */
fun checkIcsUrl(raw: String): IcsUrlReject? {
    val uri = try {
        java.net.URI(raw)
    } catch (e: Exception) {
        return IcsUrlReject.MALFORMED
    }
    if (!"https".equals(uri.scheme, ignoreCase = true)) return IcsUrlReject.NOT_HTTPS
    if (uri.userInfo != null) return IcsUrlReject.HAS_USER_INFO
    val host = uri.host
    if (host.isNullOrBlank()) return IcsUrlReject.MALFORMED
    val literal = ipv4LiteralBytes(host)
        ?: if (host.contains(':')) {
            try {
                java.net.InetAddress.getByName(host).address
            } catch (e: Exception) {
                return IcsUrlReject.MALFORMED
            }
        } else {
            null
        }
    if (literal != null && !isPublicIpBytes(literal)) return IcsUrlReject.NON_PUBLIC_HOST
    return null
}

/**
 * Validates a whole multi-line ICS address input (the settings
 * dialog text, the adb broadcast extra, a future web form) against
 * the count/size limits and the per-address rules. Any violation
 * rejects the whole input — input is never silently truncated or
 * partially applied. An empty input is valid and means "clear".
 */
fun validateCalendarUrlsText(text: String): IcsUrlsValidation {
    val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.size > IcsFeedPolicy.MAX_URL_LINES) {
        return IcsUrlsValidation.Ng(IcsUrlReject.TOO_MANY_LINES)
    }
    if (lines.any { it.length > IcsFeedPolicy.MAX_URL_LINE_CHARS }) {
        return IcsUrlsValidation.Ng(IcsUrlReject.LINE_TOO_LONG)
    }
    if (lines.sumOf { it.length } > IcsFeedPolicy.MAX_URL_TOTAL_CHARS) {
        return IcsUrlsValidation.Ng(IcsUrlReject.TOTAL_TOO_LONG)
    }
    for (line in lines) {
        checkIcsUrl(line)?.let { return IcsUrlsValidation.Ng(it) }
    }
    return IcsUrlsValidation.Ok(lines)
}
