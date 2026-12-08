#!/usr/bin/env bash
# Exercises scripts/cd/deploy.sh against the LOCAL kind cluster, with the CD RBAC (deploy/k8s/eks/cd-rbac.yaml)
# enforced through impersonation, so the permissions are tested by a real API server. No AWS involved.
#   scripts/cd/test-deploy-kind.sh <tag-to-deploy>
# <tag-to-deploy> must exist locally as photo-gallery/{gallery-service,gateway,notification-worker}:<tag> and differ
# from what kind runs now; it is loaded into kind. The cluster is put back on its original images at the end.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CTX="${KUBE_CONTEXT:-kind-photo-gallery}"
NEW="${1:?usage: $0 <tag-to-deploy>}"
DEPLOY="$ROOT/scripts/cd/deploy.sh"
AS=(--as=github-cd-test --as-group=photo-gallery-deployers)
SVCS=(notification-worker gallery-service gateway)
pass=0; failn=0
ok() { echo "PASS: $*"; pass=$((pass + 1)); }
bad() { echo "FAIL: $*"; failn=$((failn + 1)); }
k() { kubectl --context "$CTX" -n photo-gallery "$@"; }
img() { k get deployment "$1" -o jsonpath='{.spec.template.spec.containers[0].image}'; }
expect_exit() {  # expect_exit <code> <label> <env...> -- runs deploy.sh
  local want="$1" label="$2"; shift 2
  local got=0
  env "$@" KUBE_CONTEXT="$CTX" ALLOW_ANY_TAG=yes "$DEPLOY" > "$LOG" 2>&1 || got=$?
  if [[ "$got" == "$want" ]]; then ok "$label (exit $got)"; else bad "$label: exit $got, want $want"; tail -25 "$LOG"; fi
}
LOG="$(mktemp)"
ORIG="$(img gateway)"; ORIG_TAG="${ORIG##*:}"
for s in "${SVCS[@]}"; do [[ "$(img "$s")" == "photo-gallery/$s:$ORIG_TAG" ]] || { echo "kind is not on one common tag; aborting" >&2; exit 2; }; done
[[ "$ORIG_TAG" != "$NEW" ]] || { echo "pick a tag different from the running one ($ORIG_TAG)" >&2; exit 2; }
echo "kind runs $ORIG_TAG; test deploys $NEW"

cleanup() {
  echo "== restore $ORIG_TAG and remove the test RBAC"
  KUBE_CONTEXT="$CTX" ALLOW_ANY_TAG=yes IMAGE_PREFIX=photo-gallery TAG="$ORIG_TAG" "$DEPLOY" > "$LOG" 2>&1 \
    && echo "restored" || { echo "RESTORE FAILED"; tail -20 "$LOG"; }
  kubectl --context "$CTX" delete -f "$ROOT/deploy/k8s/eks/cd-rbac.yaml" --ignore-not-found >/dev/null
  rm -f "$LOG"
}
trap cleanup EXIT

for s in "${SVCS[@]}"; do kind load docker-image --name photo-gallery "photo-gallery/$s:$NEW" >/dev/null; done
kubectl --context "$CTX" apply -f "$ROOT/deploy/k8s/eks/cd-rbac.yaml" >/dev/null

echo "== 1. a user without the deployers group is refused before anything changes"
expect_exit 4 "unauthorized identity" KUBECTL_EXTRA="--as=someone-else" IMAGE_PREFIX=photo-gallery TAG="$NEW"
[[ "$(img gateway)" == "$ORIG" ]] && ok "nothing changed" || bad "image changed after refusal"

echo "== 2. CD identity (RBAC only) deploys a real new version"
expect_exit 0 "deploy $NEW" KUBECTL_EXTRA="${AS[*]}" IMAGE_PREFIX=photo-gallery TAG="$NEW"
for s in "${SVCS[@]}"; do [[ "$(img "$s")" == "photo-gallery/$s:$NEW" ]] && ok "$s on $NEW" || bad "$s is $(img "$s")"; done
grep -q "gateway /actuator/health/readiness UP" "$LOG" && ok "readiness via service proxy" || bad "no proxy health line"

echo "== 3. running it again is a no-op"
expect_exit 0 "re-run" KUBECTL_EXTRA="${AS[*]}" IMAGE_PREFIX=photo-gallery TAG="$NEW"
[[ "$(grep -c 'no change' "$LOG")" == 3 ]] && ok "3 deployments unchanged" || bad "re-run changed something"

echo "== 4. an image that cannot be pulled: rollout times out, everything goes back to $NEW"
expect_exit 1 "broken image rolled back" KUBECTL_EXTRA="${AS[*]}" IMAGE_PREFIX=photo-gallery TAG=0000000 ROLLOUT_TIMEOUT=60s
grep -q "ROLLBACK" "$LOG" && grep -q "diagnostics for deployment/notification-worker" "$LOG" && ok "diagnostics + rollback logged" || bad "missing diagnostics/rollback output"
for s in "${SVCS[@]}"; do [[ "$(img "$s")" == "photo-gallery/$s:$NEW" ]] && ok "$s back on $NEW" || bad "$s is $(img "$s")"; done
[[ "$(k get deploy notification-worker -o jsonpath='{.status.readyReplicas}')" == 1 ]] && ok "notification-worker Ready after rollback" || bad "notification-worker not Ready"

echo "== 5. unreachable API server"
KCFG="$(mktemp)"
printf 'apiVersion: v1\nkind: Config\nclusters: [{name: x, cluster: {server: "https://127.0.0.1:1"}}]\nusers: [{name: x, user: {}}]\ncontexts: [{name: x, context: {cluster: x, user: x}}]\ncurrent-context: x\n' > "$KCFG"
got=0; KUBECONFIG="$KCFG" IMAGE_PREFIX=photo-gallery TAG=1234567 "$DEPLOY" > "$LOG" 2>&1 || got=$?
[[ "$got" == 3 ]] && ok "unreachable API (exit 3)" || bad "unreachable API: exit $got"
rm -f "$KCFG"

echo "== 6. missing Deployment (admin identity, so RBAC is not what stops it)"
expect_exit 5 "missing deployment" DEPLOYMENTS=does-not-exist IMAGE_PREFIX=photo-gallery TAG="$NEW"

echo "== $pass passed, $failn failed"
[[ "$failn" == 0 ]]
