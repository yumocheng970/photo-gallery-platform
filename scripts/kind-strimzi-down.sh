#!/usr/bin/env bash
# Reverts scripts/kind-strimzi-up.sh: deletes the Strimzi Kafka resources and operator from namespace photo-gallery,
# then re-applies the plain-Kafka setup with scripts/kind-up.sh (same image tag). Postgres data and the plain Kafka
# PVC are untouched.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CTX=kind-photo-gallery
NS=photo-gallery
k() { kubectl --context "$CTX" -n "$NS" "$@"; }

k delete kafkauser,kafkatopic --all --ignore-not-found --wait=true
k delete kafka photo-kafka --ignore-not-found --wait=true
k delete kafkanodepool dual-role --ignore-not-found --wait=true
k delete deployment strimzi-cluster-operator --ignore-not-found
k scale statefulset/kafka --replicas=1
"$ROOT/scripts/kind-up.sh" "$(cat "$ROOT/deploy/k8s/kind/.generated/image-tag")"
