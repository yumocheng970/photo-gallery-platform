#!/usr/bin/env bash
# Temporarily lets THIS machine (a GitHub-hosted runner) reach the EKS public API endpoint, then removes it again.
#   scripts/cd/eks-api-access.sh add      # append <runner public IP>/32 to publicAccessCidrs, wait until applied
#   scripts/cd/eks-api-access.sh remove   # take exactly that CIDR out again (the workflow runs this with always())
# Env: EKS_CLUSTER, AWS_REGION (required); STATE_FILE (default $RUNNER_TEMP/eks-api-access.cidr);
#      POLL_SECONDS (default 15); MAX_WAIT_SECONDS (default 1500).
# Why: the cluster's public endpoint only accepts the developer's IP (deploy/aws/cluster.yaml.tpl), and GitHub-hosted
# runner IPs are not known in advance. Trade-off (docs/cd.md): the deploy role then needs eks:UpdateClusterConfig on
# this one cluster, and each change takes minutes. Only used when the workflow input api_access=temporary-runner-ip.
# It never adds 0.0.0.0/0 and never removes a CIDR it did not add.
set -euo pipefail
: "${EKS_CLUSTER:?}" "${AWS_REGION:?}"
STATE_FILE="${STATE_FILE:-${RUNNER_TEMP:-/tmp}/eks-api-access.cidr}"
POLL_SECONDS="${POLL_SECONDS:-15}"
MAX_WAIT_SECONDS="${MAX_WAIT_SECONDS:-1500}"

cluster_json() { aws eks describe-cluster --name "$EKS_CLUSTER" --region "$AWS_REGION" --output json; }
field() {  # field <json> pub|cidrs|endpoint|status
  python3 -I -c '
import json, sys
c = json.loads(sys.argv[1])["cluster"]; v = c["resourcesVpcConfig"]; f = sys.argv[2]
print({"pub": str(v.get("endpointPublicAccess")).lower(), "cidrs": ",".join(v.get("publicAccessCidrs") or []),
       "endpoint": c.get("endpoint", ""), "status": c.get("status", "")}[f])' "$1" "$2"
}
update_cidrs() {  # update_cidrs a,b,c  -> waits for the update to finish
  local list="$1" body id status waited=0
  body="$(python3 -I -c 'import json,sys; print(json.dumps({"publicAccessCidrs": sys.argv[1].split(",")}))' "$list")"
  id="$(aws eks update-cluster-config --name "$EKS_CLUSTER" --region "$AWS_REGION" --resources-vpc-config "$body" \
        --query update.id --output text)"
  echo "  update $id: publicAccessCidrs -> $list"
  while :; do
    status="$(aws eks describe-update --name "$EKS_CLUSTER" --region "$AWS_REGION" --update-id "$id" --query update.status --output text)"
    case "$status" in
      Successful) echo "  update $id: Successful after ~${waited}s"; return 0 ;;
      Failed|Cancelled)
        aws eks describe-update --name "$EKS_CLUSTER" --region "$AWS_REGION" --update-id "$id" --query update.errors --output text >&2 || true
        echo "FAIL: endpoint update $id: $status" >&2; return 1 ;;
    esac
    if ((waited >= MAX_WAIT_SECONDS)); then echo "FAIL: endpoint update $id still $status after ${waited}s" >&2; return 1; fi
    sleep "$POLL_SECONDS"; waited=$((waited + POLL_SECONDS))
  done
}

case "${1:-}" in
  add)
    ip="$(curl -fsS --max-time 10 https://checkip.amazonaws.com | tr -d '[:space:]')"
    [[ "$ip" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]] || { echo "FAIL: could not determine the runner's public IPv4 ('$ip')" >&2; exit 1; }
    cidr="$ip/32"
    j="$(cluster_json)"
    [[ "$(field "$j" status)" == ACTIVE ]] || { echo "FAIL: cluster $EKS_CLUSTER is $(field "$j" status), not ACTIVE" >&2; exit 1; }
    [[ "$(field "$j" pub)" == true ]] || { echo "FAIL: the public endpoint is disabled; a runner inside the VPC is needed (docs/cd.md)" >&2; exit 1; }
    cur="$(field "$j" cidrs)"
    : > "$STATE_FILE"
    if [[ ",$cur," == *",$cidr,"* || ",$cur," == *",0.0.0.0/0,"* ]]; then
      echo "  runner $cidr is already allowed ($cur); nothing to change"
    else
      echo "$cidr" > "$STATE_FILE"   # written BEFORE the update, so 'remove' cleans up even if waiting fails
      update_cidrs "$cur,$cidr"
    fi
    # The update can report Successful slightly before the endpoint enforces it: wait for any HTTP answer.
    ep="$(field "$j" endpoint)"
    for _ in $(seq 1 24); do
      code="$(curl -sk -o /dev/null -w '%{http_code}' --max-time 5 "$ep/version" || true)"
      [[ "$code" != 000 ]] && { echo "  API endpoint answers (HTTP $code)"; exit 0; }
      sleep 5
    done
    echo "FAIL: API endpoint still unreachable from $cidr" >&2; exit 1
    ;;
  remove)
    cidr="$(cat "$STATE_FILE" 2>/dev/null || true)"
    [[ -n "$cidr" ]] || { echo "  nothing to remove (this run added no CIDR)"; exit 0; }
    cur="$(field "$(cluster_json)" cidrs)"
    new="$(tr ',' '\n' <<< "$cur" | grep -vxF "$cidr" | paste -sd, - || true)"
    if [[ "$new" == "$cur" ]]; then echo "  $cidr is no longer present"; rm -f "$STATE_FILE"; exit 0; fi
    [[ -n "$new" ]] || { echo "FAIL: removing $cidr would leave publicAccessCidrs empty (EKS would mean 0.0.0.0/0); not changing it" >&2; exit 1; }
    update_cidrs "$new"
    rm -f "$STATE_FILE"
    ;;
  *) echo "usage: $0 add|remove" >&2; exit 64 ;;
esac
