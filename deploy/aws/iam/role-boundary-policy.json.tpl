{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "ClusterAndNodeNetworkingCniAndLoadBalancers",
      "Effect": "Allow",
      "Action": ["ec2:*", "elasticloadbalancing:*", "autoscaling:*", "kms:DescribeKey"],
      "Resource": "*"
    },
    {
      "Sid": "NodesAndCdReadTheCluster",
      "Effect": "Allow",
      "Action": [
        "eks:DescribeCluster", "eks:ListClusters", "eks:DescribeNodegroup", "eks:ListNodegroups",
        "eks:DescribeAddon", "eks:ListAddons", "eks-auth:AssumeRoleForPodIdentity"
      ],
      "Resource": "*"
    },
    {
      "Sid": "CdTemporaryRunnerIpOnThisClusterOnly",
      "Effect": "Allow",
      "Action": ["eks:UpdateClusterConfig", "eks:DescribeUpdate"],
      "Resource": "arn:aws:eks:${AWS_REGION}:${ACCOUNT_ID}:cluster/${CLUSTER}"
    },
    {
      "Sid": "NodesPullImagesIncludingAwsAddonRegistries",
      "Effect": "Allow",
      "Action": [
        "ecr:GetAuthorizationToken", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer",
        "ecr:BatchCheckLayerAvailability", "ecr:DescribeImages", "ecr:DescribeRepositories"
      ],
      "Resource": "*"
    },
    {
      "Sid": "CdPushesProjectImagesOnly",
      "Effect": "Allow",
      "Action": ["ecr:InitiateLayerUpload", "ecr:UploadLayerPart", "ecr:CompleteLayerUpload", "ecr:PutImage"],
      "Resource": "arn:aws:ecr:${AWS_REGION}:${ACCOUNT_ID}:repository/photo-gallery/*"
    },
    {
      "Sid": "GalleryServiceProjectBucketOnly",
      "Effect": "Allow",
      "Action": ["s3:GetObject", "s3:PutObject", "s3:DeleteObject", "s3:ListBucket"],
      "Resource": ["arn:aws:s3:::${BUCKET}", "arn:aws:s3:::${BUCKET}/*"]
    },
    {
      "Sid": "ClusterRoleLoadBalancerServiceLinkedRole",
      "Effect": "Allow",
      "Action": "iam:CreateServiceLinkedRole",
      "Resource": "*",
      "Condition": {"StringEquals": {"iam:AWSServiceName": "elasticloadbalancing.amazonaws.com"}}
    }
  ]
}
