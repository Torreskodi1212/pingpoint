#!/usr/bin/env bash
# Puts the PingPoint encrypted relay on Cloudflare Workers (free plan).
# Run in Termux on Kodi's phone:  bash deploy-relay.sh
# Uses the saved token at ~/.cf-token (same one as Quantum Signal).
# Never paste the token into a chat.
set -u
cd "$(dirname "$0")"
WORKER=""
[ -f "relay-worker.js" ] && WORKER="relay-worker.js"
[ -f "relay/relay-worker.js" ] && WORKER="relay/relay-worker.js"
[ -n "$WORKER" ] || { printf '\nERROR: relay-worker.js not found next to this script.\nDownload both files into the same folder, then run again.\n' >&2; exit 1; }
say(){ printf '\n\033[1m== %s\033[0m\n' "$*"; }
die(){ printf '\n\033[31mERROR: %s\033[0m\n' "$*" >&2; exit 1; }
API="https://api.cloudflare.com/client/v4"; NAME="pingpoint-relay"; TF="$HOME/.cf-token"
for c in curl jq; do
  command -v "$c" >/dev/null || { command -v pkg >/dev/null && pkg install -y "$c" >/dev/null 2>&1; command -v "$c" >/dev/null || die "Missing $c. Run: pkg install $c"; }
done
if [ -s "$TF" ]; then TOKEN="$(cat "$TF")"; else
  echo "No saved Cloudflare token at $TF."
  echo "Create one at dash.cloudflare.com/profile/api-tokens (Edit Cloudflare Workers template),"
  echo "then paste it here only — never into a chat."
  read -rsp "Paste token (hidden): " TOKEN; echo
fi
TOKEN="$(printf '%s' "$TOKEN" | tr -d '[:space:]')"
[ -n "$TOKEN" ] || die "No token entered."
cf(){ curl -sS -m 40 -H "Authorization: Bearer $TOKEN" "$@"; }

say "1/5 Checking your token"
V=$(cf "$API/user/tokens/verify") || die "Could not reach Cloudflare."
echo "$V" | jq -e '.result.status=="active"' >/dev/null 2>&1 || die "Cloudflare rejected that token."
printf '%s' "$TOKEN" > "$TF"; chmod 600 "$TF"
echo "Token valid, saved only on this phone."

say "2/5 Finding your account"
AJ=$(cf "$API/accounts?per_page=10")
ACC=$(echo "$AJ" | jq -r '.result[0].id // empty')
[ -n "$ACC" ] || die "This token can't see an account."
echo "Account: $(echo "$AJ" | jq -r '.result[0].name // empty')"

say "3/5 Your workers.dev address"
SUB=$(cf "$API/accounts/$ACC/workers/subdomain" | jq -r '.result.subdomain // empty')
[ -n "$SUB" ] || die "No workers.dev subdomain yet — open Workers & Pages in the dashboard once, pick a name, rerun."
echo "$SUB.workers.dev"

say "4/5 Uploading the encrypted relay"
LIST=$(cf "$API/accounts/$ACC/workers/scripts")
if echo "$LIST" | jq -e --arg n "$NAME" '.result[]?|select(.id==$n)' >/dev/null 2>&1; then
  MIG=""; echo "Updating your existing relay."
else
  MIG=',"migrations":{"new_tag":"v1","new_sqlite_classes":["RoomHub"]}'
  echo "Creating the relay (separate from Quantum Signal)."
fi
printf '{"main_module":"relay-worker.js","compatibility_date":"2025-06-01","bindings":[{"type":"durable_object_namespace","name":"ROOM","class_name":"RoomHub"}]%s}' "$MIG" > "${TMPDIR:-/tmp}/pp-meta.json"
UP=$(cf -X PUT "$API/accounts/$ACC/workers/scripts/$NAME" \
  -F "metadata=@${TMPDIR:-/tmp}/pp-meta.json;type=application/json" \
  -F "relay-worker.js=@$WORKER;type=application/javascript+module")
echo "$UP" | jq -e '.success==true' >/dev/null 2>&1 || { echo "$UP" | jq -r '.errors[]?|"  "+.message' 2>/dev/null; die "Cloudflare did not accept the upload (reason above)."; }

say "5/5 Switching it on"
cf -X POST "$API/accounts/$ACC/workers/scripts/$NAME/subdomain" -H 'content-type: application/json' --data '{"enabled":true}' >/dev/null 2>&1
URL="https://$NAME.$SUB.workers.dev"
echo "Waiting for $URL/health ..."
OK=0
for i in $(seq 1 30); do
  curl -fsS -m 8 "$URL/health" 2>/dev/null | grep -q '"version":2' && { OK=1; break; }
  sleep 3
done
[ "$OK" = 1 ] && echo "It's live." || echo "Not answering yet — try: curl $URL/health"
say "Done"
echo "Your encrypted relay: $URL"
echo "Next: paste that URL into PingPoint section 4 (web) or the relay URL field (app),"
echo "tap Start encrypted sharing, and give the link/code to the other phone."
