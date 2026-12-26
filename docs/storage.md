# Where recordings, photos, clips and chat records are kept

Contract for the bridge ([bridge/](../bridge/README.md)). Two folders, both set in `.env`, both outside the code if
the owner wants. "Protocol 3.5" and the like refer to the sections of [protocol.md](protocol.md).

| Setting | Default | What is in it |
|---|---|---|
| `R1_LIBRARY_DIR` | `./library` | The owner's collection: original recordings, photos and clips with readable names, plus one Markdown record per day. May be a synced folder (Dropbox, iCloud Drive…). |
| `R1_STATE_DIR` | `./data` | The bridge's own working files: SQLite database, uploads in progress, working copies, key frames, the output of mock mode (`mock-out/`), crops being made (`crops/`), spoken replies (`speech/`) and, with `R1_MCP_IP_CHECK=on`, the saved address allowlist (`allowlist-ips.json`). Must be a normal local folder, never a synced one (a sync client can corrupt a live SQLite file). |

Both are paths on this computer, used by `bridge/docker-compose.yml` (mounted at `/library` and `/data`). Paths may
contain spaces and apostrophes. `R1_LOCAL_KEEP_DAYS` (default 30) and `R1_HISTORY_DAYS` (default 30) are described
below.

## Library layout

```
2026/2026-12-17/
  2026-12-17.md
  11-06-24_recording.aac
  11-08-16_photo.jpg
  11-08-16_photo_1x1.jpg    a crop made on the device (protocol 3.5)
  11-08-16_photo_1x1-2.jpg  the same ratio again, at another place
  15-20-03_video.mp4
  15-20-03_video-2.mp4      second part of a clip recorded with a lens flip
  15-20-03_video_9x16.mp4
```

- Date and time are the device's `created_at` in `R1_TIMEZONE`; the bridge falls back to the time it received the
  item when `created_at` is missing or cannot be right (unparsable, before 2020, or more than a day after receipt).
  Same second and kind: add `-2`, `-3`… Names are built only from server-side values and fixed words.
- Key frames and spoken questions (`voice`) are not copied: the clip itself is there, and the question's text is in
  the day record.
- Day record `YYYY-MM-DD.md`, in time order, made from the database: recordings (time, length, transcript, photos
  taken during it), photos, clips (transcript), questions, and every answer of the bot under the item it answers.
  Photos are embedded and audio/clips linked with relative links, so the folder can be moved as a whole.
  `bridge_test` never appears. First line says the file is generated and that edits are overwritten when the day
  changes. No tokens, no internal addresses, no item/event ids except the 8-character short id at the end of a
  heading.
- Headings: `# YYYY-MM-DD Weekday` for the day (`Monday` … `Sunday`), then one per entry: `## HH:MM Recording`,
  `## HH:MM Photo` (with `· rear` or `· selfie` when the lens is known), `## HH:MM Video` (with `· N parts` for a clip
  in parts), `## HH:MM Question` or `## HH:MM Question (voice)`. Recordings and clips add their length, and every
  heading ends with `· <short id>`. A question reads `**Me:** …`, each answer `**<bot name>:** …` (`**Agent:** …`
  for the example bot).
- Photos and clips the device stores without sending them to the bot (protocol 3.1, `to_bot: false`) are copied and
  listed like any other, just without an answer under them.
- A question with photos or clips attached (protocol 4) lists them under the question as links to the files already
  in the library (`![photo 1](…)`, `clip 2: […](…)`, and the crop the device shows now). No second copy is written.
- Crops: the original's name plus `_1x1`, `_9x16` or `_16x9`, in the original's folder; a ratio that was made before
  at another place gets `-2`, `-3`… The day record links the crop the device shows now, under its original
  (`crop 1:1: [name](name)`); `original` on the device only removes that link. Photos are JPEG quality 95, upright,
  with the shooting time kept; clips are H.264 CRF 18 with the sound copied, upright, even sizes.

## How a file gets there

1. The upload, checksum and transcription work on the copy in `R1_STATE_DIR`, exactly as before. Nothing the device
   waits for ever depends on the library folder.
2. A background worker copies every stored original to the library: write to a temporary name in the target folder,
   fsync, compare SHA-256 with the item, rename. Then it notes the library path and time on the item. A file that was
   noted once is never copied again, so the owner may rename, move or delete files in the library freely.
3. The day record is rewritten (temporary name, rename) a little after something of that day changed, and only when
   its content is different. An unfinished day is never written half.
4. Library missing, full or not writable: log one warning per problem (not per try), retry with growing delays,
   carry on with everything else. `--doctor` reports the state in plain words.
5. Crops: a box from the device waits until its original is in the library. One thread at low priority makes the
   cropped file in `R1_STATE_DIR/crops` from the working copy (or the library original when that copy was cleaned
   up), and the worker of step 2 puts it next to the original the same way: temporary name, fsync, SHA-256, rename
   to a free name. Nothing is overwritten or deleted, and a box the device replaced before it was made is not made
   at all. The queue is in the database, so a restart goes on where it stopped. If the owner moved, renamed or
   removed the original in the meantime (checked with stat only), the crop is given up with state `source_gone` and
   not tried again until the device sends a box for it again.
6. Local clean-up: a working copy older than `R1_LOCAL_KEEP_DAYS` is removed only when its item is finished
   (answered or forwarded; a photo stored without sending it to the bot once stored, such a clip once transcribed),
   it is noted as copied, and the library file still exists with the right size (stat only: a synced file may be
   online-only and must not be downloaded for this). An item attached to a chat message stays until that message
   was delivered, and then for `R1_LOCAL_KEEP_DAYS` after the delivery, so the bot can still look at it. `0` = never
   remove. Anything else stays.

## What the bot can read

`get_r1_event` / `get_r1_photo` read from the working copies for `R1_HISTORY_DAYS`; the library is never served to
the bot. `R1_LOCAL_KEEP_DAYS` (unless 0) must be at least `R1_HISTORY_DAYS`, else the bridge refuses to start with a
clear message. Both read tools also accept the first 8 or more characters of an event id when exactly one event
matches; `reply_to_r1` still needs the full id. Original audio and video never leave this computer through the
bridge. Cropped files and spoken replies are never offered to the bot either; a photo or clip attached to a chat
message is shown to the bot through that message only, as its photo or key frames, cut on the fly from the working
copy with the crop box the device shows now (protocol 6.2). Recording transcripts for the device's player (protocol
3.6) are made from the database and only served on the tailnet API.

## Spoken replies

The audio of a spoken reply (protocol 4.1) is kept in `R1_STATE_DIR/speech`, never in the library: files are named
by a hash, not by the message id, and the oldest are removed after 7 days or when the folder passes 200 MB.
