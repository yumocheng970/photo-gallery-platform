#!/usr/bin/env bash
# Guards the CD workflow's safety properties so a later edit cannot silently weaken them (runs in CI).
# Text checks on purpose (no YAML library needed); actionlint checks syntax and semantics separately.
set -euo pipefail
F="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/.github/workflows/cd.yml}"
fails=0
check() { if eval "$2"; then echo "ok:   $1"; else echo "FAIL: $1"; fails=$((fails + 1)); fi; }

# Keys directly under "on:" (2-space indent) until the next top-level key.
# shellcheck disable=SC2034  # used inside the eval of check
triggers="$(awk '/^on:/{f=1; next} f && /^[^ #]/{exit} f && /^  [a-z_]+:/{sub(/:.*/,""); gsub(/ /,""); print}' "$F" | sort -u | paste -sd, -)"
check "only trigger is workflow_dispatch (no push / pull_request / schedule)" '[[ "$triggers" == workflow_dispatch ]]'
check "workflow-level permissions are empty" 'grep -qx "permissions: {}" "$F"'
check "the deploy job runs in the approval Environment aws-demo" 'grep -qE "^    environment: aws-demo$" "$F"'
check "id-token: write is granted exactly once (deploy job only)" '[[ "$(grep -cE "^\s+id-token: write" "$F")" == 1 ]]'
check "the gate job only deploys from main" 'grep -qF "if: github.ref == '"'"'refs/heads/main'"'"'" "$F"'
check "deploy needs the CI gate" 'grep -qE "^    needs: gate$" "$F"'
check "deploys are never cancelled half-way" 'grep -qE "^  cancel-in-progress: false" "$F"'
check "every action is pinned to a full commit SHA" '! grep -E "^\s+(- )?uses:" "$F" | grep -vqE "@[0-9a-f]{40}( |$)"'
check "no long-term AWS keys anywhere" '! grep -qiE "aws-access-key-id|aws-secret-access-key|AWS_SECRET_ACCESS_KEY" "$F"'
check "credentials come from OIDC role assumption" 'grep -qE "^\s+role-to-assume: \\$\{\{ secrets\.AWS_DEPLOY_ROLE_ARN \}\}" "$F"'
check "account ID is a secret (masked in public logs) and allow-listed" 'grep -qF "allowed-account-ids: \${{ secrets.AWS_ACCOUNT_ID }}" "$F"'
check "images are tagged with the commit SHA" 'grep -qE "^      TAG: \\$\{\{ github\.sha \}\}$" "$F"'
check "the temporary API access is always removed" 'grep -qF "if: always() && inputs.api_access == '"'"'temporary-runner-ip'"'"'" "$F"'
echo "== $fails failed"
[[ "$fails" == 0 ]]
