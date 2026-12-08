#!/usr/bin/env bash
# Rolls the three service Deployments to one image tag, verifies the result, and rolls back on any failure.
# Used by .github/workflows/cd.yml against EKS; works against any cluster that already runs the stack (tested on
# kind). It only changes Deployment images: secrets, Kafka, Postgres and the manifests themselves are provisioned
# separately (scripts/aws/40-k8s.sh), so CD never needs or sees application secrets.
#
# Env:
#   IMAGE_PREFIX      required, e.g. <registry>/photo-gallery  -> image = $IMAGE_PREFIX/<deployment>:$TAG
#   TAG               required, the git commit SHA
#   KUBE_CONTEXT      optional kubectl context (default: current context)
#   NAMESPACE         default photo-gallery
#   DEPLOYMENTS       default "notification-worker gallery-service gateway" (rolled in this order)
#   ROLLOUT_TIMEOUT   default 600s, per Deployment
#   KUBECTL_EXTRA     optional extra kubectl args (tests use --as/--as-group to run with the CD RBAC only)
#   SUMMARY_FILE      optional markdown summary output (the workflow passes $GITHUB_STEP_SUMMARY)
#
# Exit codes: 0 deployed and verified (or already at TAG) | 1 failed, rolled back to the previous images |
#             2 failed AND rollback failed (manual action needed) | 3 Kubernetes API unreachable |
#             4 not authorized (EKS access entry / RBAC) | 5 Deployment missing (stack not provisioned) | 64 usage
set -euo pipefail

: "${IMAGE_PREFIX:?IMAGE_PREFIX is required}" "${TAG:?TAG is required}"
[[ "$TAG" =~ ^[0-9a-f]{7,40}$ || "${ALLOW_ANY_TAG:-}" == yes ]] || { echo "TAG must be a git commit SHA, got '$TAG'" >&2; exit 64; }
NAMESPACE="${NAMESPACE:-photo-gallery}"
read -r -a DEPLOYS <<< "${DEPLOYMENTS:-notification-worker gallery-service gateway}"
ROLLOUT_TIMEOUT="${ROLLOUT_TIMEOUT:-600s}"
read -r -a EXTRA <<< "${KUBECTL_EXTRA:-}"
SUMMARY_FILE="${SUMMARY_FILE:-/dev/null}"

KC=(kubectl -n "$NAMESPACE")
[[ -n "${KUBE_CONTEXT:-}" ]] && KC+=(--context "$KUBE_CONTEXT")
KC+=("${EXTRA[@]}")
kc() { "${KC[@]}" "$@"; }
log() { echo "== $*"; }
summary() { echo "$*" >> "$SUMMARY_FILE"; }
image_of() { kc get deployment "$1" -o "jsonpath={.spec.template.spec.containers[?(@.name==\"$1\")].image}"; }

# ---- 1. preflight: reachability, permissions, current state (nothing changes yet) ----
log "preflight"
if ! kc version --request-timeout=15s >/dev/null 2>&1; then
  cat >&2 <<'MSG'
FAIL: the Kubernetes API is not reachable from here.
On EKS the public endpoint only accepts the CIDRs in publicAccessCidrs (the developer's IP by default), so a
GitHub-hosted runner is refused unless the workflow ran with api_access=temporary-runner-ip, or the developer
allowed the runner some other way. See docs/cd.md ("EKS API networking").
MSG
  exit 3
fi
denied=()
checks=("list replicasets" "list pods" "list events")
for d in "${DEPLOYS[@]}"; do checks+=("get deployments/$d" "patch deployments/$d"); done
for svc in gateway gallery-service; do
  [[ " ${DEPLOYS[*]} " == *" $svc "* ]] && checks+=("get services/$svc:http --subresource=proxy")
done
for check in "${checks[@]}"; do
  # shellcheck disable=SC2086  # split "verb resource [flags]"
  [[ "$(kc auth can-i $check 2>/dev/null || true)" == yes ]] || denied+=("$check")
done
if ((${#denied[@]})); then
  echo "FAIL: not authorized in namespace $NAMESPACE: ${denied[*]}" >&2
  echo "On EKS: the deploy role needs its access entry (scripts/aws/45-cd-access.sh) and deploy/k8s/eks/cd-rbac.yaml." >&2
  exit 4
fi
declare -A PREV TARGET
for d in "${DEPLOYS[@]}"; do
  if ! PREV[$d]="$(image_of "$d" 2>/dev/null)" || [[ -z "${PREV[$d]}" ]]; then
    echo "FAIL: deployment/$d (container $d) not found in $NAMESPACE; provision the stack first (scripts/aws/40-k8s.sh)" >&2
    exit 5
  fi
  TARGET[$d]="$IMAGE_PREFIX/$d:$TAG"
  echo "  $d: ${PREV[$d]} -> ${TARGET[$d]}"
done
summary "### Deploy \`$TAG\` to namespace \`$NAMESPACE\`"
summary ""
summary "| Deployment | Before | After |"
summary "|---|---|---|"

# ---- 2. diagnostics + rollback helpers ----
diagnose() {
  local d="$1"
  echo "---- diagnostics for deployment/$d ----" >&2
  kc rollout history "deployment/$d" 2>&1 | tail -5 >&2 || true
  kc get pods -l "app.kubernetes.io/name=$d" -o wide >&2 || true
  kc get events --sort-by=.lastTimestamp 2>/dev/null | grep -E "$d|Failed|BackOff|Unhealthy" | tail -15 >&2 || true
  local p
  for p in $(kc get pods -l "app.kubernetes.io/name=$d" -o jsonpath='{range .items[?(@.status.containerStatuses[0].ready==false)]}{.metadata.name}{" "}{end}' 2>/dev/null); do
    echo "-- last log lines of $p --" >&2
    kc logs "$p" --tail=30 2>&1 | tail -30 >&2 || true
  done
}
CHANGED=()
rollback() {
  local failed=0 d i
  log "ROLLBACK to the images recorded before this deploy (newest change first)"
  for ((i=${#CHANGED[@]}-1; i>=0; i--)); do
    d="${CHANGED[$i]}"
    echo "  $d -> ${PREV[$d]}"
    if ! { kc set image "deployment/$d" "$d=${PREV[$d]}" >/dev/null && kc rollout status "deployment/$d" --timeout="$ROLLOUT_TIMEOUT"; }; then
      echo "  ROLLBACK FAILED for $d" >&2; failed=1
    fi
  done
  return $failed
}
fail_and_rollback() {
  echo "DEPLOY FAILED: $*" >&2
  summary ""; summary "**Failed:** $*"
  if rollback; then
    summary "**Rolled back** to the previous images."
    echo "rolled back to the previous images" >&2; exit 1
  fi
  summary "**ROLLBACK FAILED: manual action needed.** Previous images are listed above."
  exit 2
}

# ---- 3. roll each Deployment, one at a time ----
for d in "${DEPLOYS[@]}"; do
  if [[ "${PREV[$d]}" == "${TARGET[$d]}" ]]; then
    log "$d already runs ${TARGET[$d]} (no change)"
  else
    log "rolling $d"
    CHANGED+=("$d")
    kc set image "deployment/$d" "$d=${TARGET[$d]}" >/dev/null || fail_and_rollback "kubectl set image $d"
    if ! kc rollout status "deployment/$d" --timeout="$ROLLOUT_TIMEOUT"; then
      diagnose "$d"
      fail_and_rollback "deployment/$d did not finish rolling out within $ROLLOUT_TIMEOUT"
    fi
  fi
done

# ---- 4. verify what is actually running ----
log "verify"
for d in "${DEPLOYS[@]}"; do
  read -r gen obs want upd ready avail < <(kc get deployment "$d" -o \
    jsonpath='{.metadata.generation} {.status.observedGeneration} {.spec.replicas} {.status.updatedReplicas} {.status.readyReplicas} {.status.availableReplicas}{"\n"}')
  [[ "$(image_of "$d")" == "${TARGET[$d]}" ]] || fail_and_rollback "deployment/$d spec does not reference ${TARGET[$d]}"
  if [[ "$obs" != "$gen" || "$upd" != "$want" || "$ready" != "$want" || "$avail" != "$want" ]]; then
    diagnose "$d"; fail_and_rollback "deployment/$d not fully updated (want=$want updated=$upd ready=$ready available=$avail)"
  fi
  # Every pod of the Deployment that is not already terminating (old pods drain for a while after rollout status
  # returns: preStop + graceful shutdown) must run the target image and be Ready.
  bad="$(kc get pods -l "app.kubernetes.io/name=$d" -o jsonpath='{range .items[*]}{.spec.containers[0].image}|{.status.containerStatuses[0].ready}|{.metadata.deletionTimestamp}{"\n"}{end}' \
         | awk -F'|' -v img="${TARGET[$d]}" 'NF && $3 == "" && ($1 != img || $2 != "true")' | wc -l)"
  [[ "$bad" == 0 ]] || { diagnose "$d"; fail_and_rollback "deployment/$d has $bad pod(s) not Ready on ${TARGET[$d]}"; }
  echo "  ok: $d $ready/$want ready on ${TARGET[$d]}"
  summary "| $d | \`${PREV[$d]##*/}\` | \`${TARGET[$d]##*/}\` ($ready/$want ready) |"
done
# Health through the API server's service proxy: works with the NodePort closed to the runner.
for svc in gateway gallery-service; do
  [[ " ${DEPLOYS[*]} " == *" $svc "* ]] || continue
  body="$(kc get --raw "/api/v1/namespaces/$NAMESPACE/services/$svc:http/proxy/actuator/health/readiness" 2>&1 || true)"
  [[ "$body" == *'"status":"UP"'* ]] || fail_and_rollback "$svc readiness through the service proxy: ${body:0:200}"
  echo "  ok: $svc /actuator/health/readiness UP"
done
summary ""; summary "Verified: rollouts complete, every pod Ready on the new image, gateway and gallery-service readiness UP."
echo "DEPLOY OK: ${DEPLOYS[*]} at $TAG"
