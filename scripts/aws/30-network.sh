#!/usr/bin/env bash
# Step 3 (CREATES, free): S3 gateway VPC endpoint (no NAT), Lambda security group, and the two narrow ingress rules
# on the EKS cluster security group (which eksctl managed nodes use):
#   tcp 32100-32101 (Kafka TLS+SCRAM NodePorts) from the Lambda security group only
#   tcp 30080       (gateway NodePort)          from MY_IP_CIDR only
# Kafka is never reachable from the internet.
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
VPC_ID="$(cluster_vpc)"
CLUSTER_SG="$(cluster_sg)"
save_state VPC_ID "$VPC_ID"; save_state CLUSTER_SG "$CLUSTER_SG"
echo "  vpc=$VPC_ID cluster-sg=$CLUSTER_SG"
# The rules below go on the EKS cluster security group, which managed nodes normally carry. Verify on the real nodes.
NODE_SGS="$(query "sg-0clusterplaceholder" aws ec2 describe-instances \
  --filters "Name=tag:eks:cluster-name,Values=$CLUSTER" Name=instance-state-name,Values=running \
  --query 'Reservations[].Instances[].SecurityGroups[].GroupId' --output text)"
echo "  security groups on the nodes: $(tr '\t' '\n' <<< "$NODE_SGS" | sort -u | tr '\n' ' ')"
grep -qw -- "$CLUSTER_SG" <<< "$NODE_SGS" || { echo "nodes do not carry the cluster SG $CLUSTER_SG: stop and adjust the rules" >&2; exit 1; }

say "S3 gateway endpoint on every route table of the VPC (free; replaces a NAT gateway for S3 traffic)"
read -r -a RTBS <<< "$(query "rtb-0public rtb-0priva rtb-0privb" aws ec2 describe-route-tables \
  --filters "Name=vpc-id,Values=$VPC_ID" --query 'RouteTables[].RouteTableId' --output text)"
VPCE_ID="$(create vpce-0placeholder aws ec2 create-vpc-endpoint --vpc-id "$VPC_ID" --vpc-endpoint-type Gateway \
  --service-name "com.amazonaws.$AWS_REGION.s3" --route-table-ids "${RTBS[@]}" \
  --tag-specifications 'ResourceType=vpc-endpoint,Tags=[{Key=project,Value=photo-gallery}]' \
  --query VpcEndpoint.VpcEndpointId --output text)"
save_state VPCE_ID "$VPCE_ID"

say "Lambda security group (egress only)"
LAMBDA_SG="$(create sg-0lambdaplaceholder aws ec2 create-security-group --vpc-id "$VPC_ID" \
  --group-name photo-gallery-image-lambda --description "image-lambda ENIs (egress only)" \
  --tag-specifications 'ResourceType=security-group,Tags=[{Key=project,Value=photo-gallery}]' \
  --query GroupId --output text)"
save_state LAMBDA_SG "$LAMBDA_SG"

say "ingress rules on the cluster security group"
run aws ec2 authorize-security-group-ingress --group-id "$CLUSTER_SG" --ip-permissions \
  "IpProtocol=tcp,FromPort=32100,ToPort=32101,UserIdGroupPairs=[{GroupId=$LAMBDA_SG,Description=image-lambda-to-kafka-nodeport}]" \
  --tag-specifications 'ResourceType=security-group-rule,Tags=[{Key=project,Value=photo-gallery}]'
run aws ec2 authorize-security-group-ingress --group-id "$CLUSTER_SG" --ip-permissions \
  "IpProtocol=tcp,FromPort=30080,ToPort=30080,IpRanges=[{CidrIp=$MY_IP_CIDR,Description=developer-to-gateway}]" \
  --tag-specifications 'ResourceType=security-group-rule,Tags=[{Key=project,Value=photo-gallery}]'
echo "network done: vpce=$VPCE_ID lambda-sg=$LAMBDA_SG"
