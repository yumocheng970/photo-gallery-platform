#!/usr/bin/env bash
# Simulated-failure tests for 90-teardown.sh / 99-verify-teardown.sh. NO AWS API CALLS:
#   - aws / eksctl / kubectl are replaced by scripts/aws/test/fake_cloud.py (JSON "cloud state") on a private PATH;
#   - the scripts run from a throw-away copy of the repo layout with a test config (fake account 111122223333);
#   - as a second barrier, AWS config/credential files point to /dev/null and all HTTP(S) goes to a dead proxy.
# Usage: scripts/aws/test-teardown.sh            (exit 0 = all scenarios passed)
set -euo pipefail

SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/repo/scripts/aws" "$WORK/repo/deploy/aws" "$WORK/bin"
cp "$SRC"/scripts/aws/*.sh "$WORK/repo/scripts/aws/"
cp "$SRC/deploy/aws/config.env.example" "$WORK/repo/deploy/aws/"
cat > "$WORK/repo/deploy/aws/config.env" <<'EOF'
AWS_REGION=us-east-1
AZ1=us-east-1a
AZ2=us-east-1b
CLUSTER=photo-gallery
AWS_ACCOUNT_ID=111122223333
K8S_VERSION=1.37
MY_IP_CIDR=198.51.100.7/32
AWS_PROFILE=
EOF
for t in aws eksctl kubectl; do ln -s "$SRC/scripts/aws/test/fake_cloud.py" "$WORK/bin/$t"; done
chmod +x "$SRC/scripts/aws/test/fake_cloud.py"

export PATH="$WORK/bin:$PATH" KUBECONFIG="$WORK/kubeconfig"
export AWS_CONFIG_FILE=/dev/null AWS_SHARED_CREDENTIALS_FILE=/dev/null AWS_EC2_METADATA_DISABLED=true
export HTTPS_PROXY=http://127.0.0.1:9 HTTP_PROXY=http://127.0.0.1:9 https_proxy=http://127.0.0.1:9 http_proxy=http://127.0.0.1:9
export ENI_WAIT_SECONDS=0 STACK_RETRY_SECONDS=0 CREATE_WAIT_SECONDS=0
for t in aws eksctl kubectl; do
  [[ "$(command -v "$t")" == "$WORK/bin/$t" ]] || { echo "SAFETY: $t does not resolve to the fake" >&2; exit 2; }
done

PASS=0; FAILS=0
B=photo-gallery-demo-111122223333-us-east-1
full_state() {  # a complete deployment, as 10-80 would leave it
  cat <<EOF
{"account": "111122223333",
 "buckets": {"$B": {}},
 "functions": {"photo-gallery-image-lambda": {"tags": {"project": "photo-gallery"}}},
 "log_groups": {"/aws/lambda/photo-gallery-image-lambda": {"tags": {"project": "photo-gallery"}}},
 "queues": {"photo-gallery-image-lambda-failures": {"tags": {"project": "photo-gallery"}}},
 "cluster": {"status": "ACTIVE", "sg": "sg-cluster"},
 "contexts": ["eks-photo-gallery"],
 "k8s": {"lb_services": []},
 "vpcs": {"vpc-1": {"cluster": "photo-gallery"}},
 "sgs": {"sg-lambda": {"vpc": "vpc-1", "name": "photo-gallery-image-lambda", "tags": {"project": "photo-gallery"}, "enis": 2}},
 "endpoints": {"vpce-1": {"vpc": "vpc-1", "tags": {"project": "photo-gallery"}}},
 "stacks": {
   "eksctl-photo-gallery-nodegroup-ng-m7i-flex-large": {"status": "CREATE_COMPLETE", "tags": {"alpha.eksctl.io/cluster-name": "photo-gallery"}, "owns_instances": true},
   "eksctl-photo-gallery-addon-iamserviceaccount-photo-gallery-gallery-service": {"status": "CREATE_COMPLETE", "tags": {"alpha.eksctl.io/cluster-name": "photo-gallery"}},
   "eksctl-photo-gallery-cluster": {"status": "CREATE_COMPLETE", "tags": {"alpha.eksctl.io/cluster-name": "photo-gallery"}, "owns_vpcs": ["vpc-1"], "owns_cluster": true}},
 "oidc": {"arn:aws:iam::111122223333:oidc-provider/oidc.eks.us-east-1.amazonaws.com/id/ABC": {"cluster": "photo-gallery"}},
 "repos": {"photo-gallery/gallery-service": {"tags": {"project": "photo-gallery"}},
           "photo-gallery/gateway": {"tags": {"project": "photo-gallery"}},
           "photo-gallery/notification-worker": {"tags": {"project": "photo-gallery"}}},
 "roles": {"photo-gallery-image-lambda": {"tags": {"project": "photo-gallery"},
           "attached": ["arn:aws:iam::aws:policy/service-role/AWSLambdaVPCAccessExecutionRole"], "inline": ["image-lambda-s3-sqs"]}},
 "instances": ["i-1", "i-2"]}
EOF
}
empty_state() {
  echo '{"account": "111122223333", "buckets": {}, "functions": {}, "log_groups": {}, "queues": {}, "cluster": null,
   "contexts": [], "vpcs": {}, "sgs": {}, "endpoints": {}, "stacks": {}, "oidc": {}, "repos": {}, "roles": {}, "instances": []}'
}
# patch_state <python statements on dict S>
patch_state() { python3 -I -c "import json,sys; S=json.load(open(sys.argv[1])); exec(sys.argv[2]); json.dump(S, open(sys.argv[1],'w'))" "$FAKE_STATE" "$1"; }

# scenario <name> <expected exit> <state-setup-function> [patch]: runs 90-teardown.sh live against the fake.
scenario() {
  local name="$1" want="$2"; shift 2
  export FAKE_STATE="$WORK/$name.state.json" FAKE_LOG="$WORK/$name.calls.log"
  "$1" > "$FAKE_STATE"; : > "$FAKE_LOG"
  [[ -n "${2:-}" ]] && patch_state "$2"
  rm -f "$WORK/repo/deploy/aws/.generated/state.env"
  set +e
  CONFIRM_AWS=yes "$WORK/repo/scripts/aws/90-teardown.sh" > "$WORK/$name.out" 2>&1
  GOT=$?
  set -e
  OUT="$WORK/$name.out"
  check "$name: exit $want" test "$GOT" -eq "$want"
}
check() {  # check <description> <command...>
  local what="$1"; shift
  if "$@"; then PASS=$((PASS + 1)); echo "  pass  $what"
  else FAILS=$((FAILS + 1)); echo "  FAIL  $what"; echo "------ output of last scenario:"; tail -40 "$OUT"; echo "------"; fi
}
has() { grep -qF -- "$1" "$OUT"; }
lacks() { ! grep -qF -- "$1" "$OUT"; }
state_empty() {  # nothing of the deployment left in the fake cloud (stacks may be DELETE_COMPLETE)
  python3 -I -c "
import json,sys; S=json.load(open(sys.argv[1]))
left=[k for k in ('buckets','functions','log_groups','queues','vpcs','sgs','endpoints','oidc','repos','roles','instances') if S.get(k)]
left+=[n for n,d in S['stacks'].items() if d['status']!='DELETE_COMPLETE']
left+=(['cluster'] if S.get('cluster') else [])
sys.exit(1 if left else 0)" "$FAKE_STATE"
}
no_destructive_calls() { ! grep -q '"kind": "delete"\|"kind": "mutate"' "$FAKE_LOG"; }
order_ok() {  # dependent stacks were deleted before the cluster stack
  python3 -I -c "
import json,sys; o=json.load(open(sys.argv[1])).get('stack_delete_order',[])
c=[i for i,n in enumerate(o) if n.endswith('-cluster')]; d=[i for i,n in enumerate(o) if not n.endswith('-cluster')]
sys.exit(0 if c and d and max(d) < min(c) else 1)" "$FAKE_STATE"
}

echo "== 1. nothing deployed: idempotent no-op"
scenario empty 0 empty_state
check "reports complete" has "TEARDOWN COMPLETE"
check "no destructive call" no_destructive_calls

echo "== 2. full deployment, eksctl works, Lambda ENIs released after polling"
scenario happy 0 full_state
check "reports complete" has "TEARDOWN COMPLETE"
check "everything deleted" state_empty
check "waited for ENIs" has "waiting for Lambda ENI(s)"

echo "== 3. EKS creation failed: no cluster, cluster stack ROLLBACK_COMPLETE, no context, eksctl delete fails"
scenario failed_create 0 full_state 'S["cluster"]=None; S["contexts"]=[]; S["vpcs"]={}; S["sgs"]={}; S["endpoints"]={}; S["instances"]=[]; S["oidc"]={}
S["stacks"]={"eksctl-photo-gallery-cluster": {"status": "ROLLBACK_COMPLETE", "tags": {"alpha.eksctl.io/cluster-name": "photo-gallery"}}}
S["eksctl_delete_fails"]=True; S["functions"]={}; S["log_groups"]={}; S["queues"]={}'
check "skips Kubernetes step" has "no ACTIVE cluster: skipping"
check "eksctl failure is a warning, not an abort" has "eksctl delete cluster failed; continuing"
check "CloudFormation fallback deleted the stack" has "deleted: eksctl-photo-gallery-cluster"
check "later steps still ran (bucket, ECR, role gone)" state_empty
check "reports complete" has "TEARDOWN COMPLETE"

echo "== 4. Strimzi + namespace deletion time out, eksctl fails, dependent stacks exist"
scenario k8s_failures 0 full_state 'S["k8s"]={"fail_strimzi": True, "fail_namespace": True}; S["eksctl_delete_fails"]=True'
check "namespace timeout is a warning" has "namespace photo-gallery not deleted within 300 s"
check "Strimzi timeout is a warning" has "Strimzi resources not deleted cleanly"
check "dependent stacks deleted before the cluster stack" order_ok
check "everything deleted" state_empty
check "reports complete" has "TEARDOWN COMPLETE"

echo "== 5. cluster stack DELETE_FAILED twice (blocked resource): must not claim success"
scenario delete_failed 1 full_state 'S["eksctl_delete_fails"]=True
S["stacks"]["eksctl-photo-gallery-cluster"]["fail_delete"]=2
S["stacks"]["eksctl-photo-gallery-cluster"]["blocked"]=[["ControlPlaneSecurityGroup","AWS::EC2::SecurityGroup","sg-0abc","resource sg-0abc has a dependent object"]]'
check "reports incomplete" has "TEARDOWN INCOMPLETE"
check "does not report complete" lacks "TEARDOWN COMPLETE"
check "lists the DELETE_FAILED resource" has "ControlPlaneSecurityGroup"
check "shows the reason" has "has a dependent object"
check "prints recovery steps" has "Safe recovery"
check "retried once" has "retrying once"
check "later steps still ran (bucket deleted)" python3 -I -c "import json,sys; sys.exit(1 if json.load(open(sys.argv[1]))['buckets'] else 0)" "$FAKE_STATE"
echo "   ...re-run after the blocker is gone (idempotency)"
set +e; CONFIRM_AWS=yes "$WORK/repo/scripts/aws/90-teardown.sh" > "$WORK/rerun.out" 2>&1; GOT=$?; set -e; OUT="$WORK/rerun.out"
check "re-run: exit 0" test "$GOT" -eq 0
check "re-run: everything deleted" state_empty
check "re-run: reports complete" has "TEARDOWN COMPLETE"

echo "== 6. credentials for a different account: refuse before any destructive call"
scenario wrong_account 2 full_state 'S["account"]="999999999999"'
check "refuses" has "refusing: credentials are for account 999999999999"
check "no destructive call" no_destructive_calls

echo "== 7. resources not owned by this deployment are left alone"
scenario foreign 1 full_state 'S["eksctl_delete_fails"]=True
S["stacks"]={"eksctl-photo-gallery-cluster": {"status": "CREATE_COMPLETE", "tags": {"alpha.eksctl.io/cluster-name": "someone-else"}}}
S["repos"]["photo-gallery/gateway"]["tags"]={}; S["roles"]["photo-gallery-image-lambda"]["tags"]={"project": "other"}'
check "foreign stack not deleted" has "not tagged alpha.eksctl.io/cluster-name=photo-gallery"
check "untagged repo not deleted" has "photo-gallery/gateway is not tagged"
check "foreign-tagged role not deleted" has "role photo-gallery-image-lambda is not tagged"
check "stack still present" python3 -I -c "import json,sys; sys.exit(0 if json.load(open(sys.argv[1]))['stacks']['eksctl-photo-gallery-cluster']['status']=='CREATE_COMPLETE' else 1)" "$FAKE_STATE"
check "reports incomplete" has "TEARDOWN INCOMPLETE"

echo "== 8. Lambda ENIs never released: SG kept, cluster stack blocked by it, honest failure"
scenario enis_stuck 1 full_state 'S["enis_released_per_poll"]=0; S["eksctl_delete_fails"]=True'
check "SG kept with explanation" has "Lambda ENIs still attached to sg-lambda"
check "cluster stack reported DELETE_FAILED" has "stack eksctl-photo-gallery-cluster is DELETE_FAILED"
check "reports incomplete" has "TEARDOWN INCOMPLETE"

echo "== 9. a residual-check query is denied: never assume gone"
scenario query_denied 1 full_state 'S["deny"]=["ecr describe-repositories"]'
check "denied query counted as unknown" has "?? ECR repositories photo-gallery/*: query failed"
check "reports incomplete" has "TEARDOWN INCOMPLETE"

echo "== 10. ACTIVE cluster but the kubeconfig context is missing: recreated, Kubernetes step runs"
scenario no_context 0 full_state 'S["contexts"]=[]'
check "context recreated" has "done: recreate kubeconfig context eks-photo-gallery"
check "namespace deleted" has "done: delete namespace photo-gallery"
check "reports complete" has "TEARDOWN COMPLETE"

echo "== 11. LoadBalancer Service present: deleted before the cluster"
scenario lb 0 full_state 'S["k8s"]={"lb_services": ["photo-gallery/gateway-lb"]}; S["tagged_lbs"]=["arn:aws:elasticloadbalancing:us-east-1:111122223333:loadbalancer/net/k8s-x/1"]'
check "LB Service deleted" has "done: delete LoadBalancer Service photo-gallery/gateway-lb"
check "reports complete" has "TEARDOWN COMPLETE"

echo "== 12. 99-verify-teardown.sh exit codes"
export FAKE_STATE="$WORK/verify.state.json" FAKE_LOG="$WORK/verify.calls.log"
empty_state > "$FAKE_STATE"; : > "$FAKE_LOG"
set +e; CONFIRM_AWS=yes "$WORK/repo/scripts/aws/99-verify-teardown.sh" > "$WORK/v1.out" 2>&1; V1=$?; set -e
full_state > "$FAKE_STATE"
set +e; CONFIRM_AWS=yes "$WORK/repo/scripts/aws/99-verify-teardown.sh" > "$WORK/v2.out" 2>&1; V2=$?; set -e
OUT="$WORK/v1.out"; check "clean account -> exit 0, VERIFIED CLEAN" bash -c "[[ $V1 == 0 ]] && grep -q 'VERIFIED CLEAN' '$WORK/v1.out'"
OUT="$WORK/v2.out"; check "full deployment -> exit 1, NOT CLEAN" bash -c "[[ $V2 == 1 ]] && grep -q 'NOT CLEAN' '$WORK/v2.out'"
check "verify made no destructive call" no_destructive_calls

echo
echo "simulated teardown tests: $PASS passed, $FAILS failed"
((FAILS == 0))
