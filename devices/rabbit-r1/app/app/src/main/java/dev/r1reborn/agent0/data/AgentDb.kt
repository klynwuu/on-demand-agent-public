package dev.r1reborn.agent0.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import dev.r1reborn.agent0.core.AlbumPart
import dev.r1reborn.agent0.core.ChatMessage
import dev.r1reborn.agent0.core.ItemMeta
import dev.r1reborn.agent0.core.ItemStates
import dev.r1reborn.agent0.core.ItemStatus
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.MsgState
import dev.r1reborn.agent0.core.OutMessage
import dev.r1reborn.agent0.core.Attach
import dev.r1reborn.agent0.core.Outbox
import dev.r1reborn.agent0.core.SpeechRules
import dev.r1reborn.agent0.core.Timefmt
import dev.r1reborn.agent0.core.UpStep
import dev.r1reborn.agent0.core.UploadRecord

class AgentDb(context: Context) : SQLiteOpenHelper(context, "agent0.db", null, 1) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE items (
                id TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                bot_id TEXT NOT NULL,
                created_at TEXT NOT NULL,
                created_ms INTEGER NOT NULL,
                mime TEXT NOT NULL,
                path TEXT NOT NULL,
                size_bytes INTEGER,
                sha256 TEXT,
                duration_ms INTEGER,
                parent_id TEXT,
                offset_ms INTEGER,
                group_id TEXT,
                part INTEGER,
                parts INTEGER,
                lens TEXT,
                title TEXT,
                priority INTEGER NOT NULL,
                local_state TEXT NOT NULL,
                up_step TEXT NOT NULL DEFAULT 'REGISTER',
                sent_bytes INTEGER NOT NULL DEFAULT 0,
                attempts INTEGER NOT NULL DEFAULT 0,
                next_attempt_ms INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                hash_failures INTEGER NOT NULL DEFAULT 0,
                confirmed_ms INTEGER,
                file_deleted INTEGER NOT NULL DEFAULT 0,
                server_state TEXT,
                server_error TEXT,
                transcript TEXT,
                $ADDED
            )""",
        )
        db.execSQL("CREATE INDEX items_queue ON items(local_state, up_step, priority, created_ms)")
        db.execSQL("CREATE INDEX items_group ON items(group_id)")
        db.execSQL(
            """CREATE TABLE messages (
                id TEXT PRIMARY KEY,
                role TEXT NOT NULL,
                bot_id TEXT NOT NULL,
                text TEXT,
                item_id TEXT,
                reply_to TEXT,
                created_at TEXT NOT NULL,
                created_ms INTEGER NOT NULL,
                out_state TEXT,
                attempts INTEGER NOT NULL DEFAULT 0,
                next_attempt_ms INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                seen INTEGER NOT NULL DEFAULT 1,
                voice_ms INTEGER,
                $ADDED_MESSAGES
            )""",
        )
        db.execSQL("CREATE INDEX messages_bot ON messages(bot_id, created_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /**
     * Columns added in 0.4.0 and 0.5.0, without a new database version: an older database gets them
     * here, and the older app can still open a newer one (it ignores them; added columns only).
     */
    override fun onOpen(db: SQLiteDatabase) {
        addColumns(db, "items", ADDED)
        addColumns(db, "messages", ADDED_MESSAGES)
        addShotTable(db)
    }

    /**
     * 0.5.1: the system screenshots already taken into the album, or skipped ([ShotStore]), and the
     * album copies being written ([ShotStore.PENDING]). Tables of their own, only ever created or
     * given columns, never changed otherwise: an older app does not see them. Nothing here may keep
     * the database from opening: without the tables the screenshot import does nothing.
     */
    private fun addShotTable(db: SQLiteDatabase) {
        try {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS ${ShotStore.TABLE} (
                    source TEXT PRIMARY KEY,
                    item_id TEXT,
                    skipped TEXT,
                    done_ms INTEGER NOT NULL,
                    sha256 TEXT
                )""",
            )
            // A table made by an earlier build of 0.5.1 gets the column here.
            addColumns(db, ShotStore.TABLE, "sha256 TEXT")
            db.execSQL("CREATE TABLE IF NOT EXISTS ${ShotStore.PENDING} (item_id TEXT PRIMARY KEY, made_ms INTEGER NOT NULL)")
        } catch (e: Exception) {
            Log.w("agent0", "screenshot table not there: $e")
        }
    }

    private fun addColumns(db: SQLiteDatabase, table: String, cols: String) {
        val have = HashSet<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c -> while (c.moveToNext()) have += c.getString(1) }
        for (col in cols.split(",").map { it.trim() }) {
            if (col.substringBefore(' ') !in have) db.execSQL("ALTER TABLE $table ADD COLUMN $col")
        }
    }

    private companion object {
        /**
         * hold_until_ms / hold_group: a recording's parts and photos wait until it ended and its grace
         * is over (elapsedRealtime; let go at every process start). crop / crop_state: the album's
         * crop and whether the bridge still needs it.
         */
        const val ADDED = "hold_until_ms INTEGER NOT NULL DEFAULT 0, hold_group TEXT, crop TEXT, crop_state TEXT, " +
            // 0.5.0: to_bot 0 = stored on the Mac only (spec 0.5.0 section 1); transcript_json = a
            // recording file's transcript as fetched (section 4.1), dropped with the local copy.
            "to_bot INTEGER NOT NULL DEFAULT 1, transcript_json TEXT"

        /**
         * style: a bot reply's "voice" or "text" (section 5.0); null from an older bridge.
         * attachments (0.5.0): the photo and clip ids of the owner's message, comma separated.
         */
        const val ADDED_MESSAGES = "style TEXT, attachments TEXT"
    }
}

/** Whether the bridge still has to learn an item's crop. */
object CropState {
    const val PENDING = "PENDING"
    const val SENT = "SENT"

    /** The bridge refused it (404 or 422): not tried again until the owner changes it. */
    const val REFUSED = "REFUSED"
}

/** Local states of an item before upload. */
object LocalState {
    /** Being written right now (or crashed while being written). */
    const val CAPTURING = "CAPTURING"

    /** A finished video part waiting for its group to end, so `parts` is known. */
    const val CAPTURED = "CAPTURED"

    /** Registered with the upload queue; `up_step` tracks it from here. */
    const val QUEUED = "QUEUED"
}

data class ItemRow(
    val id: String,
    val kind: String,
    val botId: String,
    val createdAt: String,
    val createdMs: Long,
    val path: String,
    val sizeBytes: Long?,
    val sha256: String?,
    val durationMs: Long?,
    val parentId: String?,
    val offsetMs: Long?,
    val groupId: String?,
    val part: Int?,
    val parts: Int?,
    val lens: String?,
    val title: String?,
    val localState: String,
    val upStep: UpStep,
    val sentBytes: Long,
    val lastError: String?,
    val confirmedMs: Long?,
    val fileDeleted: Boolean,
    val serverState: String?,
    val serverError: String?,
    val transcript: String?,
    /** False: stored on the Mac only, the bot never gets it (spec 0.5.0 section 1). */
    val toBot: Boolean = true,
)

class ItemStore(private val helper: AgentDb) {
    private val db get() = helper.writableDatabase

    private companion object {
        /** Photos, clips and recordings (0.5.0) that are finished (queued for upload or stored) and still on the R1. */
        const val ALBUM = "kind IN ('photo','video','recording') AND local_state=? AND file_deleted=0"
    }

    /**
     * Starts a row for content that is about to be written. [toBot] has no default: every caller
     * says whether the bot gets it (spec 0.5.0 section 1). [priority]: the upload order, the kind's
     * unless the caller has its own (an imported screenshot, 0.5.1).
     */
    fun insertCapturing(
        id: String, kind: String, botId: String, createdMs: Long, path: String, title: String?,
        parentId: String? = null, offsetMs: Long? = null, groupId: String? = null, part: Int? = null, lens: String? = null,
        holdGroup: String? = null, holdUntil: Long = 0, toBot: Boolean, priority: Int = Kinds.priority(kind),
        replace: Boolean = true,
    ) {
        val v = ContentValues().apply {
            put("id", id); put("kind", kind); put("bot_id", botId)
            put("created_at", Timefmt.rfc3339(createdMs)); put("created_ms", createdMs)
            put("mime", Kinds.mime(kind)); put("path", path); put("title", title)
            put("parent_id", parentId); put("offset_ms", offsetMs); put("group_id", groupId); put("part", part); put("lens", lens)
            put("priority", priority); put("local_state", LocalState.CAPTURING)
            put("hold_group", holdGroup); put("hold_until_ms", holdUntil)
            put("to_bot", if (toBot) 1 else 0)
        }
        // [replace] false (the screenshot import, 0.5.1): an existing id is an error, never overwritten.
        if (replace) db.insertWithOnConflict("items", null, v, SQLiteDatabase.CONFLICT_REPLACE) else db.insertOrThrow("items", null, v)
    }

    /** Content is complete on disk: size and hash are known, so it can be registered (3.1). */
    fun finish(id: String, sizeBytes: Long, sha256: String, durationMs: Long?, queue: Boolean, title: String? = null) {
        val v = ContentValues().apply {
            put("size_bytes", sizeBytes); put("sha256", sha256); put("duration_ms", durationMs)
            put("local_state", if (queue) LocalState.QUEUED else LocalState.CAPTURED)
            put("up_step", UpStep.REGISTER.name); put("sent_bytes", 0); put("attempts", 0); put("next_attempt_ms", 0)
            if (title != null) put("title", title)
        }
        db.update("items", v, "id=?", arrayOf(id))
    }

    /** Closes a video group: every part learns the part count and joins the queue. */
    fun finishGroup(groupId: String, parts: Int) {
        val v = ContentValues().apply { put("parts", parts); put("local_state", LocalState.QUEUED) }
        db.update("items", v, "group_id=? AND local_state=?", arrayOf(groupId, LocalState.CAPTURED))
    }

    fun delete(id: String) {
        db.delete("items", "id=?", arrayOf(id))
    }

    fun byId(id: String): ItemRow? = query("id=?", arrayOf(id), null, "1").firstOrNull()

    fun capturing(): List<ItemRow> = query("local_state=?", arrayOf(LocalState.CAPTURING))

    fun capturedGroups(): Map<String, List<ItemRow>> =
        query("local_state=? AND group_id IS NOT NULL", arrayOf(LocalState.CAPTURED)).groupBy { it.groupId!! }

    fun group(groupId: String): List<ItemRow> = query("group_id=? AND kind=?", arrayOf(groupId, Kinds.VIDEO), "part ASC")

    fun children(parentId: String): List<ItemRow> = query("parent_id=?", arrayOf(parentId), "created_ms ASC")

    /**
     * The next queued item that may be sent now, by priority then age; held ones (a recording not
     * ended, or in its grace, [elapsedNow] on the elapsedRealtime clock) wait. Returns the hold group too.
     */
    fun nextReady(now: Long, allowVideo: Boolean, elapsedNow: Long, holdStoredOnly: Boolean = false): Pair<UploadRecord, String?>? {
        val sel = StringBuilder("local_state=? AND up_step IN ('REGISTER','UPLOAD','COMPLETE') AND next_attempt_ms<=? AND hold_until_ms<=?")
        if (!allowVideo) sel.append(" AND kind<>'video'")
        // core.ShotRoute.holdStoredOnly: skipped, not waited for; the rows behind them go on.
        if (holdStoredOnly) sel.append(" AND to_bot<>0")
        val row = query(sel.toString(), arrayOf(LocalState.QUEUED, now.toString(), elapsedNow.toString()), "priority ASC, created_ms ASC", "1")
            .firstOrNull() ?: return null
        val rec = toRecord(row) ?: return null
        return rec to holdGroupOf(row.id)
    }

    /** Soonest time a waiting item that is not held becomes ready, or null if nothing waits. */
    fun nextWakeMs(allowVideo: Boolean, elapsedNow: Long, holdStoredOnly: Boolean = false): Long? {
        val sel = "local_state=? AND up_step IN ('REGISTER','UPLOAD','COMPLETE') AND hold_until_ms<=?" +
            (if (!allowVideo) " AND kind<>'video'" else "") + (if (holdStoredOnly) " AND to_bot<>0" else "")
        db.rawQuery("SELECT MIN(next_attempt_ms) FROM items WHERE $sel", arrayOf(LocalState.QUEUED, elapsedNow.toString())).use { c ->
            return if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }
    }

    fun holdGroupOf(id: String): String? =
        db.rawQuery("SELECT hold_group FROM items WHERE id=?", arrayOf(id)).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }

    /** Every row of a recording's hold: its parts and the photos taken during it. */
    fun held(group: String): List<ItemRow> = query("hold_group=?", arrayOf(group), "created_ms ASC")

    fun setHold(group: String, until: Long) {
        db.update("items", ContentValues().apply { put("hold_until_ms", until) }, "hold_group=?", arrayOf(group))
    }

    /** At process start: holds do not outlive the process that set them; everything is sent normally. */
    fun releaseAllHolds(): Int = db.update("items", ContentValues().apply { put("hold_until_ms", 0) }, "hold_until_ms<>0", null)

    /** The album's crop of these rows (all parts of a clip), to be sent to the bridge. */
    fun setCrop(ids: List<String>, json: String) {
        val v = ContentValues().apply { put("crop", json); put("crop_state", CropState.PENDING) }
        for (id in ids) db.update("items", v, "id=?", arrayOf(id))
    }

    /** A crop the bridge has not got yet, of an item it has stored: (id, body). */
    fun nextCrop(): Pair<String, String>? =
        db.rawQuery("SELECT id, crop FROM items WHERE crop_state=? AND up_step=? AND crop IS NOT NULL ORDER BY created_ms LIMIT 1", arrayOf(CropState.PENDING, UpStep.DONE.name))
            .use { c -> if (c.moveToFirst()) c.getString(0) to c.getString(1) else null }

    /** Only if the crop was not changed again meanwhile. */
    fun cropDone(id: String, json: String, state: String) {
        db.update("items", ContentValues().apply { put("crop_state", state) }, "id=? AND crop=?", arrayOf(id, json))
    }

    fun save(rec: UploadRecord) {
        val v = ContentValues().apply {
            put("up_step", rec.step.name); put("sent_bytes", rec.sentBytes); put("attempts", rec.attempts)
            put("next_attempt_ms", rec.nextAttemptMs); put("last_error", rec.lastError); put("hash_failures", rec.hashFailures)
            put("confirmed_ms", rec.confirmedMs); put("server_state", rec.serverState)
        }
        db.update("items", v, "id=?", arrayOf(rec.meta.id))
    }

    /** Network came back: everything waiting on backoff is tried again now. */
    fun resetBackoff() {
        val v = ContentValues().apply { put("next_attempt_ms", 0); put("attempts", 0) }
        db.update("items", v, "local_state=? AND up_step IN ('REGISTER','UPLOAD','COMPLETE')", arrayOf(LocalState.QUEUED))
    }

    fun retryFailed(): Int {
        val v = ContentValues().apply {
            put("up_step", UpStep.REGISTER.name); put("sent_bytes", 0); put("attempts", 0); put("next_attempt_ms", 0)
            put("hash_failures", 0); put("last_error", null as String?)
        }
        return db.update("items", v, "up_step=? AND file_deleted=0", arrayOf(UpStep.FAILED.name))
    }

    /** An item event from /v1/events or GET /v1/items/{id}. Progress never moves backwards. */
    fun applyStatus(st: ItemStatus): Boolean {
        val row = byId(st.id) ?: return false
        val v = ContentValues().apply {
            put("server_state", ItemStates.advance(row.serverState, st.state))
            put("server_error", st.error)
            if (st.transcript != null) put("transcript", st.transcript)
        }
        db.update("items", v, "id=?", arrayOf(st.id))
        return true
    }

    fun pendingCount(): Int = count("local_state=? AND up_step IN ('REGISTER','UPLOAD','COMPLETE')", arrayOf(LocalState.QUEUED))

    fun failedCount(): Int = count("up_step=?", arrayOf(UpStep.FAILED.name))

    fun waitingVideoCount(): Int =
        count("local_state=? AND kind='video' AND up_step IN ('REGISTER','UPLOAD','COMPLETE')", arrayOf(LocalState.QUEUED))

    /** Stored on the Mac and old enough: the local copy may go (protocol 3.3 plus the retention setting). */
    fun deletable(now: Long, retentionDays: Int): List<ItemRow> {
        val cutoff = now - retentionDays.coerceAtLeast(0) * 86_400_000L
        return query("up_step=? AND file_deleted=0 AND created_ms<=?", arrayOf(UpStep.DONE.name, cutoff.toString()))
    }

    /** The local copy is gone; a recording's kept transcript goes with it (spec 0.5.0 section 4.1). */
    fun markFileDeleted(id: String) {
        db.update("items", ContentValues().apply { put("file_deleted", 1); putNull("transcript_json") }, "id=?", arrayOf(id))
    }

    /** A recording file's transcript as kept on the R1 (the bridge's 200 body); null if never fetched. */
    fun transcriptJson(id: String): String? =
        db.rawQuery("SELECT transcript_json FROM items WHERE id=? AND file_deleted=0", arrayOf(id)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }

    fun setTranscriptJson(id: String, json: String) {
        db.update("items", ContentValues().apply { put("transcript_json", json) }, "id=? AND file_deleted=0", arrayOf(id))
    }

    /**
     * What a waiting message needs of item [id] before it may go (spec 0.5.0 section 2), one entry
     * per file: its upload step, whether its crop is still to be sent, and its key frames' steps. A
     * clip is named by its first part; every part of it is needed.
     */
    fun outboxNeed(id: String): List<Outbox.Need> {
        val head = db.rawQuery("SELECT kind, group_id FROM items WHERE id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) c.getString(0) to (if (c.isNull(1)) null else c.getString(1)) else null
        } ?: return listOf(Outbox.Need(null))
        val ids = if (head.first == Kinds.VIDEO && head.second != null) {
            db.rawQuery("SELECT id FROM items WHERE group_id=? AND kind=?", arrayOf(head.second, Kinds.VIDEO)).use { c ->
                val list = ArrayList<String>()
                while (c.moveToNext()) list += c.getString(0)
                list
            }.ifEmpty { listOf(id) }
        } else {
            listOf(id)
        }
        return ids.map { one ->
            val row = db.rawQuery("SELECT up_step, crop_state FROM items WHERE id=?", arrayOf(one)).use { c ->
                if (c.moveToFirst()) c.getString(0) to (if (c.isNull(1)) null else c.getString(1)) else null
            } ?: return@map Outbox.Need(null)
            val frames = ArrayList<UpStep>()
            db.rawQuery("SELECT up_step FROM items WHERE parent_id=? AND kind=?", arrayOf(one, Kinds.KEYFRAME)).use { c ->
                while (c.moveToNext()) frames += step(c.getString(0))
            }
            Outbox.Need(step(row.first), cropPending = row.second == CropState.PENDING, keyframes = frames)
        }
    }

    private fun step(name: String?): UpStep = runCatching { UpStep.valueOf(name!!) }.getOrDefault(UpStep.REGISTER)

    fun pruneHistory(olderThanMs: Long) {
        db.delete("items", "file_deleted=1 AND created_ms<?", arrayOf(olderThanMs.toString()))
    }

    fun recent(limit: Int): List<ItemRow> = query(null, null, "created_ms DESC", limit.toString())

    /**
     * Finished photos, clip parts and recording files whose local copy is kept, newest first: only
     * the columns the album needs. A recording's files are joined by their recording (hold group).
     */
    fun albumParts(): List<AlbumPart> =
        db.rawQuery(
            "SELECT id, kind, created_ms, path, duration_ms, group_id, part, up_step, crop, bot_id, parent_id, hold_group, parts FROM items WHERE $ALBUM ORDER BY created_ms DESC",
            arrayOf(LocalState.QUEUED),
        ).use { c ->
            val out = ArrayList<AlbumPart>(c.count)
            while (c.moveToNext()) {
                val kind = c.getString(1)
                val group = if (kind == Kinds.RECORDING) c.getString(11) else c.getString(5)
                out += AlbumPart(
                    id = c.getString(0), kind = kind, createdMs = c.getLong(2), path = c.getString(3),
                    durationMs = if (c.isNull(4)) null else c.getLong(4), groupId = group,
                    part = if (c.isNull(6)) null else c.getInt(6), uploaded = c.getString(7) == UpStep.DONE.name,
                    crop = if (c.isNull(8)) null else c.getString(8), botId = c.getString(9),
                    parentId = if (c.isNull(10)) null else c.getString(10),
                    parts = if (c.isNull(12)) null else c.getInt(12),
                )
            }
            out
        }

    /** Whether a row with this id exists (committed). */
    fun exists(id: String): Boolean = db.rawQuery("SELECT 1 FROM items WHERE id=?", arrayOf(id)).use { it.moveToFirst() }

    /** The album's crop of item [id] as stored ([dev.r1reborn.agent0.core.Crop.json]), or null. */
    fun cropOf(id: String): String? =
        db.rawQuery("SELECT crop FROM items WHERE id=?", arrayOf(id)).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }

    /** When a clip began: its first part's creation time; null if the group has no clip part. */
    fun clipStartMs(groupId: String): Long? =
        db.rawQuery("SELECT created_ms FROM items WHERE group_id=? AND kind=? ORDER BY part ASC, created_ms ASC LIMIT 1", arrayOf(groupId, Kinds.VIDEO))
            .use { c -> if (c.moveToFirst()) c.getLong(0) else null }

    /** Whether the album has anything, for the home key's lamp; whether the files are there is not checked. */
    fun hasAlbum(): Boolean =
        db.rawQuery("SELECT 1 FROM items WHERE $ALBUM LIMIT 1", arrayOf(LocalState.QUEUED)).use { it.moveToFirst() }

    private fun count(sel: String, args: Array<String>): Int =
        db.rawQuery("SELECT COUNT(*) FROM items WHERE $sel", args).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    private fun query(sel: String?, args: Array<String>?, order: String? = null, limit: String? = null): List<ItemRow> =
        db.query("items", null, sel, args, null, null, order, limit).use { c ->
            val out = ArrayList<ItemRow>()
            while (c.moveToNext()) out += row(c)
            out
        }

    private fun row(c: Cursor) = ItemRow(
        id = c.str("id")!!, kind = c.str("kind")!!, botId = c.str("bot_id")!!, createdAt = c.str("created_at")!!,
        createdMs = c.long("created_ms")!!, path = c.str("path")!!, sizeBytes = c.long("size_bytes"), sha256 = c.str("sha256"),
        durationMs = c.long("duration_ms"), parentId = c.str("parent_id"), offsetMs = c.long("offset_ms"),
        groupId = c.str("group_id"), part = c.long("part")?.toInt(), parts = c.long("parts")?.toInt(), lens = c.str("lens"),
        title = c.str("title"), localState = c.str("local_state")!!,
        upStep = runCatching { UpStep.valueOf(c.str("up_step")!!) }.getOrDefault(UpStep.REGISTER),
        sentBytes = c.long("sent_bytes") ?: 0, lastError = c.str("last_error"), confirmedMs = c.long("confirmed_ms"),
        fileDeleted = (c.long("file_deleted") ?: 0) != 0L, serverState = c.str("server_state"),
        serverError = c.str("server_error"), transcript = c.str("transcript"),
        toBot = (c.long("to_bot") ?: 1) != 0L,
    )

    private fun toRecord(r: ItemRow): UploadRecord? {
        val size = r.sizeBytes ?: return null
        val sha = r.sha256 ?: return null
        return UploadRecord(
            meta = ItemMeta(
                id = r.id, kind = r.kind, botId = r.botId, createdAt = r.createdAt, mime = Kinds.mime(r.kind),
                sizeBytes = size, sha256 = sha, durationMs = r.durationMs, parentId = r.parentId, offsetMs = r.offsetMs,
                groupId = r.groupId, part = r.part, parts = r.parts, lens = r.lens, toBot = r.toBot,
            ),
            path = r.path, step = r.upStep, sentBytes = r.sentBytes, lastError = r.lastError, confirmedMs = r.confirmedMs,
            serverState = r.serverState,
        ).let { rec ->
            // attempts / hash failures are only needed by the machine; read them separately.
            db.rawQuery("SELECT attempts, hash_failures, next_attempt_ms FROM items WHERE id=?", arrayOf(r.id)).use { c ->
                if (c.moveToFirst()) rec.copy(attempts = c.getInt(0), hashFailures = c.getInt(1), nextAttemptMs = c.getLong(2)) else rec
            }
        }
    }
}

/**
 * The system screenshots already handled (0.5.1, data.ScreenshotImport), by source key
 * (core.ShotImport.key) and by the SHA-256 of the source's bytes: imported (with the item made from
 * it) or skipped (with why). Rows are only added, never removed, so a screenshot whose album copy was
 * deleted is not taken in again, under its own name or another.
 *
 * [PENDING] holds the item id of an album copy while it is being written: committed before the file
 * can reach the media folder and removed in the transaction that registers it. A note left by a
 * process that died names exactly the one file to take away (ScreenshotImport.settle).
 */
class ShotStore(private val helper: AgentDb) {
    private val db get() = helper.writableDatabase

    /** Every source key handled so far. */
    fun known(): Set<String> = strings("SELECT source FROM $TABLE")

    /** The hashes of every source handled so far (rows of an earlier 0.5.1 build have none). */
    fun hashes(): MutableSet<String> = strings("SELECT sha256 FROM $TABLE WHERE sha256 IS NOT NULL")

    private fun strings(sql: String): HashSet<String> =
        db.rawQuery(sql, null).use { c ->
            val out = HashSet<String>(c.count)
            while (c.moveToNext()) out += c.getString(0)
            out
        }

    /**
     * [write] (the item's rows and its file), the record of [source] and the end of [itemId]'s pending
     * note in one transaction: either all of it is there or none of it. [write] throws to undo everything.
     */
    fun imported(source: String, itemId: String, sha256: String, atMs: Long, write: () -> Unit) {
        val d = db
        d.beginTransactionNonExclusive()
        try {
            write()
            val v = ContentValues().apply { put("source", source); put("item_id", itemId); put("done_ms", atMs); put("sha256", sha256) }
            d.insertOrThrow(TABLE, null, v)
            d.delete(PENDING, "item_id=?", arrayOf(itemId))
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    /** Never tried again: too big, too wide, unreadable, or the same bytes as one already handled. */
    fun skipped(source: String, reason: String, atMs: Long, sha256: String? = null) {
        val v = ContentValues().apply { put("source", source); put("skipped", reason); put("done_ms", atMs); put("sha256", sha256) }
        db.insertWithOnConflict(TABLE, null, v, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /** The record of [oldSource] (core.ShotImport.legacyKey) remembered under [source] too; the old one stays. */
    fun carry(source: String, oldSource: String) {
        db.execSQL(
            "INSERT OR IGNORE INTO $TABLE (source, item_id, skipped, done_ms, sha256) " +
                "SELECT ?, item_id, skipped, done_ms, sha256 FROM $TABLE WHERE source=?",
            arrayOf(source, oldSource),
        )
    }

    /** Before an album copy is moved into the media folder: its item id, committed on its own. */
    fun notePending(itemId: String, atMs: Long) {
        val v = ContentValues().apply { put("item_id", itemId); put("made_ms", atMs) }
        db.insertWithOnConflict(PENDING, null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** The notes still open: an import that failed or a process that died in the middle of one. */
    fun pending(): List<String> = strings("SELECT item_id FROM $PENDING").toList()

    fun clearPending(itemId: String) {
        db.delete(PENDING, "item_id=?", arrayOf(itemId))
    }

    companion object {
        const val TABLE = "shot_imports"
        const val PENDING = "shot_pending"
    }
}

data class MessageRow(
    val id: String,
    val role: String,
    val botId: String,
    val text: String?,
    val itemId: String?,
    val createdMs: Long,
    val outState: String?,
    val voiceMs: Long?,
    /** A bot reply's style: "voice" is shown as a voice message. */
    val style: String? = null,
    /** The owner's message: the photos and clips attached (spec 0.5.0 section 2). */
    val attachments: List<String> = emptyList(),
    /** The owner's message: why it last could not go (e.g. "incomplete" while attachments upload). */
    val lastError: String? = null,
) {
    val voice: Boolean get() = role == "bot" && style == SpeechRules.VOICE
}

class MessageStore(private val helper: AgentDb) {
    private val db get() = helper.writableDatabase

    fun insertOutgoing(
        id: String, botId: String, createdMs: Long, text: String?, itemId: String?, state: MsgState, voiceMs: Long? = null,
        attachments: List<String> = emptyList(),
    ) {
        val v = ContentValues().apply {
            put("id", id); put("role", "me"); put("bot_id", botId); put("text", text); put("item_id", itemId)
            put("created_at", Timefmt.rfc3339(createdMs)); put("created_ms", createdMs); put("out_state", state.name)
            put("voice_ms", voiceMs); put("attachments", Attach.encode(attachments))
        }
        db.insertWithOnConflict("messages", null, v, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun nextPending(now: Long): OutMessage? =
        db.query("messages", null, "out_state=? AND next_attempt_ms<=?", arrayOf(MsgState.PENDING.name, now.toString()), null, null, "created_ms ASC", "1")
            .use { c -> if (c.moveToFirst()) out(c) else null }

    fun nextWakeMs(): Long? =
        db.rawQuery("SELECT MIN(next_attempt_ms) FROM messages WHERE out_state=?", arrayOf(MsgState.PENDING.name)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }

    fun save(m: OutMessage) {
        val v = ContentValues().apply {
            put("out_state", m.state.name); put("attempts", m.attempts); put("next_attempt_ms", m.nextAttemptMs); put("last_error", m.lastError)
        }
        db.update("messages", v, "id=?", arrayOf(m.id))
    }

    /** Messages that wait for their voice item or attachments to be stored, oldest first. */
    fun waiting(): List<OutMessage> =
        db.query("messages", null, "out_state=?", arrayOf(MsgState.WAIT_ITEM.name), null, null, "created_ms ASC", null).use { c ->
            val list = ArrayList<OutMessage>()
            while (c.moveToNext()) list += out(c)
            list
        }

    /** A waiting message may go now ([MsgState.PENDING]) or cannot ([MsgState.FAILED]). */
    fun setWaitingState(id: String, state: MsgState) {
        val v = ContentValues().apply { put("out_state", state.name); put("next_attempt_ms", 0) }
        db.update("messages", v, "id=? AND out_state=?", arrayOf(id, MsgState.WAIT_ITEM.name))
    }

    fun resetBackoff() {
        db.update("messages", ContentValues().apply { put("next_attempt_ms", 0); put("attempts", 0) }, "out_state=?", arrayOf(MsgState.PENDING.name))
    }

    fun retryFailed() {
        db.update("messages", ContentValues().apply { put("out_state", MsgState.PENDING.name); put("next_attempt_ms", 0) }, "out_state=?", arrayOf(MsgState.FAILED.name))
    }

    /**
     * A message event. Same ID overwrites (a voice question gets its transcript this way).
     * Returns true if this is a bot message the user has not seen yet.
     */
    fun exists(id: String): Boolean = db.rawQuery("SELECT 1 FROM messages WHERE id=?", arrayOf(id)).use { it.moveToFirst() }

    /** The bot's latest reply to an item, for the status page's play key and voice reply. */
    fun replyTo(itemId: String): MessageRow? =
        db.rawQuery("SELECT * FROM messages WHERE role='bot' AND (reply_to=? OR item_id=?) ORDER BY created_ms DESC LIMIT 1", arrayOf(itemId, itemId))
            .use { c -> if (c.moveToFirst()) row(c) else null }

    fun upsert(m: ChatMessage, fallbackBot: String, seen: Boolean): Boolean {
        val exists = db.rawQuery("SELECT 1 FROM messages WHERE id=?", arrayOf(m.id)).use { it.moveToFirst() }
        val createdMs = Timefmt.parseEpochMs(m.createdAt) ?: System.currentTimeMillis()
        if (exists) {
            val v = ContentValues().apply {
                if (m.text != null) put("text", m.text)
                if (m.replyTo != null) put("reply_to", m.replyTo)
                if (m.style != null) put("style", m.style)
            }
            if (v.size() > 0) db.update("messages", v, "id=?", arrayOf(m.id))
            return false
        }
        val bot = m.role == "bot"
        val v = ContentValues().apply {
            put("id", m.id); put("role", if (bot) "bot" else "me"); put("bot_id", m.botId ?: fallbackBot)
            put("text", m.text); put("item_id", m.itemId); put("reply_to", m.replyTo)
            put("created_at", m.createdAt ?: Timefmt.rfc3339(createdMs)); put("created_ms", createdMs)
            put("seen", if (bot && !seen) 0 else 1)
            if (bot) put("style", m.style) else put("attachments", Attach.encode(m.attachments))
        }
        db.insertWithOnConflict("messages", null, v, SQLiteDatabase.CONFLICT_IGNORE)
        return bot && !seen
    }

    fun list(botId: String, limit: Int = 200): List<MessageRow> =
        db.query("messages", null, "bot_id=?", arrayOf(botId), null, null, "created_ms DESC", limit.toString()).use { c ->
            val out = ArrayList<MessageRow>()
            while (c.moveToNext()) out += row(c)
            out.reverse()
            out
        }

    private fun row(c: Cursor) = MessageRow(
        id = c.str("id")!!, role = c.str("role")!!, botId = c.str("bot_id")!!, text = c.str("text"),
        itemId = c.str("item_id"), createdMs = c.long("created_ms") ?: 0, outState = c.str("out_state"),
        voiceMs = c.long("voice_ms"), style = c.str("style"), attachments = Attach.decode(c.str("attachments")),
        lastError = c.str("last_error"),
    )

    fun unseenCount(): Int = db.rawQuery("SELECT COUNT(*) FROM messages WHERE seen=0", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun markAllSeen() {
        db.update("messages", ContentValues().apply { put("seen", 1) }, "seen=0", null)
    }

    private fun out(c: Cursor) = OutMessage(
        id = c.str("id")!!, botId = c.str("bot_id")!!, createdAt = c.str("created_at")!!, text = c.str("text"),
        itemId = c.str("item_id"), state = runCatching { MsgState.valueOf(c.str("out_state")!!) }.getOrDefault(MsgState.PENDING),
        attempts = c.long("attempts")?.toInt() ?: 0, nextAttemptMs = c.long("next_attempt_ms") ?: 0, lastError = c.str("last_error"),
        attachments = Attach.decode(c.str("attachments")),
    )
}

private fun Cursor.str(col: String): String? = getColumnIndex(col).let { if (it < 0 || isNull(it)) null else getString(it) }

private fun Cursor.long(col: String): Long? = getColumnIndex(col).let { if (it < 0 || isNull(it)) null else getLong(it) }
