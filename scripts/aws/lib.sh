# shellcheck shell=bash
# Shared helpers for the Phase 7-lite AWS scripts (sourced, not executed).
#
# SAFETY MODEL
#   Default is DRY-RUN: nothing touches AWS or the EKS cluster. Every AWS/eksctl/kubectl/docker-push command is
#   printed instead of run, read-only AWS queries return placeholder values, and no credentials are needed.
#   Only CONFIRM_AWS=yes runs commands for real (and therefore creates resources that cost money).
#
#   run    <cmd...>            mutating command: printed in dry-run, executed live
#   query  <placeholder> <cmd...>  read-only AWS/k8s query: placeholder in dry-run, real output live
#   create <placeholder> <cmd...>  mutating command whose output (an ID) is needed: like query, labelled [dry-run]
#   k      <kubectl args...>   kubectl against the EKS context + namespace, via run
#
# Secrets (Kafka SCRAM password, app secrets) are only read live, only into mode-600 files under
# deploy/aws/.generated/ (git-ignored), and are never printed or put on a command line.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
AWS_DIR="$ROOT/deploy/aws"
GEN="$AWS_DIR/.generated"
STATE="$GEN/state.env"
NS=photo-gallery
KCTX=eks-photo-gallery
# shellcheck disable=SC2034  # used by the step scripts
TAG_KV="Key=project,Value=photo-gallery"
LIVE=false
[[ "${CONFIRM_AWS:-}" == yes ]] && LIVE=true

if $LIVE; then
  [[ -f "$AWS_DIR/config.env" ]] || { echo "deploy/aws/config.env missing (copy config.env.example)" >&2; exit 2; }
  # shellcheck source=/dev/null
  source "$AWS_DIR/config.env"
else
  # shellcheck source=/dev/null
  source "$AWS_DIR/config.env.example"
  # shellcheck source=/dev/null
  [[ -f "$AWS_DIR/config.env" ]] && source "$AWS_DIR/config.env"
fi
[[ -n "${AWS_PROFILE:-}" ]] && export AWS_PROFILE || unset AWS_PROFILE
export AWS_REGION AWS_DEFAULT_REGION="$AWS_REGION"
mkdir -p "$GEN"
chmod 700 "$GEN"

banner() {
  if $LIVE; then echo "### LIVE: commands below run against AWS account (CONFIRM_AWS=yes) ###"
  else echo "### DRY-RUN: nothing is sent to AWS; set CONFIRM_AWS=yes only after approval ###"; fi
}
say() { echo "== $*"; }
show() { printf '%q ' "$@"; echo; }

run() {
  if $LIVE; then "$@"; else printf '[dry-run] '; show "$@"; fi
}

query() {
  local placeholder="$1"; shift
  if $LIVE; then "$@"; else printf '[dry-run query] ' >&2; show "$@" >&2; echo "$placeholder"; fi
}

create() {
  local placeholder="$1"; shift
  if $LIVE; then "$@"; else printf '[dry-run] ' >&2; show "$@" >&2; echo "$placeholder"; fi
}

k() { run kubectl --context "$KCTX" -n "$NS" "$@"; }
kq() { local p="$1"; shift; query "$p" kubectl --context "$KCTX" -n "$NS" "$@"; }

# Persisted IDs discovered/created by earlier scripts (teardown relies on them, and also re-discovers by name/tag).
# Live mode only: dry-run values are placeholders and must never be picked up by a later live run.
save_state() {  # save_state KEY VALUE
  $LIVE || return 0
  touch "$STATE"
  grep -v "^$1=" "$STATE" > "$STATE.tmp" || true
  echo "$1=$2" >> "$STATE.tmp"
  mv "$STATE.tmp" "$STATE"
}
# shellcheck source=/dev/null
load_state() {
  [[ -f "$STATE" ]] && source "$STATE"
  if $LIVE && grep -q 'placeholder\|123456789012' "$STATE" 2>/dev/null; then
    echo "$STATE contains dry-run placeholder values: delete it before a live run" >&2; exit 2
  fi
  return 0
}

account_id() { query 123456789012 aws sts get-caller-identity --query Account --output text; }
bucket_name() { echo "photo-gallery-demo-$1-$AWS_REGION"; }   # account-scoped => globally unique
# Permissions boundary every project role must carry (created by the developer; deploy/aws/iam/role-boundary-policy.json.tpl)
boundary_arn() { echo "arn:aws:iam::$1:policy/photo-gallery-role-boundary"; }
image_tag() {
  if [[ -n "${TAG:-}" ]]; then echo "$TAG"; return; fi
  local t; t="$(git -C "$ROOT" rev-parse --short HEAD)"
  [[ -z "$(git -C "$ROOT" status --porcelain)" ]] || t="$t-dirty"
  echo "$t"
}

# render TEMPLATE OUT VAR=VALUE...   (${VAR} substitution via Python's string.Template; fails on a missing var)
render() {
  local tpl="$1" out="$2"; shift 2
  python3 -I - "$tpl" "$out" "$@" <<'PY'
import string, sys
tpl, out, pairs = sys.argv[1], sys.argv[2], sys.argv[3:]
values = dict(p.split("=", 1) for p in pairs)
text = string.Template(open(tpl).read()).substitute(values)
open(out, "w").write(text)
PY
}

need_tools() {
  local missing=()
  for t in "$@"; do command -v "$t" >/dev/null || missing+=("$t"); done
  if ((${#missing[@]})); then
    if $LIVE; then echo "missing tools: ${missing[*]}" >&2; exit 2; fi
    echo "note: not installed here (needed for the live run): ${missing[*]}"
  fi
}

cluster_vpc() { query vpc-0placeholder aws eks describe-cluster --name "$CLUSTER" --query cluster.resourcesVpcConfig.vpcId --output text; }
cluster_sg() { query sg-0clusterplaceholder aws eks describe-cluster --name "$CLUSTER" --query cluster.resourcesVpcConfig.clusterSecurityGroupId --output text; }
# eksctl tags its subnets with kubernetes.io/role/internal-elb (private) and kubernetes.io/role/elb (public).
private_subnets() {
  query "subnet-0priva,subnet-0privb" aws ec2 describe-subnets \
    --filters "Name=vpc-id,Values=$1" "Name=tag:kubernetes.io/role/internal-elb,Values=1" \
    --query 'join(`,`, Subnets[].SubnetId)' --output text
}
node_ips() {   # node_ips InternalIP|ExternalIP  -> space separated
  query "10.0.1.10 10.0.2.20" kubectl --context "$KCTX" get nodes \
    -o jsonpath="{range .items[*]}{.status.addresses[?(@.type==\"$1\")].address}{\" \"}{end}"
}

# residual_check: READ-ONLY. Lists everything of THIS deployment that still exists, split into billable (or
# deletion-blocking) and free leftovers. Sets RESIDUAL_BILLABLE and RESIDUAL_FREE (counts). Used by 90-teardown.sh
# (which must not report success while anything remains) and 99-verify-teardown.sh.
# A query that FAILS (no permission, throttling) counts as billable-unknown: never assume "gone" on an error.
residual_check() {
  local account="$1" bucket="$2"
  RESIDUAL_BILLABLE=0; RESIDUAL_FREE=0
  _res() {  # _res billable|free <label> <cmd...>
    local kind="$1" label="$2" out; shift 2
    if ! $LIVE; then query "" "$@" >/dev/null; return; fi
    if ! out="$("$@" 2>&1)"; then
      echo "  ?? $label: query failed: $(head -c 200 <<< "$out")"; RESIDUAL_BILLABLE=$((RESIDUAL_BILLABLE + 1)); return
    fi
    out="$(tr -s '[:space:]' ' ' <<< "$out" | sed 's/^ //; s/ $//')"
    [[ -z "$out" || "$out" == None ]] && return
    if [[ "$kind" == billable ]]; then echo "  !! $label: $out"; RESIDUAL_BILLABLE=$((RESIDUAL_BILLABLE + 1))
    else echo "  -- $label (free): $out"; RESIDUAL_FREE=$((RESIDUAL_FREE + 1)); fi
  }
  _res billable "EKS cluster $CLUSTER" aws eks list-clusters --query "clusters[?@=='$CLUSTER']" --output text
  _res billable "CloudFormation stacks eksctl-$CLUSTER-* not deleted" aws cloudformation list-stacks \
    --query "StackSummaries[?starts_with(StackName,'eksctl-$CLUSTER-') && StackStatus!='DELETE_COMPLETE'].[StackName,StackStatus]" --output text
  _res billable "EC2 instances of cluster $CLUSTER" aws ec2 describe-instances \
    --filters "Name=tag:eks:cluster-name,Values=$CLUSTER" Name=instance-state-name,Values=pending,running,stopping,stopped,shutting-down \
    --query 'Reservations[].Instances[].InstanceId' --output text
  _res billable "EBS volumes of cluster $CLUSTER" aws ec2 describe-volumes \
    --filters "Name=tag-key,Values=kubernetes.io/cluster/$CLUSTER" --query 'Volumes[].VolumeId' --output text
  _res billable "load balancers of cluster $CLUSTER" aws resourcegroupstaggingapi get-resources \
    --resource-type-filters elasticloadbalancing:loadbalancer --tag-filters "Key=kubernetes.io/cluster/$CLUSTER" \
    --query 'ResourceTagMappingList[].ResourceARN' --output text
  _res billable "NAT gateways / Elastic IPs of cluster $CLUSTER" aws resourcegroupstaggingapi get-resources \
    --resource-type-filters ec2:natgateway ec2:elastic-ip --tag-filters "Key=alpha.eksctl.io/cluster-name,Values=$CLUSTER" \
    --query 'ResourceTagMappingList[].ResourceARN' --output text
  _res billable "VPC endpoints tagged project=photo-gallery" aws ec2 describe-vpc-endpoints \
    --filters Name=tag:project,Values=photo-gallery Name=vpc-endpoint-state,Values=pendingAcceptance,pending,available,deleting,failed \
    --query 'VpcEndpoints[].VpcEndpointId' --output text
  _res billable "Lambda function photo-gallery-image-lambda" aws lambda list-functions \
    --query "Functions[?FunctionName=='photo-gallery-image-lambda'].FunctionName" --output text
  _res billable "S3 bucket $bucket" aws s3api list-buckets --query "Buckets[?Name=='$bucket'].Name" --output text
  _res billable "ECR repositories photo-gallery/*" aws ecr describe-repositories \
    --query "repositories[?starts_with(repositoryName,'photo-gallery/')].repositoryName" --output text
  _res billable "CloudWatch log group /aws/lambda/photo-gallery-image-lambda" aws logs describe-log-groups \
    --log-group-name-prefix /aws/lambda/photo-gallery-image-lambda --query 'logGroups[].logGroupName' --output text
  _res free "SQS queue photo-gallery-image-lambda-failures" aws sqs list-queues \
    --queue-name-prefix photo-gallery-image-lambda-failures --query 'QueueUrls' --output text
  _res free "security group photo-gallery-image-lambda" aws ec2 describe-security-groups \
    --filters Name=group-name,Values=photo-gallery-image-lambda --query 'SecurityGroups[].GroupId' --output text
  _res free "IAM roles photo-gallery-*" aws iam list-roles \
    --query "Roles[?starts_with(RoleName,'photo-gallery-')].RoleName" --output text
  _res free "EKS OIDC providers in $AWS_REGION (any cluster; the account had none before)" aws iam \
    list-open-id-connect-providers --query "OpenIDConnectProviderList[?contains(Arn,'oidc.eks.$AWS_REGION.')].Arn" --output text
  echo "  residual: $RESIDUAL_BILLABLE billable/blocking, $RESIDUAL_FREE free (account $account, region $AWS_REGION)"
}
