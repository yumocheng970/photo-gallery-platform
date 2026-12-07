#!/usr/bin/env bash
# End-to-end walkthrough with curl, against a running stack (compose + host JVMs, or kind).
#
#   login -> create album -> grant client -> presigned upload (good JPEG + a fake "JPEG")
#   -> image processing (local Lambda handler invocation) -> Kafka photo.processed / photo.rejected
#   -> gallery-service consumer -> PROCESSED / FAILED -> finalize (409 PHOTOS_FAILED) -> delete failed photo
#   -> finalize -> READY -> outbox -> Kafka album.ready -> notification-worker log -> client views watermarked photo
#
# Plus authorization / failure-path checks. Exits non-zero on the first failed expectation.
#
# Environment:
#   API            base URL of the API (default http://localhost:8080 = Spring Cloud Gateway)
#   DEMO_PASSWORD  password of the seeded demo users (required)
#   PROCESS_CMD    command that processes one original key (default: scripts/run-image-lambda.sh, a LOCAL
#                  plain-JVM invocation of the Lambda handler; NOT AWS Lambda)
#   NOTIFY_LOGS_CMD  command printing notification-worker logs (e.g. "cat /tmp/worker.log" or
#                  "kubectl logs deploy/notification-worker"); if unset, the notification check is skipped
#   TIMEOUT        seconds to wait for asynchronous steps (default 60)
#   DEMO_ENV_FILE  env file to load (default .env; kind: deploy/k8s/kind/.generated/secrets.env).
#                  Values in it override the same variables from the calling shell.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="${DEMO_ENV_FILE:-$ROOT/.env}"
if [[ -f "$ENV_FILE" ]]; then
  set -a
  # shellcheck disable=SC1090
  . "$ENV_FILE"
  set +a
fi
API="${API:-http://localhost:8080}"
: "${DEMO_PASSWORD:?set DEMO_PASSWORD (same value the demo profile seeded the users with)}"
PROCESS_CMD="${PROCESS_CMD:-$ROOT/scripts/run-image-lambda.sh}"
NOTIFY_LOGS_CMD="${NOTIFY_LOGS_CMD:-}"
TIMEOUT="${TIMEOUT:-60}"
GOOD_IMAGE="$ROOT/image-lambda/src/test/resources/fixtures/exif/orientation-6.jpg"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
ok()   { printf '   ok: %s\n' "$*"; }
fail() { printf '   FAIL: %s\n' "$*" >&2; exit 1; }

# json <file> <python expression on d>   e.g. json body.json 'd["id"]'
json() { python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); v=eval(sys.argv[2]); print("" if v is None else v)' "$1" "$2"; }

# call <METHOD> <path> <token|-> [json-body]  -> writes $WORK/body.json, echoes HTTP status
call() {
  local method="$1" path="$2" token="$3" body="${4:-}"
  local args=(-sS -o "$WORK/body.json" -w '%{http_code}' -X "$method" "$API$path")
  [[ "$token" != "-" ]] && args+=(-H "Authorization: Bearer $token")
  [[ -n "$body" ]] && args+=(-H 'Content-Type: application/json' --data "$body")
  curl "${args[@]}"
}

expect() { # expect <expected-status> <actual-status> <what>
  [[ "$2" == "$1" ]] || { cat "$WORK/body.json" >&2 2>/dev/null || true; fail "$3: expected HTTP $1, got $2"; }
  ok "$3 -> $2"
}

login() {
  local s
  s=$(call POST /api/auth/login - "{\"username\":\"$1\",\"password\":\"$DEMO_PASSWORD\"}")
  expect 200 "$s" "login $1" >&2
  json "$WORK/body.json" 'd["accessToken"]'
}

# upload <token> <album> <file> <content-type>  -> echoes "photoId uploadId"; leaves upload JSON in $WORK/upload.json
upload() {
  local token="$1" album="$2" file="$3" ctype="$4" size s
  size=$(wc -c < "$file" | tr -d ' ')
  s=$(call POST "/api/albums/$album/photos/uploads" "$token" \
      "{\"filename\":\"$(basename "$file")\",\"contentType\":\"$ctype\",\"sizeBytes\":$size}")
  expect 201 "$s" "request presigned upload for $(basename "$file")" >&2
  cp "$WORK/body.json" "$WORK/upload.json"
  [[ "$(put_presigned "$WORK/upload.json" "$file")" == 200 ]] || fail "presigned PUT for $(basename "$file")"
  echo "$(json "$WORK/upload.json" 'd["photoId"]') $(json "$WORK/upload.json" 'd["uploadId"]')"
}

# put_presigned <upload.json> <file>: direct PUT to S3 with every signed header (curl sets Content-Length itself)
put_presigned() {
  local url hdrs=() s
  url=$(json "$1" 'd["upload"]["url"]')
  while IFS= read -r h; do [[ -n "$h" ]] && hdrs+=(-H "$h"); done < <(python3 -c '
import json,sys
for k,v in json.load(open(sys.argv[1]))["upload"]["headers"].items():
    if k.lower() != "content-length": print(f"{k}: {v}")' "$1")
  s=$(curl -sS -o /dev/null -w '%{http_code}' -X PUT "${hdrs[@]}" --data-binary "@$2" "$url")
  echo "$s"
  [[ "$s" == 200 ]] && echo "   ok: direct presigned PUT to S3 -> 200" >&2
}

wait_for() { # wait_for <description> <command...>: retries until the command succeeds or TIMEOUT
  local what="$1"; shift
  local deadline=$((SECONDS + TIMEOUT))
  until "$@" >/dev/null 2>&1; do
    (( SECONDS < deadline )) || fail "timed out after ${TIMEOUT}s waiting for: $what"
    sleep 1
  done
  ok "$what"
}

photo_status_is() { # <token> <photoId> <STATUS>
  [[ "$(call GET "/api/photos/$2/status" "$1" -)" == 200 ]] && [[ "$(json "$WORK/body.json" 'd["status"]')" == "$3" ]]
}

album_status_is() { # <token> <albumId> <STATUS>
  [[ "$(call GET "/api/albums/$2" "$1" -)" == 200 ]] && [[ "$(json "$WORK/body.json" 'd["status"]')" == "$3" ]]
}

notification_logged() { # <albumId>
  # grep -c, not grep -q: an early-exiting grep -q can SIGPIPE the producer and fail the pipeline (pipefail)
  [[ "$(bash -c "$NOTIFY_LOGS_CMD" 2>/dev/null | grep "NOTIFICATION delivered" | grep -c "$1")" -gt 0 ]]
}

# ---------------------------------------------------------------------------------------------------------------
step "0. Stack reachable at $API"
s=$(curl -sS -o "$WORK/body.json" -w '%{http_code}' "$API/actuator/health" || true)
[[ "$s" == 200 ]] || fail "$API/actuator/health returned '$s'. Is the stack running?"
ok "health -> 200"

step "1. Authenticate (JWT)"
ALICE=$(login alice)   # photographer
BOB=$(login bob)       # another photographer
CAROL=$(login carol)   # client

step "2. Create album, grant client access"
s=$(call POST /api/albums "$ALICE" '{"title":"Demo wedding"}'); expect 201 "$s" "alice creates album"
ALBUM=$(json "$WORK/body.json" 'd["id"]')
s=$(call POST "/api/albums/$ALBUM/access" "$ALICE" '{"clientUsername":"carol"}'); expect 200 "$s" "alice grants carol"

step "3. Authorization checks (gallery-service re-checks every request, even behind the gateway)"
s=$(call GET "/api/albums/$ALBUM" -);       expect 401 "$s" "unauthenticated request"
s=$(call GET "/api/albums/$ALBUM" "bob.not.a.jwt"); expect 401 "$s" "garbage JWT"
s=$(call GET "/api/albums/$ALBUM" "$BOB");  expect 404 "$s" "other photographer sees no such album"
s=$(call POST "/api/albums/$ALBUM/photos/uploads" "$CAROL" '{"filename":"x.jpg","contentType":"image/jpeg","sizeBytes":10}')
expect 403 "$s" "client cannot upload"

step "4. Presigned uploads straight to S3 (bytes never pass through Spring)"
read -r GOOD GOOD_UPLOAD < <(upload "$ALICE" "$ALBUM" "$GOOD_IMAGE" image/jpeg)
s=$(put_presigned "$WORK/upload.json" "$GOOD_IMAGE" 2>/dev/null || true)
[[ "$s" == 412 ]] || fail "second PUT to the same presigned URL: expected 412, got $s"
ok "overwrite attempt with the same URL -> 412 (If-None-Match: *)"
printf 'this is not an image, whatever the name says' > "$WORK/fake.jpg"
read -r BAD BAD_UPLOAD < <(upload "$ALICE" "$ALBUM" "$WORK/fake.jpg" image/jpeg)
s=$(call POST "/api/photos/$GOOD/complete" "$ALICE"); expect 200 "$s" "optional /complete (HeadObject-verified)"

if [[ "$PROCESS_CMD" == ":" ]]; then
  step "5. Image processing -> Kafka (triggered by the S3 ObjectCreated event, not invoked by this script)"
else
  step "5. Image processing -> Kafka (local invocation of the Lambda handler, not AWS Lambda)"
fi
for pair in "$GOOD $GOOD_UPLOAD" "$BAD $BAD_UPLOAD"; do
  read -r pid uid <<< "$pair"
  key="originals/$ALBUM/$pid/$uid/source"
  $PROCESS_CMD "$key" > "$WORK/lambda.log" 2>&1 || { cat "$WORK/lambda.log" >&2; fail "processing $key"; }
  # With PROCESS_CMD=":" (real S3 trigger) there is no local log; grep finding nothing must not end the demo.
  { grep -oE '"event":"(photo\.processed|photo\.rejected)"|"reason":"[A-Z_]+"|"topic":"[a-z.]+"' "$WORK/lambda.log" || true; } \
    | tr '\n' ' ' | sed 's/^/   lambda: /'; echo
done

step "6. Consumer updates PostgreSQL (asynchronously, via Kafka)"
wait_for "good photo PROCESSED" photo_status_is "$ALICE" "$GOOD" PROCESSED
wait_for "fake photo FAILED" photo_status_is "$ALICE" "$BAD" FAILED
call GET "/api/photos/$BAD/status" "$ALICE" - > /dev/null
ok "failureReason = $(json "$WORK/body.json" 'd.get("failureReason")')"
s=$(call GET "/api/albums/$ALBUM/photos" "$CAROL"); expect 200 "$s" "client lists photos before READY"
[[ "$(json "$WORK/body.json" 'len(d["items"])')" == 0 ]] || fail "client must see nothing before READY"
ok "client sees 0 photos (album not READY)"

step "7. Finalize: blocked by the FAILED photo, then succeeds"
s=$(call POST "/api/albums/$ALBUM/finalize" "$ALICE"); expect 409 "$s" "finalize with a FAILED photo"
[[ "$(json "$WORK/body.json" 'd["code"]')" == PHOTOS_FAILED ]] || fail "expected code PHOTOS_FAILED"
s=$(call DELETE "/api/photos/$BAD" "$ALICE"); expect 204 "$s" "owner deletes the FAILED photo"
s=$(call POST "/api/albums/$ALBUM/finalize" "$ALICE"); expect 200 "$s" "finalize"
ok "album status after finalize: $(json "$WORK/body.json" 'd["status"]') (READY = every photo already processed)"
wait_for "album READY" album_status_is "$ALICE" "$ALBUM" READY
s=$(call POST "/api/albums/$ALBUM/photos/uploads" "$ALICE" '{"filename":"late.jpg","contentType":"image/jpeg","sizeBytes":10}')
expect 409 "$s" "upload into a finalized album"

step "8. album.ready -> outbox -> Kafka -> notification-worker"
if [[ -n "$NOTIFY_LOGS_CMD" ]]; then
  wait_for "notification logged for album $ALBUM" notification_logged "$ALBUM"
  bash -c "$NOTIFY_LOGS_CMD" | grep "NOTIFICATION delivered" | grep "$ALBUM" | tail -1 | cut -c1-220 | sed 's/^/   /'
else
  echo "   skipped: set NOTIFY_LOGS_CMD to check the notification-worker log"
fi

step "9. Client gallery: watermarked images only"
s=$(call GET "/api/albums/$ALBUM/photos" "$CAROL"); expect 200 "$s" "client lists photos"
[[ "$(json "$WORK/body.json" 'len(d["items"])')" == 1 ]] || fail "client should see exactly 1 photo"
[[ -z "$(json "$WORK/body.json" 'd["items"][0].get("originalUrl")')" ]] || fail "client must never get an original URL"
ok "1 photo, no originalUrl, no filename"
WM_URL=$(json "$WORK/body.json" 'd["items"][0]["watermarkedUrl"]')
curl -sS -o "$WORK/watermarked.jpg" "$WM_URL"
[[ "$(head -c 2 "$WORK/watermarked.jpg" | od -An -tx1 | tr -d ' ')" == ffd8 ]] || fail "watermarked download is not a JPEG"
ok "presigned GET of watermarked.jpg -> JPEG, $(wc -c < "$WORK/watermarked.jpg" | tr -d ' ') bytes"
s=$(call GET "/api/photos/$GOOD/status" "$BOB"); expect 404 "$s" "other photographer cannot see the photo"

printf '\n\033[1mDEMO PASSED\033[0m  album=%s\n' "$ALBUM"
