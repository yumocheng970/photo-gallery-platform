#!/usr/bin/env bash
# CD setup, Kubernetes side (no cost; needs the cluster from 20-cluster.sh and the role from 15-github-oidc.sh):
# an EKS access entry that maps role photo-gallery-github-deploy to the Kubernetes group photo-gallery-deployers,
# with NO EKS access policy. The group's only permissions come from deploy/k8s/eks/cd-rbac.yaml (applied by
# 40-k8s.sh): patch the 3 Deployments' images and watch rollouts in namespace photo-gallery. Deleted with the cluster.
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
load_state
ACCOUNT_ID="${ACCOUNT_ID:-$(account_id)}"
ROLE_ARN="${GITHUB_DEPLOY_ROLE_ARN:-arn:aws:iam::$ACCOUNT_ID:role/photo-gallery-github-deploy}"

say "cluster authentication mode must allow access entries"
mode="$(query API_AND_CONFIG_MAP aws eks describe-cluster --name "$CLUSTER" --query cluster.accessConfig.authenticationMode --output text)"
case "$mode" in
  API|API_AND_CONFIG_MAP) echo "  $mode" ;;
  *) echo "authenticationMode is $mode: access entries need API or API_AND_CONFIG_MAP (deploy/aws/cluster.yaml.tpl sets it)" >&2; exit 2 ;;
esac

say "access entry for $ROLE_ARN -> group photo-gallery-deployers (no access policy)"
if [[ "$(query NONE aws eks describe-access-entry --cluster-name "$CLUSTER" --principal-arn "$ROLE_ARN" --query accessEntry.principalArn --output text 2>/dev/null || echo NONE)" == NONE ]]; then
  run aws eks create-access-entry --cluster-name "$CLUSTER" --principal-arn "$ROLE_ARN" --type STANDARD \
    --kubernetes-groups photo-gallery-deployers --tags project=photo-gallery
else
  run aws eks update-access-entry --cluster-name "$CLUSTER" --principal-arn "$ROLE_ARN" --kubernetes-groups photo-gallery-deployers
fi
say "RBAC for the group (also part of 40-k8s.sh's manifests)"
run kubectl --context "$KCTX" apply -f "$ROOT/deploy/k8s/eks/cd-rbac.yaml"
run kubectl --context "$KCTX" -n "$NS" auth can-i patch deployments/gateway --as=github-deploy-check --as-group=photo-gallery-deployers
echo "cd-access done"
