#!/usr/bin/env bash
# Step 1 (CREATES, costs pennies): ECR repositories + pushed images, private encrypted S3 bucket.
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
ACCOUNT_ID="$(account_id)"
BUCKET="$(bucket_name "$ACCOUNT_ID")"
TAG="$(image_tag)"
REGISTRY="$ACCOUNT_ID.dkr.ecr.$AWS_REGION.amazonaws.com"
save_state ACCOUNT_ID "$ACCOUNT_ID"; save_state BUCKET "$BUCKET"; save_state TAG "$TAG"; save_state REGISTRY "$REGISTRY"

say "ECR repositories (scan on push off, tagged)"
for m in gallery-service gateway notification-worker; do
  if [[ "$(query NONE aws ecr describe-repositories --repository-names "photo-gallery/$m" --query 'repositories[0].repositoryName' --output text 2>/dev/null || echo NONE)" == NONE ]]; then
    run aws ecr create-repository --repository-name "photo-gallery/$m" --image-tag-mutability IMMUTABLE \
      --tags "$TAG_KV" --output text --query repository.repositoryUri
  fi
done

say "push images photo-gallery/*:$TAG (built by scripts/build-images.sh)"
for m in gallery-service gateway notification-worker; do
  docker image inspect "photo-gallery/$m:$TAG" >/dev/null 2>&1 || { $LIVE && { echo "missing image photo-gallery/$m:$TAG: run scripts/build-images.sh $TAG" >&2; exit 2; }; echo "  note: photo-gallery/$m:$TAG not built locally"; }
done
if $LIVE; then
  aws ecr get-login-password | docker login --username AWS --password-stdin "$REGISTRY" >/dev/null
else
  echo "[dry-run] aws ecr get-login-password | docker login --username AWS --password-stdin $REGISTRY"
fi
for m in gallery-service gateway notification-worker; do
  run docker tag "photo-gallery/$m:$TAG" "$REGISTRY/photo-gallery/$m:$TAG"
  run docker push -q "$REGISTRY/photo-gallery/$m:$TAG"
done

say "S3 bucket $BUCKET: private (Block Public Access), SSE-S3, owner-enforced, tagged"
if [[ "$AWS_REGION" == us-east-1 ]]; then
  run aws s3api create-bucket --bucket "$BUCKET"
else
  run aws s3api create-bucket --bucket "$BUCKET" --create-bucket-configuration "LocationConstraint=$AWS_REGION"
fi
run aws s3api put-public-access-block --bucket "$BUCKET" --public-access-block-configuration \
  BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
run aws s3api put-bucket-encryption --bucket "$BUCKET" --server-side-encryption-configuration \
  '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"},"BucketKeyEnabled":true}]}'
run aws s3api put-bucket-ownership-controls --bucket "$BUCKET" \
  --ownership-controls 'Rules=[{ObjectOwnership=BucketOwnerEnforced}]'
run aws s3api put-bucket-tagging --bucket "$BUCKET" --tagging 'TagSet=[{Key=project,Value=photo-gallery}]'
# Safety net if teardown is forgotten: objects expire after 2 days (no versioning, so this really deletes).
run aws s3api put-bucket-lifecycle-configuration --bucket "$BUCKET" --lifecycle-configuration \
  '{"Rules":[{"ID":"expire-demo-objects","Status":"Enabled","Filter":{"Prefix":""},"Expiration":{"Days":2},"AbortIncompleteMultipartUpload":{"DaysAfterInitiation":1}}]}'
echo "base done: bucket=$BUCKET registry=$REGISTRY tag=$TAG"
