package jp.szeto.museboard.board

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Destination side-chat data: the pure validation / serialization
 * layer for the "which Muse chat do voice calls land in" setting.
 *
 * A destination is a chat (thread) ID plus a human label. The IDs
 * are treated exactly like the calendar's ICS addresses: they are
 * stored only in the on-device preferences, are never written to
 * code, logs, or this repository, and every surface that accepts
 * one (settings dialog, web setup page, adb broadcast) validates
 * through [DestinationPolicy] before storing.
 *
 * Unset (null selection) means the main chat, which is the
 * behavior the app has always had.
 */

/** One saved destination: a chat ID and its display label. */
data class ChatDestination(
    val id: String,
    val label: String,
)

object DestinationPolicy {
    /** Chat IDs are opaque tokens (UUIDs in practice); 128 chars
     *  is generous headroom while keeping a pasted blob out. */
    const val MAX_ID_CHARS = 128

    /** Labels are shown on the standby screen and in pickers. */
    const val MAX_LABEL_CHARS = 40

    /** Display label used while no destination is selected. */
    const val MAIN_LABEL = "メイン"

    /** Fixed label for destinations created from the settings
     *  row's create button. The settings create flow asks for
     *  no name at all (typing on the device is a chore); the
     *  real chat is named later in the Muse app, and this
     *  on-device label only needs to be distinguishable, so
     *  duplicates get a number suffix (受付用2, 受付用3, ...). */
    const val GENERATED_LABEL_BASE = "受付用"

    /** The label for the next settings-created destination:
     *  [GENERATED_LABEL_BASE] itself while unused, otherwise
     *  the first free numbered variant. */
    fun nextGeneratedLabel(entries: List<ChatDestination>): String {
        val used = entries.map { it.label }.toSet()
        if (GENERATED_LABEL_BASE !in used) return GENERATED_LABEL_BASE
        var n = 2
        while ("$GENERATED_LABEL_BASE$n" in used) n++
        return "$GENERATED_LABEL_BASE$n"
    }

    /**
     * Normalizes a candidate chat ID, or returns null when it is
     * unusable: after trimming it must be non-empty, at most
     * [MAX_ID_CHARS] chars, and contain no whitespace or control
     * characters (an ID is a single token, never prose).
     */
    fun validateId(raw: String): String? {
        val id = raw.trim()
        if (id.isEmpty() || id.length > MAX_ID_CHARS) return null
        if (id.any { it.isWhitespace() || it.isISOControl() }) return null
        return id
    }

    /**
     * Normalizes a candidate label, or returns null when nothing
     * displayable remains: control characters are stripped, the
     * result is trimmed, must be non-empty and at most
     * [MAX_LABEL_CHARS] chars (a longer label is rejected, never
     * silently truncated).
     */
    fun cleanLabel(raw: String): String? {
        val cleaned = raw.filter { !it.isISOControl() }.trim()
        if (cleaned.isEmpty() || cleaned.length > MAX_LABEL_CHARS) return null
        return cleaned
    }

    /** The label the standby screen shows for [selected]. */
    fun displayLabel(selected: ChatDestination?): String =
        selected?.label ?: MAIN_LABEL

    /**
     * Which transport a call takes. In SDK v0.1.0 only the
     * video call can carry the destination (thread_id) — the
     * audio call has no parameter for it — so a call with a
     * destination selected always takes the video path,
     * whatever the 音声/映像 setting says. With no destination
     * (the main chat) the setting decides, which is why that
     * setting now reads as the main-chat path preference.
     */
    fun useVideoCall(destinationSelected: Boolean, videoSettingEnabled: Boolean): Boolean =
        destinationSelected || videoSettingEnabled

    /** A fresh ID for a brand-new reception chat. */
    fun newId(): String = UUID.randomUUID().toString()

    /** Serializes the saved entries + selection for the prefs. */
    fun serialize(entries: List<ChatDestination>, selectedId: String?): String {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(JSONObject().put("id", e.id).put("label", e.label))
        }
        return JSONObject()
            .put("entries", arr)
            .put("selected", selectedId ?: JSONObject.NULL)
            .toString()
    }

    /**
     * Parses what [serialize] wrote. Tolerant by design: a
     * malformed or older value yields no entries rather than a
     * crash, entries failing validation are dropped, duplicate
     * IDs keep the first occurrence, and a selection pointing at
     * a dropped entry is cleared.
     */
    fun parse(json: String?): Pair<List<ChatDestination>, String?> {
        if (json.isNullOrBlank()) return emptyList<ChatDestination>() to null
        return try {
            val root = JSONObject(json)
            val arr = root.optJSONArray("entries") ?: return emptyList<ChatDestination>() to null
            val out = ArrayList<ChatDestination>()
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = validateId(obj.optString("id", "")) ?: continue
                val label = cleanLabel(obj.optString("label", "")) ?: continue
                if (!seen.add(id)) continue
                out += ChatDestination(id, label)
            }
            val selected = root.optString("selected", "")
                .takeIf { sel -> out.any { it.id == sel } }
            out to selected
        } catch (_: Exception) {
            emptyList<ChatDestination>() to null
        }
    }
}
