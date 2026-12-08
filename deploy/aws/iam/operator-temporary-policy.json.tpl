{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "EksClusterNodegroupsAddonsAccessEntries",
      "Effect": "Allow",
      "Action": "eks:*",
      "Resource": "*"
    },
    {
      "Sid": "EksctlReadsAwsPublicAmiParameters",
      "Effect": "Allow",
      "Action": ["ssm:GetParameter", "ssm:GetParameters"],
      "Resource": ["arn:aws:ssm:*::parameter/aws/*", "arn:aws:ssm:*:${ACCOUNT_ID}:parameter/aws/*"]
    },
    {
      "Sid": "CreateProjectRolesOnlyWithTheBoundary",
      "Effect": "Allow",
      "Action": ["iam:CreateRole", "iam:PutRolePolicy", "iam:DeleteRolePolicy", "iam:DetachRolePolicy"],
      "Resource": ["arn:aws:iam::${ACCOUNT_ID}:role/eksctl-${CLUSTER}-*", "arn:aws:iam::${ACCOUNT_ID}:role/photo-gallery-*"],
      "Condition": {"StringEquals": {"iam:PermissionsBoundary": "${BOUNDARY_ARN}"}}
    },
    {
      "Sid": "AttachOnlyKnownPoliciesToBoundedProjectRoles",
      "Effect": "Allow",
      "Action": "iam:AttachRolePolicy",
      "Resource": ["arn:aws:iam::${ACCOUNT_ID}:role/eksctl-${CLUSTER}-*", "arn:aws:iam::${ACCOUNT_ID}:role/photo-gallery-*"],
      "Condition": {
        "StringEquals": {"iam:PermissionsBoundary": "${BOUNDARY_ARN}"},
        "ArnLike": {"iam:PolicyARN": [
          "arn:aws:iam::aws:policy/AmazonEKSClusterPolicy",
          "arn:aws:iam::aws:policy/AmazonEKSVPCResourceController",
          "arn:aws:iam::aws:policy/AmazonEKSWorkerNodePolicy",
          "arn:aws:iam::aws:policy/AmazonEKSWorkerNodeMinimalPolicy",
          "arn:aws:iam::aws:policy/AmazonEKS_CNI_Policy",
          "arn:aws:iam::aws:policy/AmazonEC2ContainerRegistryPullOnly",
          "arn:aws:iam::aws:policy/AmazonEC2ContainerRegistryReadOnly",
          "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore",
          "arn:aws:iam::${ACCOUNT_ID}:policy/eksctl-*"
        ]}
      }
    },
    {
      "Sid": "ProjectRoleLifecycleNoPermissionChange",
      "Effect": "Allow",
      "Action": ["iam:DeleteRole", "iam:TagRole", "iam:UntagRole", "iam:UpdateAssumeRolePolicy"],
      "Resource": ["arn:aws:iam::${ACCOUNT_ID}:role/eksctl-${CLUSTER}-*", "arn:aws:iam::${ACCOUNT_ID}:role/photo-gallery-*"]
    },
    {
      "Sid": "PassProjectRolesToEksAndEc2Only",
      "Effect": "Allow",
      "Action": "iam:PassRole",
      "Resource": ["arn:aws:iam::${ACCOUNT_ID}:role/eksctl-${CLUSTER}-*", "arn:aws:iam::${ACCOUNT_ID}:role/photo-gallery-*"],
      "Condition": {"StringEquals": {"iam:PassedToService": ["eks.amazonaws.com", "ec2.amazonaws.com"]}}
    },
    {
      "Sid": "EksctlInstanceProfiles",
      "Effect": "Allow",
      "Action": [
        "iam:CreateInstanceProfile", "iam:DeleteInstanceProfile", "iam:AddRoleToInstanceProfile",
        "iam:RemoveRoleFromInstanceProfile", "iam:TagInstanceProfile"
      ],
      "Resource": "arn:aws:iam::${ACCOUNT_ID}:instance-profile/eksctl-${CLUSTER}-*"
    },
    {
      "Sid": "EksctlOwnPoliciesCreateAndDeleteOnly",
      "Effect": "Allow",
      "Action": ["iam:CreatePolicy", "iam:DeletePolicy"],
      "Resource": "arn:aws:iam::${ACCOUNT_ID}:policy/eksctl-*"
    },
    {
      "Sid": "OidcProvidersForIrsaAndGitHub",
      "Effect": "Allow",
      "Action": ["iam:CreateOpenIDConnectProvider", "iam:DeleteOpenIDConnectProvider", "iam:TagOpenIDConnectProvider"],
      "Resource": "arn:aws:iam::${ACCOUNT_ID}:oidc-provider/*"
    },
    {
      "Sid": "EksServiceLinkedRoles",
      "Effect": "Allow",
      "Action": "iam:CreateServiceLinkedRole",
      "Resource": "*",
      "Condition": {"StringEquals": {"iam:AWSServiceName": ["eks.amazonaws.com", "eks-nodegroup.amazonaws.com"]}}
    },
    {
      "Sid": "EcrLogin",
      "Effect": "Allow",
      "Action": "ecr:GetAuthorizationToken",
      "Resource": "*"
    },
    {
      "Sid": "ProjectEcrRepositories",
      "Effect": "Allow",
      "Action": [
        "ecr:CreateRepository", "ecr:DeleteRepository", "ecr:TagResource", "ecr:BatchDeleteImage",
        "ecr:PutImage", "ecr:InitiateLayerUpload", "ecr:UploadLayerPart", "ecr:CompleteLayerUpload",
        "ecr:BatchCheckLayerAvailability"
      ],
      "Resource": "arn:aws:ecr:${AWS_REGION}:${ACCOUNT_ID}:repository/photo-gallery/*"
    },
    {
      "Sid": "ProjectBucketOnly",
      "Effect": "Allow",
      "Action": [
        "s3:CreateBucket", "s3:DeleteBucket", "s3:PutBucketPublicAccessBlock", "s3:PutEncryptionConfiguration",
        "s3:PutBucketOwnershipControls", "s3:PutBucketTagging", "s3:PutLifecycleConfiguration",
        "s3:PutBucketNotification", "s3:ListBucket", "s3:DeleteObject"
      ],
      "Resource": ["arn:aws:s3:::${BUCKET}", "arn:aws:s3:::${BUCKET}/*"]
    }
  ]
}
