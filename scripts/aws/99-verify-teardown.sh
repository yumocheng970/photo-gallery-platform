#!/usr/bin/env bash
# Read-only check that nothing billable is left. Every section should print nothing (or "None").
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
load_state
ACCOUNT_ID="${ACCOUNT_ID:-$(account_id)}"
BUCKET="${BUCKET:-$(bucket_name "$ACCOUNT_ID")}"
check() { local what="$1"; shift; echo "-- $what"; query "" "$@" 2>&1 || true; }

check "EKS clusters" aws eks list-clusters --query clusters --output text
check "CloudFormation stacks eksctl-$CLUSTER-* (not deleted)" aws cloudformation list-stacks \
  --query "StackSummaries[?starts_with(StackName,'eksctl-$CLUSTER') && StackStatus!='DELETE_COMPLETE'].[StackName,StackStatus]" --output text
check "EC2 instances tagged project=photo-gallery (not terminated)" aws ec2 describe-instances \
  --filters Name=tag:project,Values=photo-gallery "Name=instance-state-name,Values=pending,running,stopping,stopped" \
  --query 'Reservations[].Instances[].InstanceId' --output text
check "load balancers (all; expect none from this project)" aws elbv2 describe-load-balancers --query 'LoadBalancers[].LoadBalancerArn' --output text
check "target groups" aws elbv2 describe-target-groups --query 'TargetGroups[].TargetGroupArn' --output text
check "unattached EBS volumes" aws ec2 describe-volumes --filters Name=status,Values=available --query 'Volumes[].[VolumeId,Size]' --output text
check "Elastic IPs" aws ec2 describe-addresses --query 'Addresses[].[PublicIp,AllocationId]' --output text
check "NAT gateways (not deleted)" aws ec2 describe-nat-gateways --filter Name=state,Values=pending,available \
  --query 'NatGateways[].NatGatewayId' --output text
check "VPCs from eksctl" aws ec2 describe-vpcs --filters "Name=tag:alpha.eksctl.io/cluster-name,Values=$CLUSTER" --query 'Vpcs[].VpcId' --output text
check "VPC endpoints tagged" aws ec2 describe-vpc-endpoints --filters Name=tag:project,Values=photo-gallery --query 'VpcEndpoints[].VpcEndpointId' --output text
check "ENIs in security group photo-gallery-image-lambda" aws ec2 describe-network-interfaces \
  --filters Name=group-name,Values=photo-gallery-image-lambda --query 'NetworkInterfaces[].NetworkInterfaceId' --output text
check "Lambda function" aws lambda list-functions --query "Functions[?FunctionName=='photo-gallery-image-lambda'].FunctionName" --output text
check "log groups" aws logs describe-log-groups --log-group-name-prefix /aws/lambda/photo-gallery --query 'logGroups[].logGroupName' --output text
check "SQS queues" aws sqs list-queues --queue-name-prefix photo-gallery --query QueueUrls --output text
check "S3 bucket $BUCKET (expect an error: Not Found / 404)" aws s3api head-bucket --bucket "$BUCKET"
check "ECR repositories" aws ecr describe-repositories --query "repositories[?starts_with(repositoryName,'photo-gallery/')].repositoryName" --output text
check "IAM roles photo-gallery-*" aws iam list-roles --query "Roles[?starts_with(RoleName,'photo-gallery')].RoleName" --output text
check "OIDC providers (eksctl's should be gone)" aws iam list-open-id-connect-providers --output text
check "anything else tagged project=photo-gallery in $AWS_REGION" aws resourcegroupstaggingapi get-resources \
  --tag-filters Key=project,Values=photo-gallery --query 'ResourceTagMappingList[].ResourceARN' --output text
echo "Also check other regions if any command ran with a different AWS_REGION, and Billing > Bills the next day."
