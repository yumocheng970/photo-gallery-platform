#!/usr/bin/env bash
# Step 7 (configuration, free): allow S3 to invoke the function and add the ObjectCreated notification for
# originals/ only (the function writes only processed/, so it can never trigger itself).
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
load_state
ACCOUNT_ID="${ACCOUNT_ID:-$(account_id)}"
BUCKET="${BUCKET:-$(bucket_name "$ACCOUNT_ID")}"
LAMBDA_ARN="${LAMBDA_ARN:-arn:aws:lambda:$AWS_REGION:$ACCOUNT_ID:function:photo-gallery-image-lambda}"
run aws lambda add-permission --function-name photo-gallery-image-lambda --statement-id s3-originals \
  --action lambda:InvokeFunction --principal s3.amazonaws.com \
  --source-arn "arn:aws:s3:::$BUCKET" --source-account "$ACCOUNT_ID"
render "$AWS_DIR/s3/notification.json.tpl" "$GEN/notification.json" LAMBDA_ARN="$LAMBDA_ARN"
run aws s3api put-bucket-notification-configuration --bucket "$BUCKET" \
  --notification-configuration "file://$GEN/notification.json"
run aws s3api get-bucket-notification-configuration --bucket "$BUCKET"
echo "trigger done"
