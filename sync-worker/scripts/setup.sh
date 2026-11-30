#!/usr/bin/env bash
# One-shot setup for your own Diary sync Worker: D1 + R2 + secret token + deploy.
# Writes the Worker URL and token into the repo's gitignored local.properties, so the next
# debug build offers "Use this build's Worker" in Settings > Cloudflare Sync.
#
# Usage: sync-worker/scripts/setup.sh [--rotate]
#   Safe to re-run: reuses the existing database, bucket, and token.
#   --rotate makes a new token. Every device then has to connect again.
set -euo pipefail

DB_NAME="and-diary-db"
BUCKET="and-diary-media"
WORKER_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PROPS="$WORKER_DIR/../local.properties"
ROTATE=false
[[ "${1:-}" == "--rotate" ]] && ROTATE=true

cd "$WORKER_DIR"
wrangler() { npx --no-install wrangler "$@"; }

step() { printf '\n==> %s\n' "$1"; }

prop() { [[ -f "$PROPS" ]] && sed -n "s/^$1=//p" "$PROPS" | tail -1 || true; }

set_prop() {
  touch "$PROPS"
  grep -v "^$1=" "$PROPS" > "$PROPS.tmp" || true
  printf '%s=%s\n' "$1" "$2" >> "$PROPS.tmp"
  mv "$PROPS.tmp" "$PROPS"
  chmod 600 "$PROPS"
}

step "Installing Worker dependencies"
npm install --silent

step "Checking Cloudflare login"
if ! wrangler whoami 2>/dev/null | grep -q "associated with the email"; then
  wrangler login
fi

step "D1 database '$DB_NAME'"
db_id() {
  wrangler d1 list --json 2>/dev/null |
    node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>{const db=JSON.parse(s).find(d=>d.name===process.argv[1]);process.stdout.write(db?db.uuid:"")})' "$DB_NAME"
}
DB_ID="$(db_id)"
if [[ -z "$DB_ID" ]]; then
  wrangler d1 create "$DB_NAME" >/dev/null
  DB_ID="$(db_id)"
fi
[[ -n "$DB_ID" ]] || { echo "Could not find or create the D1 database." >&2; exit 1; }
echo "id $DB_ID"

step "R2 bucket '$BUCKET'"
if wrangler r2 bucket list 2>/dev/null | grep -Eq "^name:[[:space:]]+$BUCKET\$"; then
  echo "exists"
else
  # First use of R2 needs a payment method on the account (usage stays in the free tier).
  wrangler r2 bucket create "$BUCKET" || {
    echo "Enable R2 first: https://dash.cloudflare.com/?to=/:account/r2/overview then re-run." >&2
    exit 1
  }
fi

step "wrangler.jsonc"
if [[ ! -f wrangler.jsonc ]]; then
  sed -e "s/<YOUR_D1_DATABASE_ID>/$DB_ID/" -e "s/<YOUR_R2_BUCKET_NAME>/$BUCKET/" \
    wrangler.example.jsonc > wrangler.jsonc
  echo "written (gitignored)"
else
  echo "kept your existing file"
fi

step "Applying migrations"
CI=1 wrangler d1 migrations apply DB --remote

step "Deploying the Worker"
deploy_log="$(mktemp)"
trap 'rm -f "$deploy_log"' EXIT
wrangler deploy 2>&1 | tee "$deploy_log"
URL="$(grep -oE 'https://[A-Za-z0-9.-]+\.workers\.dev' "$deploy_log" | head -1 || true)"
if [[ -z "$URL" ]]; then
  read -rp "Paste the https://...workers.dev URL printed above: " URL
fi

step "Sync token"
TOKEN="$(prop diary.sync.token)"
if [[ -z "$TOKEN" || "$ROTATE" == true ]]; then
  TOKEN="$(openssl rand -hex 32)"
  echo "generated a new token"
else
  echo "reusing the token from local.properties"
fi
printf '%s' "$TOKEN" | wrangler secret put SYNC_TOKEN >/dev/null

step "Checking the Worker"
# Header via stdin so the token never shows up in the process list.
status="$(printf 'Authorization: Bearer %s' "$TOKEN" | curl -s -o /dev/null -w '%{http_code}' -H @- "$URL/v1/health" || true)"
[[ "$status" == "200" ]] && echo "health OK" || echo "health returned HTTP $status (new Workers can take a minute)"

set_prop diary.sync.url "$URL"
set_prop diary.sync.token "$TOKEN"

cat <<EOF

Done. Worker: $URL
The URL and token are in local.properties (gitignored, mode 600).

Next:
  ./gradlew :app:installDebug
  On the tablet: Settings > Cloudflare Sync > "Use this build's Worker".
EOF
