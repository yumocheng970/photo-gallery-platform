{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "PresignUploadHeadAndDeleteOriginals",
      "Effect": "Allow",
      "Action": ["s3:PutObject", "s3:GetObject", "s3:DeleteObject"],
      "Resource": "arn:aws:s3:::${BUCKET}/originals/*"
    },
    {
      "Sid": "PresignDownloadProcessed",
      "Effect": "Allow",
      "Action": ["s3:GetObject"],
      "Resource": "arn:aws:s3:::${BUCKET}/processed/*"
    },
    {
      "Sid": "ListBucketSoMissingKeysReturn404Not403",
      "Effect": "Allow",
      "Action": ["s3:ListBucket"],
      "Resource": "arn:aws:s3:::${BUCKET}"
    }
  ]
}
