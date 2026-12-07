#!/usr/bin/env bash
# Step 8 (no new resources): the scripts/demo.sh walkthrough against EKS through the gateway NodePort, with the
# REAL S3 -> Lambda trigger doing the processing (PROCESS_CMD is a no-op), then one measured rollout test.
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
read -r -a EXT <<< "$(node_ips ExternalIP)"
API="http://${EXT[0]}:30080"
say "demo via $API"
run env API="$API" DEMO_ENV_FILE="$GEN/secrets.env" PROCESS_CMD=":" TIMEOUT=180 \
  NOTIFY_LOGS_CMD="kubectl --context $KCTX -n $NS logs deployment/notification-worker --tail=-1" \
  "$ROOT/scripts/demo.sh"
say "rollout test (gallery-service, 4 threads)"
run env API="$API" KUBE_CONTEXT="$KCTX" SECRETS_FILE="$GEN/secrets.env" APPLY_DIR="$GEN/k8s" OUT_DIR="$GEN/rollout" \
  "$ROOT/scripts/rollout-test.sh" gallery-service
echo "record the outputs in docs/aws-evidence.md"
