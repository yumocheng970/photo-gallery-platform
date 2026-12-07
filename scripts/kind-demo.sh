#!/usr/bin/env bash
# Runs scripts/demo.sh against the kind deployment: API through the gateway NodePort, image processing as an
# in-cluster Job (scripts/kind-process.sh), notification check from the notification-worker Pod logs.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export API="${API:-http://localhost:8080}"
export DEMO_ENV_FILE="$ROOT/deploy/k8s/kind/.generated/secrets.env"
export PROCESS_CMD="$ROOT/scripts/kind-process.sh"
export NOTIFY_LOGS_CMD="kubectl --context kind-photo-gallery -n photo-gallery logs deployment/notification-worker --tail=-1"
[[ -f "$DEMO_ENV_FILE" ]] || { echo "missing $DEMO_ENV_FILE; run scripts/kind-up.sh first" >&2; exit 2; }
exec "$ROOT/scripts/demo.sh"
