# on-demand-agent

**An agent that is there when you press, and gone when you let go.**

Most AI devices are built to listen all the time. This is the other way round:
a button you hold to talk, a computer you own that keeps the record, and an
agent of your choice that does the thinking. Nothing is heard until you press.

This repo is a *way of doing it*, not a product. It is the working setup one
person uses every day, written down so you can fork it and have your own coding
agent adapt it to your hardware and your agent. Start with [AGENTS.md](AGENTS.md).

> Unofficial. Not affiliated with rabbit inc., xAI, or any agent vendor.
> The reference build happens to use a Rabbit R1, a Mac mini and Grok Bot.

## The idea in three parts

```
  [ device ]  ── hold to talk ──▶  [ bridge on your computer ]  ── webhook ──▶  [ your agent ]
  button, mic,                     transcribes locally,                      thinks, replies
  optional camera                  keeps the originals,      ◀── MCP tools ──  through MCP
                                   writes a daily record
```

- **The device is the ears and the hands.** Anything with a button and a mic.
  A camera is optional. Android or Linux.
- **Your computer is the memory.** The bridge stores the original audio and
  photos, transcribes on your machine, queues when offline, and writes one
  Markdown file per day. Originals never leave it.
- **The agent is the brain, and it is swappable.** It gets text and an event id
  by webhook, then reads, looks at photos and replies through three MCP tools.
  Grok Bot is the first one wired up; any agent that can take a webhook and call
  MCP tools can take its place.

Why these choices: [DESIGN.md](DESIGN.md).

## What's here

| Folder | What |
| --- | --- |
| `bridge/` | The bridge: Python 3.12, standard library plus Pillow, runs in Docker. Has a mock mode and a fake device, so you can try it with no hardware. [bridge/README.md](bridge/README.md) |
| `devices/rabbit-r1/app/` | Reference device client: Android (Kotlin) app for a rooted R1. |
| `devices/rabbit-r1/flash/` | Scripts to flash and root an R1. Can brick it; read [docs/hardware/rabbit-r1.md](docs/hardware/rabbit-r1.md) first. |
| `docs/protocol.md` | The contract: device ⇄ bridge ⇄ agent. Implement this and any device or agent fits. |
| `docs/storage.md` | Where the bridge keeps what, and what the library folder looks like. |
| `docs/agents/` | How to plug in an agent: [any agent](docs/agents/any-agent.md), and [Grok Bot](docs/agents/grok-bot.md) as a worked example. |
| `bridge/routines/` | Example routine prompt for the agent side. |
| `showcase/` | A three.js model of the device and a small studio page. |

## Try it with no hardware

You need Docker, Python 3, ffmpeg, and a speech-to-text server on the same
computer that speaks the OpenAI transcription API (`POST /v1/audio/transcriptions`;
see [bridge/README.md](bridge/README.md), "Speech-to-text"). Without one, uploads
still work but recordings wait at "transcribing".

```bash
cd bridge
cp -n .env.example .env && chmod 600 .env
cp -n bots.example.json bots.json
# replace the two change-me tokens with random values (never printed):
python3 -c 'import re,secrets; p=".env"; s=open(p).read(); s=re.sub(r"(?m)^(R1_DEVICE_TOKEN|R1_MCP_TOKEN)=change-me.*$", lambda m: m[1]+"="+secrets.token_urlsafe(36), s); open(p,"w").write(s)'
mkdir -p data library && chmod 700 data
docker compose up -d --build                  # mock mode: no real agent needed
docker compose exec r1-bridge python bridge.py --doctor
python3 tools/fake_r1.py --env-file .env      # a fake device holds the button for you
```

Then point your coding agent at [AGENTS.md](AGENTS.md) and tell it what device
and which agent you have.

## What your agent receives

Mock mode writes webhook payloads locally and simulates replies. MCP is a separate
connection. If it is reachable, a client with the MCP token and an event ID can
still read that event's transcript and photos.

For local-only use, keep `R1_MODE=mock` and leave `R1_MCP_TOKEN` empty to disable
MCP, or keep MCP on loopback without a proxy or tunnel for local testing. Use an
unsynced library folder. Before publishing MCP, use a fresh `R1_STATE_DIR` if you
want earlier mock events to stay private.

In live mode, the agent can receive and keep the following:

- **To the agent, by webhook:** the transcript of every recording and clip sent to
  a bot, every question you type or speak, and with each question your recent
  conversation with that bot (the last 30 minutes). Photo numbers and titles go
  along; the photos themselves only when the agent fetches one through MCP, as a
  reduced JPEG without metadata. Original audio and video never go.
- **Kept by the agent platform:** whatever its chat and memory keep. The example
  routine ([bridge/routines/example.md](bridge/routines/example.md)) can post a
  summary of each event, with its pictures, in the agent's chat, and can write to
  the agent's long-term memory. Both are **off** in the example until you switch
  them on.
- **Stored only, never sent:** photos and clips taken from the device's home
  screen while "send to bot" is off, until you attach one to a question.
  In live mode, every recording's transcript goes to the agent. Use the
  local-only setup above to keep recordings and transcripts on your computer.
- **Screenshots:** once the device app has full "Photos and videos" access, it
  copies every new system screenshot into its album and uploads it to your
  computer as a stored-only photo. They reach your library folder, not the agent.
  See [devices/rabbit-r1/app/README.md](devices/rabbit-r1/app/README.md), "Privacy notes".
- **Your library folder:** if you put it in iCloud Drive, Dropbox or another
  synced folder, that provider gets a copy of every original recording, photo
  and clip.
- **Public on the internet:** only the MCP path `/mcp`, behind a token. If you
  turn on photo links, anyone holding a link can download that one photo for 10
  minutes (up to 3 downloads) without the token.
- **Several bots on one bridge** share one MCP token and can read each other's
  events if they know an event id. Use one bot per bridge if that matters.

## Status

Works daily for one person. Not hardened, not supported, no promises.
Fork it, change it, make it yours. Before you publish your fork, read
"Before you publish your own fork" in [AGENTS.md](AGENTS.md).

## License

MIT, except `devices/rabbit-r1/flash/dt2w/` (a Linux kernel module) and the
prebuilt module made from it, which are GPL-2.0-only. Third-party credits are in
[NOTICE](NOTICE).

---

*on Demand Agent "her" — built by Hong Wu*

Discuss the project on [X (@hongwuxyz)](https://x.com/hongwuxyz).
