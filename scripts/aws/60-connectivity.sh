#!/usr/bin/env bash
# Step 6 (no new resources): prove Lambda -> S3 (gateway endpoint) and Lambda -> Kafka (TLS + SCRAM over the
# NodePort, hostname verification on) BEFORE wiring the S3 trigger.
# Invokes the function synchronously with a synthetic ObjectCreated event for a key that does not exist:
# HeadObject returns 404 (ListBucket granted), the handler publishes photo.rejected(OBJECT_MISSING), and
# gallery-service discards it as an unknown photo. Nothing in the database changes.
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
load_state
ACCOUNT_ID="${ACCOUNT_ID:-$(account_id)}"
BUCKET="${BUCKET:-$(bucket_name "$ACCOUNT_ID")}"
FN=photo-gallery-image-lambda
A="$(python3 -c 'import uuid;print(uuid.uuid4())')"; P="$(python3 -c 'import uuid;print(uuid.uuid4())')"; U="$(python3 -c 'import uuid;print(uuid.uuid4())')"
KEY="originals/$A/$P/$U/source"
python3 -I - "$GEN/connectivity-event.json" "$BUCKET" "$KEY" "$AWS_REGION" <<'PY'
import json, sys
out, bucket, key, region = sys.argv[1:]
json.dump({"Records": [{"eventSource": "aws:s3", "eventName": "ObjectCreated:Put", "awsRegion": region,
    "s3": {"bucket": {"name": bucket}, "object": {"key": key, "size": 1, "sequencer": "00"}}}]}, open(out, "w"))
PY
say "invoke with missing key $KEY"
run aws lambda invoke --function-name "$FN" --cli-binary-format raw-in-base64-out \
  --payload "file://$GEN/connectivity-event.json" --log-type Tail \
  --query '[StatusCode,FunctionError]' --output text "$GEN/connectivity-response.json"
run cat "$GEN/connectivity-response.json"
say "expected: Lambda log shows photo.rejected published; gallery-service log shows the discard"
run aws logs tail "/aws/lambda/$FN" --since 5m --format short
k logs deployment/gallery-service --since=5m --all-containers=false
echo "PASS if: StatusCode 200, no FunctionError, Lambda log has \"event\":\"photo.rejected\" with OBJECT_MISSING,"
echo "         gallery-service log has 'photo event discarded' for photoId $P"
