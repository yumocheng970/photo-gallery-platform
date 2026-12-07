{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "ReadOriginals",
      "Effect": "Allow",
      "Action": ["s3:GetObject"],
      "Resource": "arn:aws:s3:::${BUCKET}/originals/*"
    },
    {
      "Sid": "WriteProcessedOnly",
      "Effect": "Allow",
      "Action": ["s3:PutObject"],
      "Resource": "arn:aws:s3:::${BUCKET}/processed/*"
    },
    {
      "Sid": "ListBucketSoMissingKeysReturn404Not403",
      "Effect": "Allow",
      "Action": ["s3:ListBucket"],
      "Resource": "arn:aws:s3:::${BUCKET}"
    },
    {
      "Sid": "OnFailureDestination",
      "Effect": "Allow",
      "Action": ["sqs:SendMessage"],
      "Resource": "arn:aws:sqs:${AWS_REGION}:${ACCOUNT_ID}:photo-gallery-image-lambda-failures"
    }
  ]
}
