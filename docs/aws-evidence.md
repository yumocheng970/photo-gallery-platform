# Phase 7-lite: AWS demonstration evidence (2026-12-07)

A **one-time, manual** deployment to AWS, run once with the developer's explicit approval and torn down the same
day. It is not a running environment, and this deployment was **not** done by CD: GitHub Actions only built and tested at the time.
A later, separate session (2026-12-08 UTC) verified the manual, approval-gated CD workflow once on a fresh temporary
cluster; that evidence is in [`cd.md`](cd.md#verified-on-aws-2026-12-08-utc). The plan, resource list, cost estimate and gates are in
[`aws-phase7-plan.md`](aws-phase7-plan.md). The scripts are the ones in `scripts/aws/` (`00`…`99`).

Account ID, bucket name, IP addresses and credentials are deliberately left out. The raw logs (demo output, Lambda
and service logs, rollout results, teardown log) are kept locally under `deploy/aws/.generated/evidence/`, which is
git-ignored.

## What was verified on real AWS

| Claim | Evidence |
|---|---|
| EKS cluster ran the stack | EKS 1.37 (nodes `v1.37.1-eks`, Amazon Linux 2023, containerd 2.3.7), eksctl 0.233.0, us-east-1. Managed node group: 2 × m7i-flex.large in us-east-1a and us-east-1b, both `Ready`. All pods `Running`: gateway ×2, gallery-service ×2, notification-worker, Postgres, Strimzi operator, Kafka (Strimzi 1.3.1, Kafka 4.3.2, 1 KRaft node), entity operator |
| Presigned upload to real S3 | Presigned PUT → `200`; replaying the same URL → `412` (`If-None-Match: *` is signed); `/complete` → `200` after a server-side `HeadObject`. gallery-service got its S3 credentials through IRSA |
| Real S3 → Lambda trigger | The bucket's `ObjectCreated` notification on `originals/` invoked the Lambda; the demo script did **not** invoke it (`PROCESS_CMD=":"`). Lambda logs show the good image → `photo.processed`, the fake JPEG → `photo.rejected` |
| Lambda in a VPC → Kafka on EKS | Java 21 Lambda in the cluster's private subnets, S3 through a gateway endpoint (no NAT gateway). It published to the Strimzi **NodePort listener over SASL_SSL** (SCRAM-SHA-512, cluster CA, hostname verification on, per-topic ACLs); `kafka.published` log lines carry partition and offset. Security groups allow the NodePorts only from the Lambda's security group |
| Kafka → PostgreSQL → outbox → notification | The consumer marked the good photo `PROCESSED` and the fake one `FAILED` (`UNSUPPORTED_FORMAT`). Finalize was blocked by the FAILED photo (`409`), succeeded after deleting it, the album became `READY`, `album.ready` went through the outbox, and notification-worker logged `NOTIFICATION delivered type=ALBUM_READY` |
| Authorization behind the gateway | `401` (no token), `401` (garbage JWT), `404` (other photographer's album), `403` (client tries to upload), `409` (upload into a finalized album); the client sees only the watermarked JPEG, with no original URL or filename |
| Full walkthrough | `scripts/aws/80-demo.sh` → `scripts/demo.sh` against the gateway NodePort: **`DEMO PASSED`** (album `791a03bd…`) |
| Rolling restart on EKS | See the rollout section below |
| Teardown | `90-teardown.sh` → `TEARDOWN COMPLETE`; `99-verify-teardown.sh` → `VERIFIED CLEAN`; resources also checked one by one (below) |

### Lambda measurements (from the REPORT lines)

| | Value |
|---|---|
| Runtime / config | `java21` (runtime `java:21.mainline.v136`), 1536 MB, 60 s timeout, 2 async retries, SQS on-failure destination |
| Cold start (`Init Duration`) | 2,361 – 3,133 ms (3 cold starts) |
| Handler duration | cold 394 – 1,742 ms; warm 111 – 486 ms (6 invocations after the handler fix) |
| Max memory used | 199 – 219 MB |

Only small demo images were processed (the watermarked output was 1,243 bytes), so these numbers say nothing about
large photos. Memory looks oversized for this input, but Lambda CPU scales with memory, so lowering it would need
its own measurement.

## Problems found on AWS (and what was done)

1. **The typed Lambda handler failed on the real AWS Java 21 runtime**, before any project code ran: `An error
   occurred during JSON parsing`, `ClassNotFoundException:
   com.amazonaws.services.s3.event.S3EventNotification$S3EventNotificationRecord`. The runtime's built-in event
   serializer took an AWS SDK v1 code path; local runs and the Testcontainers tests never use that serializer. Fix
   (commit `1eb9d45`): `S3ObjectCreatedStreamHandler`, a `RequestStreamHandler` that reads the three needed fields
   with the bundled Jackson and keeps the same batch/retry semantics. Unit tests check it maps events exactly like
   the typed handler, URL-encoded keys included. After deploying it, a test invoke returned `200` with no
   `FunctionError`, and the Lambda → Kafka → gallery-service path worked.
2. **`scripts/demo.sh` stopped silently at step 5 in real-trigger mode.** With no local Lambda log, a summary `grep`
   found nothing and `pipefail` + `set -e` ended the script. The S3-triggered Lambda had in fact processed both
   uploads (Lambda logs for album `ce8237f3…`). Fix (commit `8f91716`), then the full demo passed.
3. gallery-service restarted **once** at start-up because Postgres was not accepting connections yet; it recovered
   by itself. Ordering is left to probes and restarts, not init containers.
4. During teardown, Strimzi `KafkaTopic` finalizers kept the namespace from deleting within 300 s. No AWS resource
   was involved (no LoadBalancer Services, no PVCs), and deleting the cluster removed it.
5. **The control plane ran about 2 hours longer than needed.** The teardown log has no output between 21:31 and
   23:34 UTC (eksctl normally logs about once a minute), which points to the local machine being suspended; the
   cause was not confirmed. The nodes were already terminated, but `DeleteCluster` was only called at 23:35. Lesson:
   keep the machine awake until teardown has finished.

## Rollout test on EKS

`scripts/rollout-test.sh gallery-service` (driven by `80-demo.sh`): `kubectl rollout restart` of gallery-service
(2 replicas, `maxUnavailable: 0`, `preStop` sleep 5 s) while 4 threads sent requests through the gateway NodePort.

| Window | Requests | Failed | p50 | p95 | p99 | max |
|---|---|---|---|---|---|---|
| During the rollout (42.0 s) | 2,309 | **0** | 56 ms | 83 ms | 1,059 ms | 1,824 ms |
| Whole run | 3,457 | 1 | 55 ms | 82 ms | 1,064 ms | 10,010 ms |

The one failure was a read that timed out after 10 s at +53.28 s. It was **outside** the rollout window, and its
cause was not investigated. This is one run with 4 client threads from a laptop over the internet. It shows that
this rollout dropped nothing; it is not a zero-downtime guarantee.

## Timeline (UTC, from CloudTrail and the script logs)

| Time | Event |
|---|---|
| 20:26 | EC2 `RunInstances` dry runs (instance eligibility check, nothing created) |
| 20:28:54 | `CreateCluster` (EKS control plane billing starts) |
| 20:45:50 | Node instances launched |
| 20:58 – 20:59 | Connectivity test, then the first demo run (S3 trigger worked; script bug at step 5) |
| 21:00 – 21:02 | Second demo run: `DEMO PASSED`; rollout test |
| 21:02:46 | `90-teardown.sh` started |
| 21:28:31 | Node instances terminated |
| 23:35:16 | `DeleteCluster` (after the gap in item 5 above) |
| 23:39:52 | eksctl: "all cluster resources were deleted"; then S3, ECR, IAM; `TEARDOWN COMPLETE` |

## Teardown verification

- `90-teardown.sh` (exit 0) in order: S3 notification, Lambda, its log group and SQS queue; Strimzi and the namespace
  (warnings only, see item 4); Lambda security group after its ENIs were released; the S3 gateway endpoint; `eksctl
  delete cluster` (4 CloudFormation stacks: node group, IRSA, vpc-cni add-on, cluster/VPC); the S3 bucket (emptied);
  3 ECR repositories; the Lambda execution role. Residual check: **0 billable/blocking**.
- `99-verify-teardown.sh` (exit 0): no EKS cluster, no `eksctl-photo-gallery-*` stacks, no instances, load
  balancers, target groups, unattached EBS volumes, Elastic IPs, NAT gateways, eksctl VPC, VPC endpoints, Lambda
  ENIs, Lambda function, log groups, SQS queues, project IAM roles or OIDC provider; the bucket returns `404`.
  **`VERIFIED CLEAN`.**
- The tag search (Resource Groups Tagging API) still listed the two terminated instances, one security group rule and
  the VPC endpoint. That API keeps recently deleted resources for a while. Direct lookups return `NotFound` for the
  endpoint and the rule, and nothing for the instances.
- EKS and EC2 were also checked in us-east-2, us-west-1 and us-west-2: none.
- The developer's own IAM user and permissions were not changed by any script.

## Cost (estimate; the actual bill was not yet visible when this was written)

| Item | Running time | Rate | Estimate |
|---|---|---|---|
| EKS control plane | 20:28:54 → about 23:39, 3.2 h | $0.10/h | about $0.32 |
| 2 × m7i-flex.large | 20:45:50 → 21:28:31, 0.71 h each | $0.0958/h | about $0.14 |
| Public IPv4 (2 nodes) | 0.71 h each | $0.005/h | about $0.01 |
| EBS gp3 root volumes | 2 × 20 GiB, 0.71 h | $0.08/GB-month | < $0.01 |
| Lambda, S3, ECR, CloudWatch Logs, SQS | a few dozen invocations, MBs of data | | cents or free tier |
| **Total** | | | **about $0.50** |

Without the item 5 gap the total would have been about $0.30. The account is on the AWS Free plan and this was paid
from its credits; a $5 monthly budget alert was set beforehand. Check Billing → Bills for the real figure.

## Not verified on AWS

- Lambda's asynchronous retries and its SQS on-failure destination: no transient failure happened, so neither path
  ran.
- Large images, Lambda memory/CPU sizing under load, and any sustained traffic.
- Node or broker failure: one Kafka broker (replication factor 1, ephemeral storage) and an in-cluster ephemeral
  Postgres, chosen for a short demo. `replicas: 2` shows rolling updates, not fault tolerance.
- Any automated deployment. The AWS run was started by hand from the scripts; CI does not deploy.
