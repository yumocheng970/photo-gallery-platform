#!/usr/bin/env bash
# Step 2 (CREATES, the main hourly cost): EKS cluster + 2x m7i-flex.large managed nodes + OIDC + IRSA role, via eksctl.
# Takes ~15-20 minutes. NAT gateway disabled; control-plane logging off.
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
load_state
ACCOUNT_ID="${ACCOUNT_ID:-$(account_id)}"
BUCKET="${BUCKET:-$(bucket_name "$ACCOUNT_ID")}"

say "render deploy/aws/.generated/cluster.yaml"
render "$AWS_DIR/iam/gallery-service-policy.json.tpl" "$GEN/gallery-service-policy.json" BUCKET="$BUCKET"
POLICY_INDENTED="$(sed 's/^/        /' "$GEN/gallery-service-policy.json")"
render "$AWS_DIR/cluster.yaml.tpl" "$GEN/cluster.yaml" CLUSTER="$CLUSTER" AWS_REGION="$AWS_REGION" \
  K8S_VERSION="$K8S_VERSION" AZ1="$AZ1" AZ2="$AZ2" MY_IP_CIDR="$MY_IP_CIDR" GALLERY_POLICY_INDENTED="$POLICY_INDENTED" \
  BOUNDARY_ARN="$(boundary_arn "$ACCOUNT_ID")"
echo "  rendered $GEN/cluster.yaml"

say "create cluster"
run eksctl create cluster -f "$GEN/cluster.yaml"
run aws eks update-kubeconfig --name "$CLUSTER" --region "$AWS_REGION" --alias "$KCTX"
run kubectl --context "$KCTX" get nodes -o wide
ROLE_ARN="arn:aws:iam::$ACCOUNT_ID:role/$CLUSTER-gallery-service"
save_state GALLERY_ROLE_ARN "$ROLE_ARN"
echo "cluster done: context $KCTX, IRSA role $ROLE_ARN"
