# Design

These are the choices behind the setup, and what each one costs. If you adapt
it, keep the ones you agree with and drop the rest.

## 1. The button is the boundary

There is no wake word and no background listening. The mic opens when a finger
holds the button and closes when it lets go. Whether it listens is decided by a
hand, not by a model guessing whether you meant it.

*Cost:* you have to reach for it. A short press while the screen is off starts a
long recording, so a stray press can record for a long time. The reference app
makes that visible on screen; a vibration reminder is still on the wish list.

## 2. Your computer is the memory

The bridge on your own computer keeps every original: audio, photos, clips. It
transcribes on the same machine and writes one Markdown file per day. That record
is plain files you can read, grep, back up or move. Swap the device, swap the
agent, and the record stays.

*Cost:* you run a computer that is always on. A Mac mini is what we use; any
machine that runs Docker will do. And if the library folder is a synced one
(iCloud Drive, Dropbox), the sync provider holds a copy too.

## 3. The brain is rented, and swappable

The agent does the thinking: answering, summarising, remembering across days.
Today that is a cloud agent, so text and shared photos do go to it. The bridge
is the only way out: one module (`bridge/r1bridge/egress.py`) sends payloads, it
never sends originals, it strips photo metadata and shrinks them, and it refuses
fields that look like files or paths.

The link is two plain pieces: a webhook in (text plus an event id) and three MCP
tools out (read the event, fetch a photo, reply). Any agent that can do both can
take over. With a local model on the same computer, nothing leaves the house at
all.

*Cost:* say "private" only if your brain is local. With a cloud agent, the
honest line is: "audio stays on my computer; only the words and the photos I
choose go to the agent." What exactly goes: "What your agent receives" in the
[README](README.md).

## 4. Nothing gets lost

The device queues recordings when it is offline and resumes uploads where they
stopped. It deletes nothing until the bridge confirms it has the file and the
checksum matches. The bridge queues webhook deliveries and retries them.

## 5. Context is kept with the moment

Photos taken while recording are pinned to the second they were taken
(`[photo 3 @ 02:14]`), so later you can see what you were looking at when you
said it. Clips get keyframes the agent can look at.

## 6. A second life for old hardware

The reference device is a discontinued gadget that was given a new job. Any
device with a button and a mic you can program is a candidate: an old phone, a
Raspberry Pi with a push button, a walkie-talkie-shaped thing you build.

## Non-goals

- Always-on listening, wake words, ambient capture.
- A product, an app store build, or support.
- Making the agent smarter. The agent is yours; this is the wire to it.
