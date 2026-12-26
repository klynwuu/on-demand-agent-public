package dev.r1reborn.agent0.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.util.LruCache
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.AlbumEntry
import dev.r1reborn.agent0.core.AlbumNav
import dev.r1reborn.agent0.core.AlbumPart
import dev.r1reborn.agent0.core.Attach
import dev.r1reborn.agent0.core.AttachPick
import dev.r1reborn.agent0.core.Bot
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.MessageMachine
import dev.r1reborn.agent0.core.MsgState
import dev.r1reborn.agent0.core.SpeechRules
import dev.r1reborn.agent0.core.Shown
import dev.r1reborn.agent0.core.Timefmt
import dev.r1reborn.agent0.data.MessageRow
import dev.r1reborn.agent0.data.Thumbs
import dev.r1reborn.agent0.rec.RecordingService
import java.lang.ref.WeakReference
import java.util.UUID

/**
 * Chat with the current bot: bubbles, tap or hold to talk, typing, and the bot picker (tap the
 * bot's name; it takes the place of the bubbles until a bot is chosen).
 *
 * 0.5.0 (spec section 2): "+" opens a picker of the photos and clips still on the R1; the chosen
 * ones wait in a strip above the input row (kept by the app, so leaving the chat keeps them) and
 * go with the next message, spoken, typed, or sent alone from the strip. Such a message waits in
 * the outbox until they are on the Mac ("waiting for upload").
 */
class ChatActivity : BaseActivity() {
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var botName: TextView
    private lateinit var botLamp: Lamp
    private lateinit var botBtn: View
    private lateinit var talkBtn: View
    private lateinit var talkLabel: TextView
    private lateinit var talkDot: View
    private lateinit var listBox: View
    private lateinit var headerLine: View
    private lateinit var kbBtn: View
    private lateinit var talkRow: View
    private lateinit var talkingRow: View
    private lateinit var talkTime: TextView
    private lateinit var talkLevel: LevelBars
    private lateinit var typeRow: View
    private lateinit var header: View
    private lateinit var input: EditText
    private lateinit var picker: View
    private lateinit var botList: LinearLayout
    private lateinit var content: View
    private lateinit var attachBtn: View
    private lateinit var attachStrip: View
    private lateinit var attachThumbs: LinearLayout
    private lateinit var attachSend: View
    private lateinit var attachPage: View
    private lateinit var attachGrid: GridView
    private lateinit var attachEmpty: View
    private lateinit var attachConfirm: KeyButton
    private var lengthFont: Typeface? = null

    /** The picker is open: what is chosen there, the entries it lists and the wheel's square. */
    private var picking: AttachPick? = null
    private var pickEntries: List<AlbumEntry> = emptyList()
    private var pickSel = 0

    /** Thumbnails for the strip, the picker and the bubbles (RGB_565 squares), by bytes. */
    private val pictures = object : LruCache<String, Bitmap>(PICTURE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val noPicture = HashSet<String>()
    private val asked = HashSet<String>()

    /** What the bubbles need to know of an attached item: its kind, and whether it is a later part of a clip. */
    private val attachInfo = HashMap<String, Pair<String, Boolean>?>()
    private val adapter = Adapter()
    private var shownBot: String? = null
    private var talkOnResume = false
    private var typing = false
    private var pickerBots: List<Bot> = emptyList()
    private var pickerSel = 0
    private val shownTalkSecond = Shown<Long>()

    private val pickerBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closePicker()
    }

    private val attachBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeAttach(keep = false)
    }

    private val pickCells = object : BaseAdapter() {
        override fun getCount() = pickEntries.size

        override fun getItem(position: Int): Any = pickEntries[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = convertView as? AlbumCell ?: AlbumCell(this@ChatActivity).also { it.font = lengthFont }
            val e = pickEntries[position]
            val bmp = pictures.get(e.id)
            cell.bind(e, position, bmp, e.id in noPicture, position == pickSel)
            cell.chosen = picking?.number(e.id) ?: 0
            if (bmp == null && e.id !in noPicture) askPicture(e)
            return cell
        }
    }

    /** Five times a second while listening: the bars (only that view redraws) and, per second, the time. */
    private val talkTicker = object : Runnable {
        override fun run() {
            if (!app.talk.capturing) {
                showTalk()
                return
            }
            talkLevel.push(app.talk.level())
            if (shownTalkSecond.changed(app.talk.elapsedMs() / 1000)) talkTime.show(Timefmt.mss(app.talk.elapsedMs()))
            app.main.postAtTime(this, TICK, SystemClock.uptimeMillis() + 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        botBtn = findViewById(R.id.botBtn)
        botName = findViewById(R.id.botName)
        botLamp = findViewById(R.id.botLamp)
        talkBtn = findViewById(R.id.talkBtn)
        talkLabel = findViewById(R.id.talkLabel)
        talkDot = findViewById(R.id.talkDot)
        listBox = findViewById(R.id.listBox)
        headerLine = findViewById(R.id.headerLine)
        // ScrollView makes itself focusable; the first wheel step would only move focus to it.
        findViewById<View>(R.id.pickerScroll).isFocusable = false
        kbBtn = findViewById(R.id.kbBtn)
        talkRow = findViewById(R.id.talkRow)
        talkingRow = findViewById(R.id.talkingRow)
        talkTime = findViewById(R.id.talkTime)
        talkLevel = findViewById(R.id.talkLevel)
        typeRow = findViewById(R.id.typeRow)
        header = findViewById(R.id.header)
        input = findViewById(R.id.input)
        picker = findViewById(R.id.picker)
        botList = findViewById(R.id.botList)
        findViewById<Lamp>(R.id.talkLamp).lit = true
        content = findViewById(R.id.content)
        attachBtn = findViewById(R.id.attachBtn)
        attachStrip = findViewById(R.id.attachStrip)
        attachThumbs = findViewById(R.id.attachThumbs)
        attachSend = findViewById(R.id.attachSend)
        attachPage = findViewById(R.id.attachPage)
        attachGrid = findViewById<GridView>(R.id.attachGrid).apply { isFocusable = false }
        attachEmpty = findViewById(R.id.attachEmpty)
        attachConfirm = findViewById(R.id.attachConfirm)
        lengthFont = runCatching { resources.getFont(R.font.hanken_grotesk_medium) }.getOrNull()
        attachGrid.adapter = pickCells
        attachGrid.setOnItemClickListener { _, _, position, _ -> togglePick(position) }
        attachBtn.setOnClickListener { openAttach() }
        attachSend.setOnClickListener { send(fromStrip = true) }
        findViewById<View>(R.id.attachCancel).setOnClickListener { closeAttach(keep = false) }
        attachConfirm.setOnClickListener { closeAttach(keep = true) }
        list.adapter = adapter
        list.emptyView = empty
        findViewById<View>(R.id.backBtn).setOnClickListener { goHome() }
        botBtn.setOnClickListener { if (picker.visibility == View.VISIBLE) closePicker() else openPicker() }
        talkBtn.setOnClickListener { toggleTalk() }
        talkingRow.setOnClickListener { toggleTalk() }
        kbBtn.setOnClickListener { showTyping(true) }
        findViewById<View>(R.id.closeKbBtn).setOnClickListener { showTyping(false) }
        findViewById<View>(R.id.sendBtn).setOnClickListener { send(fromStrip = false) }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEND) {
                send(fromStrip = false)
                true
            } else false
        }
        onBackPressedDispatcher.addCallback(this, pickerBack)
        onBackPressedDispatcher.addCallback(this, attachBack)
        talkOnResume = savedInstanceState == null && intent.getBooleanExtra(EXTRA_TALK, false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_TALK, false)) talkOnResume = true
    }

    override fun onResume() {
        super.onResume()
        visible = WeakReference(this)
        app.chatVisible = true
        app.messages.markAllSeen()
        app.notifier.clearReplies()
        app.talk.listener = { app.main.post { showTalk() } }
        app.poller.kick()
        // Opened by a side-button hold: start listening now that the screen is visible.
        if (talkOnResume) {
            talkOnResume = false
            if (app.talk.holding) startTalk()
        }
        refresh()
        keepStripInStep()
    }

    override fun onPause() {
        if (visibleInstance === this) visible = WeakReference(null)
        app.chatVisible = false
        if (app.talk.capturing) app.talk.end(send = !isFinishing)
        app.talk.listener = null
        app.main.removeCallbacksAndMessages(TICK)
        super.onPause()
    }

    override fun onDestroy() {
        pictures.evictAll()
        super.onDestroy()
    }

    /** On resume and on every app change; the list is only reloaded when the messages differ. */
    override fun refresh() {
        val bot = app.settings.currentBot()
        botName.show(app.settings.currentBotName())
        botBtn.describe(getString(R.string.bot_desc, app.settings.currentBotName()))
        val ready = app.settings.config?.bots?.firstOrNull { it.id == bot }?.ready ?: true
        botLamp.lit = ready && app.status.reachable && app.net.online
        input.hint = getString(R.string.chat_hint, app.settings.currentBotName())
        val rows = app.messages.list(bot)
        // A reply starting or stopping to be read: its key turns between play and stop.
        val speaking = if (app.speech.offered) app.speech.current else null
        val speakingKey = speaking?.let { app.speech.key(it) } ?: SpeechRules.Key.PLAY
        val offered = app.speech.offered
        if (speaking != adapter.speaking || speakingKey != adapter.speakingKey || offered != adapter.speechOffered) {
            adapter.speaking = speaking
            adapter.speakingKey = speakingKey
            adapter.speechOffered = offered
            if (rows == adapter.rows) adapter.notifyDataSetChanged()
        }
        if (shownBot != bot || rows != adapter.rows) {
            // Follow the conversation unless the user scrolled up to read older messages.
            val stick = shownBot != bot || adapter.count == 0 || list.lastVisiblePosition >= adapter.count - 2
            adapter.rows = rows
            adapter.notifyDataSetChanged()
            if (stick) list.setSelection(adapter.count - 1)
        }
        shownBot = bot
        if (app.chatVisible) app.messages.markAllSeen()
        if (picker.visibility == View.VISIBLE) fillPicker()
        showTalk()
        showStrip()
    }

    /** Which bottom row is shown, and the talk key's state. */
    private fun showTalk() {
        val busy = RecordingService.active
        val capturing = app.talk.capturing
        attachBtn.shown(app.settings.config?.attach == true)
        talkRow.shown(!typing && !capturing)
        talkingRow.shown(!typing && capturing)
        typeRow.shown(typing)
        talkBtn.isEnabled = !busy
        talkLabel.isEnabled = !busy
        talkDot.shown(!busy)
        talkLabel.show(getString(if (busy) R.string.chat_talk_busy else R.string.chat_talk))
        if (capturing && !app.main.hasCallbacks(talkTicker)) {
            talkLevel.clear()
            shownTalkSecond.forget()
            talkTime.show(Timefmt.mss(app.talk.elapsedMs()))
            app.main.removeCallbacksAndMessages(TICK)
            app.main.postAtTime(talkTicker, TICK, SystemClock.uptimeMillis() + 200)
        }
    }

    private fun startTalk() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.mic_permission_needed, Toast.LENGTH_SHORT).show()
            return
        }
        app.talk.begin()
        showTalk()
    }

    private fun toggleTalk() {
        if (app.talk.capturing) app.talk.end(send = true) else startTalk()
        showTalk()
    }

    private fun showTyping(on: Boolean) {
        if (on && app.talk.capturing) return
        typing = on
        closePicker()
        showTalk()
        // The keyboard takes most of the 320 dp screen: give the rest to the input row and the
        // newest messages, and bring the header back when typing is closed.
        header.shown(!on)
        headerLine.shown(!on)
        val imm = getSystemService(InputMethodManager::class.java)
        if (on) {
            input.requestFocus()
            imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        } else {
            imm.hideSoftInputFromWindow(input.windowToken, 0)
            input.clearFocus()
        }
    }

    /**
     * The typed words, with whatever waits in the strip; [fromStrip]: the strip's own send key, which
     * also sends the pictures alone. A message with pictures waits in the outbox until they are on
     * the Mac (net.UploadWorker); the strip empties at once.
     */
    private fun send(fromStrip: Boolean) {
        if (app.talk.capturing) return
        val bot = app.settings.currentBot()
        val text = if (typing || !fromStrip) input.text.toString().trim() else ""
        val attachments = app.attachedIds()
        if (text.isEmpty() && attachments.isEmpty()) return
        app.messages.insertOutgoing(
            id = UUID.randomUUID().toString(), botId = bot, createdMs = System.currentTimeMillis(),
            text = text.ifEmpty { null }, itemId = null, state = if (attachments.isEmpty()) MsgState.PENDING else MsgState.WAIT_ITEM,
            attachments = attachments,
        )
        if (text.isNotEmpty()) input.setText("")
        app.attachmentsSent(attachments)
        app.uploader.kick()
        refresh()
        list.setSelection(adapter.count - 1)
    }

    // --- Attachments (0.5.0): the strip and the picker. ---

    /** Something chosen may have left the album (deleted, cleaned up): it drops out. */
    private fun keepStripInStep() {
        if (app.attach.isEmpty) return
        app.io.execute {
            val album = app.albumEntries()
            app.main.post {
                if (isDestroyed) return@post
                if (app.attach.retain(album)) showStrip()
            }
        }
    }

    /** The strip: one picture per chosen entry, each a key that takes it out; only touched when it changed. */
    private fun showStrip() {
        val on = app.settings.config?.attach == true && !app.attach.isEmpty && attachPage.visibility != View.VISIBLE
        attachStrip.shown(on)
        attachSend.shown(!app.talk.capturing)
        if (!on) return
        val entries = app.attach.entries
        while (attachThumbs.childCount > entries.size) attachThumbs.removeViewAt(attachThumbs.childCount - 1)
        while (attachThumbs.childCount < entries.size) {
            attachThumbs.addView(
                AttachThumb(this).apply {
                    removable = true
                    isClickable = true
                    isSoundEffectsEnabled = false
                    contentDescription = getString(R.string.attach_remove)
                },
                LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(2) },
            )
        }
        entries.forEachIndexed { i, e ->
            val v = attachThumbs.getChildAt(i) as AttachThumb
            v.bind(e.id, e.isClip, pictures.get(e.id))
            v.setOnClickListener {
                app.attach.remove(e.id)
                showStrip()
            }
            if (pictures.get(e.id) == null && e.id !in noPicture) askPicture(e)
        }
    }

    private fun openAttach() {
        if (app.settings.config?.attach != true || app.talk.capturing) return
        if (typing) showTyping(false)
        closePicker()
        picking = AttachPick(app.attach.entries)
        pickEntries = emptyList()
        pickSel = 0
        pickCells.notifyDataSetChanged()
        showConfirm()
        attachEmpty.shown(false)
        showAttachPage(true)
        app.io.execute {
            // Taken while any bot was chosen: attached, it is for this chat's bot.
            val list = app.albumEntries().filter { Attach.allowed(it) }
            app.main.post {
                if (isDestroyed || picking == null) return@post
                pickEntries = list
                // Chosen ones no longer on the R1 drop out here too.
                picking?.retain(list)
                attachEmpty.shown(list.isEmpty())
                pickCells.notifyDataSetChanged()
                showConfirm()
            }
        }
    }

    /** [keep]: "attach N" makes the choice the strip; cancel, back and the side button leave it as it was. */
    private fun closeAttach(keep: Boolean) {
        val p = picking ?: return
        if (keep) app.attach.set(p)
        picking = null
        pickEntries = emptyList()
        pickCells.notifyDataSetChanged()
        showAttachPage(false)
        showStrip()
    }

    private fun showAttachPage(on: Boolean) {
        attachBack.isEnabled = on
        attachPage.shown(on)
        header.shown(!on)
        headerLine.shown(!on)
        content.shown(!on)
        if (on) {
            talkRow.shown(false)
            talkingRow.shown(false)
            typeRow.shown(false)
            attachStrip.shown(false)
        } else {
            showTalk()
        }
    }

    private fun showConfirm() {
        attachConfirm.show(getString(R.string.attach_confirm, picking?.size ?: 0))
    }

    private fun togglePick(position: Int) {
        val p = picking ?: return
        val e = pickEntries.getOrNull(position) ?: return
        pickSel = position
        if (p.toggle(e) == AttachPick.Toggle.FULL) Toast.makeText(this, R.string.attach_full, Toast.LENGTH_SHORT).show()
        showPicks()
        showConfirm()
    }

    /** Numbers and the wheel's frame on the squares shown; nothing else is touched. */
    private fun showPicks() {
        val p = picking ?: return
        for (i in 0 until attachGrid.childCount) {
            val c = attachGrid.getChildAt(i) as? AlbumCell ?: continue
            c.chosen = c.boundId?.let { p.number(it) } ?: 0
            c.selectedCell = c.position == pickSel
        }
    }

    private fun pickWheel(direction: Int) {
        if (pickEntries.isEmpty()) return
        val n = AlbumNav.step(pickSel, direction, pickEntries.size)
        if (n == pickSel) return
        pickSel = n
        showPicks()
        val c0 = attachGrid.getChildAt(0) ?: return attachGrid.setSelection(n)
        val first = attachGrid.firstVisiblePosition
        val top = c0.top + (n / 3 - first / 3) * (c0.height + attachGrid.verticalSpacing)
        val dy = AlbumNav.scrollToShow(top, top + c0.height, attachGrid.listPaddingTop, attachGrid.height - attachGrid.listPaddingBottom)
        if (dy != 0) attachGrid.scrollListBy(dy)
    }

    /** A thumbnail on the thumbs thread; every view showing that id takes it when it comes. */
    private fun askPicture(e: AlbumEntry) {
        if (!asked.add(e.id)) return
        val thumbs = app.thumbs
        thumbs.handler.post {
            val bmp = thumbs.square(e)
            app.main.post { gotPicture(e.id, bmp) }
        }
    }

    private fun gotPicture(id: String, bmp: Bitmap?) {
        asked.remove(id)
        if (isDestroyed) return
        if (bmp == null) {
            noPicture += id
            return
        }
        pictures.put(id, bmp)
        for (i in 0 until attachGrid.childCount) (attachGrid.getChildAt(i) as? AlbumCell)?.takePicture(id, bmp)
        for (i in 0 until attachThumbs.childCount) (attachThumbs.getChildAt(i) as? AttachThumb)?.takePicture(id, bmp)
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i).findViewById<LinearLayout>(R.id.attachRow) ?: continue
            for (k in 0 until row.childCount) (row.getChildAt(k) as? AttachThumb)?.takePicture(id, bmp)
        }
    }

    /**
     * An attached item for a bubble: its kind and whether it is a later part of a clip (not shown: the
     * clip's first part stands for it); null if the R1 no longer knows it. Read once per item.
     */
    private fun attachedItem(id: String): Pair<String, Boolean>? = attachInfo.getOrPut(id) {
        app.items.byId(id)?.let { it.kind to (it.kind == Kinds.VIDEO && (it.part ?: 1) > 1) }
    }

    /** The owner's bubble: its attached pictures; a picture still on the R1 is loaded like the album's. */
    private fun showAttached(row: LinearLayout, m: MessageRow) {
        val ids = if (m.role == "me") m.attachments.filter { attachedItem(it)?.second != true } else emptyList()
        row.shown(ids.isNotEmpty())
        if (ids.isEmpty()) return
        while (row.childCount > ids.size) row.removeViewAt(row.childCount - 1)
        while (row.childCount < ids.size) row.addView(AttachThumb(this), LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(3) })
        ids.forEachIndexed { i, id ->
            val info = attachedItem(id)
            val clip = info?.first == Kinds.VIDEO
            (row.getChildAt(i) as AttachThumb).bind(id, clip, pictures.get(id))
            if (pictures.get(id) == null && id !in noPicture && info != null) {
                val r = app.items.byId(id)
                if (r != null && !r.fileDeleted) {
                    askPicture(AlbumEntry(listOf(AlbumPart(r.id, r.kind, r.createdMs, r.path, r.durationMs, r.groupId, r.part, true))))
                }
            }
        }
    }

    // --- Bot picker: rows of keys in place of the bubbles; the wheel moves, Enter picks. ---

    private fun openPicker() {
        val bots = app.settings.config?.bots.orEmpty()
        app.io.execute { app.uploader.refreshConfig() }
        if (bots.isEmpty()) {
            Toast.makeText(this, getString(R.string.bot_line, app.settings.currentBotName()), Toast.LENGTH_SHORT).show()
            return
        }
        if (typing) showTyping(false)
        pickerSel = bots.indexOfFirst { it.id == app.settings.currentBot() }.coerceAtLeast(0)
        fillPicker()
        listBox.shown(false)
        picker.shown(true)
        pickerBack.isEnabled = true
    }

    private fun fillPicker() {
        val bots = app.settings.config?.bots.orEmpty()
        if (bots != pickerBots || botList.childCount != bots.size) {
            pickerBots = bots
            botList.removeAllViews()
            bots.forEachIndexed { i, b ->
                val row = LayoutInflater.from(this).inflate(R.layout.item_bot, botList, false)
                row.findViewById<TextView>(R.id.name).text = b.name
                row.findViewById<View>(R.id.note).shown(!b.ready)
                row.setOnClickListener { choose(i) }
                botList.addView(row)
            }
        }
        pickerSel = pickerSel.coerceIn(0, (bots.size - 1).coerceAtLeast(0))
        for (i in 0 until botList.childCount) botList.getChildAt(i).findViewById<Lamp>(R.id.lamp).lit = i == pickerSel
    }

    private fun choose(i: Int) {
        val b = pickerBots.getOrNull(i) ?: return
        app.settings.selectedBot = b.id
        closePicker()
        refresh()
    }

    private fun closePicker() {
        if (picker.visibility != View.VISIBLE) return
        picker.shown(false)
        listBox.shown(true)
        pickerBack.isEnabled = false
    }

    override fun onWheel(direction: Int): Boolean {
        if (picking != null) {
            pickWheel(direction)
            return true
        }
        if (picker.visibility == View.VISIBLE) {
            if (pickerBots.isNotEmpty()) {
                pickerSel = (pickerSel + direction).mod(pickerBots.size)
                fillPicker()
            }
            return true
        }
        // A jump, not a smooth scroll (spec 3: nothing animates).
        list.scrollListBy(direction * dp(60))
        return true
    }

    override fun onEnterKey(): Boolean {
        if (picking != null) {
            togglePick(pickSel)
            return true
        }
        if (picker.visibility != View.VISIBLE) return false
        choose(pickerSel)
        return true
    }

    /** Tap = back to home (mockup); in the attachment picker, back to the chat. */
    override fun onSideTap(): Boolean {
        if (picking != null) closeAttach(keep = false) else goHome()
        return true
    }

    private inner class Adapter : BaseAdapter() {
        var rows: List<MessageRow> = emptyList()
        var speaking: String? = null
        var speakingKey = SpeechRules.Key.PLAY
        var speechOffered = false
        private val wide by lazy { dp(194) }
        private val narrow by lazy { dp(150) }

        override fun getCount() = rows.size

        override fun getItem(position: Int) = rows[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: LayoutInflater.from(this@ChatActivity).inflate(R.layout.item_bubble, parent, false)
            val m = rows[position]
            val me = m.role == "me"
            val bubble = v.findViewById<TextView>(R.id.bubble)
            val meta = v.findViewById<TextView>(R.id.meta)
            val play = v.findViewById<KeyButton>(R.id.playBtn)
            val voiceBar = v.findViewById<View>(R.id.voiceBar)
            val canPlay = !me && speechOffered && !m.text.isNullOrBlank()
            val voice = canPlay && m.voice
            voiceBar.shown(voice)
            play.shown(canPlay && !voice)
            val maxW = if (canPlay && !voice) narrow else wide
            if (bubble.maxWidth != maxW) bubble.maxWidth = maxW
            if (canPlay) {
                val key = if (speaking == m.id) speakingKey else SpeechRules.Key.PLAY
                val target = if (voice) v.findViewById<KeyButton>(R.id.voicePlay) else play
                // Orange when its audio is already on the R1 (0.5.0 section 3).
                target.showSpeech(key, app.speech.cached(m.id))
                target.setOnClickListener { app.speech.toggle(m.id) }
                if (voice) {
                    v.findViewById<TextView>(R.id.voiceLabel).show(
                        getString(
                            when (key) {
                                SpeechRules.Key.PLAY -> R.string.voice_reply
                                SpeechRules.Key.PREPARING -> R.string.speech_preparing
                                SpeechRules.Key.STOP -> R.string.speech_playing
                            },
                        ),
                    )
                }
            }
            (v as LinearLayout).gravity = if (me) Gravity.END else Gravity.START
            showAttached(v.findViewById(R.id.attachRow), m)
            bubble.setBackgroundResource(if (me) R.drawable.bubble_me else R.drawable.bubble_bot)
            bubble.setTextColor(getColor(if (me) R.color.display_text else R.color.ink))
            val pictures = me && m.attachments.isNotEmpty()
            val words = m.text?.takeIf { it.isNotBlank() }
                ?: when {
                    m.voiceMs != null -> getString(R.string.chat_voice, Timefmt.clock(m.voiceMs))
                    // Pictures alone: no words to show, only the pictures above.
                    pictures && m.itemId == null -> null
                    else -> getString(R.string.chat_voice, "")
                }
            bubble.shown(words != null)
            if (words != null) bubble.text = words
            val state = m.outState
            meta.visibility = if (me && state != null && state != MsgState.SENT.name) View.VISIBLE else View.GONE
            // Waiting for its pictures to reach the Mac (locally, or the bridge said "incomplete").
            val waitingUpload = pictures && (state == MsgState.WAIT_ITEM.name || (state == MsgState.PENDING.name && m.lastError == MessageMachine.INCOMPLETE))
            meta.text = getString(
                when {
                    state == MsgState.FAILED.name -> R.string.chat_failed
                    waitingUpload -> R.string.chat_waiting_upload
                    else -> R.string.chat_sending
                },
            )
            return v
        }
    }

    companion object {
        const val EXTRA_TALK = "talk"
        private val TICK = Any()

        /** About three screens of picker squares, as the album keeps. */
        private const val PICTURE_BYTES = 3 * 15 * Thumbs.SIZE * Thumbs.SIZE * 2
        private var visible = WeakReference<ChatActivity>(null)

        /** The chat screen if it is in front right now. */
        val visibleInstance: ChatActivity? get() = visible.get()
    }
}
