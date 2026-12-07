#!/usr/bin/env bash
# TEARDOWN (same day, always). Deletes everything the 10-80 scripts created, in dependency order.
#
# Guarantees (all exercised by scripts/aws/test-teardown.sh with a simulated AWS, no real API calls):
#   - SAFE TARGETING: verifies the caller's account against AWS_ACCOUNT_ID (config.env) and the saved state before
#     any destructive call; only deletes resources that carry this deployment's names AND ownership tags
#     (project=photo-gallery, or eksctl's alpha.eksctl.io/cluster-name=$CLUSTER for its stacks). The S3 bucket is
#     also accepted by its exact account-scoped name, because its tags are set after creation.
#   - NO EARLY ABORT: every step runs even if an earlier one failed; failures are collected.
#   - IDEMPOTENT: "not found" counts as done, so it can be re-run after a partial failure or a partial deploy
#     (including an EKS cluster that never became ACTIVE).
#   - CloudFormation fallback: after `eksctl delete cluster` (success or not), any remaining eksctl-$CLUSTER-* stack is
#     deleted directly: dependent stacks first, the cluster stack last, waiting for each.
#   - HONEST RESULT: ends with a read-only residual check; exits 0 and prints TEARDOWN COMPLETE only if no step
#     failed and nothing billable/blocking remains. Otherwise prints what is blocked and how to recover; exits 1.
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
load_state
FN=photo-gallery-image-lambda
ROLE=photo-gallery-image-lambda
QUEUE=photo-gallery-image-lambda-failures
LOG_GROUP="/aws/lambda/$FN"
CLUSTER_STACK="eksctl-$CLUSTER-cluster"
FAILED=()    # cleanup steps that did not complete (teardown is incomplete)
WARNED=()    # problems that do not leave anything billable (reported, not fatal)
BLOCKED=()   # CloudFormation resources in DELETE_FAILED
# AWS/kubectl "does not exist" error shapes only; credential, throttling or permission errors never match.
NOT_FOUND_RE='NotFound|NoSuch[A-Za-z]+|does not exist|NonExistentQueue|ResourceNotFoundException|RepositoryNotFoundException'

fail() { FAILED+=("$1"); echo "  FAILED: $1"; }
warn() { WARNED+=("$1"); echo "  WARNING: $1"; }

# try <description> <cmd...>: destructive call. Live: success or "not found" => done; anything else => FAILED.
# Never aborts the script. Sets TRY_OK.
try() {
  local what="$1" err; shift
  TRY_OK=true
  if ! $LIVE; then run "$@"; return 0; fi
  if err="$("$@" 2>&1 >/dev/null)"; then echo "  done: $what"; return 0; fi
  if grep -qiE "$NOT_FOUND_RE" <<< "$err"; then echo "  already gone: $what"; return 0; fi
  TRY_OK=false; fail "$what: $(tr '\n' ' ' <<< "$err" | head -c 300)"; return 0
}

# look <placeholder> <cmd...>: read-only lookup that must not abort the script. Prints the result, or MISSING when
# the resource does not exist, or ERROR (and records a failure) on any other error.
look() {
  local placeholder="$1" out; shift
  if ! $LIVE; then query "$placeholder" "$@"; return 0; fi
  if out="$("$@" 2>&1)"; then
    out="$(tr -s '[:space:]' ' ' <<< "$out" | sed 's/^ //; s/ $//')"
    [[ -z "$out" || "$out" == None ]] && echo MISSING || echo "$out"
  elif grep -qiE "$NOT_FOUND_RE" <<< "$out"; then echo MISSING
  else echo "ERROR: $(tr '\n' ' ' <<< "$out" | head -c 200)"; fi
}
is_error() { [[ "$1" == ERROR:* ]]; }
# tag_of <placeholder> <cmd...>: like look, for a tag-value query on ONE named resource. A missing resource errors
# (=> MISSING); an existing resource without the tag prints None (=> UNTAGGED, never confused with MISSING).
tag_of() {
  local v; v="$(look "$@")"
  if $LIVE && [[ "$v" == MISSING ]] && "${@:2}" 2>/dev/null | grep -qx None; then echo UNTAGGED; else echo "$v"; fi
}

# ---------------------------------------------------------------------------------------------------------------
say "0. safety checks (account, region, names)"
[[ "$CLUSTER" =~ ^photo-gallery ]] || { echo "refusing: CLUSTER '$CLUSTER' is not a photo-gallery cluster name" >&2; exit 2; }
if $LIVE; then
  [[ "${AWS_ACCOUNT_ID:-}" =~ ^[0-9]{12}$ ]] || { echo "refusing: set AWS_ACCOUNT_ID (12 digits) in deploy/aws/config.env" >&2; exit 2; }
  CALLER="$(aws sts get-caller-identity --query Account --output text 2>&1)" || { echo "refusing: cannot verify the caller identity: $CALLER" >&2; exit 2; }
  [[ "$CALLER" == "$AWS_ACCOUNT_ID" ]] || { echo "refusing: credentials are for account $CALLER, config.env says $AWS_ACCOUNT_ID" >&2; exit 2; }
  [[ -z "${ACCOUNT_ID:-}" || "$ACCOUNT_ID" == "$AWS_ACCOUNT_ID" ]] || { echo "refusing: state.env is for account $ACCOUNT_ID" >&2; exit 2; }
fi
ACCOUNT_ID="${AWS_ACCOUNT_ID:-123456789012}"
BUCKET="$(bucket_name "$ACCOUNT_ID")"
echo "  account $ACCOUNT_ID, region $AWS_REGION, cluster $CLUSTER, bucket $BUCKET"

# ---------------------------------------------------------------------------------------------------------------
say "1. S3 trigger off (no new invocations), then the function, its log group and the failure queue"
B="$(look "$BUCKET" aws s3api list-buckets --query "Buckets[?Name=='$BUCKET'].Name" --output text)"
if is_error "$B"; then fail "bucket lookup: $B"
elif [[ "$B" != MISSING ]]; then
  try "remove bucket notification" aws s3api put-bucket-notification-configuration --bucket "$BUCKET" --notification-configuration '{}'
fi
T="$(tag_of photo-gallery aws lambda get-function --function-name "$FN" --query 'Tags.project' --output text)"
if is_error "$T"; then fail "function lookup: $T"
elif [[ "$T" == photo-gallery ]]; then try "delete function $FN" aws lambda delete-function --function-name "$FN"
elif [[ "$T" != MISSING ]]; then fail "function $FN is not tagged project=photo-gallery ($T): not deleting"
fi
T="$(tag_of photo-gallery aws logs list-tags-log-group --log-group-name "$LOG_GROUP" --query 'tags.project' --output text)"
if is_error "$T"; then fail "log group lookup: $T"
elif [[ "$T" == photo-gallery ]]; then try "delete log group $LOG_GROUP" aws logs delete-log-group --log-group-name "$LOG_GROUP"
elif [[ "$T" != MISSING ]]; then fail "log group $LOG_GROUP is not tagged project=photo-gallery ($T): not deleting"
fi
Q="$(look "https://sqs.$AWS_REGION.amazonaws.com/$ACCOUNT_ID/$QUEUE" aws sqs get-queue-url --queue-name "$QUEUE" --query QueueUrl --output text)"
if is_error "$Q"; then fail "queue lookup: $Q"
elif [[ "$Q" != MISSING ]]; then
  T="$(tag_of photo-gallery aws sqs list-queue-tags --queue-url "$Q" --query 'Tags.project' --output text)"
  if [[ "$T" == photo-gallery ]]; then try "delete queue $QUEUE" aws sqs delete-queue --queue-url "$Q"
  else fail "queue $QUEUE is not tagged project=photo-gallery ($T): not deleting"; fi
fi

# ---------------------------------------------------------------------------------------------------------------
say "2. Kubernetes: Strimzi resources and LoadBalancer Services (releases any NLB), then the namespace"
STATUS="$(look ACTIVE aws eks describe-cluster --name "$CLUSTER" --query cluster.status --output text)"
if [[ "$STATUS" == CREATING ]] && $LIVE; then
  # EKS refuses to delete a cluster that is still CREATING; wait for it to settle (ACTIVE or FAILED), max ~25 min.
  for i in $(seq 1 50); do
    sleep "${CREATE_WAIT_SECONDS:-30}"; STATUS="$(look ACTIVE aws eks describe-cluster --name "$CLUSTER" --query cluster.status --output text)"
    [[ "$STATUS" == CREATING ]] || break
    echo "  cluster still CREATING ($i/50)"
  done
fi
echo "  cluster status: $STATUS"
if is_error "$STATUS"; then fail "cluster lookup: $STATUS"
elif [[ "$STATUS" == ACTIVE ]]; then
  if $LIVE && ! grep -qx "$KCTX" < <(kubectl config get-contexts -o name 2>/dev/null); then
    try "recreate kubeconfig context $KCTX" aws eks update-kubeconfig --name "$CLUSTER" --region "$AWS_REGION" --alias "$KCTX"
  fi
  try "delete Strimzi resources" kubectl --context "$KCTX" -n "$NS" delete kafka,kafkanodepool,kafkatopic,kafkauser \
    --all --ignore-not-found --wait=true --timeout=300s
  $TRY_OK || { FAILED=("${FAILED[@]:0:${#FAILED[@]}-1}"); warn "Strimzi resources not deleted cleanly (cluster deletion removes them; no AWS resources involved)"; }
  LBS="$(look "" kubectl --context "$KCTX" get svc -A -o jsonpath='{range .items[?(@.spec.type=="LoadBalancer")]}{.metadata.namespace}/{.metadata.name} {end}')"
  if is_error "$LBS"; then fail "listing LoadBalancer Services: $LBS (the residual check still looks for tagged load balancers)"
  elif [[ "$LBS" != MISSING ]]; then
    for nsname in $LBS; do try "delete LoadBalancer Service $nsname" kubectl --context "$KCTX" -n "${nsname%%/*}" delete svc "${nsname#*/}" --timeout=300s; done
  fi
  try "delete namespace $NS" kubectl --context "$KCTX" delete namespace "$NS" --ignore-not-found --timeout=300s
  $TRY_OK || { FAILED=("${FAILED[@]:0:${#FAILED[@]}-1}"); warn "namespace $NS not deleted within 300 s (cluster deletion removes it; nothing billable)"; }
else
  echo "  no ACTIVE cluster: skipping the Kubernetes step"
fi

# ---------------------------------------------------------------------------------------------------------------
say "3. Lambda security group: revoke the rule that references it, wait for Lambda's ENIs, delete it"
VPC_ID="$(look vpc-0placeholder aws ec2 describe-vpcs --filters "Name=tag:alpha.eksctl.io/cluster-name,Values=$CLUSTER" --query 'Vpcs[0].VpcId' --output text)"
is_error "$VPC_ID" && { fail "VPC lookup: $VPC_ID"; VPC_ID=MISSING; }
LAMBDA_SG=MISSING
if [[ "$VPC_ID" != MISSING ]]; then
  LAMBDA_SG="$(look sg-0lambdaplaceholder aws ec2 describe-security-groups --filters "Name=vpc-id,Values=$VPC_ID" \
    Name=group-name,Values=photo-gallery-image-lambda Name=tag:project,Values=photo-gallery --query 'SecurityGroups[0].GroupId' --output text)"
  is_error "$LAMBDA_SG" && { fail "Lambda SG lookup: $LAMBDA_SG"; LAMBDA_SG=MISSING; }
fi
if [[ "$LAMBDA_SG" != MISSING ]]; then
  CLUSTER_SG="$(look sg-0clusterplaceholder aws eks describe-cluster --name "$CLUSTER" --query cluster.resourcesVpcConfig.clusterSecurityGroupId --output text)"
  if [[ "$CLUSTER_SG" == sg-* ]]; then
    try "revoke Kafka NodePort rule on $CLUSTER_SG" aws ec2 revoke-security-group-ingress --group-id "$CLUSTER_SG" --ip-permissions \
      "IpProtocol=tcp,FromPort=32100,ToPort=32101,UserIdGroupPairs=[{GroupId=$LAMBDA_SG}]"
  fi
  ENIS=MISSING
  if $LIVE; then
    # AWS releases a deleted function's hyperplane ENIs asynchronously (often 20+ minutes).
    for i in $(seq 1 "${ENI_WAIT_ROUNDS:-90}"); do
      ENIS="$(look "" aws ec2 describe-network-interfaces --filters "Name=group-id,Values=$LAMBDA_SG" --query 'NetworkInterfaces[].NetworkInterfaceId' --output text)"
      [[ "$ENIS" == MISSING ]] && break
      is_error "$ENIS" && break
      echo "  waiting for Lambda ENI(s) $ENIS to be released ($i/${ENI_WAIT_ROUNDS:-90})"; sleep "${ENI_WAIT_SECONDS:-20}"
    done
  else
    echo "[dry-run] wait until: aws ec2 describe-network-interfaces --filters Name=group-id,Values=$LAMBDA_SG is empty"
  fi
  if [[ "$ENIS" == MISSING ]]; then
    try "delete security group $LAMBDA_SG" aws ec2 delete-security-group --group-id "$LAMBDA_SG"
  else
    fail "Lambda ENIs still attached to $LAMBDA_SG ($ENIS): security group kept; it will block VPC deletion. Re-run later"
  fi
fi

# ---------------------------------------------------------------------------------------------------------------
say "4. S3 gateway endpoint (not in eksctl's stacks: it must go before the VPC)"
if [[ "$VPC_ID" != MISSING ]]; then
  VPCES="$(look vpce-0placeholder aws ec2 describe-vpc-endpoints --filters "Name=vpc-id,Values=$VPC_ID" \
    Name=tag:project,Values=photo-gallery --query 'VpcEndpoints[].VpcEndpointId' --output text)"
  if is_error "$VPCES"; then fail "VPC endpoint lookup: $VPCES"
  elif [[ "$VPCES" != MISSING ]]; then
    read -r -a VPCE_IDS <<< "$VPCES"
    try "delete VPC endpoint(s) ${VPCE_IDS[*]}" aws ec2 delete-vpc-endpoints --vpc-endpoint-ids "${VPCE_IDS[@]}"
  fi
fi

# ---------------------------------------------------------------------------------------------------------------
say "5. EKS: eksctl delete cluster, then the CloudFormation fallback for anything left"
# list_stacks: "name status" for every eksctl-$CLUSTER-* stack that is not DELETE_COMPLETE.
list_stacks() {
  look "" aws cloudformation list-stacks --query \
    "StackSummaries[?starts_with(StackName,'eksctl-$CLUSTER-') && StackStatus!='DELETE_COMPLETE'].[StackName,StackStatus]" --output text
}
STACKS="$(list_stacks)"
if [[ "$STATUS" != MISSING || "$STACKS" != MISSING ]] || ! $LIVE; then
  if $LIVE; then
    if eksctl delete cluster --name "$CLUSTER" --region "$AWS_REGION" --wait --disable-nodegroup-eviction; then
      echo "  eksctl delete cluster finished"
    else
      warn "eksctl delete cluster failed; continuing with the CloudFormation fallback"
    fi
  else
    run eksctl delete cluster --name "$CLUSTER" --region "$AWS_REGION" --wait --disable-nodegroup-eviction
  fi
else
  echo "  no cluster and no eksctl stacks"
fi

stack_status() {  # current status, or MISSING once deleted
  look DELETE_COMPLETE aws cloudformation describe-stacks --stack-name "$1" --query 'Stacks[0].StackStatus' --output text
}
report_blocked() {
  local stack="$1" res reasons
  res="$(look "" aws cloudformation list-stack-resources --stack-name "$stack" \
    --query "StackResourceSummaries[?ResourceStatus=='DELETE_FAILED'].[LogicalResourceId,ResourceType,PhysicalResourceId]" --output text)"
  reasons="$(look "" aws cloudformation describe-stack-events --stack-name "$stack" \
    --query "StackEvents[?ResourceStatus=='DELETE_FAILED'] | [0:5].[LogicalResourceId,ResourceStatusReason]" --output text)"
  BLOCKED+=("$stack: resources [$res] reasons [$reasons]")
  fail "stack $stack is DELETE_FAILED (blocked resources listed below)"
}
delete_stack() {  # delete_stack NAME: delete, wait, one retry, report blockers
  local stack="$1" st attempt
  for attempt in 1 2; do
    st="$(stack_status "$stack")"
    is_error "$st" && { fail "status of $stack: $st"; return; }
    [[ "$st" == MISSING || "$st" == DELETE_COMPLETE ]] && { echo "  deleted: $stack"; return; }
    if [[ "$st" != DELETE_IN_PROGRESS ]]; then
      try "delete-stack $stack (was $st, attempt $attempt)" aws cloudformation delete-stack --stack-name "$stack"
      $TRY_OK || return
    fi
    if $LIVE; then
      aws cloudformation wait stack-delete-complete --stack-name "$stack" 2>/dev/null && { echo "  deleted: $stack"; return; }
      st="$(stack_status "$stack")"
      [[ "$st" == MISSING || "$st" == DELETE_COMPLETE ]] && { echo "  deleted: $stack"; return; }
      echo "  $stack is $st after waiting"
      [[ "$attempt" == 1 ]] && { echo "  retrying once in ${STACK_RETRY_SECONDS:-60} s (e.g. ENIs still being released)"; sleep "${STACK_RETRY_SECONDS:-60}"; }
    else
      run aws cloudformation wait stack-delete-complete --stack-name "$stack"; return
    fi
  done
  [[ "$st" == DELETE_FAILED ]] && report_blocked "$stack" || fail "stack $stack ended in $st"
}

STACKS="$(list_stacks)"
if is_error "$STACKS"; then
  fail "listing CloudFormation stacks: $STACKS"
elif [[ "$STACKS" != MISSING && -n "$STACKS" ]]; then
  read -r -a WORDS <<< "$STACKS"
  DEPENDENT=(); HAVE_CLUSTER_STACK=false
  for ((i = 0; i < ${#WORDS[@]}; i += 2)); do
    name="${WORDS[i]}"
    owner="$(tag_of "$CLUSTER" aws cloudformation describe-stacks --stack-name "$name" \
      --query "Stacks[0].Tags[?Key=='alpha.eksctl.io/cluster-name'].Value | [0]" --output text)"
    if [[ "$owner" == MISSING ]]; then continue; fi    # deleted meanwhile
    if [[ "$owner" != "$CLUSTER" ]]; then fail "stack $name is not tagged alpha.eksctl.io/cluster-name=$CLUSTER ($owner): not deleting"; continue; fi
    if [[ "$name" == "$CLUSTER_STACK" ]]; then HAVE_CLUSTER_STACK=true; else DEPENDENT+=("$name"); fi
  done
  # Node group / IRSA (addon) / other stacks depend on the cluster stack's VPC and cluster: delete them first.
  for name in "${DEPENDENT[@]}"; do delete_stack "$name"; done
  $HAVE_CLUSTER_STACK && delete_stack "$CLUSTER_STACK"
fi
# eksctl creates the OIDC provider through the IAM API (not a stack); remove it if eksctl did not.
for arn in $(look "" aws iam list-open-id-connect-providers --query "OpenIDConnectProviderList[?contains(Arn,'oidc.eks.$AWS_REGION.')].Arn" --output text); do
  [[ "$arn" == MISSING ]] && break
  is_error "$arn" && { fail "OIDC provider lookup failed"; break; }
  owner="$(tag_of "$CLUSTER" aws iam list-open-id-connect-provider-tags --open-id-connect-provider-arn "$arn" \
    --query "Tags[?Key=='alpha.eksctl.io/cluster-name'].Value | [0]" --output text)"
  [[ "$owner" == "$CLUSTER" ]] && try "delete OIDC provider $arn" aws iam delete-open-id-connect-provider --open-id-connect-provider-arn "$arn"
done

# ---------------------------------------------------------------------------------------------------------------
say "6. S3 bucket (empty, then delete)"
B="$(look "$BUCKET" aws s3api list-buckets --query "Buckets[?Name=='$BUCKET'].Name" --output text)"
if is_error "$B"; then fail "bucket lookup: $B"
elif [[ "$B" == "$BUCKET" ]]; then   # exact, account-scoped name => created by 10-base.sh
  try "empty bucket $BUCKET" aws s3 rm "s3://$BUCKET" --recursive --only-show-errors
  try "delete bucket $BUCKET" aws s3api delete-bucket --bucket "$BUCKET"
fi

# ---------------------------------------------------------------------------------------------------------------
say "7. ECR repositories (with their images)"
for m in gallery-service gateway notification-worker; do
  repo="photo-gallery/$m"
  T="$(tag_of photo-gallery aws ecr list-tags-for-resource --resource-arn "arn:aws:ecr:$AWS_REGION:$ACCOUNT_ID:repository/$repo" \
    --query "tags[?Key=='project'].Value | [0]" --output text)"
  if is_error "$T"; then fail "repository $repo lookup: $T"
  elif [[ "$T" == photo-gallery ]]; then try "delete repository $repo" aws ecr delete-repository --repository-name "$repo" --force
  elif [[ "$T" != MISSING ]]; then fail "repository $repo is not tagged project=photo-gallery ($T): not deleting"
  fi
done

# ---------------------------------------------------------------------------------------------------------------
say "8. IAM: Lambda execution role (the IRSA role belongs to an eksctl stack, step 5)"
T="$(tag_of photo-gallery aws iam list-role-tags --role-name "$ROLE" --query "Tags[?Key=='project'].Value | [0]" --output text)"
if is_error "$T"; then fail "role lookup: $T"
elif [[ "$T" == photo-gallery ]]; then
  for p in $(look arn:aws:iam::aws:policy/service-role/AWSLambdaVPCAccessExecutionRole aws iam list-attached-role-policies \
      --role-name "$ROLE" --query 'AttachedPolicies[].PolicyArn' --output text); do
    [[ "$p" == MISSING ]] || try "detach $p" aws iam detach-role-policy --role-name "$ROLE" --policy-arn "$p"
  done
  for p in $(look image-lambda-s3-sqs aws iam list-role-policies --role-name "$ROLE" --query 'PolicyNames' --output text); do
    [[ "$p" == MISSING ]] || try "delete inline policy $p" aws iam delete-role-policy --role-name "$ROLE" --policy-name "$p"
  done
  try "delete role $ROLE" aws iam delete-role --role-name "$ROLE"
elif [[ "$T" != MISSING ]]; then fail "role $ROLE is not tagged project=photo-gallery ($T): not deleting"
fi

# ---------------------------------------------------------------------------------------------------------------
say "9. local kubeconfig entry and generated files holding secrets"
if $LIVE; then
  if grep -qx "$KCTX" < <(kubectl config get-contexts -o name 2>/dev/null); then
    kcluster="$(kubectl config view -o jsonpath="{.contexts[?(@.name==\"$KCTX\")].context.cluster}" 2>/dev/null || true)"
    kuser="$(kubectl config view -o jsonpath="{.contexts[?(@.name==\"$KCTX\")].context.user}" 2>/dev/null || true)"
    kubectl config delete-context "$KCTX" >/dev/null 2>&1 || warn "could not delete kubeconfig context $KCTX"
    [[ -n "$kcluster" ]] && { kubectl config delete-cluster "$kcluster" >/dev/null 2>&1 || warn "could not delete kubeconfig cluster entry"; }
    [[ -n "$kuser" ]] && { kubectl config unset "users.$kuser" >/dev/null 2>&1 || warn "could not delete kubeconfig user entry"; }
    echo "  removed kubeconfig context $KCTX"
  else
    echo "  no kubeconfig context $KCTX"
  fi
else
  run kubectl config delete-context "$KCTX"
fi
run rm -f "$GEN/lambda-env.json" "$GEN/secrets.env"

# ---------------------------------------------------------------------------------------------------------------
say "10. residual check (read-only)"
residual_check "$ACCOUNT_ID" "$BUCKET"
echo
((${#WARNED[@]})) && { echo "Warnings (nothing billable):"; printf '  - %s\n' "${WARNED[@]}"; }
if ! $LIVE; then echo "dry-run finished (nothing was deleted)"; exit 0; fi
if ((${#FAILED[@]} == 0 && RESIDUAL_BILLABLE == 0)); then
  ((RESIDUAL_FREE)) && echo "Free leftovers listed above (no charges); re-run this script to remove them."
  echo "TEARDOWN COMPLETE: no step failed and nothing billable remains. Next: scripts/aws/99-verify-teardown.sh, Billing tomorrow."
  exit 0
fi
echo "TEARDOWN INCOMPLETE: ${#FAILED[@]} failed step(s), $RESIDUAL_BILLABLE billable/blocking resource group(s) remain."
((${#FAILED[@]})) && { echo "Failed steps:"; printf '  - %s\n' "${FAILED[@]}"; }
if ((${#BLOCKED[@]})); then
  echo "CloudFormation DELETE_FAILED resources:"; printf '  - %s\n' "${BLOCKED[@]}"
fi
cat <<'EOF'
Safe recovery (in order; never delete anything that is not in the lists above):
  1. Wait 15-30 minutes and re-run this script: most blockers are Lambda/ELB ENIs that AWS releases late.
  2. For a DELETE_FAILED stack, delete the listed blocking resource itself (e.g. aws ec2 delete-network-interface
     --network-interface-id eni-..., aws ec2 delete-security-group --group-id sg-...) after checking that it carries
     the photo-gallery / eksctl tags, then re-run this script.
  3. Only if a listed resource is already gone or must be kept: aws cloudformation delete-stack --stack-name <stack>
     --retain-resources <LogicalResourceId ...> (the retained resources then stay and must be removed by hand).
  4. Run scripts/aws/99-verify-teardown.sh and check Billing; do not leave the session with billable leftovers.
EOF
exit 1
