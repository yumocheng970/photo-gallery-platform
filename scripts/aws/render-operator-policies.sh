#!/usr/bin/env bash
# OFFLINE: renders the two customer-managed policies the DEVELOPER creates in the IAM console before a live run
# (Claude never creates or attaches IAM policies), into deploy/aws/.generated/ (git-ignored: they contain the
# account ID), and checks JSON validity and IAM size limits.
#   photo-gallery-role-boundary        <- role-boundary-policy.json.tpl  (permissions boundary of every project role)
#   photo-gallery-temporary-operator   <- operator-temporary-policy.json.tpl (attach to the operator user for the
#                                         session together with AmazonEC2FullAccess + AWSCloudFormationFullAccess,
#                                         keep ReadOnlyAccess; detach and delete after teardown)
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
ACCOUNT_ID="${AWS_ACCOUNT_ID:-123456789012}"
[[ "$ACCOUNT_ID" =~ ^[0-9]{12}$ ]] || { echo "AWS_ACCOUNT_ID in deploy/aws/config.env must be 12 digits" >&2; exit 2; }
BUCKET="$(bucket_name "$ACCOUNT_ID")"
for p in role-boundary operator-temporary; do
  render "$AWS_DIR/iam/$p-policy.json.tpl" "$GEN/$p-policy.json" ACCOUNT_ID="$ACCOUNT_ID" AWS_REGION="$AWS_REGION" \
    CLUSTER="$CLUSTER" BUCKET="$BUCKET" BOUNDARY_ARN="$(boundary_arn "$ACCOUNT_ID")"
  chmod 600 "$GEN/$p-policy.json"
done
python3 -I - "$GEN/role-boundary-policy.json" "$GEN/operator-temporary-policy.json" <<'PY'
import json, re, sys
for path in sys.argv[1:]:
    doc = json.load(open(path))
    size = len(re.sub(r"\s", "", json.dumps(doc)))
    assert size <= 6144, f"{path}: {size} > 6144 (managed policy limit, whitespace excluded)"
    print(f"  {path.split('/')[-1]}: valid JSON, {len(doc['Statement'])} statements, {size}/6144 chars")
PY
