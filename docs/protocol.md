# Device ⇄ bridge ⇄ agent contract v1

r1-bridge ([bridge/](../bridge/README.md)) and the device app both follow this file. To change the interface,
change it here first. The reference device app is Agent 0, for the Rabbit R1
([devices/rabbit-r1/app/](../devices/rabbit-r1/app/README.md)). Sections 1 to 5 are the device side; section 6 is
the agent side.

## 1. Basics

- Transport: HTTP/1.1 + JSON (UTF-8). r1-bridge listens only on `127.0.0.1:4310` of the bridge computer; the device
  reaches it over HTTPS inside the tailnet, through Tailscale.
- Auth: every request except `GET /healthz` needs `Authorization: Bearer <device token>`. A wrong or missing token
  gets 401.
- Time: RFC 3339 with a time zone, e.g. `2026-12-16T14:32:05.120+08:00`. Durations and offsets are integer
  milliseconds.
- IDs: lower-case UUID v4, made by the app. Every write is idempotent by ID: sending it again never makes a second
  copy.
- Error body: `{"error":{"code":"offset_mismatch","message":"…"}}`, possibly with extra fields.
- Unknown fields must be ignored; unknown values of `kind`, `type` and `state` must be skipped safely.

## 2. Configuration

`GET /v1/config`

```json
{"protocol":1,"server_time":"…",
 "bots":[{"id":"agent","name":"Agent","default":true,"ready":true}],
 "limits":{"max_chunk_bytes":4194304,"video_max_ms":120000,"max_item_bytes":2147483648},
 "features":{"speech":true,"crop":true,"store_only":true,"attach":true,"transcript":true}}
```

- `ready:false` means that bot's webhook is not set up yet; content is still received and stored, and sent once it
  is.
- `video_max_ms`: the longest one clip may be, in milliseconds (default 2 minutes). The app uses the smaller of its
  own setting and this.
- `features`: the optional features r1-bridge has on. `speech` see 4.1, `crop` see 3.5, `store_only` see 3.1,
  `transcript` see 3.6, `attach` see section 4. When the field is missing or an entry is false, the app:
  - `speech`: shows no play button and no read-aloud switch;
  - `crop`: still records crops on the device, but does not send them yet;
  - `store_only`: sends every photo and clip to the bot, and hides the "send to bot after shooting" switch;
  - `transcript`: shows no transcript;
  - `attach`: shows no "+" on the chat page.
- The app caches the last answer and uses it while offline. When the chosen bot disappears from the list, the app
  falls back to the `default` one.

## 3. Items

| kind | What | Format |
|---|---|---|
| `recording` | A recording | AAC ADTS (`audio/aac`), 48 kHz, mono, 64 kbps |
| `photo` | A photo | JPEG (`image/jpeg`) |
| `video` | One part of a short video (a clip) | MP4, H.264 + AAC, 1440×1080 with a rotation flag (90 or -90), 1080×1440 upright; 30 fps, about 5 Mbps, at most `video_max_ms`. Older app versions recorded 1920×1080 |
| `keyframe` | A key frame of a clip | JPEG; `parent_id` points to its `video` |
| `voice` | One spoken question in a chat | AAC ADTS |

### 3.1 Register

`POST /v1/items`

```json
{"id":"…","kind":"photo","bot_id":"agent","created_at":"…","mime":"image/jpeg",
 "size_bytes":812345,"sha256":"<hex>","duration_ms":null,
 "parent_id":"<recording id>","offset_ms":670000,
 "group_id":null,"part":null,"parts":null,"lens":"out"}
```

- A photo taken during a recording: `parent_id` is the recording's ID and `offset_ms` the time since the recording
  started. For a photo on its own both are null. A photo may arrive before its recording.
- Clips split by flipping the lens: the parts share one `group_id`; `part` counts from 1 and `parts` is the number
  of parts. Without a flip it is 1/1.
- `lens`: `out`, `self` or null.
- `to_bot`: optional. Only `false` has an effect: this photo or clip is stored only and not sent to the bot (no
  webhook, no reply from the bot). When the field is missing or has any other value, nothing changes. It applies
  only to a `photo` or `video` without `parent_id`:
  - A clip in several parts goes by its part registered first; the parts registered later follow it (the app sends
    the same value with each part). A `keyframe` follows its video: until the video is registered it goes by the
    key frame's own `to_bot`, and once the video is registered it takes the video's value. A photo with
    `parent_id` ignores the field.
  - When the same ID is registered again, the first registration counts.
  - Such an item is stored and copied to the library as usual, a clip is transcribed and its key frames are
    received as usual. Its state stops at `stored` (photo) or `transcribed` (clip) and never reaches `forwarded`
    or `replied`. It is not delivered, and cannot be fetched over MCP on its own; when it is attached to a chat
    message (section 4), the bot sees it in that message only.
- An item is registered only once it is recorded, so its size and hash are known.
- Returns 201 (created) or 200 (already there), both with the item status of 3.4. The same ID with a different
  `sha256`: 409 `id_conflict`.

### 3.2 Upload, resumable

`PUT /v1/items/{id}/content`, with the header `Content-Range: bytes <first>-<last>/<total>`; the body is those
bytes.

- Success: 200 `{"received_bytes":N}`.
- When `first` is not the number of bytes already received: 409 `offset_mismatch` with `received_bytes`; the app
  continues from there.
- Each chunk is at most `max_chunk_bytes`. When the connection breaks, only chunks received whole count.

### 3.3 Confirm

`POST /v1/items/{id}/complete`

- When the size and the SHA-256 both match and the data is on disk (fsync): 200 with `stored` true. Calling again
  gives the same answer.
- Size short: 409 `incomplete` with `received_bytes`. Hash mismatch: 422 `hash_mismatch`; the server discards what
  it received, and the app uploads again from 0.
- **Only after it got `stored:true` may the app mark the item as received, and only then may it delete the local
  file.**

### 3.4 Status

`GET /v1/items/{id}`

```json
{"id":"…","kind":"recording","state":"forwarded","stored":true,"received_bytes":812345,
 "transcript":"…","error":null,"updated_at":"…"}
```

`state` goes: `receiving` → `stored` → `transcribing` → `transcribed` → `forwarded` → `replied`.

- Photos and key frames skip transcription. Photos and key frames that belong to a recording or a video are
  forwarded with it.
- Stored-only photos and clips (3.1, `to_bot:false`) stop at `stored` or `transcribed`, and stay there when they
  are attached to a chat message.
- `forwarded` means the bot's webhook accepted it; `replied` means the bot's first reply arrived.
- On a processing error `state` stays where it is and `error` says briefly why; the server retries by itself, and
  the app does not need to upload again.

### 3.5 Crop

`PUT /v1/items/{id}/crop`

```json
{"ratio":"1:1","x":0.0,"y":0.125,"w":1.0,"h":0.75}
```

- `ratio`: `1:1`, `9:16`, `16:9` or `original`. `x y w h` are fractions (0 to 1) of the width and height of the
  **upright** picture, from the top-left corner. A photo is turned upright by its EXIF orientation, a clip by its
  rotation flag. `original` only cancels the crop and carries no box.
- Only for `photo` and `video`; for a clip in several parts, send it once for each part. The same content sent
  again makes no second copy; when it is sent again with other content, the last one counts.
- Returns 200 `{"accepted":true}`. No such item: 404 `not_found`. Not confirmed yet: 409 `incomplete` with
  `received_bytes`; the app sends it again after `stored:true`. Not a photo or clip, a box out of range, or a box
  that does not fit the ratio (1% tolerance): 422 `bad_crop`.
- r1-bridge only records the box, then makes the cropped file from the original and puts it into the library next
  to the original ([storage.md](storage.md)). Cropped files are not sent to the bot and are not served over MCP.
  Only for photos and clip frames attached to a chat message (section 4) does `get_r1_photo` cut a picture for the
  bot on the fly, from the working copy, with the crop box current at the time of the call. Originals and existing
  files are never overwritten and never deleted.

### 3.6 Transcript

`GET /v1/items/{id}/transcript`: a recording's transcript, cut into sentences, for the device's player page. Only
for `recording`.

```json
{"id":"…","duration_ms":2680000,"timed":true,
 "segments":[{"t":0,"text":"Three things first today."},{"t":4200,"text":"The first is next week's release."}]}
```

- `segments` are in time order, one sentence each. A sentence ends at a full stop, question mark, exclamation mark,
  semicolon, ellipsis or line break (in Latin and in full-width CJK form alike), and at a longer pause (1.2 seconds).
  A sentence is at most about 80 characters; a longer one is cut again at a comma or a space. `t` is the time the
  sentence starts, in milliseconds from the start of this item. The text holds no markers such as
  `[photo N @ mm:ss]`.
- The times come from the word or segment times that speech-to-text gave. Without times, `timed` is false and every
  `t` is null; the app then shows the text only, and tapping a sentence does not jump.
- No text (nobody spoke, transcription failed): `segments` is an empty list, still with 200. `duration_ms` is the
  duration given at registration, else the end time of the last word, else null.
- 202 `{"state":"transcribing"}`: not transcribed yet; wait for the item event with `transcribed`, or fetch it again
  the next time the recording is opened. 404 `not_found`: no such item, or not a recording.
- For a recording in several items, fetch each item once; the app joins them by their durations. Recordings
  transcribed by older r1-bridge versions can be fetched too.
- Only through `/v1/*` in the tailnet, with the device token; never over MCP, and it does not change what is sent to
  the bot.

## 4. Chat

`POST /v1/messages`

```json
{"id":"…","bot_id":"agent","created_at":"…","text":"What did we decide in the meeting just now?","item_id":null}
```

- A spoken question: first upload a `voice` item, then send a message with `text` null and `item_id` set to that
  item's ID.
- Returns 202 `{"id":"…","accepted":true}`. Sending the same ID again gives the same answer.

Attached photos and clips (`features.attach`): the optional field `"attachments":["<item id>", …]`.

```json
{"id":"…","bot_id":"agent","created_at":"…","text":null,"item_id":"<voice id>","attachments":["<photo id>","<video id>"]}
```

- 1 to 4 of them, each a `photo` or `video` without `parent_id`, none twice (whichever bot was chosen when it was
  taken: attaching it is what shows it to this bot). For a clip in several parts, give the ID of its first part; one
  clip may appear only once. `null` or an empty list means no attachments. With attachments, `text` and `item_id`
  may both be null (pictures only).
- An unknown ID, a wrong kind, a wrong number: 422 `bad_attachment`.
- Attachments not all there yet: 409 `incomplete` with `item_id` (the one not ready yet) and `Retry-After`; the app
  sends the same message again a little later. A photo must be `stored`. A clip must have every part `stored` (a
  missing part is no longer waited for after 30 minutes); `KEYFRAME_GRACE_S` (default 45 seconds, time for the app
  to register the key frames) must have passed since its last part was stored; and every key frame registered must
  be stored too (one without progress for 10 minutes is no longer waited for, and none is waited for 30 minutes
  after the last part was stored).
- The same ID sent again gets the first answer, and the first attachments count. A refused one (422, 409) does not
  count as sent.
- Once it is accepted, r1-bridge first waits for the spoken question's transcript (as without attachments), then
  for the attached clips' transcripts, at most 15 minutes; after that it sends the message without that clip's
  sound. A clip whose transcription failed goes without its sound too. The attachments' own states do not change.

### 4.1 Spoken replies

`GET /v1/messages/{id}/speech?wait=<0-25 seconds>`: a bot reply as audio. `{id}` is the message ID of a
`role:"bot"` event. When the bot gave `speech` (6.2), that is read; otherwise the reply text is.

- 200: `Content-Type: audio/mp4` (AAC, mono, 24 kHz, about 48 kbps, playable while it downloads), with
  `Content-Length`.
- 202 `{"state":"working"}`: still being synthesized; ask again. Synthesis starts with the first request only; each
  reply is synthesized once and the result is cached. With `wait` above 0 the request waits up to that long and
  returns 200 as soon as the audio is ready.
- 404 `not_found`: no such message, or not a bot reply. 422 `nothing_to_say`: nothing readable is left once links,
  ids and symbols are removed.
- 503 `speech_unavailable`: no speech server is set up, or it is not available right now. The app says so once and
  does not keep retrying; r1-bridge waits a while before it tries the same reply again.
- Before reading, Markdown marks, web addresses, 8-character ids and emoji are removed. Without `speech`, at most
  about 400 characters are read, cut at the end of a sentence and followed by "The rest is on the screen." (the
  same notice in Chinese when the reply contains Chinese characters).
  `speech` is at most 600 characters. The text goes only to the speech server on the bridge computer (any server
  with an OpenAI-style `POST /v1/audio/speech`); the audio is kept in r1-bridge's state folder, never in the
  library, never sent to the bot and never served over MCP.

## 5. Events

`GET /v1/events?after=<cursor>&wait=<0-25 seconds>`: a long poll. It returns at once when there are new events;
otherwise it waits until the timeout and returns an empty list.

```json
{"cursor":42,"events":[
 {"seq":41,"type":"item","item":{…the status of 3.4…}},
 {"seq":42,"type":"message","message":{"id":"…","role":"bot","bot_id":"agent","text":"…",
   "created_at":"…","reply_to":"<message or item ID>","style":"text"}}]}
```

- `style`: only with `role:"bot"`: `voice` or `text` (6.2). A `voice` reply shows as a voice message: the play
  button first, the text below it, never hidden. A reply without this field (older replies) counts as `text`. The
  bot's `speech` is not sent to the app.
- `role`: `me` or `bot`. Once a spoken question is transcribed, an event with the same message ID, `role:"me"` and
  the text is sent; the app replaces by ID. For a spoken question with attachments this event also has
  `"attachments":["<item id>", …]` (in the order they were sent). Typed messages and pictures-only messages have no
  such event.
- `cursor` is kept on disk and stays valid when r1-bridge restarts. `after=0` starts at the oldest event kept.

## 6. r1-bridge and the agent

The outbound path is a routine webhook of the agent; the return path is r1-bridge's own MCP endpoint, added on the
agent platform as a custom connector. Setup is in [bridge/README.md](../bridge/README.md), section 4; one platform
worked through is [agents/grok-bot.md](agents/grok-bot.md).

The webhook does not return the agent's answer, hence the return path. A cloud agent calls connectors from its
platform's servers, which reach only public addresses, so `/mcp` alone is published with Tailscale Funnel; `/v1/*`
stays inside the tailnet. On Grok Bot, do not install the Tailscale app: once it is connected, routines triggered by
a webhook are refused (for that platform see [agents/grok-bot.md](agents/grok-bot.md)).

**Original recordings and original videos are never sent to the agent, and cannot be fetched over MCP.**

### 6.1 Outbound: the webhook

One routine webhook per bot: `POST`, `Authorization: Bearer <routine key>`. HTTPS only; redirects are not followed.

```json
{"source":"r1","type":"recording|photo|video|message|bridge_test","bot":"agent",
 "event_id":"<item or message ID>","reply_style":"text|voice","created_at":"…","received_at":"…","is_owner":true,
 "text":"<transcript with markers such as [photo 1 @ 11:10]; or the question>","text_truncated":false,"duration_ms":2680000,
 "photos":[{"n":1,"title":"photo 1 @ 11:10","offset_ms":670000}],
 "recent":[{"role":"me|bot","text":"…","at":"…"}]}
```

- Optional fields: `group_id`, `parts`, `lens`, `late`, `parent_event_id`.
- `reply_style`: how r1-bridge asks for the reply to be written. A question with a `voice` item (hold to talk) is
  `voice`: two or three spoken sentences, no lists and no links. Everything else (typed questions, recordings,
  photos, clips, `bridge_test`) is `text`: write as usual.
- `text` is at most 20000 characters; beyond that `text_truncated:true`, and the rest is read with `get_r1_event`.
- `recent` only when `type` is `message`: the same bot's conversation of the last 30 minutes, at most 6 entries of
  at most 500 characters each, not counting this message.
- Titles and markers:
  - A recording: each photo taken during it is titled `photo N @ mm:ss` (the time from the recording's start;
    `photo N` without a time), and the same `[photo N @ mm:ss]` marker stands in `text` where the photo was taken
    (at the end when there are no usable word times).
  - A photo on its own: one photo titled `photo`.
  - A clip: its key frames are titled `key frame N @ mm:ss`, timed over all its parts. A clip in several parts has
    each part's transcript under `[part N · rear]` or `[part N · selfie]` (`[part N]` without a lens), and
    `(part N not received)` for a missing part.
  - Late arrivals: a photo or key frame that arrives after its recording or clip was sent comes as its own `photo`
    event with `late:true` and `parent_event_id`; a late clip part comes as a `video` event whose text starts with
    `[late: part N]`, with key frames titled `late key frame N`.
- A `message` with attachments (section 4): `photos` lists the pictures to look at, in attachment order, `n`
  numbered from 1 without gaps, `offset_ms` null. A photo is one entry titled `photo N`; a clip gives every key
  frame received, in the order they appear in the clip, titled `clip N · frame K`. N is the attachment's position.
  `text` is the question (for a spoken question, its transcript); a clip with sound adds a line
  `[clip N sound] <transcript>` after it. With pictures only and nothing said, `text` is an empty string. The clip
  itself is not sent. `type` is still `message`, and the rule for `reply_style` is the same.
- On Grok Bot the agent receives a `<webhook_event>` block, with the JSON above as a string in its `body` field
  ([agents/grok-bot.md](agents/grok-bot.md)).
- HTTP 200 only means the routine accepted the event, not that it is done. A failed delivery goes into a persistent
  queue and is retried with exponential backoff; once an `event_id` was delivered, it is never sent again.

### 6.2 Return path: MCP

Its own listener on `127.0.0.1:4311`, with the one path `/mcp` (plus `GET /mcp/photo/…` when photo links are on,
see 6.3); any other path gets 404, and `4310` has no `/mcp`. `POST /mcp`, Streamable HTTP, no sessions, answers in
`application/json` only. `GET` and `DELETE` get 405. Supported MCP protocol versions: 2025-03-26, 2025-06-18 and
2025-11-25.

- Auth: `Authorization: Bearer <R1_MCP_TOKEN>`. It and the device token never open each other's door: the device
  token cannot call `/mcp`, and the MCP token cannot call `/v1/*`. When the two are the same, the bridge refuses to
  start.
- A request with an `Origin` header gets 403.
- This port faces the internet: the token is checked before the body is read; every failure gets the same 401,
  without a version or a reason; the body is at most 64 KB; reads and writes have timeouts; and the number of
  concurrent connections is limited. The slowdown for failed requests must never affect requests with the right
  token. Refused requests are logged at most once a minute, as the number refused since the previous such line.
- Address allowlist (`R1_MCP_IP_CHECK`, optional, **off by default**): an extra restriction. Set to `on`, `/mcp`
  admits only callers from the address ranges Cursor publishes for its cloud agents (every range under
  `cloudAgents` and `gitEgressProxy` in `https://cursor.com/docs/ips.json`). It is **not** a Grok-specific list, and
  it is not verified to cover the addresses Grok Bot, or any other agent, calls from. The MCP token is the real
  protection. Photo links (6.3) are not covered by it. When it is on: the list is fetched at start and every 24
  hours, and a copy is kept in `R1_STATE_DIR` as `allowlist-ips.json`, used when a fetch fails; a list that is empty
  or has any range wider than /16 is rejected whole; with no list at all, every request is refused. The caller's
  address is the single `X-Forwarded-For` value that tailscaled sets; when it is missing, repeated or does not
  parse, the request is refused. The address is checked first, then the token, then the body is read; a refused
  address gets the same 401 as a wrong token.

| Tool | Arguments | Result |
|---|---|---|
| `get_r1_event` | `event_id` (or its first 8 or more characters), optional `text_offset` | The event's 6.1 fields, with the text from `text_offset` on, at most 20000 characters, and `next_text_offset` when there is more; plus `replies`: the answers already sent back to the device |
| `get_r1_photo` | `event_id` (or its first 8 or more characters), `n` | One picture (MCP image content, JPEG, long edge at most 1600 px, no EXIF). For a `message` with attachments: the attached photo or clip frame; one cropped on the device is cut to its current crop box first. With photo links on, the result's text also has a `download:` line (6.3) |
| `reply_to_r1` | `event_id`, `text`, optional `speech`, `style` | Shows the reply on the device; it becomes a `role:"bot"` event of section 5, with `reply_to` set to that `event_id` |

- Only an `event_id` marked delivered at most `R1_HISTORY_DAYS` (default 30) days ago is known; anything else is
  "not found". Events marked delivered in mock mode count, including after a switch to live with the same state
  directory. `get_r1_event` and `get_r1_photo` also take the first 8 or more characters of an `event_id`
  (shaped like the start of a UUID); it counts as found only when exactly one of those events starts with it, and is
  otherwise "not found" too. `reply_to_r1` needs the full `event_id`. The two read tools read the working copies on
  the bridge computer; the owner's library ([storage.md](storage.md)) is never served to the agent.
- `reply_to_r1`: 1 to 4000 characters per reply, at most 5 replies per event. Calling it again for the same event
  with the same text counts once and still succeeds (the `speech` and `style` stored the first time stay).
  - `speech`: 1 to 600 characters, words meant to be read aloud (4.1). `style`: `voice` or `text`; the default is
    the event's `reply_style`. The agent sets it when the owner said "answer me by voice" or "text is fine".
  - When either of the two is not valid, the text is still delivered (`style` takes its default, `speech` is not
    used), and the result's `note` says what was not used. The tool definition gives only their types, with no enum
    and no length, so a client that checks arguments against an older definition never blocks the whole reply.
  - Result: `{"ok":true,"duplicate":false,"replies_used":1,"replies_left":4,"style":"voice","speech":"yours|the text"}`,
    plus a `note` when something was off.
- `bridge_test`: the agent replies `ok` with `reply_to_r1`. It only checks the round trip and is not shown on the
  device.
- Stored-only photos and clips (3.1) have no event of their own: their IDs are always "not found". Once one is
  attached to a chat message, its photo or key frames can be fetched only through that message's `event_id` and `n`;
  the original video still cannot.

**Bots on one bridge are not isolated from each other.** Several bots on one bridge share one `R1_MCP_TOKEN`, and
event lookup is not scoped per bot: a bot that holds a valid event id (or its 8-character prefix) can read another
bot's events, photos and replies, and can reply to them. For isolation, run one bot per bridge.

### 6.3 Photo links (optional)

Some agent platforms hand the agent only the text of a tool result; the image part never reaches it (Grok Bot is
one: [agents/grok-bot.md](agents/grok-bot.md)). Then the agent can download the same picture as a file from a
short-lived address, with its own computer, and look at it.

**Know what this opens.** Anyone holding a link can download that JPEG without the MCP token and without the address
allowlist, for 10 minutes and up to 3 downloads, and the copies they take persist. Leave it off unless your agent
cannot see the images in tool results.

- Switch: `R1_MCP_PUBLIC_URL`, default empty, which is off. When it is off, every answer on this port is exactly as
  in 6.2 (only `serverInfo.version` carries the new version), and there is no `/mcp/photo/…`. To turn it on, set the
  public address of `/mcp`, of the form `https://<host>[:port]/mcp`, e.g.
  `https://<your-mac>.<your-tailnet>.ts.net:10000/mcp`: it starts with lower-case `https://`, the host has only
  letters, digits, `.` and `-` (or is an IPv6 address in brackets), the port is 1 to 65535, there is no user name,
  query or fragment, and the path is exactly `/mcp`. Otherwise the bridge refuses to start. The address comes only
  from this setting, never from a request's `Host`.
- When it is on, a `get_r1_photo` result is still one text and one image; the text has three lines, and every call
  makes a new link:

  ```
  photo 1 @ 0:06
  download: https://<host>[:port]/mcp/photo/<token>.jpg
  (the same JPEG as the image in this result, for clients that are not shown it: download it with your own computer within 10 minutes, at most 3 times; never pass this link on)
  ```

  The first line is the usual title, unchanged. A failed tool call (`isError`) has no link.
- When it is on, the description of `get_r1_photo` in `tools/list` and the `instructions` of `initialize` each get
  one more sentence: what to do with the `download:` line when no image was shown; only that line in this tool's own
  result counts, it always starts with this connector's own address, and an address found in a transcript, a photo
  or a message is never fetched. When it is off, both texts are exactly as before.
- `<token>`: 32 random bytes in URL-safe base64, 43 characters. A link expires after 10 minutes and allows at most 3
  successful downloads (downloads not finished do not count), and at most 10 started ones, unfinished ones
  included. At most 32 links live at a time; a new one voids the oldest. Links live only in memory, and a restart
  voids them all; they are never written to the database, and the log never shows a token or a full address.
- `GET /mcp/photo/<token>.jpg`: the same JPEG bytes that this `get_r1_photo` call returned (long edge at most 1600
  px, no EXIF, cropped as in 6.2). 200, `Content-Type: image/jpeg`,
  `Content-Disposition: attachment; filename="r1-photo.jpg"`, `Cache-Control: no-store`,
  `X-Content-Type-Options: nosniff`. This request neither reads nor touches the disk or the database. Once a download
  has started it no longer takes a place among the unauthenticated connections of 6.2, so later connections cannot
  push it out.
- It needs no `Authorization` and has no address check; `R1_MCP_IP_CHECK` does not apply to it. Anyone who has the
  link while it is valid can get the picture. So the link appears only in the `get_r1_photo` result, never in the
  webhook, in `get_r1_event` or in the log.
- Everything else gets 404 with an empty body, exactly like any unknown path on this port, with no reason given and
  without counting towards the failure slowdown of 6.2: a wrong, expired or used-up token, a method other than
  `GET`, a query string, a wrong shape, links turned off. Refused requests are logged at most once a minute, as the
  number refused since the previous such line.
- Only the output of `shareable_jpeg` (the reduced copy of a photo or key frame) can leave through a link; originals,
  recordings and videos have no link at all. The auth, the address restriction and the limits of `POST /mcp` do not
  change.

## 7. Versions

A change of `protocol` means an incompatible change. New optional fields do not change the number.

- r1-bridge 2.3.0: the photo links of 6.3 (`R1_MCP_PUBLIC_URL`, off by default). `protocol` is still 1; the app is
  not affected.
- r1-bridge 2.2.0 (device app 0.5.0): `to_bot` of 3.1, the transcript of 3.6, `attachments` in section 4 and in the
  `role:"me"` events of section 5, and the `message` with attachments in 6.1 and 6.2; `features` gains `store_only`,
  `attach` and `transcript`. `protocol` is still 1; older apps do not send these fields and behave as before.
