#!/usr/bin/env bash
# TEARDOWN (same day, always). Deletes everything the 10-80 scripts created, in dependency order, tolerating
# resources that are already gone. Re-discovers resources by name/tag, so it also works after a partial deploy
# or a lost deploy/aws/.generated/state.env. Then run 99-verify-teardown.sh.
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
load_state
ACCOUNT_ID="${ACCOUNT_ID:-$(account_id)}"
BUCKET="${BUCKET:-$(bucket_name "$ACCOUNT_ID")}"
FN=photo-gallery-image-lambda
# gone <cmd...>: run a delete; in live mode a "not found" style failure is reported and ignored.
gone() { if $LIVE; then "$@" >/dev/null 2>&1 && echo "  deleted: $*" || echo "  (already gone or failed, check 99-verify): $*"; else run "$@"; fi; }

say "1. S3 trigger off first (no new invocations), then the function, its log group and the failure queue"
gone aws s3api put-bucket-notification-configuration --bucket "$BUCKET" --notification-configuration '{}'
gone aws lambda delete-function --function-name "$FN"
gone aws logs delete-log-group --log-group-name "/aws/lambda/$FN"
QUEUE_URL="$(query "https://sqs.$AWS_REGION.amazonaws.com/$ACCOUNT_ID/$FN-failures" aws sqs get-queue-url \
  --queue-name "$FN-failures" --query QueueUrl --output text 2>/dev/null || true)"
[[ -n "$QUEUE_URL" ]] && gone aws sqs delete-queue --queue-url "$QUEUE_URL"

say "2. Kubernetes: Strimzi Kafka + any LoadBalancer Service (releases NLBs, none expected), then the namespace"
if $LIVE && ! kubectl --context "$KCTX" get ns "$NS" >/dev/null 2>&1; then
  echo "  namespace or cluster already gone"
else
  k delete kafka,kafkanodepool,kafkatopic,kafkauser --all --ignore-not-found --wait=true --timeout=300s
  run kubectl --context "$KCTX" get svc -A --field-selector spec.type=LoadBalancer
  run kubectl --context "$KCTX" delete svc -A --field-selector spec.type=LoadBalancer --ignore-not-found
  run kubectl --context "$KCTX" delete namespace "$NS" --ignore-not-found --timeout=300s
fi

VPC_ID="$(query vpc-0placeholder aws ec2 describe-vpcs --filters "Name=tag:alpha.eksctl.io/cluster-name,Values=$CLUSTER" \
  --query 'Vpcs[0].VpcId' --output text 2>/dev/null || echo None)"
LAMBDA_SG="$(query sg-0lambdaplaceholder aws ec2 describe-security-groups --filters "Name=vpc-id,Values=$VPC_ID" \
  Name=group-name,Values=photo-gallery-image-lambda --query 'SecurityGroups[0].GroupId' --output text 2>/dev/null || echo None)"
CLUSTER_SG="$(query sg-0clusterplaceholder aws eks describe-cluster --name "$CLUSTER" \
  --query cluster.resourcesVpcConfig.clusterSecurityGroupId --output text 2>/dev/null || echo None)"

say "3. Lambda security group: revoke the rule that references it, wait for Lambda's ENIs to be released"
if [[ "$LAMBDA_SG" != None ]]; then
  [[ "$CLUSTER_SG" != None ]] && gone aws ec2 revoke-security-group-ingress --group-id "$CLUSTER_SG" --ip-permissions \
    "IpProtocol=tcp,FromPort=32100,ToPort=32101,UserIdGroupPairs=[{GroupId=$LAMBDA_SG}]"
  if $LIVE; then
    # AWS deletes a deleted function's hyperplane ENIs asynchronously (can take 20+ minutes).
    for i in $(seq 1 90); do
      n="$(aws ec2 describe-network-interfaces --filters "Name=group-id,Values=$LAMBDA_SG" --query 'length(NetworkInterfaces)' --output text)"
      [[ "$n" == 0 ]] && break
      echo "  waiting for $n Lambda ENI(s) to be released ($i/90)"; sleep 20
    done
  else
    echo "[dry-run] wait until: aws ec2 describe-network-interfaces --filters Name=group-id,Values=$LAMBDA_SG is empty"
  fi
  gone aws ec2 delete-security-group --group-id "$LAMBDA_SG"
fi

say "4. S3 gateway endpoint (not part of eksctl's stacks: must go before the VPC)"
read -r -a VPCES <<< "$(query vpce-0placeholder aws ec2 describe-vpc-endpoints --filters "Name=vpc-id,Values=$VPC_ID" \
  Name=tag:project,Values=photo-gallery --query 'VpcEndpoints[].VpcEndpointId' --output text 2>/dev/null || true)"
((${#VPCES[@]})) && gone aws ec2 delete-vpc-endpoints --vpc-endpoint-ids "${VPCES[@]}"

say "5. EKS cluster, node group, OIDC provider, IRSA role, VPC (eksctl CloudFormation stacks; ~10-15 min)"
if [[ -f "$GEN/cluster.yaml" ]]; then
  run eksctl delete cluster -f "$GEN/cluster.yaml" --wait --disable-nodegroup-eviction
else
  run eksctl delete cluster --name "$CLUSTER" --region "$AWS_REGION" --wait --disable-nodegroup-eviction
fi
run kubectl config delete-context "$KCTX"

say "6. S3 bucket (empty, then delete)"
gone aws s3 rm "s3://$BUCKET" --recursive
gone aws s3api delete-bucket --bucket "$BUCKET"

say "7. ECR repositories (with their images)"
for m in gallery-service gateway notification-worker; do
  gone aws ecr delete-repository --repository-name "photo-gallery/$m" --force
done

say "8. IAM: Lambda role (the IRSA role is deleted by eksctl in step 5)"
gone aws iam detach-role-policy --role-name photo-gallery-image-lambda \
  --policy-arn arn:aws:iam::aws:policy/service-role/AWSLambdaVPCAccessExecutionRole
gone aws iam delete-role-policy --role-name photo-gallery-image-lambda --policy-name image-lambda-s3-sqs
gone aws iam delete-role --role-name photo-gallery-image-lambda

say "9. local generated files holding secrets"
run rm -f "$GEN/lambda-env.json" "$GEN/secrets.env"
echo "teardown finished: now run scripts/aws/99-verify-teardown.sh (and check Billing tomorrow)"
