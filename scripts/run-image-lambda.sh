#!/usr/bin/env bash
# LOCAL invocation of image-lambda's real handler class in a normal JVM, against LocalStack S3.
# This is NOT AWS Lambda: no Lambda runtime, S3 trigger, IAM role, VPC or async retry policy is involved.
# The event is a real-format S3 ObjectCreated notification (bundled as image-lambda/src/main/resources/events/s3-object-created.template.json),
# parsed by the same serializer library the Lambda Java runtime uses.
#
# Usage:  scripts/run-image-lambda.sh <originalKey> [bucket]
#   originalKey: originals/{albumId}/{photoId}/{uploadId}/source (from the upload response / owner photo list)
# Needs:  ./mvnw -pl image-lambda -am -DskipTests package   and LocalStack from deploy/compose.yaml running.
# Reads S3_ENDPOINT, S3_PATH_STYLE, S3_EMULATOR_ACCESS_KEY/SECRET_KEY, AWS_REGION, S3_BUCKET from .env if present.
# Exit code: 0 = done (processed or permanently rejected; see JSON logs), 1 = transient failure (Lambda would retry).
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 ]]; then
  sed -n '2,12p' "$0"
  exit 2
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if [[ -f "$ROOT/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  . "$ROOT/.env"
  set +a
fi

KEY="$1"
BUCKET="${2:-${S3_BUCKET:-photo-gallery-local}}"
JAR="$ROOT/image-lambda/target/image-lambda-0.1.0-SNAPSHOT.jar"

if [[ ! -f "$JAR" ]]; then
  echo "Missing $JAR. Build it first: ./mvnw -pl image-lambda -am -DskipTests package" >&2
  exit 2
fi
export S3_BUCKET="$BUCKET"
# LocalRunner builds the notification from the bundled template and refuses keys that would need URL-encoding.
java -Djava.awt.headless=true -cp "$JAR" com.photogallery.imagelambda.local.LocalRunner --key "$KEY" --bucket "$BUCKET"
