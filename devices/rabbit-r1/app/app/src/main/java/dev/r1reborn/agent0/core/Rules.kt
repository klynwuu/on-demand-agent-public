package dev.r1reborn.agent0.core

import org.json.JSONException
import org.json.JSONObject

/**
 * Whether the app should keep a long-poll open for replies while it is not on screen.
 * A sent question or uploaded item opens a window; a bot message answering it closes that window.
 */
class ReplyWatch {
    private val waiting = HashMap<String, Long>()

    @Synchronized
    fun expect(id: String, untilMs: Long) {
        val old = waiting[id]
        if (old == null || untilMs > old) waiting[id] = untilMs
    }

    @Synchronized
    fun onReply(replyTo: String?) {
        if (replyTo != null) waiting.remove(replyTo)
    }

    @Synchronized
    fun isPending(now: Long): Boolean {
        waiting.entries.removeAll { it.value <= now }
        return waiting.isNotEmpty()
    }

    companion object {
        const val MESSAGE_WINDOW_MS = 5 * 60_000L
        const val PHOTO_WINDOW_MS = 5 * 60_000L
        const val VIDEO_WINDOW_MS = 10 * 60_000L

        /** Transcription of a long recording takes a while: wait at least 10 min, longer for long ones. */
        fun recordingWindowMs(durationMs: Long): Long = maxOf(10 * 60_000L, durationMs / 3)
    }
}

/** The current bot: the chosen one while the bridge still lists it, else the default one. */
object BotChoice {
    fun current(selected: String?, bots: List<Bot>): String {
        if (bots.isEmpty()) return selected ?: Protocol.DEFAULT_BOT
        if (selected != null && bots.any { it.id == selected }) return selected
        return bots.firstOrNull { it.isDefault }?.id ?: bots.first().id
    }

    fun displayName(id: String, bots: List<Bot>): String = bots.firstOrNull { it.id == id }?.name ?: id
}

/** The JSON file pushed over adb for provisioning (README: "Provisioning over adb"). */
data class Provision(
    val bridgeUrl: String,
    val deviceToken: String,
    val botId: String?,
    val videoWifiOnly: Boolean?,
    val video720p: Boolean?,
    val retentionDays: Int?,
)

object ProvisionParser {
    sealed class Result {
        data class Ok(val p: Provision) : Result()
        data class Bad(val why: String) : Result()
    }

    fun parse(text: String): Result {
        val o = try {
            JSONObject(text)
        } catch (_: JSONException) {
            return Result.Bad("not_json")
        }
        val url = Protocol.str(o, "bridge_url")?.trim()?.trimEnd('/')
        val token = Protocol.str(o, "device_token")?.trim()
        if (url.isNullOrEmpty() || !UrlRule.isAcceptable(url)) return Result.Bad("bridge_url")
        if (token.isNullOrEmpty()) return Result.Bad("device_token")
        val days = if (o.has("retention_days") && !o.isNull("retention_days")) o.optInt("retention_days", -1) else null
        return Result.Ok(
            Provision(
                bridgeUrl = url,
                deviceToken = token,
                botId = Protocol.str(o, "bot_id")?.takeIf { it.isNotBlank() },
                videoWifiOnly = if (o.has("video_wifi_only") && !o.isNull("video_wifi_only")) o.optBoolean("video_wifi_only") else null,
                video720p = if (o.has("video_720p") && !o.isNull("video_720p")) o.optBoolean("video_720p") else null,
                retentionDays = days?.takeIf { it in 0..365 },
            ),
        )
    }
}

object UrlRule {
    /** https everywhere; plain http only for the emulator host and loopback (tests). */
    fun isAcceptable(url: String): Boolean {
        val u = url.trim().lowercase()
        if (u.startsWith("https://") && u.length > "https://".length) return true
        return u.startsWith("http://10.0.2.2") || u.startsWith("http://127.0.0.1") || u.startsWith("http://localhost")
    }

    fun normalize(url: String): String = url.trim().trimEnd('/')
}

/**
 * Who a side-button press belongs to. Decided at the press, so a press that wakes the screen is
 * not handed to whatever screen comes up before the release.
 */
object PressContext {
    /**
     * A press counts as "from screen off" if the screen was off; or if the screen-off broadcast came
     * and the screen-on one not yet ([offSeen]): the press itself woke the screen, and it can reach
     * the app before that broadcast does; or if the screen came on within [WAKE_WINDOW_MS].
     */
    fun fromScreenOff(interactive: Boolean, offSeen: Boolean, lastScreenOnMs: Long, nowMs: Long): Boolean =
        !interactive || offSeen || (lastScreenOnMs > 0 && nowMs - lastScreenOnMs in 0 until WAKE_WINDOW_MS)

    const val WAKE_WINDOW_MS = 600L
}

/**
 * A tap of the side button where it belongs to the recording: the home screen, the recording
 * screen, another app in front, and any press from screen off (spec 2). The camera keeps its
 * shutter and the other screens their own tap.
 *
 * The button never stops a recording: people press it to turn the screen off or on, and a stop
 * there lost recordings. A recording ends only with the stop key on screen or in the notification.
 */
object RecordTap {
    enum class Action {
        /** Start a recording. */
        START,

        /** Turn the screen off; the recording goes on. */
        SCREEN_OFF,

        /** Nothing more: the press has already woken the screen. */
        NONE,
    }

    /**
     * [playing]: the album's recording player is playing (spec 0.5.0 section 4). Then, as during a
     * recording, the button only turns the screen off and on, and never starts a recording.
     */
    fun decide(recording: Boolean, fromScreenOff: Boolean, playing: Boolean = false): Action = when {
        !recording && !playing -> Action.START
        fromScreenOff -> Action.NONE
        else -> Action.SCREEN_OFF
    }
}

object EvdevNodes {
    /** `/dev/input/eventN` of the device called [name] in /proc/bus/input/devices text. */
    fun findHandler(devices: String, name: String): String? {
        val block = devices.split(Regex("\\n\\s*\\n")).firstOrNull { it.contains("N: Name=\"$name\"") } ?: return null
        val handlers = block.lines().firstOrNull { it.startsWith("H: Handlers=") } ?: return null
        return Regex("\\bevent\\d+\\b").find(handlers)?.value?.let { "/dev/input/$it" }
    }
}
