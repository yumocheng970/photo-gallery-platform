#!/usr/bin/env bash
# Measured rolling-restart test on kind: runs closed-loop API load through the gateway while one Deployment is
# restarted (kubectl rollout restart), then reports every failed request and the latency distribution.
# Results describe THIS run on THIS laptop (single-node kind), not a general zero-downtime guarantee.
#
# Usage: scripts/rollout-test.sh <gallery-service|gateway> [--without-prestop] [threads]
#   --without-prestop  first remove the preStop sleep from the Deployment (an unmeasured rollout), measure the
#                      restart of pods that have NO preStop, then restore the manifests (another unmeasured rollout).
#                      Used to measure what the preStop hook is for.
# Output: summary on stdout; raw per-request results under $OUT_DIR (default: a new temp directory).
# Env (defaults = kind): KUBE_CONTEXT (kind-photo-gallery), SECRETS_FILE (deploy/k8s/kind/.generated/secrets.env),
#   APPLY_DIR (kustomization re-applied after --without-prestop; deploy/k8s/kind/.generated), API (http://localhost:8080).
#   scripts/aws/80-demo.sh sets them for EKS.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TARGET="${1:?usage: rollout-test.sh <gallery-service|gateway> [--without-prestop] [threads]}"
shift
case "$TARGET" in gallery-service|gateway) ;; *) echo "unknown deployment $TARGET" >&2; exit 2 ;; esac
WITHOUT_PRESTOP=false
if [[ "${1:-}" == "--without-prestop" ]]; then WITHOUT_PRESTOP=true; shift; fi
THREADS="${1:-4}"
GEN="$ROOT/deploy/k8s/kind/.generated"
KUBE_CONTEXT="${KUBE_CONTEXT:-kind-photo-gallery}"
SECRETS_FILE="${SECRETS_FILE:-$GEN/secrets.env}"
APPLY_DIR="${APPLY_DIR:-$GEN}"
k() { kubectl --context "$KUBE_CONTEXT" -n photo-gallery "$@"; }

[[ -f "$SECRETS_FILE" ]] || { echo "$SECRETS_FILE missing (kind: run scripts/kind-up.sh first)" >&2; exit 2; }
DEMO_PASSWORD="$(grep '^DEMO_PASSWORD=' "$SECRETS_FILE" | cut -d= -f2-)"
export DEMO_PASSWORD API="${API:-http://localhost:8080}"
OUT_DIR="${OUT_DIR:-$(mktemp -d)}"
mkdir -p "$OUT_DIR"
RESULTS="$OUT_DIR/$TARGET-$(date +%Y%m%dT%H%M%S).json"
STOP="$OUT_DIR/stop"
rm -f "$STOP"

if $WITHOUT_PRESTOP; then
  echo "== removing preStop from $TARGET (unmeasured rollout)"
  k patch deployment "$TARGET" --type=json -p '[{"op":"remove","path":"/spec/template/spec/containers/0/lifecycle"}]'
  k rollout status "deployment/$TARGET" --timeout=300s
fi

echo "== load: $THREADS threads through $API"
python3 "$ROOT/scripts/rollout_load.py" "$RESULTS" "$STOP" "$THREADS" &
LOAD_PID=$!
sleep 10                                   # steady state before the rollout
ROLL_START="$(date +%s.%N)"
k rollout restart "deployment/$TARGET"
k rollout status "deployment/$TARGET" --timeout=300s
ROLL_END="$(date +%s.%N)"
sleep 10                                   # keep loading after the last old pod is gone
touch "$STOP"
wait "$LOAD_PID"

if $WITHOUT_PRESTOP; then
  echo "== restoring manifests (unmeasured rollout)"
  k apply -k "$APPLY_DIR" >/dev/null
  k rollout status "deployment/$TARGET" --timeout=300s
fi

python3 - "$RESULTS" "$ROLL_START" "$ROLL_END" "$TARGET" "$WITHOUT_PRESTOP" <<'PY'
import json, sys
path, start, end, target, without = sys.argv[1], float(sys.argv[2]), float(sys.argv[3]), sys.argv[4], sys.argv[5]
data = json.load(open(path))
res = data["results"]
ok = lambda r: r["outcome"] in ("200", "201")
def pct(xs, p):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(round(p / 100 * (len(xs) - 1))))] if xs else float("nan")
def line(name, rs):
    ms = [r["ms"] for r in rs]
    fails = [r for r in rs if not ok(r)]
    print(f"  {name:<16} requests={len(rs):<6} failed={len(fails):<4} "
          f"p50={pct(ms,50):.0f}ms p95={pct(ms,95):.0f}ms p99={pct(ms,99):.0f}ms max={max(ms):.0f}ms")
during = [r for r in res if start <= r["t"] <= end]
print(f"\nRollout restart of deployment/{target} (preStop {'REMOVED' if without == 'true' else 'sleep 5s'}), "
      f"{data['threads']} threads, rollout took {end - start:.1f}s")
line("whole run", res)
line("during rollout", during)
fails = [r for r in res if not ok(r)]
if fails:
    by = {}
    for r in fails:
        by[r["outcome"]] = by.get(r["outcome"], 0) + 1
    print("  failures by outcome:", ", ".join(f"{k} x{v}" for k, v in sorted(by.items())))
    for r in fails[:20]:
        print(f"    t={r['t'] - start:+7.2f}s  {r['op']:<5}  {r['outcome']}  {r['ms']:.0f}ms")
else:
    print("  no failed requests")
print(f"  raw results: {path}")
PY
