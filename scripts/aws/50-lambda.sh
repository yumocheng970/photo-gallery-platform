#!/usr/bin/env bash
# Step 5 (CREATES, ~free at demo volume): image-lambda execution role, on-failure SQS queue, log group (1-day
# retention), and the Java 21 function in the EKS VPC private subnets with the Kafka SASL_SSL settings.
# The S3 trigger is NOT added here (70-trigger.sh), so connectivity can be tested first (60-connectivity.sh).
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
load_state
ACCOUNT_ID="${ACCOUNT_ID:-$(account_id)}"
BUCKET="${BUCKET:-$(bucket_name "$ACCOUNT_ID")}"
VPC_ID="${VPC_ID:-$(cluster_vpc)}"
LAMBDA_SG="${LAMBDA_SG:-sg-0lambdaplaceholder}"
KAFKA_BOOTSTRAP="${KAFKA_BOOTSTRAP:-10.0.1.10:32100}"
FN=photo-gallery-image-lambda
ROLE=photo-gallery-image-lambda
QUEUE=photo-gallery-image-lambda-failures
JAR="$ROOT/image-lambda/target/image-lambda-0.1.0-SNAPSHOT.jar"

say "execution role $ROLE (S3 originals read, processed write, SQS on-failure; VPC ENI + logs via AWS managed policy)"
render "$AWS_DIR/iam/image-lambda-policy.json.tpl" "$GEN/image-lambda-policy.json" \
  BUCKET="$BUCKET" AWS_REGION="$AWS_REGION" ACCOUNT_ID="$ACCOUNT_ID"
run aws iam create-role --role-name "$ROLE" --assume-role-policy-document "file://$AWS_DIR/iam/lambda-trust.json" \
  --tags "$TAG_KV" --query Role.Arn --output text
run aws iam put-role-policy --role-name "$ROLE" --policy-name image-lambda-s3-sqs \
  --policy-document "file://$GEN/image-lambda-policy.json"
run aws iam attach-role-policy --role-name "$ROLE" \
  --policy-arn arn:aws:iam::aws:policy/service-role/AWSLambdaVPCAccessExecutionRole

say "on-failure queue + log group"
QUEUE_URL="$(create "https://sqs.$AWS_REGION.amazonaws.com/$ACCOUNT_ID/$QUEUE" aws sqs create-queue --queue-name "$QUEUE" \
  --attributes MessageRetentionPeriod=345600 --tags project=photo-gallery --query QueueUrl --output text)"
QUEUE_ARN="arn:aws:sqs:$AWS_REGION:$ACCOUNT_ID:$QUEUE"
run aws logs create-log-group --log-group-name "/aws/lambda/$FN" --tags project=photo-gallery
run aws logs put-retention-policy --log-group-name "/aws/lambda/$FN" --retention-in-days 1

say "function environment (SCRAM password + cluster CA read from Kubernetes secrets, written to a mode-600 file)"
ENV_FILE="$GEN/lambda-env.json"
if $LIVE; then
  PASS="$(kubectl --context "$KCTX" -n "$NS" get secret image-lambda -o jsonpath='{.data.password}' | base64 -d)"
  CA="$(kubectl --context "$KCTX" -n "$NS" get secret photo-kafka-cluster-ca-cert -o jsonpath='{.data.ca\.crt}' | base64 -d)"
else
  PASS="dry-run-password"; CA="$(cat "$ROOT/image-lambda/src/test/resources/kafka/test-ca.pem")"
fi
(umask 077; PASS="$PASS" CA="$CA" python3 -I - "$ENV_FILE" "$BUCKET" "$KAFKA_BOOTSTRAP" <<'PY'
import json, os, sys
out, bucket, bootstrap = sys.argv[1:]
env = {
    "S3_BUCKET": bucket,
    "KAFKA_BOOTSTRAP_SERVERS": bootstrap,
    "KAFKA_SECURITY_PROTOCOL": "SASL_SSL",
    "KAFKA_SASL_MECHANISM": "SCRAM-SHA-512",
    "KAFKA_SASL_USERNAME": "image-lambda",
    "KAFKA_SASL_PASSWORD": os.environ["PASS"],
    "KAFKA_SSL_TRUSTSTORE_PEM": os.environ["CA"].strip().replace("\n", "\\n"),
    "JAVA_TOOL_OPTIONS": "-XX:+TieredCompilation -XX:TieredStopAtLevel=1",
}
doc = {"Variables": env}
size = sum(len(k) + len(v) for k, v in env.items())
if size > 4096:
    sys.exit(f"Lambda environment is {size} bytes; the limit is 4 KB")
json.dump(doc, open(out, "w"))
print(f"  environment: {len(env)} variables, {size} bytes of 4096 (values not shown)")
PY
)
unset PASS CA

SUBNETS="$(private_subnets "$VPC_ID")"
say "function $FN (java21, x86_64, 1536 MB, 60 s, private subnets $SUBNETS)"
$LIVE && sleep 10   # IAM role propagation before Lambda validates it
run aws lambda create-function --function-name "$FN" --runtime java21 --architectures x86_64 \
  --handler com.photogallery.imagelambda.handler.S3ObjectCreatedStreamHandler::handleRequest \
  --role "arn:aws:iam::$ACCOUNT_ID:role/$ROLE" --zip-file "fileb://$JAR" \
  --memory-size 1536 --timeout 60 \
  --vpc-config "SubnetIds=$SUBNETS,SecurityGroupIds=$LAMBDA_SG" \
  --environment "file://$ENV_FILE" --logging-config "LogGroup=/aws/lambda/$FN,LogFormat=Text" \
  --tags project=photo-gallery --query FunctionArn --output text
run aws lambda wait function-active-v2 --function-name "$FN"
# Async invocations (S3 events): 2 retries, then the event goes to the SQS queue instead of being dropped.
run aws lambda put-function-event-invoke-config --function-name "$FN" --maximum-retry-attempts 2 \
  --maximum-event-age-in-seconds 3600 --destination-config "OnFailure={Destination=$QUEUE_ARN}"
save_state LAMBDA_ARN "arn:aws:lambda:$AWS_REGION:$ACCOUNT_ID:function:$FN"
save_state QUEUE_URL "$QUEUE_URL"
echo "lambda done (env file $ENV_FILE is deleted by teardown)"
