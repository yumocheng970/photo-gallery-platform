# CD: GitHub Actions → ECR → EKS (manual, approval-gated)

> **Status: implemented and validated locally only. It has never run against AWS.** No real CD deployment has
> happened, and the IAM role, OIDC provider and EKS access entry it needs do not exist. The one real AWS deployment
> so far (2026-12-07, [`aws-evidence.md`](aws-evidence.md)) was done **by hand** with `scripts/aws/`, not by this
> workflow. "Validated locally" below means: lint, policy checks, a fake-AWS test, and the deploy script run
> against a real Kubernetes API server (kind) with the CD permissions enforced.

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
| AWS identity | OIDC → role `photo-gallery-github-deploy`, trust condition `sub = repo:<owner>/<repo>:environment:aws-demo`, `aud = sts.amazonaws.com`, max session 1 h | Only jobs of this repository running in that Environment can assume it: not other branches' jobs outside the Environment, not forks, not other repositories |
| AWS permissions | [`github-deploy-policy.json.tpl`](../deploy/aws/iam/github-deploy-policy.json.tpl): `ecr:GetAuthorizationToken` (AWS offers no resource scoping for it); push/describe on the **3 named** ECR repositories; `eks:DescribeCluster` on **this cluster** | Enough to push images and build a kubeconfig, nothing else. No IAM, S3, EC2 or Lambda actions, and no wildcard actions |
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
| `temporary-runner-ip` | yes, [`eks-api-access.sh`](../scripts/cd/eks-api-access.sh) | Adds `<runner IP>/32`, waits for the EKS update, deploys, removes exactly that CIDR (`always()`). Never adds `0.0.0.0/0`, never removes a CIDR it did not add. Costs extra IAM (`UpdateClusterConfig`) and **several minutes per change (not measured)**. If the runner is killed before cleanup, the /32 stays until removed by hand |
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
| Rendered IAM documents | valid JSON; the trust `sub` is `repo:yumocheng970/photo-gallery-platform:environment:aws-demo`; no wildcard actions; the optional statement appears only with `--with-endpoint-access` |
| `cd-rbac.yaml` | `kubectl apply --dry-run=server` accepted on kind; part of the EKS kustomize render |
| shellcheck (`-S warning`) on `scripts/cd/*.sh`, `scripts/aws/*.sh` | clean |
| `scripts/aws/test-teardown.sh` | 56/56 (unchanged by this work) |

The kind deploy test depends on a local cluster, so it does not run in CI. CI runs the policy check and the
fake-AWS test.

## Not verified (needs a real AWS run)

- OIDC role assumption, the trust condition and the IAM policy against real AWS (for example, whether ECR push needs
  any action the policy lacks).
- The EKS access entry and `authenticationMode: API_AND_CONFIG_MAP` on a real cluster. eksctl's schema only types
  the field as a string; the value is one of the three EKS API values.
- `temporary-runner-ip` against the real EKS API, including how long each endpoint update takes.
- Any run of `cd.yml` on GitHub: it has never been started.

## Setup steps that need your approval

None of these have been done. Run them in this order, and only for an approved, time-boxed demo, because steps
3–4 bring back the hourly cost of the cluster (about $0.31/h, see `aws-phase7-plan.md`).

**IAM (needs IAM permissions; `pgp-dev` no longer has them, so grant them yourself or run this as an admin):**
1. Add to your git-ignored `deploy/aws/config.env`: `GITHUB_REPO=yumocheng970/photo-gallery-platform`,
   `GITHUB_ENVIRONMENT=aws-demo`, and `CD_ENDPOINT_ACCESS=yes` only if you want `temporary-runner-ip`.
2. Review the dry run: `scripts/aws/15-github-oidc.sh` (prints the OIDC provider, role, trust and policy; the
   rendered JSON is in `deploy/aws/.generated/github-deploy-*.json`). Then, if approved:
   `CONFIRM_AWS=yes scripts/aws/15-github-oidc.sh`. It creates the GitHub OIDC provider (free), the role and its
   inline policy. Both are free and can stay between demos.

**AWS demo environment (costs money; same gates as Phase 7):**
3. `CONFIRM_AWS=yes` `10-base` → `20-cluster` → `30-network` → `40-k8s` (also applies `cd-rbac.yaml`). The
   cluster template now sets `authenticationMode: API_AND_CONFIG_MAP`; this has not been tried on a real cluster.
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
