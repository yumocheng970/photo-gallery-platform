#!/usr/bin/env bash
# Installs the Strimzi Cluster Operator (pinned release, SHA-256 verified) into a namespace, watching only that
# namespace. Idempotent. Works against any kubectl context (kind rehearsal or EKS).
#
# Usage: scripts/strimzi-install.sh <kube-context> <namespace>
set -euo pipefail

CTX="${1:?usage: strimzi-install.sh <kube-context> <namespace>}"
NS="${2:?usage: strimzi-install.sh <kube-context> <namespace>}"
VERSION=1.3.1
SHA256=557c1452cbf58f80714858b25203cb644de5b15edb1e9adf6bf7fcf8b22a1931   # strimzi-cluster-operator-1.3.1.yaml
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CACHE="$ROOT/deploy/k8s/strimzi/.cache"
FILE="$CACHE/strimzi-cluster-operator-$VERSION.yaml"
URL="https://github.com/strimzi/strimzi-kafka-operator/releases/download/$VERSION/strimzi-cluster-operator-$VERSION.yaml"

mkdir -p "$CACHE"
if [[ ! -f "$FILE" ]]; then
  curl -fsSL --proto '=https' -o "$FILE.tmp" "$URL"
  mv "$FILE.tmp" "$FILE"
fi
echo "$SHA256  $FILE" | sha256sum -c --quiet || { echo "checksum mismatch for $FILE" >&2; rm -f "$FILE"; exit 1; }

kubectl --context "$CTX" get namespace "$NS" >/dev/null 2>&1 || kubectl --context "$CTX" create namespace "$NS"
# The release file installs into namespace "myproject"; RoleBindings must name the namespace the operator runs in.
sed "s/namespace: myproject/namespace: $NS/" "$FILE" | kubectl --context "$CTX" -n "$NS" apply --server-side -f - >/dev/null
kubectl --context "$CTX" -n "$NS" rollout status deployment/strimzi-cluster-operator --timeout=300s
echo "Strimzi $VERSION operator ready in namespace $NS (context $CTX)"
