# CD: GitHub Actions → ECR → EKS (manual, approval-gated)

> **Status: verified once on real AWS (2026-12-08 UTC), then torn down.** Run
> [47982870997](https://github.com/yumocheng970/photo-gallery-platform/actions/runs/47982870997) of this workflow,
> started by hand and approved in the `aws-demo` Environment, assumed the deploy role through GitHub OIDC, pushed the
> three images to ECR tagged with the commit SHA, and rolled all three EKS Deployments, with readiness `UP`. It is a
> **manual, one-off** run: nothing deploys automatically, and the AWS environment no longer exists (cluster, ECR, IAM
> role, OIDC provider and GitHub secrets were deleted the same session). The first Phase 7-lite deployment
> ([`aws-evidence.md`](aws-evidence.md)) was done by hand with `scripts/aws/`, not by this workflow.
> Details: [Verified on AWS](#verified-on-aws-2026-12-08-utc).

## What the workflow does

[`.github/workflows/cd.yml`](../.github/workflows/cd.yml), started only by hand ("Run workflow", `workflow_dispatch`)
on `main`:

1. **gate** (no AWS access): stops unless the `ci` workflow succeeded for this exact commit, so CD only ships
   commits that passed `mvn verify`.
2. **deploy**, in the GitHub Environment **`aws-demo`**. With required reviewers set, the job waits for a person to
   approve, and it gets no secrets or AWS credentials before that.
   1. Builds the jars and the three service images from the commit, still without AWS credentials.
   2. Gets **short-lived AWS credentials through GitHub OIDC** (`aws-actions/configure-aws-credentials`, 1 h
      session). No access keys are stored anywhere.
   3. Pushes `photo-gallery/{gallery-service,gateway,notification-worker}:<full commit SHA>` to ECR. The repositories
      have immutable tags; a tag that already exists is not pushed again, so re-running is safe.
   4. Optional, input `api_access=temporary-runner-ip`: adds the runner's IP to the EKS API allow-list for this run,
      and removes it at the end even when the run fails (see "EKS API networking").
   5. [`scripts/cd/deploy.sh`](../scripts/cd/deploy.sh): rolls the Deployments one at a time, verifies them, and
      **rolls back automatically** if anything fails.

CD changes **only the container images** of the three Deployments. It never creates infrastructure and never reads
application secrets. The cluster, Kafka, Postgres, Secrets and manifests come from `scripts/aws/00…80` (a manual
run that costs money). The Lambda is not a Pod and is not deployed here (`scripts/aws/50-lambda.sh`).

Runs never overlap (`concurrency: cd-aws-demo`) and are never cancelled half-way.

## Security design

| Layer | Choice | Why |
|---|---|---|
| Trigger | `workflow_dispatch` only, `main` only | Nothing deploys on push. [`check-workflow-policy.sh`](../scripts/cd/check-workflow-policy.sh) fails CI if a push trigger is ever added |
| Approval | GitHub Environment `aws-demo` with required reviewers | The approval happens before the job starts, so before any credentials exist |
| AWS identity | OIDC → role `photo-gallery-github-deploy`, trust conditions `sub = repo:…:environment:aws-demo` (exact string, see below), `ref = refs/heads/main`, `aud = sts.amazonaws.com`, max session 1 h | Only jobs of this repository, running in that Environment, from `main`, can assume it: not forks, not other repositories. The `ref` condition was added after an IAM Access Analyzer warning, so `main` is enforced by AWS too, not only by the Environment's branch rule (the live run assumed the role with this condition in place, so IAM does evaluate it) |
| AWS permissions | [`github-deploy-policy.json.tpl`](../deploy/aws/iam/github-deploy-policy.json.tpl): `ecr:GetAuthorizationToken` (AWS offers no resource scoping for it); push/describe on the **3 named** ECR repositories; `eks:DescribeCluster` on **this cluster** | Enough to push images and build a kubeconfig, nothing else. No IAM, S3, EC2 or Lambda actions, and no wildcard actions |
| Permissions boundary | Every project role (the GitHub role and all roles eksctl creates: cluster, node group, IRSA, vpc-cni add-on) carries [`photo-gallery-role-boundary`](../deploy/aws/iam/role-boundary-policy.json.tpl): EC2/ELB/autoscaling, cluster reads, image pulls, image pushes to the 3 repos, the project bucket. **No IAM (except the ELB service-linked role) and no `sts:AssumeRole`** | A role's effective permissions are the intersection of its policies and its boundary, so whatever policy a role gets, it can't do IAM or reach other roles |
| Optional | [`github-deploy-endpoint-policy.json.tpl`](../deploy/aws/iam/github-deploy-endpoint-policy.json.tpl): `eks:UpdateClusterConfig` + `eks:DescribeUpdate` on this cluster, only with `--with-endpoint-access` | Needed only for `temporary-runner-ip`. `UpdateClusterConfig` can change more than the allow-list (for example logging or endpoint access), which is why it is opt-in |
| Kubernetes identity | EKS **access entry** mapping the role to group `photo-gallery-deployers`, with **no EKS access policy** ([`45-cd-access.sh`](../scripts/aws/45-cd-access.sh)); the cluster uses `authenticationMode: API_AND_CONFIG_MAP` | Access entries are managed through the EKS API instead of editing `aws-auth`, and disappear with the cluster |
| Kubernetes permissions | [`cd-rbac.yaml`](../deploy/k8s/eks/cd-rbac.yaml): in namespace `photo-gallery` only, `get`/`patch` on the 3 named Deployments, `list`/`watch` Deployments and ReplicaSets, read pods, events and logs, `get services/proxy` on `gateway:http` and `gallery-service:http` | No Secrets, ConfigMaps, `exec`, or other namespaces |
| Public logs | Account ID and role ARN are Environment **secrets** (masked from the first step); `mask-aws-account-id: true`; `allowed-account-ids` | Actions logs of a public repository are public; credentials can't be used against a different account by mistake |
| Supply chain | Every action pinned to a full commit SHA; kubectl v1.37.3 with a SHA-256 written in the workflow | Tags can be moved; a checksum downloaded next to the file proves nothing |

## EKS API networking

The cluster's public API endpoint accepts only `publicAccessCidrs` (the developer's /32, `deploy/aws/cluster.yaml.tpl`).
GitHub-hosted runners have changing IPs, so by default they are refused. The deploy script checks this first and
stops with exit code 3 and an explanation, before anything changes.

| Option | Implemented | Trade-off |
|---|---|---|
| `already-allowed` (default) | yes | The workflow assumes the endpoint already accepts the runner, for example because the developer opened it for the demo window. Nothing extra in IAM |
| `temporary-runner-ip` | yes, [`eks-api-access.sh`](../scripts/cd/eks-api-access.sh) | Adds `<runner IP>/32`, waits for the EKS update, deploys, removes exactly that CIDR (`always()`). Never adds `0.0.0.0/0`, never removes a CIDR it did not add. Costs extra IAM (`UpdateClusterConfig`) and **one EKS update per change: measured once at ~30 s to add and ~105 s to remove**. If the runner is killed before cleanup, the /32 stays until removed by hand |
| Self-hosted runner in the VPC (private endpoint) | no | No public API exposure, but it needs a machine in the VPC (cost) and GitHub advises against self-hosted runners on public repositories |
| `publicAccessCidrs = 0.0.0.0/0` | no (not recommended) | Authentication is still required, but the API server is exposed to the whole internet |

## Failure handling

`scripts/cd/deploy.sh` exit codes: `0` deployed and verified (or already at the tag) · `1` failed and **rolled back**
to the images recorded before the run · `2` failed **and** rollback failed (manual action; the previous images are
in the job summary) · `3` API unreachable · `4` not authorized (access entry / RBAC) · `5` a Deployment is missing.

- **Preflight, before any change:** the API is reachable; `kubectl auth can-i` for every action it will take; all
  three Deployments exist; the previous images are recorded.
- **Rollout:** one Deployment at a time (`notification-worker`, `gallery-service`, `gateway`), with `kubectl
  rollout status --timeout`. On a timeout it prints diagnostics (pods, events, logs of pods that are not Ready),
  then sets every Deployment it changed back to its previous image, newest first, and waits for those rollouts.
- **Verification:** each Deployment's spec references the new image; `observedGeneration`, updated, ready and
  available replicas all match; every pod that is not terminating runs the new image and is Ready; gateway and
  gallery-service `/actuator/health/readiness` return `UP` through the API server's service proxy. That route works
  even though the NodePort is closed to the runner.
- **Limits:** a rollback restores images, not data. Flyway migrations that gallery-service ran at start-up stay, so
  migrations must stay backward compatible with the previous version. There is no end-to-end functional test after a
  deploy (the demo needs the NodePort and the demo password); the manual `scripts/aws/80-demo.sh` covers that.

## What was validated locally

| Check | Result |
|---|---|
| actionlint 1.7.12 on `ci.yml` and `cd.yml` | 0 errors; the inputs exist in the pinned `configure-aws-credentials` v6.3.2 `action.yml` |
| `scripts/cd/check-workflow-policy.sh` | 13/13 checks pass; a copy with a push trigger and an unpinned action fails 2 checks |
| `scripts/cd/test-deploy-kind.sh 8e4f833`: `deploy.sh` against the kind cluster, CD RBAC enforced by impersonating group `photo-gallery-deployers` | **17/17**: an identity without the group is refused (exit 4, nothing changed); a real version change to the images that ran on EKS, all Ready, readiness `UP` via the service proxy (proves the RBAC, including `resourceNames` on `services/proxy`); re-run is a no-op; an unpullable image rolls out, times out, is diagnosed and rolled back (exit 1); unreachable API (exit 3); missing Deployment (exit 5). The cluster was put back on its original images afterwards |
| `scripts/cd/test-eks-api-access.sh` (fake `aws` and `curl`) | 13/13: add/remove, idempotency, never removes foreign CIDRs, `0.0.0.0/0` untouched, refuses when the public endpoint is disabled or the cluster isn't ACTIVE, failed and stuck EKS updates, bad runner IP, never empties the list |
| `scripts/aws/dry-run-all.sh` (now including `15-github-oidc` and `45-cd-access`) | runs to completion, printing commands only |
| Rendered IAM documents | valid JSON; the trust `sub` defaults to `repo:<owner>/<repo>:environment:aws-demo` (override with `GITHUB_SUB`, see below); no wildcard actions; the optional statement appears only with `--with-endpoint-access` |
| `cd-rbac.yaml` | `kubectl apply --dry-run=server` accepted on kind; part of the EKS kustomize render |
| shellcheck (`-S warning`) on `scripts/cd/*.sh`, `scripts/aws/*.sh` | clean |
| `scripts/aws/test-teardown.sh` | 56/56 (unchanged by this work) |

The kind deploy test depends on a local cluster, so it does not run in CI. CI runs the policy check and the
fake-AWS test.

## Verified on AWS (2026-12-08 UTC)

One manual run on a temporary EKS 1.37 cluster built with `scripts/aws/` 10 → 20 → 30 → 40 → 45, using the IAM design
above (boundary on every project role, the temporary operator policy for the human operator). Raw logs and
CloudTrail extracts are kept locally and git-ignored, because they contain the account ID and IP addresses.

| Check | Result |
|---|---|
| Infrastructure stages 10, 20, 30, 40, 45 | all succeeded with the temporary operator policy; no `AccessDenied` |
| Boundary | present on the eksctl cluster role, node role, vpc-cni add-on role, the gallery-service IRSA role and the GitHub deploy role |
| Access entry + RBAC | access entry of type STANDARD, group `photo-gallery-deployers`, **0** access policies; impersonated `auth can-i` matrix 7/7 allowed actions yes, 9/9 forbidden actions no (Secrets, `exec`, other namespaces, other Deployments …) |
| First run (47974049477) | **failed at OIDC** (`Not authorized to perform sts:AssumeRoleWithWebIdentity`), before any change. CloudTrail showed that this repository sends the **immutable-ID subject** `repo:<owner>@<owner-id>/<repo>@<repo-id>:environment:aws-demo`, not `repo:<owner>/<repo>:…`. Fix: the trust `sub` is now set from `GITHUB_SUB` (exact string, no wildcards; `15-github-oidc.sh` refuses anything else), keeping the `ref` and `aud` conditions |
| Second run (47982870997) | **passed.** Gate job confirmed a successful `ci` run for the SHA; the deploy job waited for approval (~10 min), then ran for ~4 min 40 s |
| OIDC | CloudTrail `AssumeRoleWithWebIdentity` OK, session `gh-cd-47982870997-1`; no stored AWS keys anywhere |
| ECR | 3 × `PutImage` by `photo-gallery-github-deploy`, tag `2815e9d8c2cacce76fe540613b68cf2470ce7a9d`, new digests (different from the baseline `ecc628d` images) |
| `temporary-runner-ip` | runner /32 added (EKS update ~30 s), API answered, removed in `always()` (~105 s); `publicAccessCidrs` ended at the developer's single /32 |
| Rollout | `deploy.sh`: preflight passed; notification-worker, gallery-service, gateway rolled one at a time (~66 s in total); every pod replaced and Ready on the SHA image (5/5); readiness `UP` for gateway and gallery-service through the service proxy; `DEPLOY OK`. All three Deployments at revision 2 |
| Smoke test after the run | `80-demo.sh` steps 0–4 passed on the new version (health, login, authorization checks, presigned S3 uploads). Step 6 timed out **as expected**: the Lambda stages (50/70) were not deployed for this CD test, so nothing processed the upload |
| Logs | the account ID does not appear in the saved Actions log (masked secrets + `mask-aws-account-id`) |

**Honest scope.** The application code was the same in both commits; the run proves the delivery path (identity,
registry, rollout, verification), not a functional change. Rollback was exercised only against kind (see above),
not on EKS. One run is not a reliability figure.

**Cleanup.** `90-teardown.sh` completed with no failed step; `99-verify-teardown.sh` reported no billable
leftovers (resources still listed by the tagging API were checked directly: instances terminated, volumes, ENIs and
the VPC endpoint gone). Then `15-github-oidc.sh --delete` removed the deploy role and the GitHub OIDC provider, and the
`aws-demo` Environment secrets and variables were deleted (the Environment and its protection rules remain).

## Still not verified

- Automatic rollback on EKS (only on kind).
- `already-allowed` mode on EKS (the run used `temporary-runner-ip`).
- Any deploy that changes behaviour or runs a new Flyway migration.

## Setup steps that need your approval

These were done once for the 2026-12-08 run and then undone. To repeat, run them in this order, and only for an approved, time-boxed demo, because steps
3–4 bring back the hourly cost of the cluster (about $0.31/h, see `aws-phase7-plan.md`).

**Operator permissions (you, in the IAM console; never done by Claude):**

0. `scripts/aws/render-operator-policies.sh` renders two customer-managed policies into the git-ignored
   `deploy/aws/.generated/` (they contain the account ID). Create them in the console **boundary first**, with these exact names:
   - `photo-gallery-role-boundary` ← `role-boundary-policy.json`
   - `photo-gallery-temporary-operator` ← `operator-temporary-policy.json`. This is eksctl's documented
     minimum ("IamLimitedAccess" and "EksAllAccess"), tightened as follows. It may create or change project roles
     (`eksctl-photo-gallery-*`, `photo-gallery-*`) **only if they carry the boundary**; attach only an allow-list of
     AWS-managed EKS/ECR/SSM policies plus `eksctl-*`; `PassRole` only to `eks.amazonaws.com` and
     `ec2.amazonaws.com`; it **cannot** remove or replace a boundary or edit any policy version; it has ECR and S3
     write access only to the project's repositories and bucket. Reads come from `ReadOnlyAccess`.

   Attach `photo-gallery-temporary-operator`, `AmazonEC2FullAccess` and `AWSCloudFormationFullAccess` (eksctl's
   documented minimum) to the operator user for the session, and keep `ReadOnlyAccess`. Remaining breadth:
   `AmazonEC2FullAccess` and `eks:*` can create EC2/EKS resources anywhere in the account (a cost risk), but they
   can't escalate IAM, because `PassRole` only reaches roles that carry the boundary. This policy does not support
   `50-lambda.sh` (Lambda role/`PassRole` to Lambda), which the CD test does not need.

**IAM for CD:**
1. Add to your git-ignored `deploy/aws/config.env`: `GITHUB_REPO=yumocheng970/photo-gallery-platform`,
   `GITHUB_ENVIRONMENT=aws-demo`, and `CD_ENDPOINT_ACCESS=yes` only if you want `temporary-runner-ip`. If the
   repository sends the immutable-ID subject (check a failed `AssumeRoleWithWebIdentity` in CloudTrail), also set
   `GITHUB_SUB=repo:<owner>@<owner-id>/<repo>@<repo-id>:environment:aws-demo`.
2. Review the dry run: `scripts/aws/15-github-oidc.sh` (prints the OIDC provider, role, trust and policy; the
   rendered JSON is in `deploy/aws/.generated/github-deploy-*.json`). Then, if approved:
   `CONFIRM_AWS=yes scripts/aws/15-github-oidc.sh`. It creates the GitHub OIDC provider (free), the role and its
   inline policy; the role carries the permissions boundary. Both are free.

**AWS demo environment (costs money; same gates as Phase 7):**
3. `CONFIRM_AWS=yes` `10-base` → `20-cluster` → `30-network` → `40-k8s` (also applies `cd-rbac.yaml`). The
   cluster template now sets `authenticationMode: API_AND_CONFIG_MAP`; it worked on the 2026-12-08 cluster.
4. `CONFIRM_AWS=yes scripts/aws/45-cd-access.sh`: creates the access entry (free, deleted with the cluster).

**GitHub (repository settings):**
5. Settings → Environments → New environment **`aws-demo`**:
   - Required reviewers: you.
   - Deployment branches and tags: selected branches, `main` only.
   - Environment **secrets**: `AWS_ACCOUNT_ID`, and `AWS_DEPLOY_ROLE_ARN` (`arn:aws:iam::<account>:role/photo-gallery-github-deploy`).
   - Environment **variables**: `AWS_REGION=us-east-1`, `EKS_CLUSTER=photo-gallery`.
6. Pushing the workflow file to `main` requires your approval of a push. Then Actions → **cd** → Run workflow,
   and approve the deployment when GitHub asks.

**Afterwards:**
7. Same-day teardown: `90-teardown.sh` + `99-verify-teardown.sh`. The access entry goes with the cluster. The
   GitHub role is listed as a *free* leftover ("IAM roles photo-gallery-*"); remove it with
   `CONFIRM_AWS=yes scripts/aws/15-github-oidc.sh --delete`, which keeps the OIDC provider if another role still
   trusts it. If `temporary-runner-ip` was used and the run was killed, check `publicAccessCidrs` before teardown.
8. Then, in the console: detach the three session policies from the operator user, delete
   `photo-gallery-temporary-operator`, and delete `photo-gallery-role-boundary` last (only once no role uses it).

Validation of these IAM documents (offline and read-only, before any were created):
- **IAM Access Analyzer `ValidatePolicy`:** no findings on the operator, boundary and GitHub deploy policies. The
  GitHub trust policy has only a generic audience SUGGESTION.
- **Boundary coverage:** the gallery-service and GitHub policies, and the AWS-managed policies eksctl attaches
  (fetched read-only), all fit inside the boundary. The exceptions are two
  `AmazonEC2ContainerRegistryPullOnly` actions for features this project doesn't use (pull-through cache, ECR
  bearer-token sign-in).
- **eksctl:** `eksctl create cluster --dry-run` accepts the rendered config, with the boundary on all four roles.
