# Connecting any agent

The bridge talks to an agent through two plain pieces. Any agent platform that can do both can be the brain:

```
device ──> bridge ──webhook (event JSON, Bearer key)──> your agent's routine
                  <──MCP over HTTPS: get_r1_event / get_r1_photo / reply_to_r1── (Bearer R1_MCP_TOKEN)
```

A worked example for one platform is [grok-bot.md](grok-bot.md). The full contract is
[docs/protocol.md](../protocol.md), section 6.

## Checklist

### 1. The agent can take a webhook

- [ ] The platform runs a prompt (a "routine", "automation", "workflow"…) for each incoming `POST` to an HTTPS URL.
- [ ] It accepts `Authorization: Bearer <key>`; the bridge always sends one. Put the URL and key into
      `bridge/.env` as `R1_BOT_AGENT_WEBHOOK_URL` / `R1_BOT_AGENT_WEBHOOK_KEY` (another bot: section 5 of
      [bridge/README.md](../../bridge/README.md)).
- [ ] You know how the event reaches the prompt. The bridge sends one JSON object per event (protocol 6.1). Some
      platforms hand it over as is; Grok wraps it as a JSON string in the `body` of a `<webhook_event>` block. Say
      which in the routine prompt.
- [ ] The URL is `https://`. The bridge refuses anything else and never follows redirects.

### 2. The agent can call a remote MCP server

- [ ] It supports a custom MCP connector over Streamable HTTP, by address, with a custom header:
      `Authorization: Bearer <R1_MCP_TOKEN>`. No OAuth.
- [ ] It can reach a public HTTPS address. The bridge's MCP port is published alone with Tailscale Funnel
      (`https://<your-mac>.<your-tailnet>.ts.net:10000/mcp`; [bridge/README.md](../../bridge/README.md), section 4).
      A local agent on the same computer can use `http://127.0.0.1:4311/mcp` without a public route. If earlier mock
      events must stay private, use a fresh `R1_STATE_DIR` before allowing remote access.
- [ ] After connecting it lists exactly three tools: `get_r1_event`, `get_r1_photo`, `reply_to_r1`.
- [ ] `get_r1_event` with `event_id` `00000000-0000-4000-8000-000000000000` answers "event not found". That means the
      address and the token are right.
- [ ] It can see the image in a tool result. If it sees only the text, `get_r1_photo` cannot show it photos. Photo
      links (`R1_MCP_PUBLIC_URL`) work around that, at a cost: anyone holding a link can download that JPEG without
      the token and without the allowlist, for 10 minutes and up to 3 downloads, and keep the copy. Decide knowingly.

### 3. The routine prompt

- [ ] Start from [bridge/routines/example.md](../../bridge/routines/example.md) and keep what it marks as required:
      the tool names, `reply_to_r1` for every event, `bridge_test` → `ok`, the safety section.
- [ ] "Chat summary" and "Long-term memory" stay off unless you want the platform to keep that content.
- [ ] By default the agent uses only the three R1 tools. Any other write action (a message, a note, a post) waits for
      your request on the device and goes through the platform's own approval.
- [ ] If the platform asks for approval of tool calls, allow the R1 connector's three tools to run without asking,
      or answers will wait and never reach the device.

### 4. Prove the round trip

```bash
cd bridge
# .env: R1_MODE=live, the webhook URL and key set
docker compose up -d
docker compose exec r1-bridge python bridge.py --doctor
docker compose exec r1-bridge python bridge.py --selftest   # outbound HTTP 200, then reply_to_r1 "ok" comes back
```

Then record a few words on the device and wait for the answer.

## Options you may not need

| Setting | Default | When to use it |
|---|---|---|
| `R1_MCP_PUBLIC_URL` | off | Only if the agent cannot see images in tool results (see above). |
| `R1_MCP_IP_CHECK` | off | An extra restriction that admits only the address ranges Cursor publishes for its cloud agents. It is not a list for any particular agent and is not verified to cover Grok Bot or yours: turn it on only if you have checked that your agent calls from those ranges. The token protects `/mcp` either way. |
| More bots | one bot `agent` | Each bot gets its own webhook; all share the MCP connector and its token, and can read each other's events by id. For isolation, one bot per bridge. |

## If the agent cannot take webhooks

It can still work on a schedule if it can call MCP, but there is no "list recent events" tool yet, so it cannot
discover new events. Adding a `list_r1_events(since)` tool to `bridge/r1bridge/mcp.py` is the smallest change, and a
protocol change: update `docs/protocol.md` with it.
