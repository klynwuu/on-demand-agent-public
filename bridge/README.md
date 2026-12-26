# r1-bridge

The computer side of on-demand-agent. The device app sends recordings, photos, short videos and chat messages
here; r1-bridge:

1. receives and keeps the originals (resumable uploads, SHA-256 checks, nothing lost on a power cut), then copies
   them in the background into your library folder with readable names, plus one Markdown record per day
   (section 2, "Two folders");
2. transcribes recordings, spoken questions and the sound of clips with a speech-to-text server on this computer,
   and places markers such as `[photo 1 @ 11:10]` in the transcript at the moment each photo was taken;
3. sends each event (transcript plus photo numbers and titles) to the chosen agent's webhook (default bot id
   `agent`);
4. serves a small MCP endpoint on its own port: the agent uses it to fetch photos, read long transcripts and send
   its answer back to the device with `reply_to_r1`;
5. optionally has a local speech server read the agent's replies aloud on the device (section 2, "Spoken
   replies"), and makes cropped copies of photos and clips cropped on the device (section 2, "Crops");
6. keeps photos and clips taken from the device's home screen without sending them ("stored only"), lets the
   owner attach photos and clips to a question, and gives the device a timed, sentence-by-sentence transcript of
   each recording (`GET /v1/items/{id}/transcript`).

```
device app ──HTTPS (tailscale serve, tailnet only)──> 127.0.0.1:4310  /v1/*   r1-bridge (Docker)
                                                      ├─ R1_STATE_DIR    database, uploads in progress, working copies
                                                      ├─ R1_LIBRARY_DIR  your library: originals + one record per day
                                                      ├─ speech-to-text  on this computer
                                                      ├─ text-to-speech  on this computer (optional)
                                                      └─ webhook ────> your agent's routine
agent ──HTTPS (tailscale funnel, public)────────────> 127.0.0.1:4311  only POST /mcp (plus GET /mcp/photo/… when photo links are on)
       get_r1_event / get_r1_photo / reply_to_r1 ──> /v1/events ──> the reply shows on the device
```

**Privacy boundary.** Original audio and video never leave this computer. There is one way out in the code,
`r1bridge/egress.py`: the webhook carries text and photo numbers and titles only, and every payload is checked
before it is sent. Photos reach the agent only one at a time through MCP (or, with photo links on, through the
short-lived link of that one call), as a re-encoded JPEG: turned upright from its EXIF orientation, long edge at
most 1600 px, with EXIF, GPS, comments and every other piece of metadata removed. The original file is never
sent. Audio and video go only to the local speech-to-text server, and reply text only to the local speech server.
Apart from the webhook, speech-to-text and text-to-speech, the only other outbound request is the optional
address allowlist (section 2, off by default), fetched from a fixed address with no data in it. The tests check
all of this.

What reaches your agent in live mode: the transcripts of recordings and clips, your questions (typed or spoken)
with the last 30 minutes of your conversation with that bot, the numbers and titles of photos, and whichever
photos the agent fetches. See "What your agent receives" in the top-level [README](../README.md).

Dependencies: the Python standard library plus Pillow (photos only), pinned by version and hash in
`requirements.txt` and installed with `--require-hashes` when the image is built. Spoken replies and clip crops
need ffmpeg: the `Dockerfile` builds a small ffmpeg and ffprobe from the ffmpeg.org source tarball (version and
SHA-256 pinned; about 14 MB, with x264, so GPL). The contract is [docs/protocol.md](../docs/protocol.md)
(section 6 is the agent side).

## Files

| Path | What |
|---|---|
| `bridge.py` | Entry point; `--doctor` checks everything, `--selftest` tests one round trip per bot |
| `r1bridge/` | The service (device API, MCP, storage, speech-to-text, webhook, pipeline) |
| `bots.example.json` | Example bot list (no secrets), one bot `agent`. Copy it to `bots.json` |
| `.env.example` | Every setting, with an explanation. Copy it to `.env` and fill it in |
| `requirements.txt` | Pillow's pinned version and hashes |
| `routines/example.md` | Example routine prompt for the agent |
| `tools/fake_r1.py` | Plays the part of the device for one end-to-end pass |
| `tools/grok-setup.sh` | macOS helper for one platform, a Grok bot ([docs/agents/grok-bot.md](../docs/agents/grok-bot.md)) |
| `tests/` | Unit and integration tests (local fake speech-to-text, fake webhook, MCP client) |
| `data/` | Default `R1_STATE_DIR` (git-ignored): `r1-bridge.sqlite3`, `media/YYYY/MM/DD/` (working copies), `crops/`, `speech/` (spoken reply cache), `mock-out/` |
| `library/` | Default `R1_LIBRARY_DIR` (git-ignored): your library; usually moved to a folder of your choice |

---

## 1. Start in mock mode

Mock mode writes webhook payloads to `data/mock-out/webhook/`. A fake bot replies through the same code as
`reply_to_r1`. MCP runs independently of webhook delivery: when enabled and reachable, a client with the MCP
token and an event ID can still read that event's transcript and photos.

For local-only use, keep `R1_MODE=mock` with an unsynced library. Leave `R1_MCP_TOKEN` empty to disable the MCP
listener, or keep the Docker host port on loopback without a proxy or tunnel to run MCP tests locally.
`--doctor` can warn about the empty MCP token in mock mode; this is expected when you disable MCP.
If earlier mock events must stay private, create a fresh local directory and point `R1_STATE_DIR` at it before
making MCP reachable by a remote agent. Reusing the same state directory keeps those events readable within
the MCP history window.

```bash
cd bridge
cp -n .env.example .env && chmod 600 .env
cp -n bots.example.json bots.json
python3 - <<'PY'
import os, re, secrets
s = open(".env").read()
for k in ("R1_DEVICE_TOKEN", "R1_MCP_TOKEN"):   # replaces the placeholders; the values are never printed
    s = re.sub(rf"(?m)^{k}=(change-me.*)?$", f"{k}={secrets.token_urlsafe(36)}", s)
s = re.sub(r"(?m)^BRIDGE_UID=.*$", f"BRIDGE_UID={os.getuid()}", s)
s = re.sub(r"(?m)^BRIDGE_GID=.*$", f"BRIDGE_GID={os.getgid()}", s)
open(".env", "w").write(s)
PY
```

Then check the rest of `.env`:

- `R1_DEVICE_TOKEN`: at least 32 random characters for the device app. If you enable MCP, use a separate
  random `R1_MCP_TOKEN` of at least 32 characters. The snippet above generates both for local testing.
  The bridge rejects placeholders, short tokens, and two identical tokens.
- `ASR_URL`: your speech-to-text server (see "Speech-to-text" below).
- `R1_TIMEZONE`, and the two folders `R1_STATE_DIR` / `R1_LIBRARY_DIR` (the defaults `./data` and `./library`
  are fine to start with; section 2).
- `R1_MODE=mock` stays as it is for now.

```bash
mkdir -p data library && chmod 700 data
docker compose build          # needs the internet: the pinned python:3.12-slim base and Pillow from PyPI
docker compose up -d
docker compose logs -f        # look for MODE=MOCK, MCP listening, bot agent ready=yes, ASR reachable
docker compose exec r1-bridge python bridge.py --doctor
python3 tools/fake_r1.py --env-file .env      # plays the device; needs ffmpeg, and macOS `say` or --audio
```

`fake_r1.py` makes a short spoken clip (macOS `say` plus ffmpeg, or a file you give with `--audio`), uploads a
photo first, then the recording in chunks (dropping one connection and resuming), and waits for the transcript,
the photo marker and the bot's reply. It reads the timed transcript, stores a photo and a short clip that are not
sent to the bot, checks the 422 and 409 answers for attachments, then asks a question with both attached and waits
for the answer (about 45 seconds, with a few 409s while the clip's key frames arrive). Last, with
`R1_MCP_TOKEN` known and `R1_MCP_IP_CHECK=off`, it acts as the agent over MCP: handshake, read the event, fetch the
photo and the attached pictures, and check that the device token does not open MCP. `--restart-cmd "docker
restart r1-bridge"` restarts the container part-way through. Every line `PASS` means it works. Its test items stay
in the database and the library.

Container hardening: read-only root file system, `cap_drop: ALL`, `no-new-privileges`, a non-root user, listening
on `127.0.0.1` only, no tokens, URLs or message text in the logs, and a health check.

The MCP port (4311) faces the internet, so it also: checks the token before reading the body; answers a missing
and a wrong token with exactly the same empty 401, with no version or reason (neither port sends a `Server`
header); takes at most 8 KB and 40 lines of headers and 64 KB of body, with `Content-Length` (no chunked bodies);
times out slow headers and bodies; keeps connections without a valid token in their own capped pool (the oldest
is dropped first) so they cannot crowd out the right token; and after more than 20 wrong tokens in a minute
answers each failure one second late. Requests with an `Origin` header get 403. With `R1_MCP_TOKEN` empty, 4311
does not listen at all.

### Speech-to-text

**Not included.** The bridge accepts only a server on this computer (inside the container, write
`host.docker.internal:<port>`). Any OpenAI-compatible transcription server works if it offers:

- `POST /v1/audio/transcriptions` (multipart): fields `file` (AAC or MP4), `response_format` (`verbose_json`;
  `json` after a refusal), and sometimes `language` and `allow_partial`. The answer is JSON with `text`, and
  ideally `words` or `segments` with times in seconds; those place the photo markers.
- `GET /health` answering JSON with `"status": "healthy"` (only the doctor uses it).

The bridge sends no `model` field. If your server needs one, add it in `_fields()` in `r1bridge/asr.py`.
`ASR_LANGUAGE` (empty = let the server detect) is passed on as `language`.

## 2. Folders and options

### Two folders: state and library

Both are set in `.env`, as paths on this computer (relative paths start at the folder of `docker-compose.yml`;
put a path with spaces or an apostrophe in double quotes, e.g. `R1_LIBRARY_DIR="/path/with spaces/r1-library"`).
Run `docker compose up -d` after a change.

| Setting | Default | What goes there |
|---|---|---|
| `R1_LIBRARY_DIR` | `./library` | **Your library**: original recordings, photos and clips with readable names, plus one Markdown record per day. May be a synced folder (Dropbox, iCloud Drive…); then that provider also holds a copy of every original |
| `R1_STATE_DIR` | `./data` | **The bridge's own working files**: the SQLite database, half-uploaded files, working copies. A normal local folder, **never a synced one** (sync tools can damage a database in use). It must exist before start-up |

The library looks like this:

```
2026/2026-12-17/
  2026-12-17.md               the day's record
  11-06-24_recording.aac
  11-08-16_photo.jpg
  15-20-03_video.mp4
  15-20-03_video-2.mp4        part 2 of the same clip, filmed after flipping the lens
  15-20-03_video_1x1.mp4      the version cropped to a square on the device ("Crops" below)
```

- Dates and times are those the device recorded, in `R1_TIMEZONE` (the time the bridge received the item when the
  device's time is missing or clearly wrong). Files of the same kind in the same second get `-2`, `-3`.
- Key frames and spoken questions are not copied on their own: the clip itself is there, and the question's text
  is in the day's record.
- The day's record lists, by time: recordings (length, transcript, photos taken while recording), photos, clips
  (transcript) and questions, with each of the bot's answers under the item it answers. Photos show inline;
  recordings and clips are relative links, so the whole library can be moved. The 8 characters at the end of each
  heading are the start of the event id; you can give them to the bot. The record is generated from the database
  and rewritten whole when that day changes: edits you make in it are overwritten.
- **The bridge only adds files to the library; it never deletes.** It writes a temporary name, syncs it to disk,
  checks the SHA-256, then renames it. What was copied once is not copied again, so you may rename, move or delete
  files in the library.
- Copying runs in the background. When the library is missing, full or not writable, the log has one warning per
  kind of problem and the bridge retries at growing intervals; uploads, transcription, delivery and replies carry
  on. `--doctor` describes the library's state.
- Stored-only photos and clips are copied and recorded like the rest, without an answer below them.
- A question with attachments lists them in the record as links to the files already in the library
  (`![photo 1](…)`, `clip 2: […](…)`); nothing is copied twice.

Moving the library: change `R1_LIBRARY_DIR` and `docker compose up -d`. What was copied before stays where it is;
move it yourself if you want. Moving the state folder: `docker compose stop`, move the whole folder, change
`R1_STATE_DIR`, `docker compose up -d`.

### Crops

In the device's album a photo or clip can be cropped to 1:1, 9:16 or 16:9. The device only records the crop box
and sends it (`PUT /v1/items/{id}/crop`); once the original is in the library, the bridge makes the cropped file
from it, next to the original, named with `_1x1`, `_9x16` or `_16x9`. A new box for the same ratio is saved as
`-2`, `-3`: **never overwritten, never deleted**. The day's record links the version the device shows now;
switching back to "original" on the device only removes that link. Photos are JPEG (quality 95, upright, capture
time kept); clips H.264 (CRF 18, sound copied as is). Crops run one at a time, at low priority, on two threads
(about 40 seconds for a 2-minute clip), and resume after a restart. When the original was moved or deleted from the
library, that crop is given up (`source_gone` in the database). Cropped files are not sent to the bot. When a
cropped photo or clip is attached to a question, `get_r1_photo` gives the bot a crop made on the fly from the
working copy (long edge at most 1600 px, no EXIF), not these files. Without a library or without ffmpeg in the
image, `features.crop` in `/v1/config` is false and the device keeps the box to itself.

### Local cleanup

Working copies in the state folder are deleted after `R1_LOCAL_KEEP_DAYS` (default 30) days, but only when all of
these hold: the item is finished (delivered to the bot or answered; a stored-only photo once stored, a clip once
transcribed), it was copied into the library, and that file is still there with the right size (checked from file
information only; a cloud-only file in a synced folder is not downloaded for this). Photos and clips attached to a
question count from the moment that question was sent, so the bot can still see them for that long. Key frames and
voice clips do not go into the library and are kept. `0` means never delete.

### How long the bot can read

`get_r1_event` / `get_r1_photo` read the working copies, and only events sent to a bot in the last
`R1_HISTORY_DAYS` (default 30) days. The library is never offered to the bot. `R1_LOCAL_KEEP_DAYS` (when not 0)
must be at least `R1_HISTORY_DAYS`, or the bridge refuses to start and says why. Both tools also accept the first 8
or more characters of an event id when exactly one event starts with them; `reply_to_r1` needs the full id.
Stored-only photos and clips have no event of their own, so the bot gets "not found"; once attached to a question
the bot can fetch that question's pictures by `n`, never the clip itself. The recording transcript for the device's
playback page goes only through `/v1/*` in the tailnet, never through MCP.

### Spoken replies (optional)

With headphones or a speaker on the device, the bot's replies can be read aloud. A speech server on this computer
turns the text into audio and the bridge converts it to AAC (mono, 24 kHz, 48 kbps) for the device. Set it in
`.env` and run `docker compose up -d`:

| Setting | Default | Meaning |
|---|---|---|
| `TTS_URL` | empty = off | The local speech server. Local addresses only (in the container `host.docker.internal:<port>`), like `ASR_URL` |
| `TTS_STYLE` | `openai` | The only style: any server with an OpenAI-style `POST /v1/audio/speech` that can answer WAV |
| `TTS_VOICE` | empty | Empty = `alloy` |

- The bridge sends JSON `model` (`tts-1`), `input`, `voice` and `response_format` (`wav`). If your server needs
  another model name, change `OPENAI_MODEL` in `r1bridge/tts.py`.
- A reply is synthesized the first time someone asks to hear it, and only once. One at a time, on its own thread:
  transcription, delivery and the bot never wait for it.
- How the bot writes is hinted by `reply_style` in the webhook: `voice` for a question asked by holding the button,
  `text` for the rest. The bot can change it with `style` on `reply_to_r1` (when the owner said "answer me by
  voice" or "text is fine"), and can add `speech` (at most 600 characters), a version meant to be heard.
- With `speech`, that is read; otherwise the reply text is: Markdown marks, links, 8-character ids and emoji
  removed, at most about 400 characters, cut at a sentence end, followed by "The rest is on the screen." (in
  Chinese when the reply contains Chinese characters). Wrong
  `speech` or `style` values never stop the text; the tool result has a `note`.
- Audio is cached in `R1_STATE_DIR/speech` (file names are hashes, not message ids); the oldest go after 7 days or
  above 200 MB. Never in the library, never sent to the bot.
- The log records message ids, lengths and timings, never the text.
- Speech server down: the device gets one 503 and says so once; the bridge does not retry the same reply for 20
  seconds. `--doctor` has one line for spoken replies: off, OK, or not reachable.

### Photo links (optional, `R1_MCP_PUBLIC_URL`, [protocol](../docs/protocol.md) 6.3)

Some agent platforms hand the agent only the text of a tool result; the image part never reaches it (a Grok bot is
one). With the public address of `/mcp` in `.env` (the same as in the agent's connector, e.g.
`https://<your-mac>.<your-tailnet>.ts.net:10000/mcp`), each `get_r1_photo` result gets two more lines: a
`download:` address and a sentence on how to use it. The agent downloads the same reduced JPEG with its own
computer.

**Know what this opens.** It adds a download path, `GET /mcp/photo/<link>.jpg`, under the public `/mcp`, that
needs **no token and no allowlisted address**: anyone who holds a link can download that JPEG, for 10 minutes and
up to 3 downloads (at most 10 started), and the copies they take are theirs to keep. At most 32 links live at a
time; they exist only in memory, a restart voids them all, and they never appear in the log. Every other request
there gets the same empty 404 as an unknown path, and does not count towards the wrong-token limit.

Default empty, which is off: then every answer on 4311 is as without the feature, apart from the version in
`serverInfo`. The address must start with lower-case `https://`, the host may hold only letters, digits, `.` and
`-` (or an IPv6 address in brackets), the port is 1 to 65535 and the path exactly `/mcp`; otherwise the bridge
refuses to start.

### Address allowlist (optional, `R1_MCP_IP_CHECK`)

**Off by default.** `R1_MCP_IP_CHECK=on` is an extra restriction on `POST /mcp`: only callers from the address
ranges Cursor publishes for its cloud agents (every range under `cloudAgents` and `gitEgressProxy` in
`https://cursor.com/docs/ips.json`) get through. It is **not** a Grok list, and it is not verified to cover the
addresses Grok Bot or any other agent calls from. If your agent gets 401 with the right token, turn it off. The MCP
token is the real protection either way. Photo links (above) are not covered by it.

With it on, the bridge fetches the list at start and every 24 hours (that one address only, HTTPS, no redirects,
at most 1 MB) and keeps a copy in `R1_STATE_DIR/allowlist-ips.json`, used when a fetch fails. A new list that is
empty or has a range wider than /16 is rejected whole. With no list at all, every caller is refused; the log and
`--doctor` say so. The caller's address is the one `X-Forwarded-For` value tailscaled sets on Funnel requests
(it overwrites what the caller sent); a missing, repeated or malformed value is refused. Address first, then token,
then body; a wrong address and a wrong token get the same 401. The right token from an unlisted address logs one
warning with the address (rate limited) and makes the list refresh early, at most once in 10 minutes. A direct
local call to `POST /mcp` (not through Funnel) is refused, so keep it off while you test MCP with `fake_r1.py`.

## 3. Reach it from the device (Tailscale serve, tailnet only)

The device API listens only on `127.0.0.1:4310`; the device reaches it over HTTPS inside your tailnet. (If 4310 is
taken, change `R1_HOST_PORT` in `.env` and the local port below.)

1. Look at this computer's serve setup first and keep what is there: `tailscale serve status`
2. Give the bridge its own HTTPS port:
   ```bash
   tailscale serve --bg --https=4310 http://127.0.0.1:4310
   ```
   The device's bridge address is then `https://<your-mac>.<your-tailnet>.ts.net:4310`.
3. Put that address and `R1_DEVICE_TOKEN` into the device app (or push a provisioning file with adb:
   [devices/rabbit-r1/app/README.md](../devices/rabbit-r1/app/README.md), "Provisioning over adb").
4. The app's settings page lists the bot `Agent`: it works.

`/v1/*` goes this way only. Never publish it with Funnel.

Before Tailscale issues HTTPS certificates, choose a neutral machine name: the full host name goes into public
Certificate Transparency logs. See "Before you publish your own fork" in [AGENTS.md](../AGENTS.md).

## 4. Connect an agent

Two links: a **webhook** the bridge calls for each event (outbound), and the **MCP connector** the agent calls to
read and reply (return path). The general checklist is [docs/agents/any-agent.md](../docs/agents/any-agent.md);
a worked example for one platform is [docs/agents/grok-bot.md](../docs/agents/grok-bot.md).

### Outbound: the webhook

1. On your agent platform, create a routine (or whatever it calls a prompt run per incoming webhook) triggered by a
   webhook. Use [routines/example.md](routines/example.md) as its prompt.
2. Put its URL and key into `.env`:
   - URL → `R1_BOT_AGENT_WEBHOOK_URL` (must be `https://`)
   - key → `R1_BOT_AGENT_WEBHOOK_KEY` (the bridge calls with `Authorization: Bearer <key>`)

While a bot's URL or key is missing, the device shows that bot as "not ready": everything is still uploaded,
stored and transcribed, and delivered once the values are set and the bridge restarted. Nothing needs redoing on
the device.

### Return path: MCP over Tailscale Funnel

Cloud agents call connectors from their own servers, which can reach only public addresses, so Tailscale Funnel
publishes **the one path `/mcp`**.

> ⚠️ **This puts one port of your computer on the internet. Do it yourself, knowingly; never let an automated
> flow do it for you.** Only `https://<your-mac>.<your-tailnet>.ts.net:10000/mcp` becomes public; `POST /mcp` takes
> only `R1_MCP_TOKEN` (the device token does not work there) and `/v1/*` is not reachable through it. With photo
> links on, `GET /mcp/photo/<link>.jpg` under it needs no token (section 2); with them off, that is a 404 like any
> unknown path.

1. Check that `R1_MCP_TOKEN` is set and the bridge was restarted with it (log line `MCP listening`):
   ```bash
   curl -s -o /dev/null -w '%{http_code}\n' -X POST http://127.0.0.1:4311/mcp   # 401
   ```
2. Look at what is there first: `tailscale serve status`, `tailscale funnel status`
3. Publish (your decision):
   ```bash
   tailscale funnel --bg --https=10000 --set-path=/mcp http://127.0.0.1:4311/mcp
   ```
   If Tailscale says this machine cannot use Funnel yet, enable it for the machine in the Tailscale admin console
   as prompted, then run it again.
4. Check from outside the tailnet (a phone on mobile data with Tailscale off, or any outside machine):
   ```bash
   tailscale funnel status          # only :10000 with /mcp added
   curl -s -o /dev/null -w '%{http_code}\n' -X POST https://<your-mac>.<your-tailnet>.ts.net:10000/mcp   # 401
   curl -s -o /dev/null -w '%{http_code}\n' https://<your-mac>.<your-tailnet>.ts.net:10000/v1/config     # 404
   ```
5. To close it again (any time; the bridge keeps working, the bot just cannot reply meanwhile):
   ```bash
   tailscale funnel --https=10000 --set-path=/mcp off
   ```
6. Add a custom MCP connector to your agent: address `https://<your-mac>.<your-tailnet>.ts.net:10000/mcp`
   (Streamable HTTP), header `Authorization: Bearer <R1_MCP_TOKEN>`. It should list three tools: `get_r1_event`,
   `get_r1_photo`, `reply_to_r1`. If the agent cannot see the images `get_r1_photo` returns, decide whether to turn
   on photo links (section 2). When the tools' parameters change in a new version, reconnect the connector so it
   reads the list again (the bridge sends no `listChanged`).
7. Switch to live and test:
   ```bash
   # .env: R1_MODE=live
   docker compose up -d
   docker compose exec r1-bridge python bridge.py --doctor     # every line [ OK ]
   docker compose exec r1-bridge python bridge.py --selftest   # outbound HTTP 200, return path received
   ```
   `--selftest` sends one `type: bridge_test` event and waits up to 180 seconds for `reply_to_r1` with `ok`. It
   reports the outbound half (webhook status and time) and the return half (round trip) separately, and says which
   one failed. That reply is not shown on the device and not written to the library.
8. Record a few words and take a photo on the device: the bot's reply appears there.

## 5. More bots

1. Give the other bot its own webhook routine (start from `routines/example.md`) and the same MCP connector (same
   address, same `R1_MCP_TOKEN`).
2. Add it to `bots.json` (names of environment variables only, never URLs or keys):
   ```json
   {"id": "work", "name": "Work", "webhook_url_env": "R1_BOT_WORK_WEBHOOK_URL", "webhook_key_env": "R1_BOT_WORK_WEBHOOK_KEY"}
   ```
   - `id`: lower-case letters, digits, `-`, `_`; the device chooses a bot by it.
   - To make it the default bot, move `"default": true` to it (exactly one).
3. Add `R1_BOT_WORK_WEBHOOK_URL=…` and `R1_BOT_WORK_WEBHOOK_KEY=…` to `.env`.
4. `docker compose up -d` (recreates the container to read the new variables), then `--doctor` and `--selftest`.
   The device's settings page shows the new bot.

An unknown `bot_id` from the device is stored as usual and given to the default bot.

**Bots on one bridge are not isolated from each other.** They all use the same `R1_MCP_TOKEN`, and event lookup
is not scoped per bot: a bot that holds a valid event id (or its first 8 characters) can read another bot's event,
its photos and the replies already sent, and can reply to it. If you need isolation between agents, run one bot
per bridge.

## 6. Troubleshooting

| Symptom | Where to look / what to do |
|---|---|
| The container does not start, log `refusing to start` | The next words say why: a token missing, too short, a placeholder, or the same as the other; `bots.json` invalid; `ASR_URL` not local; `R1_MCP_PUBLIC_URL` not `https://<host>[:port]/mcp` |
| `bind source path does not exist` | The `R1_STATE_DIR` folder must exist: `mkdir -p` it (or fix the path) |
| A mount error for `bots.json` | `cp bots.example.json bots.json` before `docker compose up` |
| The device says 401 | Its token differs from `R1_DEVICE_TOKEN`; after a change run `docker compose up -d` |
| The device cannot connect | On this computer `curl http://127.0.0.1:4310/healthz` should give `{"ok": true}`; then `tailscale serve status` |
| Stuck at "transcribing" | The speech-to-text server is busy with another long recording (it queues). Check its `/health`; the bridge keeps retrying and loses nothing |
| A bot shows "not ready" | `--doctor` lists the missing variable |
| `--selftest` outbound fails | 401/403 = wrong key; 404 = wrong URL; check on the agent platform that the routine is enabled, and its run history |
| Outbound works, return path fails | `R1_MCP_TOKEN` set? `tailscale funnel status`; the connector's address and token; is the routine prompt current? With `R1_MCP_IP_CHECK=on`, look for `not on the allowlist` in the log: the agent calls from an address the list does not have, so turn the allowlist off |
| The bot answers `not found` | Wrong `event_id`, or the event is older than `R1_HISTORY_DAYS`; only events sent to a bot can be read and answered; an 8-character prefix that matches several events is also `not found`, so give more characters |
| Nothing new in the library | `--doctor`'s library lines; `library` in the log. Usual causes: wrong `R1_LIBRARY_DIR` (quote paths with spaces or apostrophes), folder not writable, free space below `MIN_FREE_GB`. Once fixed it catches up without a restart |
| No play key on the device | `TTS_URL` empty, or no ffmpeg in the image (`--doctor`, spoken replies line). An old image needs `docker compose build` |
| Play key says reading aloud is unavailable | The speech server is off or overloaded: `--doctor`; `speech failed` in the log |
| Cropped files do not appear | The original must be in the library first; `crop` in the log. `source_gone` means the original was moved or deleted: save the crop again on the device |
| The bot did not answer a photo or clip from the home screen | By design when "send to bot" is off in the device settings: stored only. To show it to the bot, attach it to a question with "+" |
| A question with a clip stays "waiting for upload" | The clip and its key frames must all be there (409 `incomplete`), and at least `KEYFRAME_GRACE_S` (45 s) after the clip was stored. `message -> 409` in the log. After that it waits for the clip's transcript, at most 15 minutes |
| Disk full | Below `MIN_FREE_GB` new uploads are refused (the device retries later) and copying to the library pauses; working copies already in the library are removed after `R1_LOCAL_KEEP_DAYS`, which you can lower (not below `R1_HISTORY_DAYS`) |

```bash
docker compose logs --tail=200 r1-bridge
docker compose exec r1-bridge python bridge.py --doctor
docker compose restart r1-bridge      # safe at any time; uploads, transcription and deliveries resume
ls data/mock-out/webhook/              # mock mode: what would have gone to the bot (in R1_STATE_DIR)
```

Only one bridge can run per computer: the container name and ports are fixed. Run `bridge.py` inside the
container only with `--doctor` or `--selftest`; without them it starts a second bridge.

The log records ids, states and error kinds, never tokens, URLs or message text.

## 7. Tests

The standard way is inside the image (Python 3.12 with Pillow, no network):

```bash
docker build -t r1-bridge:local .
docker run --rm --read-only --tmpfs /tmp --network none -v "$PWD":/src:ro -w /src/tests r1-bridge:local python -m unittest discover
```

On the host, `cd tests && python3 -m unittest discover` works too; without Pillow the photo tests are skipped, and
without ffmpeg the tests that need it are skipped.

All tests use local fakes for speech-to-text, the speech server and the webhook, and never call a real service.
They cover, among others: resumed and repeated uploads, hash mismatches, short writes, a restart at every stage,
photos that arrive first, multi-part clips, bots becoming ready, webhook failure and recovery, the MCP handshake
(in a real client's order), unsupported protocol versions, the two tokens never opening each other's door, unknown,
undelivered and expired event ids, 8-character prefixes, duplicate replies, the reply limit, transcript paging,
EXIF removal and resizing, slow connections and wrong tokens that cannot crowd out the right one, the optional
allowlist (with a local fake list), the database migrations, and that original audio and video never leave the
computer; the library (names, day records, same-second names, never overwriting, catching up after it was
missing, read-only or full); local cleanup; spoken replies (text cleaning, `reply_style`, `speech` and `style`,
caching, a server that is down); crops (EXIF orientations 1/6/8, clips rotated 90 and -90); stored-only items and
attachments; timed transcripts in English, Chinese and mixed text; and photo links (off is byte-for-byte as
before, the link limits, the 404s, nothing in the logs).
