package dev.r1reborn.agent0.core

/**
 * Photos and clips taken from the home page are stored on the Mac only (spec 0.5.0 section 1),
 * decided when they are taken and kept with the item, so a later change of the switch or of the
 * bridge does not change what an item already in the queue does.
 */
object ShotRoute {
    /**
     * Whether a new photo or clip goes to the bot: always with an older bridge (no
     * `features.store_only`), always during a recording, else only with the switch on.
     */
    fun toBot(storeOnlyFeature: Boolean, sendSetting: Boolean, duringRecording: Boolean): Boolean =
        !storeOnlyFeature || sendSetting || duringRecording

    /**
     * Whether an item may go to the bridge now (0.5.1). One the bot must not get (`to_bot:false`) only
     * while the bridge says it can store without sending (`features.store_only`): an older bridge
     * would hand it to the bot. Until then it waits in the queue, the items behind it go on, and it
     * goes by itself once the feature is seen again.
     */
    fun mayUpload(toBot: Boolean, storeOnlyFeature: Boolean): Boolean = toBot || storeOnlyFeature

    /** The queue skips every `to_bot:false` item now ([mayUpload] for such an item is false). */
    fun holdStoredOnly(storeOnlyFeature: Boolean): Boolean = !mayUpload(toBot = false, storeOnlyFeature = storeOnlyFeature)

    /** The settings switch "send shots to the bot" is only there when the bridge can store without sending. */
    fun switchShown(storeOnlyFeature: Boolean): Boolean = storeOnlyFeature

    /** The status page's steps. */
    enum class Step { LOCAL, STORED, TRANSCRIBED, FORWARDED, REPLIED }

    /** Stored-only items stop at stored (photo) or transcribed (clip): no bot steps, nothing to wait for. */
    fun steps(kind: String, toBot: Boolean): List<Step> = buildList {
        add(Step.LOCAL)
        add(Step.STORED)
        if (kind != Kinds.PHOTO && kind != Kinds.KEYFRAME) add(Step.TRANSCRIBED)
        if (toBot) {
            add(Step.FORWARDED)
            add(Step.REPLIED)
        }
    }

    /**
     * How long the app listens for the bot's reply once it is stored (the event poller runs with the
     * screen off only then); 0 for what the bot never gets.
     */
    fun replyWindowMs(kind: String, toBot: Boolean, durationMs: Long?): Long = when {
        !toBot -> 0
        kind == Kinds.RECORDING -> ReplyWatch.recordingWindowMs(durationMs ?: 0)
        kind == Kinds.VIDEO -> ReplyWatch.VIDEO_WINDOW_MS
        kind == Kinds.PHOTO -> ReplyWatch.PHOTO_WINDOW_MS
        else -> 0
    }
}
