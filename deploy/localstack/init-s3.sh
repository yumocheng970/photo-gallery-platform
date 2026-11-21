#!/bin/bash
# LocalStack ready.d hook: private bucket, Block Public Access, narrow CORS for one approved dev origin.
# LocalStack may not enforce Block Public Access / CORS exactly like AWS. CORS is not authorization.
set -euo pipefail

BUCKET="${S3_BUCKET:-photo-gallery-local}"
ORIGIN="${S3_CORS_ORIGIN:-http://localhost:5173}"

awslocal s3api head-bucket --bucket "$BUCKET" 2>/dev/null || awslocal s3api create-bucket --bucket "$BUCKET"

awslocal s3api put-public-access-block --bucket "$BUCKET" --public-access-block-configuration \
  BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true

awslocal s3api put-bucket-cors --bucket "$BUCKET" --cors-configuration "{
  \"CORSRules\": [{
    \"AllowedOrigins\": [\"$ORIGIN\"],
    \"AllowedMethods\": [\"PUT\", \"GET\"],
    \"AllowedHeaders\": [\"content-type\", \"if-none-match\"],
    \"MaxAgeSeconds\": 600
  }]
}"

echo "init-s3: bucket $BUCKET ready (Block Public Access on, CORS origin $ORIGIN)"
