package dev.r1reborn.agent0.rec

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.Adts
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.MsgState
import dev.r1reborn.agent0.core.SpaceRule
import dev.r1reborn.agent0.core.StallWatch
import dev.r1reborn.agent0.core.Timefmt
import dev.r1reborn.agent0.data.MediaFiles
import dev.r1reborn.agent0.hw.Recorder
import dev.r1reborn.agent0.ui.ChatActivity
import java.io.File
import java.util.UUID

/** Global flags of the short-video capture, for side-button routing and crash recovery. */
object VideoSession {
    @Volatile var filming = false
    @Volatile var activeGroupId: String? = null
}

/**
 * Talking to the bot: hold the side button (or tap the on-screen button), speak, let go. The clip
 * becomes a `voice` item, and the message is sent once that item is stored (protocol section 4).
 * The microphone is only opened while the chat screen is visible.
 */
class Talk(private val app: App) {
    /** The side button is being held for talking. */
    @Volatile var holding = false
        private set

    @Volatile var capturing = false
        private set

    private var recorder: Recorder? = null
    private var file: File? = null
    private var id: String? = null
    private var botId: String? = null
    private var startedMs = 0L

    /** The photos and clips chosen in the chat when this question began: they go with it (spec 0.5.0 section 2). */
    private var attachIds: List<String> = emptyList()
    private val stall = StallWatch(RecordingService.STALL_MS)

    var listener: (() -> Unit)? = null

    /** Side button hold began: open the chat (if needed) and start listening there. */
    fun sideHoldStart() {
        if (RecordingService.active || VideoSession.filming) return
        holding = true
        val chat = ChatActivity.visibleInstance
        if (chat != null) {
            begin()
        } else {
            app.startActivity(
                Intent(app, ChatActivity::class.java)
                    .putExtra(ChatActivity.EXTRA_TALK, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            )
        }
    }

    fun sideHoldEnd(send: Boolean) {
        holding = false
        if (capturing) end(send)
    }

    /** Starts the microphone. Call from the visible chat screen. Says why when it cannot. */
    fun begin(): Boolean {
        if (capturing || RecordingService.active || VideoSession.filming) return false
        app.speech.interrupt()
        // The microphone wins over the album's recording player (AudioTurn).
        app.player.pauseForMic()
        val free = app.media.freeBytes()
        if (!SpaceRule.canStartVoice(free)) {
            Log.w("agent0", "voice message refused: $free bytes free")
            app.toastLong(app.texts.getString(R.string.space_low_short, SpaceRule.megabytes(free), SpaceRule.megabytes(SpaceRule.START_SHORT)))
            return false
        }
        val newId = UUID.randomUUID().toString()
        val f = app.media.newFile(Kinds.VOICE, newId, "aac")
        val r = app.newRecorder()
        r.onEnd = { reason -> app.main.post { if (recorder === r && capturing) failed(reason) } }
        if (!r.start(f)) {
            Log.w("agent0", "voice recorder did not start")
            f.delete()
            app.toast(R.string.mic_unavailable)
            return false
        }
        recorder = r
        file = f
        id = newId
        botId = app.settings.currentBot()
        startedMs = System.currentTimeMillis()
        attachIds = app.attachedIds()
        app.items.insertCapturing(
            id = newId, kind = Kinds.VOICE, botId = botId!!, createdMs = startedMs, path = f.path, title = app.texts.getString(R.string.item_voice),
            toBot = true,
        )
        capturing = true
        app.main.removeCallbacks(watch)
        app.main.postDelayed(watch, 1_000)
        listener?.invoke()
        return true
    }

    /** No audio for a while counts as a dead microphone too. */
    private val watch = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            if (!capturing) return
            val now = SystemClock.elapsedRealtime()
            if (stall.stalled(now, r.lastSampleAtMs())) failed("no audio for ${now - r.lastSampleAtMs()} ms")
            else app.main.postDelayed(this, 1_000)
        }
    }

    /** The microphone died while talking: send what was said, and say what happened. */
    private fun failed(reason: String) {
        Log.w("agent0", "voice message: microphone ended: $reason")
        end(send = true, micFailed = true)
    }

    /** Stops listening; sends unless [send] is false or the clip is too short to be speech. */
    fun end(send: Boolean) = end(send, micFailed = false)

    private fun end(send: Boolean, micFailed: Boolean) {
        if (!capturing) return
        capturing = false
        app.main.removeCallbacks(watch)
        val r = recorder
        val itemId = id
        val f = file
        val bot = botId ?: app.settings.currentBot()
        val attachments = attachIds
        attachIds = emptyList()
        recorder = null
        file = null
        listener?.invoke()
        Thread {
            runCatching { r?.stop() }
            // The file decides, not the recorder: whole frames on disk are audio.
            val scan = if (f != null && f.isFile) Adts.repair(f) else null
            val usableMs = if (scan != null && scan.frames > 0) scan.durationMs else 0
            if (itemId != null) {
                if (send && f != null && usableMs >= MIN_MS) {
                    app.items.finish(itemId, f.length(), MediaFiles.sha256(f), usableMs, queue = true, title = app.texts.getString(R.string.item_voice))
                    app.messages.insertOutgoing(
                        id = UUID.randomUUID().toString(), botId = bot, createdMs = startedMs, text = null, itemId = itemId,
                        state = MsgState.WAIT_ITEM, voiceMs = usableMs, attachments = attachments,
                    )
                    // Sent: the strip above the input row empties (only what went with it).
                    if (attachments.isNotEmpty()) app.main.post { app.attachmentsSent(attachments) }
                    app.uploader.kick()
                    if (micFailed) app.main.post { app.toastLong(app.texts.getString(R.string.talk_mic_failed_partial, Timefmt.clock(usableMs))) }
                } else {
                    app.items.delete(itemId)
                    f?.delete()
                    when {
                        micFailed -> app.main.post { app.toastLong(app.texts.getString(R.string.talk_mic_failed)) }
                        send -> app.main.post { app.toast(R.string.talk_too_short) }
                    }
                }
            }
            app.changes.post()
        }.start()
    }

    fun level(): Float = recorder?.level() ?: 0f

    fun elapsedMs(): Long = recorder?.positionMs() ?: 0

    companion object {
        const val MIN_MS = 600L
    }
}
