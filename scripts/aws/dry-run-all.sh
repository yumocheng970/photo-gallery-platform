#!/usr/bin/env bash
# Prints every command of the full deploy + teardown without touching AWS (refuses to run with CONFIRM_AWS=yes).
set -euo pipefail
[[ "${CONFIRM_AWS:-}" != yes ]] || { echo "dry-run-all never runs live; unset CONFIRM_AWS" >&2; exit 2; }
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
for s in 00-preflight 10-base 15-github-oidc 20-cluster 30-network 40-k8s 45-cd-access 50-lambda 60-connectivity 70-trigger 80-demo 90-teardown 99-verify-teardown; do
  echo; echo "################ $s ################"
  "$DIR/$s.sh"
done
