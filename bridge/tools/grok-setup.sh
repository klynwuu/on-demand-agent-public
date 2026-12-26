#!/bin/bash
# Example helper for ONE agent platform: a Grok bot on macOS (uses pbcopy/pbpaste and the Tailscale app).
# Other agents and other systems do not need it; see docs/agents/any-agent.md.
#
# Helps connect the Grok bot without ever printing a secret. Secrets only pass through the clipboard.
#   copy-token   clipboard <- "Bearer <R1_MCP_TOKEN>", for the connector's Authorization header
#   save-url     .env <- webhook URL from the clipboard
#   save-key     .env <- webhook key from the clipboard (then the clipboard is cleared)
#   check        say which values are set (never shows them)
#   brief        print the brief in docs/agents/grok-bot.md with the MCP address and the routine prompt filled in
#                (the brief names this script by its repo-relative path; no local path goes into it)
# BOT_ENV_PREFIX (default R1_BOT_AGENT) names the bot's .env variables: <prefix>_WEBHOOK_URL / _KEY.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"   # bridge/
export ENV_FILE="${ENV_FILE:-$here/.env}"
prefix="${BOT_ENV_PREFIX:-R1_BOT_AGENT}"

value() { sed -n "s/^$1=//p" "$ENV_FILE" | head -1; }

save() {  # $1 = variable; the value comes from the clipboard on stdin
  pbpaste | python3 -c '
import os, re, sys
name, path = sys.argv[1], os.environ["ENV_FILE"]
raw = sys.stdin.read().strip()
src = open(path).read()
token = re.search(r"(?m)^R1_MCP_TOKEN=(.+)$", src)
links = sorted(set(re.findall(r"https://[A-Za-z0-9.-]+/[^\s\"#$\x27<>`]+", raw)))
want = "the webhook URL" if name.endswith("_URL") else "the webhook key"
v = why = ""
if not raw:
    why = "the clipboard is empty"
elif "grok-setup.sh" in raw:
    why = "the clipboard holds this command itself"
elif token and token[1] in raw:
    why = "the clipboard still holds the connector token"
elif name.endswith("_URL"):
    if len(links) == 1:
        v = links[0]
    else:
        why = "no https address on the clipboard" if not links else "several addresses on the clipboard"
else:
    k = re.sub(r"^(Authorization:\s*)?(Bearer\s+)?", "", raw, flags=re.I)
    if links:
        why = "the clipboard holds an address, not a key"
    elif re.fullmatch(r"[A-Za-z0-9._~+/=-]{16,512}", k):
        v = k
    else:
        why = "what is on the clipboard does not look like a key"
if not v:
    sys.exit(f"Not saved: {why}. Copy {want} from the Webhook section of routine R1, then run this again "
             "straight away without copying anything else in between.")
new, n = re.subn(rf"(?m)^{name}=.*$", lambda m: name + "=" + v, src)
if n != 1:
    sys.exit(f"Not saved: .env must have exactly one line {name}=")
fd = os.open(path + ".new", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(fd, "w") as f:
    f.write(new)
os.replace(path + ".new", path)
print(f"Saved {name} ({len(v)} characters, not shown)")
' "$1"
}

case "${1:-}" in
  copy-token)
    t="$(value R1_MCP_TOKEN)"; [ -n "$t" ] || { echo "R1_MCP_TOKEN is not set yet"; exit 1; }
    printf 'Bearer %s' "$t" | pbcopy
    echo "Copied to the clipboard. Paste it as the value of the connector's Authorization header, never into a chat." ;;
  save-url) save "${prefix}_WEBHOOK_URL" ;;
  save-key) save "${prefix}_WEBHOOK_KEY"; printf '' | pbcopy; echo "Clipboard cleared." ;;
  check)
    for k in R1_MCP_TOKEN "${prefix}_WEBHOOK_URL" "${prefix}_WEBHOOK_KEY"; do
      if [ -n "$(value "$k")" ]; then echo "$k is set"; else echo "$k is not set"; fi
    done ;;
  brief)
    ts=/Applications/Tailscale.app/Contents/MacOS/Tailscale; [ -x "$ts" ] || ts=tailscale
    host="$("$ts" status --json | python3 -c 'import json,sys; print(json.load(sys.stdin)["Self"]["DNSName"].rstrip("."))')"
    sed '1,/^## Brief for the bot/d' "$here/../docs/agents/grok-bot.md" \
      | sed "s#{{MCP_URL}}#https://$host:10000/mcp#g"
    sed '1,/^## Prompt$/d' "$here/routines/example.md"
    echo; echo "<<<<<< End of the routine instructions" ;;
  *) sed -n '2,12p' "$0"; exit 2 ;;
esac
