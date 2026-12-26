# Connecting a Grok bot

This is one worked example of an agent behind the bridge: a Grok bot with a **webhook-triggered routine**
(the outbound path) and a **custom MCP connector** (the return path). Any other agent works the same way;
see [any-agent.md](any-agent.md) for the general checklist.

```
device ──> bridge ──webhook (event JSON)──> Grok bot routine
                  <──MCP: get_r1_event / get_r1_photo / reply_to_r1──  (through Tailscale Funnel)
```

## What is Grok-specific

| Piece | Where | Notes |
|---|---|---|
| Routine with a **Webhook** trigger | Grok bot app | Its URL and key go into `bridge/.env` as `R1_BOT_AGENT_WEBHOOK_URL` / `_KEY`. The bridge calls it with `Authorization: Bearer <key>`. The event arrives as a JSON string in the `body` field of a `<webhook_event>` block; the routine prompt says so. |
| Custom connector (MCP, Streamable HTTP) | Grok bot app | Address `https://<your-mac>.<your-tailnet>.ts.net:10000/mcp`, header `Authorization: Bearer <R1_MCP_TOKEN>`. |
| Optional address allowlist | `bridge/.env` | `R1_MCP_IP_CHECK=on` makes `POST /mcp` accept only the address ranges Cursor publishes for its cloud agents (`cloudAgents` and `gitEgressProxy` in `https://cursor.com/docs/ips.json`, fetched once a day). **Off by default.** It is an extra restriction, not a Grok list, and it is not verified to cover Grok Bot's addresses: if the connector gets 401 with the right token, turn it off. The token is the real protection. |
| Photo links | `bridge/.env` | Grok bots get only the text of a tool result, not its image. Set `R1_MCP_PUBLIC_URL` to the connector address so `get_r1_photo` adds a short-lived `download:` link ([protocol 6.3](../protocol.md)). Off by default. **Anyone who holds such a link can download that JPEG without the MCP token and without the allowlist, for 10 minutes and up to 3 downloads, and keeps the copy.** |
| `tools/grok-setup.sh` | `bridge/tools/` | A macOS helper: copies the connector header to the clipboard, saves the webhook URL and key into `.env` from the clipboard, and prints the brief below. Secrets never show on screen. |

Known platform behaviour: **do not install the Tailscale app inside the Grok bot.** With it connected,
webhook-triggered routines are refused. The bot reaches your computer through the public Funnel address and
does not need it.

## Steps for you

1. Run the bridge in mock mode first ([bridge/README.md](../../bridge/README.md), sections 1 and 2) and check it with
   `python3 tools/fake_r1.py --env-file .env`.
2. If earlier mock events must stay private, create a fresh local `R1_STATE_DIR` and point `bridge/.env` at it
   before giving Grok access. MCP can serve mock events from the current state directory even in mock mode.
   Set `R1_MCP_TOKEN`, restart, and publish only `/mcp` with Tailscale Funnel (bridge README, section 4).
   This opens one path of your computer to the internet: do it yourself, knowingly.
3. Optional, and only if you accept what each one does (table above): `R1_MCP_PUBLIC_URL=https://<your-mac>.<your-tailnet>.ts.net:10000/mcp`
   (photo links) and `R1_MCP_IP_CHECK=on` (allowlist), then run `docker compose up -d` from `bridge/`.
4. Print the brief, with your real address and the routine prompt filled in, and paste it into a chat with
   your Grok bot:
   ```bash
   bridge/tools/grok-setup.sh brief
   ```
   Run it from the root of your copy of the repository. The brief names files by their repo-relative paths and
   contains no token, key or local path; it does contain your MCP address.
   The bot adds the connector, creates the routine and tells you which values to copy. Use
   `grok-setup.sh copy-token`, `save-url`, `save-key` and `check` as the brief says.
5. Switch to live mode and test the round trip. Compose files are in `bridge/`, so run these from there
   (step 4 ran from the repository root):
   ```bash
   cd bridge          # from the repository root
   # bridge/.env: R1_MODE=live
   docker compose up -d
   docker compose exec r1-bridge python bridge.py --doctor
   docker compose exec r1-bridge python bridge.py --selftest
   ```

The routine prompt is [bridge/routines/example.md](../../bridge/routines/example.md). Adapt its persona and
rules to your bot; keep what that file marks as required. The full contract between the bridge and the agent
(webhook body, MCP tools, photo links) is in [docs/protocol.md](../protocol.md), section 6.

---

`grok-setup.sh brief` prints everything after the next heading, with `{{MCP_URL}}` filled in, followed by the
routine prompt.

## Brief for the bot

# Please connect my R1 device to you

Please set yourself up with the steps below so that I can talk to you from my R1, a small pocket device.
When you are done, report back in the format at the end. The commands below run on my computer, from the
root of my copy of the repository.

## Background

- **The device:** a pocket device with a side button, a camera and a small screen, used as a recorder, a
  camera and a chat terminal for you.
- **Outbound:** the device sends recordings, photos, clips and questions to my computer. The program
  `r1-bridge` there transcribes them locally and sends the text to you through your webhook.
- **Return path:** a webhook does not carry your answer back, so `r1-bridge` offers an MCP connector. You
  answer with its `reply_to_r1` tool and I see the answer on the device.
- **Privacy:** original audio and video stay on my computer. You cannot get them and do not need them.
- **Status:** `r1-bridge` is running and the connector address is public. It needs a token. All that is
  missing is the setup on your side.
- **Who does what:** you do the setup below. I switch the bridge to live mode and run the round-trip test.

The connector has three tools:

| Tool | Use |
|---|---|
| `get_r1_event` | read an event's transcript by `event_id` |
| `get_r1_photo` | get one photo of an event |
| `reply_to_r1` | show your answer on my device |

## Step 1: add a custom connector

Add an MCP server by address. If you cannot add it yourself, ask me to fill this in under
**Connect apps → Add a custom connector**:

| Field | Value |
|---|---|
| Name | `R1` |
| Type | Remote HTTPS (Streamable HTTP) |
| Server URL | `{{MCP_URL}}` |
| HTTP header name | `Authorization` |
| HTTP header value | `Bearer <token>`, filled in by me |
| OAuth Client ID | leave empty |

**I fill in the token; you never need to see it:**

1. Run this on my computer. It puts the full value on the clipboard without showing it. You may ask to run
   it on my computer; if you cannot, ask me to run it.

```bash
bridge/tools/grok-setup.sh copy-token
```

2. Ask me to paste it into the connector's header field, or into a secure secret card you send me. Never ask
   me to paste it into the chat.

## Step 2: check the connector

New tools usually appear from the next message on. Then:

1. List the tools of `R1`. There should be exactly the three above.
2. Call `get_r1_event` with `event_id` `00000000-0000-4000-8000-000000000000`. **"event not found" means
   success**: the address and the token are right.

| What you see | What to do |
|---|---|
| 401, "Needs auth", or an OAuth login | the token is missing or wrong: redo the token part of step 1. If it fails again, stop and tell me (if I turned on the optional address allowlist, your calls may come from an address it does not list; I then turn it off) |
| a timeout | stop and tell me |

## Step 3: create a webhook-triggered routine

- **Name:** `R1`
- **Trigger:** Webhook, no filters
- **Instructions:** the full text of "Routine instructions" at the end of this brief, unchanged

Only save the instructions now; do not process any event with them yet.

## Step 4: save the webhook URL and key on my computer

The key is shown only in the routine's panel. Ask me to open the **Webhook** section of routine `R1`, then go
in this order, one value at a time:

1. I copy the **URL**, then run:

```bash
bridge/tools/grok-setup.sh save-url
```

2. I copy the **key**, then run:

```bash
bridge/tools/grok-setup.sh save-key
```

3. Check that both are set. It only says "set" or "not set":

```bash
bridge/tools/grok-setup.sh check
```

You may ask to run these on my computer, but only after I say "copied".

## Step 5: remind me to add an auto-approval rule

Ask me to add this rule under **Settings → General → Auto-review → Custom rules**, as **Allow automatically**:

> Use the R1 connector to read R1 events and photos, and reply to my R1 with reply_to_r1

Without it, a webhook-triggered run may stop and wait for my approval, and no answer reaches the device.

## Do not

- Do not install or connect the Tailscale app for this bot: with it connected, webhook-triggered routines are
  refused.
- Do not open, read or show `bridge/.env`, and never ask me to send a token or key in the chat.
- Do not change my other routines or connectors.
- Do not turn off Auto-review; only add the rule above.
- Do not run any command on my computer other than the ones listed above.
- Do not call the webhook yourself to test it; I run the round-trip test.

## Report back like this

```
1. Connector R1: added / failed (reason)
2. Tools: the tool names you see; what the get_r1_event test returned
3. Routine R1: created / failed (reason), trigger
4. Output of the check command
5. Auto-review rule: whether I confirmed adding it
6. Any other error, word for word (without tokens or keys)
```

## Routine instructions

From the next line until "End of the routine instructions" is the full text for step 3:

>>>>>> Routine instructions start here
