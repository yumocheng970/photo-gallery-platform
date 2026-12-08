#!/usr/bin/env bash
# CD setup, IAM only (CREATES IAM objects, no hourly cost; needs IAM permissions the developer grants and approves):
#   - the GitHub Actions OIDC identity provider (token.actions.githubusercontent.com, audience sts.amazonaws.com)
#   - role photo-gallery-github-deploy, assumable ONLY by repo:$GITHUB_REPO:environment:$GITHUB_ENVIRONMENT, 1 h max
#   - inline policy: push to the 3 ECR repos + eks:DescribeCluster on this cluster
#     (+ eks:UpdateClusterConfig/DescribeUpdate on this cluster if CD_ENDPOINT_ACCESS=yes)
# Kubernetes access is separate: scripts/aws/45-cd-access.sh (after the cluster exists).
#   scripts/aws/15-github-oidc.sh                          # create / update
#   scripts/aws/15-github-oidc.sh --with-endpoint-access   # same, plus the optional endpoint statement
#                                                          # (or CD_ENDPOINT_ACCESS=yes in deploy/aws/config.env)
#   scripts/aws/15-github-oidc.sh --delete                 # remove the role (and the OIDC provider if unused)
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
ROLE=photo-gallery-github-deploy
ACCOUNT_ID="$(account_id)"
: "${GITHUB_REPO:?set GITHUB_REPO in deploy/aws/config.env}" "${GITHUB_ENVIRONMENT:?set GITHUB_ENVIRONMENT in deploy/aws/config.env}"
[[ "$GITHUB_REPO" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] || { echo "GITHUB_REPO must be owner/name" >&2; exit 2; }
if $LIVE && [[ -n "${AWS_ACCOUNT_ID:-}" && "$ACCOUNT_ID" != "$AWS_ACCOUNT_ID" ]]; then
  echo "credentials are for another account than AWS_ACCOUNT_ID in config.env; refusing" >&2; exit 2
fi
PROVIDER_ARN="arn:aws:iam::$ACCOUNT_ID:oidc-provider/token.actions.githubusercontent.com"
# The exact OIDC subject GitHub sends. Classic format by default; repositories that use GitHub's immutable-ID format
# send repo:<owner>@<owner_id>/<repo>@<repo_id>:environment:<env> instead (seen in the 2026-12-08 run): set GITHUB_SUB.
GITHUB_SUB="${GITHUB_SUB:-repo:$GITHUB_REPO:environment:$GITHUB_ENVIRONMENT}"
[[ "$GITHUB_SUB" =~ ^repo:[^:*]+:environment:${GITHUB_ENVIRONMENT}$ ]] || { echo "GITHUB_SUB must be repo:...:environment:$GITHUB_ENVIRONMENT, no wildcards" >&2; exit 2; }
ENDPOINT_ACCESS="${CD_ENDPOINT_ACCESS:-no}"
[[ "${1:-}" == --with-endpoint-access ]] && ENDPOINT_ACCESS=yes

if [[ "${1:-}" == --delete ]]; then
  say "delete role $ROLE"
  run aws iam delete-role-policy --role-name "$ROLE" --policy-name github-deploy || true
  run aws iam delete-role --role-name "$ROLE" || true
  say "OIDC provider: deleted only if no other role trusts it"
  users="$(query "" aws iam list-roles --query "Roles[?contains(to_string(AssumeRolePolicyDocument), 'token.actions.githubusercontent.com')].RoleName" --output text)"
  if [[ -z "$users" || "$users" == None ]]; then run aws iam delete-open-id-connect-provider --open-id-connect-provider-arn "$PROVIDER_ARN" || true
  else echo "  kept: still trusted by $users"; fi
  exit 0
fi

say "render policies into $GEN"
render "$AWS_DIR/iam/github-deploy-trust.json.tpl" "$GEN/github-deploy-trust.json" \
  ACCOUNT_ID="$ACCOUNT_ID" GITHUB_SUB="$GITHUB_SUB"
render "$AWS_DIR/iam/github-deploy-policy.json.tpl" "$GEN/github-deploy-policy.json" \
  ACCOUNT_ID="$ACCOUNT_ID" AWS_REGION="$AWS_REGION" CLUSTER="$CLUSTER"
if [[ "$ENDPOINT_ACCESS" == yes ]]; then
  render "$AWS_DIR/iam/github-deploy-endpoint-policy.json.tpl" "$GEN/github-deploy-endpoint.json" \
    ACCOUNT_ID="$ACCOUNT_ID" AWS_REGION="$AWS_REGION" CLUSTER="$CLUSTER"
  # Merge the optional statement into the one inline policy.
  python3 -I - "$GEN/github-deploy-policy.json" "$GEN/github-deploy-endpoint.json" <<'PY'
import json, sys
base, extra = (json.load(open(p)) for p in sys.argv[1:3])
base["Statement"] += extra["Statement"]
json.dump(base, open(sys.argv[1], "w"), indent=2)
PY
  echo "  includes eks:UpdateClusterConfig + eks:DescribeUpdate on cluster/$CLUSTER (CD_ENDPOINT_ACCESS=yes)"
fi
python3 -I -c 'import json,sys; [json.load(open(p)) for p in sys.argv[1:]]' "$GEN/github-deploy-trust.json" "$GEN/github-deploy-policy.json"
echo "  trust: sub=$GITHUB_SUB, ref=refs/heads/main, audience sts.amazonaws.com"

say "GitHub OIDC identity provider"
if [[ "$(query NONE aws iam list-open-id-connect-providers --query "OpenIDConnectProviderList[?Arn=='$PROVIDER_ARN'].Arn" --output text)" =~ ^(NONE|None|)$ ]]; then
  # No thumbprint: IAM validates token.actions.githubusercontent.com through its trusted root CAs.
  run aws iam create-open-id-connect-provider --url https://token.actions.githubusercontent.com \
    --client-id-list sts.amazonaws.com --tags "$TAG_KV"
else
  echo "  exists: $PROVIDER_ARN"
fi

say "role $ROLE (max session 1 h)"
if [[ "$(query NONE aws iam get-role --role-name "$ROLE" --query Role.RoleName --output text 2>/dev/null || echo NONE)" == NONE ]]; then
  run aws iam create-role --role-name "$ROLE" --max-session-duration 3600 --permissions-boundary "$(boundary_arn "$ACCOUNT_ID")" \
    --assume-role-policy-document "file://$GEN/github-deploy-trust.json" --tags "$TAG_KV" --query Role.Arn --output text
else
  run aws iam update-assume-role-policy --role-name "$ROLE" --policy-document "file://$GEN/github-deploy-trust.json"
fi
run aws iam put-role-policy --role-name "$ROLE" --policy-name github-deploy --policy-document "file://$GEN/github-deploy-policy.json"
save_state GITHUB_DEPLOY_ROLE_ARN "arn:aws:iam::$ACCOUNT_ID:role/$ROLE"
echo "github-oidc done: set the GitHub Environment secret AWS_DEPLOY_ROLE_ARN=arn:aws:iam::<account>:role/$ROLE (docs/cd.md)"
