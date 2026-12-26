# Agent 0 (the R1 app)

Turns a Rabbit R1 flashed with LineageOS 21 (Android 14) and rooted with Magisk into a voice recorder, a camera and
a front end for chatting with your agent. The app talks only to the bridge on your Mac (`../../../bridge`); the
protocol is `../../../docs/protocol.md` (v1). How to flash the R1 is in `../../../docs/hardware/rabbit-r1.md`.

- Package `dev.r1reborn.agent0`, version 0.5.1 (versionCode 11); minSdk 33, targetSdk / compileSdk 34
- 0.5.1: system screenshots go into the album automatically, are uploaded to the Mac as stored-only photos, and can
  be attached with "+" in the chat; media volume in settings; "send" in the viewer shares photos and clips through
  Tailscale to your own phone or computer
- 0.5.0: photos and clips taken from the home page are stored on the Mac only, not sent to the bot, by default;
  "+" in the chat attaches photos and clips; the audio of a reply is fetched while the screen is off; recordings
  are in the album and can be played (1×/1.5×/2×, keeps playing with the screen off) with their transcript (tap a
  sentence to jump there)
- 0.4.0: recordings can be paused / continued / discarded, and are sent 10 seconds after stop; press the photo key
  twice for a selfie; the photo screen is full-screen 4:3 with 1:1 and 9:16 guides; clips are 3:4, 30 fps, 45 s by
  default (adjustable); non-destructive crop in the album; bot replies are read aloud when headphones or a speaker
  are connected, and voice replies show as voice messages
- 0.3.1: while recording the side key only turns the screen off and on, it no longer stops the recording; the
  selfie preview is mirrored; volume control while watching a clip
- The screen follows the R1: 480×640 px, 320 dpi (240×320 dp), no back key, every page has an exit on screen
- Side key = record / hold to talk; scroll wheel = move the selection or scroll

## Layout

| Path | What |
|---|---|
| `app/src/main/java/dev/r1reborn/agent0/core/` | Logic that does not depend on Android: protocol parsing, the chunked-upload state machine, clip segments and key-frame times, side-key gestures, rules. All unit tests are here |
| `…/data/` | Settings, the token (encrypted with Android Keystore), the local database, media files, provisioning import, album thumbnails (`Thumbs.kt`) |
| `…/net/` | HTTP client, upload thread, reply long-polling, network state |
| `…/hw/` | Side key (accessibility service + evdev read as root), the lens motor, audio recording, the camera |
| `…/rec/` | The recording foreground service, recovery after a crash, key frames, hold to talk |
| `…/ui/` | Pages: home, recording, photo / clip, status, chat, album, recording player, settings, setup. `Widgets.kt` holds the shared keys, lamps, lever, dial, tape reel and level bars; `AlbumViews.kt` the album grid, the viewer, attachment thumbnails and the player's progress bar |
| `app/src/main/res/values/`, `values-zh-rCN/` | English (default) and Chinese (Simplified) texts with the same keys; strings marked `translatable="false"` live only in `values/`. `res/font/` holds subset Hanken Grotesk and Bitcount Single (OFL, licences in `assets/fonts/`) |
| `magisk/` | Magisk module: side-key keylayout, battery and accessibility settings after boot, the double-tap-to-wake kernel module; `pack.sh` packs it |
| `tools/fake_bridge.py` | A fake bridge written from the protocol (standard library only), for emulator tests |
| `tools/provision.emulator.example.json` | Example provisioning file for the emulator and the fake bridge (placeholder token) |
| `NOTICE` | Open-source projects this app learned from, and their licences |

## Build

Needs JDK 17, the Android SDK (platform 34, build-tools 34.0.0) and Gradle 8.11.1 (the wrapper pins it). Put
`sdk.dir=<path to your Android SDK>` in `local.properties` (git-ignored), or set `ANDROID_HOME`.

Set `JAVA_HOME` to a JDK 17, for example `export JAVA_HOME=$(/usr/libexec/java_home -v 17)` on macOS, or the
`openjdk@17` that Homebrew installs.

```bash
cd devices/rabbit-r1/app
./gradlew assembleDebug          # or gradle assembleDebug
./gradlew testDebugUnitTest      # unit tests
./gradlew lintDebug              # lint
```

Output: `app/build/outputs/apk/debug/app-debug.apk`, signed with the debug key only.

## Install on the R1

**Ask before every install.** With the R1 on USB:

```bash
adb devices                              # note the R1's serial
adb -s <R1 serial> install -r -g app/build/outputs/apk/release/app-release.apk   # gradle assembleRelease first; the debug build carries fault injection and is for testing only
```

Then open Agent 0 on the R1. The first start opens the setup page; finish each line: microphone, camera,
notifications, the side-key accessibility service, no battery restrictions, root, the side-key module, side-key
reading with the screen off, default launcher, connection to the Mac.

`-g` grants every runtime permission at install, including "Photos and videos" (`READ_MEDIA_IMAGES`), and that one
permission switches on the screenshot import below. If you do not want system screenshots copied to your computer,
install without `-g` and leave the optional screenshot line of the setup page unticked, or revoke it afterwards:
`adb -s <R1 serial> shell pm revoke dev.r1reborn.agent0 android.permission.READ_MEDIA_IMAGES`.

## Privacy notes

- **Screenshots are copied to your computer.** Once "Photos and videos" is fully granted, every new system
  screenshot (`Pictures/Screenshots/`, `DCIM/Screenshots/`) is copied into the album and uploaded to the bridge as
  a stored-only photo (`to_bot:false`): it lands in your library folder, and it never goes to the agent unless you
  attach it to a question yourself. There is no separate on/off setting in the app; the permission is the switch
  (see "Install on the R1" above). This export leaves the behaviour unchanged.
- **The app's pages show over the lock screen.** Every page derives from `ui/BaseActivity.kt`, which calls
  `setShowWhenLocked(true)` and `setTurnScreenOn(true)`. That includes home, chat (with its history), the album
  and playback, settings and status. On the R1, which runs without a lock screen (the Magisk module turns the
  delayed lock off), this is what makes the side key instant. On a phone with a PIN or pattern it means anyone
  holding the device can read the chat history and open the album without unlocking it. Sharing to another app
  asks Android to dismiss the lock first (`data/ShareOut.kt`). The behaviour is unchanged in this export; if you
  run the app on a locked phone, remove those two calls or check what is exposed (see the checklist below).

## Provisioning over adb

To avoid typing the address and token on the R1's small screen, push a provisioning file. Start from
`tools/provision.emulator.example.json`, save your copy as `provision.json` (git-ignored) and fill it in:

```json
{
  "bridge_url": "https://your-mac.your-tailnet.ts.net:4310",
  "device_token": "<the same value as the bridge's R1_DEVICE_TOKEN>",
  "bot_id": "agent",
  "retention_days": 7,
  "video_wifi_only": false
}
```

```bash
adb -s <R1 serial> unroot
adb -s <R1 serial> push provision.json /sdcard/Android/data/dev.r1reborn.agent0/files/provision.json
```

Run `adb unroot` first: a file pushed as root has the wrong owner and SELinux label, and the app cannot read it.

The next time the home page comes back, the app reads it, shows "settings imported", and **deletes the file at
once** (valid or not). The token is kept encrypted with an AES-GCM key in Android Keystore; settings show only its
last few characters. Where Keystore is not available (some GSIs), the token falls back to the app's private folder,
and settings say so. Delete `provision.json` from your computer when you are done.

Plain HTTP is allowed only for `10.0.2.2`, `127.0.0.1` and `localhost` (emulator tests); on the R1 the address must
be Tailscale HTTPS.

## Magisk module (side key)

```bash
sh magisk/pack.sh      # makes magisk/out/r1-agent0-magisk-<version>.zip
```

Run `../flash/install-module.sh` (it first completes Magisk's own tool files), then reboot the R1. **Ask before
installing.** `magisk/module/r1_dt2w.ko` is built by `../flash/dt2w/build.sh`.

Magisk 31 no longer shows a root prompt: turn on Agent 0 by hand in the Magisk app → "Superuser", or its requests
are refused.

The module does four things:

1. `system/usr/keylayout/mtk-kpd.kl`: maps the side key (scancode 116) from POWER to `BUTTON_1 WAKE`, so the side
   key no longer locks the screen and wakes it when pressed with the screen off.
2. `service.sh`: after every boot, adds the app to the Doze allowlist, allows it to run in the background and turns
   on the side-key accessibility service; the result is written to `service.log` in the module folder.
3. `service.sh` (since v0.2.1): after every boot, sets `lock_screen_lock_after_timeout` to 0, app installed or not.
   Without a lock screen, LineageOS still runs a "delayed lock" 5 seconds after the screen times out, and the screen
   turns itself back on (SystemUI's `BOUNCER_DOZING`), again and again; a delay of 0 removes that step.
4. Removing the module turns the side key back into the power key.

Holding the side key for 8 seconds on the settings page (or while recording or filming) opens the system power
menu, so the R1 can still be switched off with the module installed; tap outside the menu to close it.

## Interface (0.2.0)

Light grey background, light keys, a small black screen and orange keys.

- **Wi-Fi** (0.2.1): the second line of settings shows whether Wi-Fi is connected; "choose network" opens the
  system's Wi-Fi list, for changing hotspots.
- **Language**: the lever on the first line of settings switches between Chinese (labelled in Chinese) and "english", at once,
  and is remembered. It is kept in the app's own settings (`Settings.language`) and applied before each page is
  created; when it was never chosen the interface is Chinese (`core/UiRules.kt`, `Language.fromTag`; the R1's
  system language is en-US, so the system language is not followed). Android's per-app language (`LocaleManager`)
  is not used: it takes effect asynchronously, and on the device the first start after install stayed in English.
  English labels are lower case. Notifications, recording titles and messages follow the current language;
  switching does not affect a recording in progress, only its notification. Crash recovery recognises the part
  number of a recording title in both languages ("recording (part 2)" and its Chinese form).
- **Fonts**: Latin text and digits use Hanken Grotesk (300/400/500), the digits on the small black screen
  Bitcount Single, both subset to the characters in use; Chinese uses the system's Noto Sans CJK and is not bundled.
- **Keys and controls**: a key's "thickness" is a 1.5 dp solid bottom edge; pressed, the face drops. The item the
  wheel selects lights its orange lamp. Levers and dials jump straight to their position, no animation. Choosing a
  bot is a group of keys on the chat page (tap the bot's name to open it, the wheel moves, Enter chooses, back
  closes).
- **Power**: nothing is redrawn when nothing changed. The home clock updates only when the minute changes, network
  state only when it changes; the recording page redraws only the level bars, at most 5 times a second, and the
  timer and reel step once a second; no timers once a page is left or the screen is off. At most 2 layers of
  overdraw. To check: `adb -s emulator-5554 shell dumpsys gfxinfo dev.r1reborn.agent0 reset`, wait 10 seconds, then
  read `Total frames rendered`: home, chat, settings, status, album and the viewer (photo, paused or unplayed clip)
  should be 0 when still.

## Album (0.3.0, volume 0.3.1)

- **Home**: an "album" key, as tall as "settings" (44 dp). Its lamp is orange when the wheel selects it; otherwise
  dark grey when there are photos, light grey when there are none. Wheel order follows the screen top to bottom:
  record, album, settings, photo, clip, chat.
- **Album page**: three columns of squares, newest first, not grouped by day. Only photos and clips (including
  ones taken while recording, and selfies); no key frames, voice messages or (before 0.5.0) recordings; only
  finished items whose file is still there and not deleted. A clip in several parts (one `group_id`) is one square
  and plays its parts in order. A clip square shows ▶ and the total length at the bottom left; a square not yet on
  the Mac has an unlit grey lamp at the top right; a file that cannot be opened is a grey square. The wheel moves
  the selection frame (2 dp orange) and keeps it on screen, Enter or a tap opens it, one press of the side key goes
  home.
- **Viewer**: black background, the photo scaled to the screen by its EXIF orientation. A small black bar at the top:
  back, time and "3/27", delete. Tap the picture to show / hide the bar; the wheel or a left / right swipe changes to
  the previous / next item (no animation, stops at the ends); while a clip plays, the wheel changes the volume
  instead (below). The side key or back returns to the album, on the same square.
- **Clips**: first the first frame and ▶; tap to play (with sound, `MediaPlayer` + `SurfaceView`), tap again to
  pause, back to the first frame at the end. Leaving the page, the screen going off or a recording starting stops
  and releases it. Clips do not play while recording ("recording, not playing now").
- **Volume** (0.3.1): the R1 has no volume keys, so a clip has a small black bar at the bottom: "−", a volume bar,
  "+", each with a 44 dp touch area. Tap or drag the bar to set the level; "−" and "+" move one step. About 12
  steps, reaching exactly 0 and the maximum (the R1's media volume is 0..25, in steps 0, 2, 4 … 25). While the clip
  is stopped (▶ showing) the bar stays; while it plays it shows for 2.5 seconds after playback starts and after each
  change, then hides. Not shown for photos and broken files. While playing, wheel up = louder, down = quieter, and
  the wheel does not change items; when stopped, the wheel changes items as usual; a swipe always does. It sets the
  media volume (`STREAM_MUSIC`) without the system volume panel. Touching the bar never pauses, toggles the top bar
  or swipes away. The 2.5 s timer is cancelled on pause, stop and leaving the page; there is no repeating timer.
  Rules: `ClipVolume` in `core/Album.kt`, with unit tests.
- **Delete**: deletes only the copy on the R1. "delete" turns into an orange "confirm delete"; a second tap within
  3 seconds deletes, a tap elsewhere or 3 seconds cancels. Items the Mac has not confirmed (`up_step` not DONE)
  cannot be deleted ("not on the Mac yet, cannot delete"); a clip in parts must have every part uploaded and is
  deleted as a whole. The database is checked again in the background before deleting. Thumbnail and file go
  together.
- **Photo / clip page**: a small key with the latest photo or clip sits at the top right of the viewfinder (hidden
  when the album is empty, and while taking a photo or filming); it opens the viewer. The same while recording.
- **Thumbnails**: made on a background thread the first time they are shown: 148 px square JPEGs in
  `cacheDir/thumbs/<item id>.jpg`, decoded at target size (`ImageDecoder`, EXIF-rotated); clips use their first
  frame. A file that cannot be opened leaves an empty thumbnail file as a marker and is not retried. About three
  screens are kept in an LruCache (RGB_565, sized in bytes); decodes not yet started are dropped during fast
  scrolling. The viewer keeps one screen-sized picture.

## Side key and wheel

| Action | Result |
|---|---|
| Not recording: press the side key with the screen off, on home or in another app | Start recording |
| Recording: press on the recording page, home or another app (screen on) | Screen off, recording goes on |
| Recording: press with the screen off | Only turns the screen on, recording goes on |
| Recording paused (0.4.0): press | Same: only screen off / on, neither continues nor stops |
| Photo / clip page: press | Shutter (photo, or start / stop a clip), also while recording |
| Chat, settings, status, setup or album page: press | Home |
| Viewer: press | Back to the album, on the square just viewed |
| Home, chat or status page: hold | Opens the chat and talks; release to send |
| Hold while recording or filming, or on the recording, settings or setup page | Ignored; 8 seconds opens the system power menu |
| Wheel | Home: select (Enter opens); album: move the frame (Enter opens); viewer: previous / next, while a clip plays volume (up louder, down quieter) (Enter plays / pauses a clip, on a photo shows / hides the bar); settings, setup and chat: scroll; photo / clip page: flip the lens |

**The side key does not stop a recording** (0.3.1): people press it to turn the screen off or on; before, one press
while recording stopped it. A recording ends only with "stop" on the recording page or "stop" in the notification.
The recording page's small black screen says the side key turns the screen off / on and does not stop; home says
"key: sleep" under the record key. A press with the screen off, or one that just turned it on (the screen-on
broadcast not yet received, or on for less than 0.6 s), counts as "pressed with the screen off": it only turns the
screen on and never off again. Rules: `RecordTap` and `PressContext` in `core/Rules.kt`, with unit tests.

The wheel and side key reach the accessibility service before the window; without the service the page handles them
itself (the first wheel turn may be used by the system to leave touch mode). With the screen off the side key is
read as root from `/dev/input` (the accessibility service gets no keys then).

## 0.4.0

Rules are in `core/` with unit tests: `Hold.kt` (grace, pause, confirm twice, double press), `Frame.kt` (framing,
guides, crop, clip length), `Speech.kt` (queueing and fetching speech), `Bluetooth.kt` (the Bluetooth page's list,
search, pairing and connecting).

- **Pause, continue, discard**: pausing stops sampling, releases the microphone and stops the timer; continuing
  appends to the same file (ADTS append; paused time does not count). Photos can be taken while paused, marked at
  the moment of the pause. After 30 minutes paused the recording stops, is saved, and you are told. "discard" turns
  into "tap again"; a second tap within 3 seconds deletes every file and photo of this recording; nothing is sent.
- **10-second grace**: nothing is uploaded before a recording ends; after "stop" the status page says "sending in
  10 s" with "discard" and "send now"; leaving the page or turning the screen off does not cancel it (a partial wake
  lock is held). Recordings stopped by an error, low space or the 6-hour limit, and recovered ones, are sent at once.
  How: an item carries `hold_until_ms` (`elapsedRealtime`) and `hold_group`; the upload thread takes only due items;
  every app process start clears all holds, so a kill, restart or upgrade never leaves anything stuck (killed during
  the grace, it is sent on the next start). The database only gains columns; 0.3.1 can still open it.
- **Press twice for a selfie**: one press of the photo key within 350 ms takes a rear photo, two take a selfie: the
  lens turns, takes the photo, turns back; the key says "turning to selfie…" / "turning back…" and takes no new
  press meanwhile.
- **Photo page**: the preview fills 480×640 (`FIT_CENTER`, the shape of the whole 4:3 sensor), the keys float over
  it; two sets of 1 px faint lines for 1:1 (80 px top and bottom) and 9:16 (60 px left and right), drawn once; a
  small line at the top is the size actually saved (photo `3:4 · 2448×3264`, clip `3:4 · 1080×1440`, from the
  resolution the camera really gives). Clips are 30 fps, about 5 Mbps; without 1440×1080 it falls back to 16:9 and
  the preview is letterboxed at its real ratio. The log has `camera sizes (VIDEO, 4:3): preview …, clip 1080x1440`
  and `clip file: 1440x1080, rotation 90, 30 fps`.
- **Clip length**: settings "clip length" 15 s, 30 s, 45 s (default), 1 min, 2 min, a tap moves to the next; the
  smaller of this and the Mac's `limits.video_max_ms` applies (with an older bridge still at 30 s, settings say the
  Mac limits it to 30 s). Space is checked for the chosen length before starting.
- **Crop**: viewer "crop" → original, 1:1, 9:16, 16:9; the frame is always as large as possible, drag or wheel to
  move it, "save" / "cancel"; clips use their first frame. The file is not touched: the R1 keeps only the frame and
  the viewer blacks out what is outside and shows the ratio. Once the item is uploaded the app sends
  `PUT /v1/items/{id}/crop` (once per part of a clip) and the Mac makes the cropped file; offline it is kept, and
  retried 60 seconds after a failure; without `features.crop` on the bridge it is only kept. Coordinates are
  fractions of the upright picture (origin top left), also for clips with a rotation flag and selfies.
- **Replies read aloud** (`features.speech`): every bot reply in the chat has ▶, so do replies on the status page;
  voice replies (message event `style` `voice`) show as voice messages: ▶ first, the text below. After a tap a still
  "…" shows (the Mac is still making it), then ■ while it plays. With Bluetooth / wired headphones or a speaker
  connected, new replies of either kind are read in order automatically (also with the screen off), only those that
  arrived within 5 minutes; nothing is read while recording, filming or holding to talk, and what is playing stops
  at once; afterwards the latest 3 that arrived meanwhile are read. Audio comes over the app's own authenticated
  connection, cached in `cacheDir/speech`, at most 20 MB. A 503 from the Mac is reported once and not asked for
  again automatically. Settings have a "Bluetooth" line (the device name; opens the app's own Bluetooth page) and
  "read replies aloud with headphones".
- **Bluetooth page** (`ui/BluetoothActivity.kt`, rules in `core/Bluetooth.kt`): on the R1 the system Bluetooth
  settings' large title and navigation keys cover "pair new device" and the list, so the app has its own page. It
  needs the "Nearby devices" permission (`BLUETOOTH_SCAN` with `neverForLocation`, `BLUETOOTH_CONNECT`); when
  refused, a line and an "allow" key (granted directly as root once the system stops asking; without root it opens
  the app info page); with Bluetooth off, "turn on Bluetooth". Entering the page searches once (about 12 seconds);
  leaving the page and pairing cancel it. Paired devices first (a connected one has a lit orange lamp), then found
  ones; only named devices, audio devices first, by signal. Tap a found device to pair; after pairing it waits 6
  seconds for the headphones to connect themselves, otherwise calls the hidden `BluetoothA2dp.connect` once by
  reflection, logging only on failure; if still not connected within 10 seconds, or the call is not available, the
  line suggests putting the headphones back in their case and taking them out again. "System Bluetooth settings" at
  the bottom is a fallback. Device names and addresses are never logged.

## 0.5.0

The interface is in `../../../docs/protocol.md` (3.1 `to_bot`, 3.6 transcripts, section 4 attachments). Rules are
in `core/` with unit tests (`V5RulesTest`): `Shots.kt` (send a shot or not, the status page steps), `Attach.kt`
(what can be attached, choosing, when a waiting message may go), `Speech.kt` (preparing speech with the screen
off), `Player.kt` (seeking and speed, who holds the audio, splitting and following the transcript), `RecordTap` in
`Rules.kt` (the side key only turns the screen off while playing).

- **Stored only**: photos and clips taken from home are registered with `"to_bot": false` (every part of a clip
  and its key frames too); the status page shows only "on the R1" and "stored on the Mac" (a clip has one more step,
  "transcribed"), with "Kept, not sent. To show it to the bot, tap “+” in the chat." below, and waits for no reply.
  Photos taken while recording go with the recording as before. The setting "send shots to the bot" (off by
  default) brings back 0.4.0's behaviour; it is decided at the moment of the shot and kept in the item's `to_bot`
  column. Without `features.store_only` on the bridge the switch is hidden and every shot is sent.
- **Attaching photos and clips**: at the bottom of the chat, "+", tap to talk, keyboard. "+" opens a picker (photos
  and clips still on the R1 in the album, without recordings or photos taken while recording; any bot's), a tap
  selects (a number appears at the top left) or deselects, the wheel moves, at most 4, "attach N" / "cancel" (back
  and the side key also cancel). Chosen items sit in a strip above the input row; a tap removes one; "send" at the
  right sends the pictures alone. A spoken or typed message takes them along, and the strip clears once it is sent;
  leaving the chat keeps it, restarting the app clears it; items deleted or cleaned up drop out by themselves. A
  clip in parts is named by its first part. The message waits in the R1's outbox (`WAIT_ITEM`) until the voice and
  every attachment (every part and key frame of a clip) is on the Mac and any crop frame has been sent; on 409
  `incomplete` from the bridge the same message is sent again after `Retry-After` (without it, with backoff up to
  once every 30 seconds, never giving up); 422 `bad_attachment` shows "not sent". Meanwhile the bubble says
  "waiting for upload". Small pictures of the attachments sit above the bubble (clips with ▶), from the R1's own
  list (typed and picture-only messages have no `role:"me"` event).
- **Speech prepared with the screen off**: when a bot reply arrives with the screen off, the screen is still off 3
  seconds later, the reply will not be read automatically (no headphones, or the switch is off), the Mac can read
  aloud and the reply is at most 5 minutes old, its audio is fetched into the cache on a separate thread, silently
  and without marking it read. At most the latest 3 are queued; each holds a wake lock for at most 60 seconds,
  released when done; failures are not reported or retried. A reply whose audio is already on the R1 has an orange
  play key, the others the usual colour (voice replies too).
- **Recordings in the album**: recordings still on the R1 are listed by time with photos and clips; the square
  shows a microphone, date, time and length; a recording in parts (part 2 and so on) is one entry. Swiping in the
  viewer skips recordings. Opening one shows the player (`ui/PlayerActivity.kt`; the audio is in
  `rec/TapePlayer.kt` and belongs to the app, not the page): play / pause, a progress bar (tap or drag), played and
  total time, the wheel jumps 10 seconds back or forward, speed 1× → 1.5× → 2× (pitch kept, remembered), volume as
  for clips. It keeps playing with the screen off; while playing the side key only turns the screen off and on
  (`RecordTap`). Starting a recording, a clip or hold-to-talk pauses it; replies that arrive while it plays are read
  after it stops; tapping a reply's ▶ pauses the recording first. Leaving the player with the screen on stops it.
  Deleting works as for photos: only once the Mac has it.
- **Transcripts** (`features.transcript`): below the player, one sentence per line, 13.5sp, filling the rest of the
  page, scrollable. Fetched from the Mac on opening (`GET /v1/items/{id}/transcript`, on a separate thread) and
  kept in the item's `transcript_json` column, so it can be read offline later; cleared together with the local
  file. A recording in parts fetches each part and joins them by their lengths. The sentence being played is lit
  (an orange line at its left), and only those two lines are redrawn when it changes; if that sentence is off
  screen the list jumps there (no scrolling); after a finger drag it does not follow for 5 seconds. Tap a sentence to
  play from there. With `timed:false` only the text shows, nothing is lit and taps do not jump. Not yet on the Mac,
  or a 202 from the Mac: "the mac is still transcribing", fetched again when the `transcribed` event arrives; no
  text: "no transcript"; the Mac unreachable and nothing kept: "connect to the mac to see the transcript", fetched
  once connected. The log records only the number of sentences, never the text.

## 0.5.1

- **Screenshots into the album**: system screenshots (`Pictures/Screenshots/`, `DCIM/Screenshots/`, PNG or JPEG,
  finished) are decoded and saved as JPEG (quality 95, long edge decoded to at most 2048 px) into the app's own
  photo folder and registered like a stored-only photo from home (`to_bot:false`, title "screenshot", time = when
  the screenshot was taken); the upload thread sends them to the Mac after recordings and clips (the priority is
  written in the same transaction; camera photos are unchanged). After that they can be viewed, cropped, deleted,
  attached and sent like photos. The original is read only: never changed, moved or deleted; no other folder is read.
- **When they are imported**: one round at a time on the importer's own thread (background priority,
  `data/ScreenshotImport.kt`). Places that read the album list (`App.albumEntries()`: opening the album, "+" in the
  chat) and home coming to the front only request a round and return at once; a change notification is sent only
  when at least one picture was imported (the album and the home lamp follow; a round that stops on an error still
  notifies for what it saved), and nothing otherwise. If MediaStore's generation is the same as when the last round
  finished, nothing is even queried. At most 30 per round, newest first; if there are more, another round follows
  at once. Space is checked before each picture; below the photo minimum (64 MB) the round stops.
- **Each screenshot is imported once**: the source is recognised only by values of the file itself (volume,
  lower-case `RELATIVE_PATH`, `DISPLAY_NAME`, size, `DATE_MODIFIED`; not `_ID` or `DATE_ADDED`, so a re-indexed
  media store still finds it), plus the SHA-256 of the original bytes, both in the table `shot_imports` (a table
  made by an early 0.5.1 gains the `sha256` column; sources an early build recorded by `_ID` are recorded under the
  new key as they are the first time they are seen). The same picture renamed or moved to another screenshot folder
  is recognised by its SHA-256, only recorded, not decoded again. Deleted from the album, it is not imported again.
  Over 20 MB, wider or taller than 4096 px, or not decodable: recorded as skipped, not tried again (the log says
  why). A file that is gone (just moved, say) records nothing, neither source nor SHA-256, and the next one is
  tried; it is imported in its new place. Other failures (memory, I/O, the database) are not recorded and not
  retried for 10 minutes in this process. Registration only inserts (an existing id is an error, nothing is
  overwritten), and a file is never moved over one of the same name in the photo folder. The log has no paths or
  item ids.
- **Failures half way**: the copy is first written into a `.part` folder and synced; before it is moved into the
  photo folder a "pending" row (`shot_pending`, the item id only) is committed on its own; moving the file,
  registering the item, recording the source and removing the pending row happen in one transaction. On a failure
  or a kill, the next round (or the next start) looks at the pending rows: if the item exists only the row goes;
  if not, only the file named exactly "<that id>.jpg" in the photo folder is deleted. Nothing is deleted by name
  pattern or by time; the `.part` folder is emptied at process start.
- It needs the "Photos and videos" permission (`READ_MEDIA_IMAGES`; `adb install -g` grants it). The setup page has
  one more, optional line for screenshots that does not block finishing; after two refusals, when Android no longer
  asks, its key opens the app's page in system settings. Without the permission, or without `features.store_only`
  on the bridge (screenshots cannot be sent to the bot on their own), nothing happens and the album is as before.
  Rules: `core/Screenshots.kt` (`ScreenshotsTest`).
- **Volume in settings**: below "read replies aloud with headphones", a "volume" line naming where sound goes now
  ("headphones or speaker" or "built-in speaker"; Android keeps one level per output), and a row `−`, a 12-step bar,
  `+`, as on the player: a key moves one step, tapping the bar jumps to the nearest step. It sets the media volume
  (`STREAM_MUSIC`: speech, the player and clips all use it), with no setting of its own. Changes made elsewhere (the
  player, plugging headphones in or out) are picked up when the page comes back and by a once-a-second check,
  redrawn only when changed. Each change plays a short tone of about 120 ms (media volume; one `ToneGenerator`
  only while the page is in front, released when leaving, silent if it cannot be made); no tone at volume 0, while
  the microphone is in use (recording, filming, hold to talk) or while sound is playing. Rules: `core/VolumeRow.kt`
  (`VolumeRowTest`).
- **"send" in the viewer**: photos and clips (when every part is still on the R1) get a "send" key on the small black
  bar (recordings do not). "← back" and three keys do not fit there, so back is just "←" (screen readers say "back"),
  and the date shrinks when it does not fit; while confirming a delete, crop and send step aside. A tap checks the
  file again on a separate thread, then opens Tailscale's share screen (`com.tailscale.ipn`, that package only, no
  hard-coded screen; when it is not installed or will not open, the system share chooser; when neither opens, a
  message, never a crash), `ACTION_SEND` for one file, `ACTION_SEND_MULTIPLE` for a clip's parts in order. When the
  screen is locked (the app's pages show over the lock screen), the system is asked to dismiss the lock first so the
  share screen is not hidden.
  - Received names are the time taken (local time zone): `R1-20261221-111005.jpg`, clips `.mp4`, parts 2 and 3 get
    `-2`, `-3`.
  - Original or cropped is decided at the tap by the crop stored in the database (read on `app.io`, where a crop
    just saved has already been written), not by the page's list. A cropped photo is sent cropped: on a separate
    thread, with the album's own rules (orientation, `CropGeometry`), decoded to at most 2048 px on the long edge and
    8 megapixels, saved as JPEG (quality 95) in the cache's `share/` folder under a name made of the item id and the
    crop's tag; the folder is emptied on the next send, and once per process before its first use (app start or
    provider, whichever comes first, under one lock); after a process restart it is made again when read. Clips
    are sent as they are; with a crop the app says clips are sent uncropped.
  - Files come from `data/ShareProvider.kt`: not exported, read permission for just that URI given to the receiving
    app (`FLAG_GRANT_READ_URI_PERMISSION`). URIs hold only the item id (`/item/<id>`, `/crop/<id>/<tag>`, the tag
    being the first 12 characters of the SHA-256 of the stored crop JSON; malformed ones are refused); the database
    is asked each time, only photos and clips that still exist are served, and only the version that should be sent
    now: a cropped photo is not served as `/item/<id>` (the original), and after the crop changes an old tag's
    `/crop/…` is not served either (an app holding an old grant cannot read the new, larger picture); clips are
    served as they are. Only files at the canonical path in the app's photo and clip folders (crops in `share/`,
    named from id and tag) are opened, read only (other modes are refused: nothing can be added, changed or
    deleted); it answers `DISPLAY_NAME` and `SIZE` (under the same lock as reading the file), and a caller without
    a grant does not even get the type (`getTypeAnonymous`). No in-memory table, so it works after a process
    restart. Sending never changes or deletes an item and never writes the database. Rules: `core/Share.kt`
    (`ShareTest`).
- **Stored-only items need a bridge that knows them**: `to_bot:false` items (stored-only photos, clips and their
  key frames, screenshots) are uploaded only when the bridge's config has `features.store_only`; without it (an older
  bridge, or no config yet) the upload thread skips them when choosing the next item, without blocking the others
  or spinning on them; once the config shows the feature, it carries on by itself (getting such a config wakes the
  upload thread). Rule: `ShotRoute.mayUpload` (`V5RulesTest`).

## Interrupted recordings, space and length

- **Microphone interrupted**: an error in the recording thread (a stuck encoder, a codec error, repeated read
  failures) tells the recording service at once; a watchdog also counts 5 seconds without new audio data while
  recording as an interruption. The part recorded so far is finished, saved and queued for upload, and a new file
  starts at once (also with the screen off; Android 14 allows this for a foreground microphone service). The new
  file's title is "recording (part 2)", "recording (part 3)" … (also in Chinese); photos taken afterwards
  belong to the new file, with times in the new file. The recording page's small black screen shows that part 2 has
  started. A single read failure does not add up: one successful read resets the count.
- **Three failed restarts in a row** (the microphone does not open, or fails again within 10 seconds) stop the
  recording, and then: vibration, a tone, a high-priority notification that the recording was interrupted at 23:10
  and the part before was saved, and the status page of the saved part opens. It never stops silently.
- **Storage**: below 200 MB free, recording and clips do not start; below 64 MB, photos and voice messages do not,
  each with a message saying how much is left. While recording, space is checked every 10 seconds; below 64 MB the
  recording stops and is saved, with the same vibration, tone and notification. Settings show free space under the
  app's own usage.
- **Retention and clean-up**: once the Mac confirms an item (`up_step` = DONE), recordings, clips, key frames and
  voice messages stay on the R1 for "days to keep" (default 7) and are then deleted. Photos are no longer deleted by
  age: only when free space drops below 2 GB (`SpaceRule.KEEP_PHOTOS_FREE`, more than the 200 MB a recording needs)
  are photos deleted, oldest first, among those on the Mac and older than the retention days, until space is above
  2 GB again. Nothing that is not on the Mac is ever deleted. The upload thread's scheduled clean-up and "clean up" in
  settings use the same rule (`Retention.plan` in `core/Upload.kt`).
- **Six hours at most**: after 6 hours a recording stops, is saved, and you are told (the wake lock is only taken
  for 6 hours 10 minutes).
- **Voice messages**: if the microphone fails while talking, what was recorded is sent as usual when it is longer
  than 0.6 s, with a message saying only the first part was sent; otherwise a message says nothing was recorded.
- Finishing trusts the file on disk: any file with complete audio frames is kept; no item with sound is deleted, and
  no file is left without an item.

## Lens

The lens sits on a motorised arm, driven through `/sys/devices/platform/step_motor_ms35774/orientation`: 0 faces
you, 90 is folded away, 180 faces out; writing needs root. The app runs the motor once round after boot to calibrate,
and folds the lens away after using the camera; facing you, the picture and photos get an extra 180° rotation.
Facing you, the photo and clip previews are also mirrored (0.3.1), like a mirror; saved photos, clips and key frames
are not mirrored, so text in them reads normally. Viewfinder corners, the centre cross and the small key at the top
right do not flip. Rules: `LensRotation` in `hw/CameraBackend.kt`. Only the back camera is requested; a failed first
open or a dropped stream reopens it automatically.

Only devices that are not an R1 (the emulator: no `mtk-kpd` key device and no motor node) use a simulated motor;
settings then say "simulated". On the R1, when root is refused or the node cannot be written, moving the lens
fails: no photo, clip or photo while recording is taken (it would show the inside of the case); a message says the
lens did not turn and asks to check root, and the lens is folded away once more. If flipping fails during a clip,
what was filmed is saved.

## Emulator tests

AVD: `r1-test`, android-34 default arm64-v8a, 480×640, 320 dpi, 2 GB RAM, back camera emulated, no front camera.

```bash
emulator -avd r1-test -no-window -no-audio -no-snapshot -no-boot-anim -gpu swiftshader_indirect
```

- **`-no-audio` is required**: on a Mac, CoreAudio input makes the emulator hang and crash when the microphone opens.
  The price: everything recorded is silent.
- Fake bridge (on the Mac): copy `tools/provision.emulator.example.json` to `tools/provision.emulator.json`
  (git-ignored), put a test token of your own in it, then
  `python3 -I tools/fake_bridge.py --port 4311 --token <that token> --data /tmp/fake-bridge --max-chunk 262144`
  and `adb -s emulator-5554 push tools/provision.emulator.json /sdcard/Android/data/dev.r1reborn.agent0/files/provision.json`.
  If port 4311 is taken (say, a real bridge runs on this Mac), start the fake bridge on another port and push a copy
  of the provisioning file with that port; never let the emulator reach a real bridge.
  It walks each item through received → transcribed → forwarded → replied and answers as the bot.
- Fault injection (listens on 127.0.0.1 only): `curl -X POST -d '{"delay_put_s":3}' http://127.0.0.1:4311/_test/faults`,
  also `drop_puts`, `offline`, `reject_auth`; 0.4.0 added `features` (false = an older bridge), `video_max_ms`,
  `speech_working` (answers 202 a few times first), `speech_unavailable` (503), `reply_style`;
  `POST /_test/reply` makes the bot say something now (optionally with `style`); `GET /_test/state` shows what
  arrived, including `crops`. Reading aloud needs `--speech-file` with an AAC .m4a; `--old` acts as a bridge before
  0.4.0. 0.5.0 added `store_only`, `attach`, `transcript` (false = without that feature; `--v4` turns all three off),
  `transcript_mode` (`timed`, `untimed`, `empty`, `hold` keeps answering 202), `transcript_lang` (`en`, the default,
  or `zh`: made-up sentences) and `keyframe_grace_s` (how long after a clip's last part is stored a message with it
  gets 409, default 45).
- No network: `adb -s emulator-5554 shell svc wifi disable; svc data disable`; `enable` to restore.
- Side key: F12 on the emulator. One press: `adb shell input keyevent KEYCODE_F12`; hold N ms:
  `adb shell input keycombination -t N KEYCODE_F12 KEYCODE_F11`. An injected F12 goes only to the window in front:
  with another app in front, or with the screen off, the app does not get it. To use the real accessibility path,
  create an external keyboard with the emulator's `uinput` and send scancode 88 (F12); it is mapped by
  `Generic.kl`, and an external keyboard's keys also wake the screen. The emulator has no root `/dev/input` path,
  so "pressed with the screen off" can only be simulated with `input keyevent KEYCODE_WAKEUP KEYCODE_F12` (screen on,
  then press at once).
- Wheel: `adb shell input keyevent KEYCODE_DPAD_DOWN` **does not go through the accessibility service** (injected
  events bypass the input filter); to test the real path, send kernel events to the emulator keyboard as root:
  `adb shell "sendevent /dev/input/event12 1 108 1; sendevent /dev/input/event12 0 0 0; sendevent /dev/input/event12 1 108 0; sendevent /dev/input/event12 0 0 0"`
  (108 = down, 103 = up; the device number is the one `getevent -lp` lists for `qwerty2`).
- The bridge in `../../../bridge` also works in mock mode (127.0.0.1:4310, `http://10.0.2.2:4310` from the
  emulator); see its README.
- **In-app fault injection (debug builds only; release builds have neither this code nor the receiver)**:
  `adb -s emulator-5554 shell am broadcast -n dev.r1reborn.agent0/.DebugFaultReceiver --es fault <name> [--ei count N] [--el ms N]`.
  `mic_die` throws on the next microphone read; `mic_stall` stops microphone data (triggers the 5-second watchdog);
  `mic_open_fail --ei count 3` the next 3 microphone opens fail; `mic_hiccup --ei count N` N read failures;
  `lens_fail --ei count N` the next N lens moves fail; `max_ms --el ms 60000` sets the longest recording to 1 minute;
  `pause_ms --el ms 5000` sets the pause limit to 5 seconds; `headset --ei count 1` pretends headphones are
  connected (the emulator has none; for testing automatic reading); `bt --es scene search|paired|off|none` makes
  the next Bluetooth page use made-up devices (`search` finds a few that can be paired, those starting with
  "Headphones" connect themselves, the others show the hint; `paired` one connected, one paired; `scene real` goes
  back to the real ones); `clear` restores everything. The emulator has a virtual Bluetooth of its own, so the
  permission prompt, search start and end, turning Bluetooth off and "turn on Bluetooth" can be tried for real.
  `share_probe --es id <item id> [--es old <tag>]` (0.5.1) asks the send provider from inside the app: the type,
  name and size of `/item/<id>` and of `/crop/<id>/<tag>` with the current crop tag (the tag is logged), whether
  each can be read, the old tag too when `old` is given, and whether writes, inserts, updates, deletes and
  malformed paths are all refused; results go to the log (the provider is not exported, so adb cannot ask it
  itself, and `content read` is refused). Needs the DUMP permission, which only adb shell has. The code is in
  `app/src/debug/`.
- Low space: `adb -s emulator-5554 root`, then `adb -s emulator-5554 shell fallocate -l <bytes> /data/local/tmp/fill.bin`
  to use up space; `rm` it afterwards.

What the emulator proves: pages and gestures, recording (continuing with the screen off), photos while recording,
30-second clips and lens flips in parts, key frames, recovery after the process is killed, resumed uploads after a
network loss, video on Wi-Fi only, unread notices, clean-up; with the injections above also: recording continuing
after a microphone interruption, the notice after 3 failed restarts, low-space refusal and stop, the 6-hour limit
(shortened), no photo when the lens fails; 0.4.0's pause / continue / discard, the 10-second grace (screen off and
killed included), the pause limit (shortened), press twice for a selfie (simulated motor), viewfinder and saved
photo / clip edges matching, the crop display and what is sent to the bridge, offline then online, the reading
queue (pretend headphones); 0.5.0's stored-only shots and the switch, choosing and sending attachments (including
409 resent after `Retry-After`, and a spoken question with attachments), speech prepared with the screen off and
the orange key, playing recordings (screen off, the side key does not start a recording, replies wait while
playing), every transcript state, new features hidden with an older bridge. The emulator has no 1440×1080, so clips
fall back to 1024×768; real sizes, sound and Bluetooth are in the checklist below.

## Hardware checklist (on a real R1)

| Item | What to do on the R1 | Passes when |
|---|---|---|
| Long recording | Start recording with the side key, press the side key again to turn the screen off, wait 10 minutes, press the side key to turn the screen on, then tap "stop" on screen | The status page shows about 10:00; the file on the Mac plays to the end; the system did not kill it meanwhile (if it did, reopening recovers what was recorded) |
| Photo while recording | Tap "photo" while recording; the lens comes out, takes the photo, folds back | The recording is not interrupted; the transcript on the status page has "photo n @ time", at the right time |
| Clips | Set clip length to 2 minutes in settings (the bridge allows 120 seconds), film 5 full clips in a row | All 5 complete; the camera page says "3:4 · 1080×1440"; the log has `camera sizes (VIDEO, 4:3) … clip 1080x1440` and `clip file: 1440x1080, rotation 90, 30 fps`; the audio in the files is AAC; the device does not get noticeably hot |
| Photo and guides | Take a rear photo of something with straight lines | The photo page says "3:4 · 2448×3264"; the saved photo's edges match the preview's (log `photo 2448x3264`) |
| Pause and discard | Pause while recording, screen off for 1 minute, screen on, continue, stop; record again and tap "discard" twice | The length excludes the pause; the Mac has one file that plays to the end; the discarded one is not on the Mac |
| Press twice for a selfie | Press "photo" twice quickly while recording | The lens turns to you, takes one photo, turns back; the recording goes on; the transcript marks the photo at the moment of the press |
| Reading aloud | Pair Bluetooth headphones in settings → Bluetooth → choose the device, record something, wait for the bot's reply; then hold the side key to ask a question | The reply is read through the headphones automatically; the reply to the question is a voice message; with the headphones unplugged new replies are silent, and ▶ plays through the speaker |
| Crop | Crop a photo and a clip to 1:1 in the album | On the R1 the outside is black and marked "1:1"; the Mac gains cropped files, originals unchanged |
| Stored only and attachments (0.5.0) | Take a photo and a clip from home; in the chat, tap "+", attach both, ask a question | The status page says "stored on the Mac" and nothing happens on the bot's side; the question first says "waiting for upload", goes within about 45 seconds, and the bot's answer mentions the pictures |
| Speech with the screen off (0.5.0) | Without headphones, ask a question and turn the screen off at once, turn it on a while later | No sound with the screen off; the reply's play key is orange and plays at once |
| Playing recordings (0.5.0) | Open a 10-minute recording in the album, play at 2×, screen off for 1 minute, one press of the side key | It keeps playing with the screen off; the side key only turns the screen on and does not start a recording; the transcript lights the sentence being played |
| Lens flip | Settings → lens test: out, self, folded, calibrate; reboot once | All three positions reached; selfie orientation correct; one automatic calibration after the reboot |
| Side key and wheel | Install the Magisk module and reboot; press the side key with the screen off; press it a few times while recording | The screen turns on and recording starts; while recording a press turns the screen off, another only turns it on, and the recording never stops; hold to talk works; holding 8 s opens the power menu; the wheel responds on the first turn |
| Interrupted recording notice | Record 30 minutes with the screen off, unplug and plug headphones once and take a phone call meanwhile | The recording goes on (if the microphone was taken, "recording (part 2)" appears); if it finally stops, there is vibration, a tone and a high-priority notification |
| Lens failure | Refuse this app's root in Magisk and open the camera | No photo; a message says the lens did not turn; after root is restored, one flip and photos work again |
| Hotspot | Turn off the phone hotspot while a long recording uploads, turn it on again later | The status page says it waits for the hotspot; when it is back the upload resumes where it stopped, and the file's sha256 on the Mac matches |
| Battery | From full, record 1 hour, and film 5 clips | Note the battery percentage per hour of recording and per clip |
| Lock screen (only on a device with a PIN or pattern) | Set a screen lock, lock the device, then press the side key and open the chat, the album and a recording's playback from there | Write down which pages open without the PIN and what they show (chat history, album, playback). With the code unchanged they all open over the lock screen; decide whether that is acceptable for that device |
| Screenshot import | With "Photos and videos" granted, take a system screenshot; then revoke the permission and take another | The first appears in the album and in the library folder on the computer (stored only, the agent gets nothing); the second is not imported |

Also only checkable on the R1: whether Keystore encrypts the token (settings say so when it cannot), the automatic
reopen after hi846's first failed open, the motor's real sysfs path and values, and whether the side-key keylayout
file really is `mtk-kpd.kl` (see `service.log` in the module folder).

## Known limits

- The audio codec of clips is chosen by CameraX from the device's EncoderProfiles; the app cannot set it. On the
  emulator it is AMR-NB; on the R1 it should be AAC (check).
- When recording or a photo starts, the system's privacy indicator briefly shows the status bar for about 2 seconds,
  covering the top line of the page.
- On the emulator, the status page opened after stopping a recording sometimes keeps the status bar (the page is
  pushed down and the bottom row of keys is half hidden); screen off and on fixes it. The same in 0.3.1; entering
  the status page from a clip does not do it. Not seen on the R1, to be confirmed.
- The album's selection frame is orange, hard to see on an orange photo.
- The emulator needs `-no-audio`, so clip sound can only be checked on the R1.
- Toasts shown too often in a short time are throttled by the system; low space, lens failures and the like are
  also logged, a stopped recording also has a notification, vibration and tone, and a failed photo while recording
  is also shown on the recording page for 10 seconds.
- The protocol has no field linking "part 2" to the part before it; the Mac can only tell from the title (which is
  in the interface language of the moment, Chinese or English).
- On the first start (language never chosen) the system first has to set the app language to Chinese; home is built
  once in English and at once rebuilt in Chinese, this once only.
- Switching language rebuilds the current page; the photo / clip page goes back to the rear lens; recording and
  uploads are not affected.
- When the emulator simulates "holding the side key on home" with `input keycombination`, the chat page cancels the
  key as soon as it opens, so talking ends at once; this comes from injected events going straight to a window. On
  the R1 the side key is read as root or by the accessibility service and is not affected by the window change;
  holding inside the chat page works.
