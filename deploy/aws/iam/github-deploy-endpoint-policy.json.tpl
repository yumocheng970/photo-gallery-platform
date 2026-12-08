{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "OptionalTemporaryRunnerIpOnTheApiEndpoint",
      "Effect": "Allow",
      "Action": ["eks:UpdateClusterConfig", "eks:DescribeUpdate"],
      "Resource": "arn:aws:eks:${AWS_REGION}:${ACCOUNT_ID}:cluster/${CLUSTER}"
    }
  ]
}
