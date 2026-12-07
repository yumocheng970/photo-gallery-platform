#!/usr/bin/env bash
# Step 0 (read-only): tools, config, identity, EKS version support, budget, leftovers from an earlier run.
# Live mode only READS from AWS (sts, eks describe-cluster-versions, budgets, tagging API). Creates nothing.
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
banner
need_tools aws eksctl kubectl docker python3 git

say "config"
for v in AWS_REGION AZ1 AZ2 CLUSTER K8S_VERSION MY_IP_CIDR; do
  [[ -n "${!v:-}" ]] || { echo "config.env: $v is empty" >&2; exit 2; }
  echo "  $v=${!v}"
done
[[ "$MY_IP_CIDR" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}/32$ ]] || { echo "MY_IP_CIDR must be a single /32" >&2; exit 2; }
[[ "$AZ1" == "$AWS_REGION"* && "$AZ2" == "$AWS_REGION"* && "$AZ1" != "$AZ2" ]] || { echo "AZ1/AZ2 must be two AZs of $AWS_REGION" >&2; exit 2; }
if $LIVE && [[ "$MY_IP_CIDR" == 203.0.113.10/32 ]]; then echo "MY_IP_CIDR is still the documentation example" >&2; exit 2; fi

say "build artifacts"
JAR="$ROOT/image-lambda/target/image-lambda-0.1.0-SNAPSHOT.jar"
[[ -f "$JAR" ]] || { echo "missing $JAR: run ./mvnw -B clean verify first" >&2; exit 2; }
SIZE=$(stat -c %s "$JAR")
echo "  image-lambda jar: $((SIZE / 1024 / 1024)) MiB (direct upload limit 50 MiB zipped)"
((SIZE < 50 * 1024 * 1024)) || { echo "jar too large for direct Lambda upload" >&2; exit 2; }
echo "  image tag: $(image_tag)"

say "identity (read-only)"
ACCOUNT_ID="$(account_id)"
echo "  account: $ACCOUNT_ID   bucket will be: $(bucket_name "$ACCOUNT_ID")"

say "EKS version $K8S_VERSION support status (read-only)"
query "STANDARD_SUPPORT" aws eks describe-cluster-versions --cluster-versions "$K8S_VERSION" \
  --query 'clusterVersions[0].versionStatus' --output text
echo "  must print STANDARD_SUPPORT (extended support costs \$0.60/h instead of \$0.10/h)"

say "budget alarm (read-only; the developer creates it in the console)"
query "photo-gallery-demo 10.0 USD" aws budgets describe-budgets --account-id "$ACCOUNT_ID" \
  --query 'Budgets[].[BudgetName,BudgetLimit.Amount,BudgetLimit.Unit]' --output text
echo "  stop here if no budget is listed"

say "leftovers tagged project=photo-gallery in $AWS_REGION (read-only; should be empty before a new run)"
query "" aws resourcegroupstaggingapi get-resources --tag-filters Key=project,Values=photo-gallery \
  --query 'ResourceTagMappingList[].ResourceARN' --output text
query "" aws eks list-clusters --query "clusters[?@=='$CLUSTER']" --output text
echo "preflight done"
