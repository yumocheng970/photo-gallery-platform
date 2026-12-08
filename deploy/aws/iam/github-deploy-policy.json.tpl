{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "EcrLoginHasNoResourceScope",
      "Effect": "Allow",
      "Action": "ecr:GetAuthorizationToken",
      "Resource": "*"
    },
    {
      "Sid": "PushTheThreeServiceImagesOnly",
      "Effect": "Allow",
      "Action": [
        "ecr:DescribeRepositories",
        "ecr:DescribeImages",
        "ecr:BatchCheckLayerAvailability",
        "ecr:BatchGetImage",
        "ecr:InitiateLayerUpload",
        "ecr:UploadLayerPart",
        "ecr:CompleteLayerUpload",
        "ecr:PutImage"
      ],
      "Resource": [
        "arn:aws:ecr:${AWS_REGION}:${ACCOUNT_ID}:repository/photo-gallery/gallery-service",
        "arn:aws:ecr:${AWS_REGION}:${ACCOUNT_ID}:repository/photo-gallery/gateway",
        "arn:aws:ecr:${AWS_REGION}:${ACCOUNT_ID}:repository/photo-gallery/notification-worker"
      ]
    },
    {
      "Sid": "KubeconfigForTheDemoClusterOnly",
      "Effect": "Allow",
      "Action": "eks:DescribeCluster",
      "Resource": "arn:aws:eks:${AWS_REGION}:${ACCOUNT_ID}:cluster/${CLUSTER}"
    }
  ]
}
