#!/usr/bin/env bash
# Offline test of scripts/cd/eks-api-access.sh with fake `aws` and `curl` on PATH (no AWS, no network).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
mkdir -p "$T/bin"
pass=0; failn=0
ok() { echo "PASS: $*"; pass=$((pass + 1)); }
bad() { echo "FAIL: $*"; failn=$((failn + 1)); }

cat > "$T/bin/aws" <<'FAKE'
#!/usr/bin/env bash
# Fake AWS CLI: cluster state in $FAKE/{cidrs,pub,status}; every call logged to $FAKE/calls.
echo "$*" >> "$FAKE/calls"
case "$2" in
  describe-cluster)
    python3 -I -c 'import json,sys; c=open(sys.argv[1]).read().split(); print(json.dumps({"cluster":{"status":sys.argv[3],
      "endpoint":"https://fake.eks","resourcesVpcConfig":{"endpointPublicAccess":sys.argv[2]=="true","publicAccessCidrs":c}}}))' \
      "$FAKE/cidrs" "$(cat "$FAKE/pub")" "$(cat "$FAKE/status")" ;;
  update-cluster-config)
    [[ -f "$FAKE/update_fails_call" ]] && { echo "ResourceInUseException" >&2; exit 254; }
    for ((i=1; i<=$#; i++)); do [[ "${!i}" == --resources-vpc-config ]] && { j=$((i+1)); body="${!j}"; }; done
    # A Failed update changes nothing, like EKS; otherwise the new list applies.
    [[ "$(cat "$FAKE/final_status")" == Failed ]] || \
      python3 -I -c 'import json,sys; print(" ".join(json.loads(sys.argv[1])["publicAccessCidrs"]))' "$body" > "$FAKE/cidrs"
    echo 0 > "$FAKE/polls"; echo upd-123 ;;
  describe-update)
    if [[ "$*" == *"update.errors"* ]]; then echo "simulated error"; exit 0; fi
    n=$(( $(cat "$FAKE/polls") + 1 )); echo $n > "$FAKE/polls"
    if (( n < 2 )); then echo InProgress; else cat "$FAKE/final_status"; fi ;;
  *) echo "fake aws: unexpected $*" >&2; exit 2 ;;
esac
FAKE
cat > "$T/bin/curl" <<'FAKE'
#!/usr/bin/env bash
if [[ "$*" == *checkip* ]]; then cat "$FAKE/ip"; else printf 401; fi
FAKE
chmod +x "$T/bin/aws" "$T/bin/curl"

reset() {  # reset "<cidrs>" [pub] [status] [final]
  rm -rf "$T/f"; mkdir -p "$T/f"
  echo "$1" > "$T/f/cidrs"; echo "${2:-true}" > "$T/f/pub"; echo "${3:-ACTIVE}" > "$T/f/status"
  echo "${4:-Successful}" > "$T/f/final_status"; echo "203.0.113.7" > "$T/f/ip"; : > "$T/f/calls"
}
run() { env PATH="$T/bin:$PATH" FAKE="$T/f" EKS_CLUSTER=photo-gallery AWS_REGION=us-east-1 STATE_FILE="$T/f/state" \
        POLL_SECONDS=1 MAX_WAIT_SECONDS=2 "$ROOT/scripts/cd/eks-api-access.sh" "$@" > "$T/out" 2>&1; }
cidrs() { cat "$T/f/cidrs"; }
updates() { grep -c update-cluster-config "$T/f/calls" || true; }

reset "198.51.100.10/32"
run add && [[ "$(cidrs)" == "198.51.100.10/32 203.0.113.7/32" ]] && ok "add appends the runner /32, keeps the developer CIDR" || { bad "add: $(cidrs)"; cat "$T/out"; }
run remove && [[ "$(cidrs)" == "198.51.100.10/32" ]] && ok "remove restores the original list" || { bad "remove: $(cidrs)"; cat "$T/out"; }
run remove && [[ "$(updates)" == 2 ]] && ok "second remove is a no-op" || bad "second remove made an update"

reset "198.51.100.10/32 203.0.113.7/32"
run add && [[ "$(updates)" == 0 ]] && ok "already allowed: no update" || bad "updated an already-allowed CIDR"
run remove && [[ "$(cidrs)" == "198.51.100.10/32 203.0.113.7/32" ]] && ok "never removes a CIDR it did not add" || bad "removed a pre-existing CIDR"

reset "0.0.0.0/0"
run add && [[ "$(updates)" == 0 ]] && ok "open endpoint: no update, nothing added" || bad "changed an open endpoint"

reset "198.51.100.10/32" false
if run add; then bad "public endpoint disabled should fail"; else ok "public endpoint disabled: refuses"; fi

reset "198.51.100.10/32" true UPDATING
if run add; then bad "non-ACTIVE cluster should fail"; else [[ "$(updates)" == 0 ]] && ok "cluster not ACTIVE: refuses, no update"; fi

reset "198.51.100.10/32" true ACTIVE Failed
if run add; then bad "failed update should fail"; else grep -q "simulated error" "$T/out" && ok "failed update: exits non-zero with the AWS errors"; fi
run remove && [[ "$(cidrs)" == "198.51.100.10/32" && ! -f "$T/f/state" ]] && ok "cleanup after a failed add: nothing applied, nothing removed, state cleared" || { bad "cleanup: $(cidrs)"; cat "$T/out"; }

reset "198.51.100.10/32" true ACTIVE InProgress
if run add; then bad "stuck update should time out"; else grep -q "still InProgress" "$T/out" && ok "stuck update: times out"; fi

reset "198.51.100.10/32"; echo "not-an-ip" > "$T/f/ip"
if run add; then bad "bad IP should fail"; else [[ "$(updates)" == 0 ]] && ok "unknown runner IP: refuses, no update"; fi

reset "198.51.100.10/32"; echo "203.0.113.7/32" > "$T/f/state"; echo "203.0.113.7/32" > "$T/f/cidrs"
if run remove; then bad "must not empty the list"; else [[ "$(cidrs)" == "203.0.113.7/32" ]] && ok "refuses to leave publicAccessCidrs empty"; fi

echo "== $pass passed, $failn failed"
[[ "$failn" == 0 ]]
