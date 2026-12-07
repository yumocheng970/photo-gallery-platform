# Phase 7-lite: one-time AWS demonstration — deployment plan

> **Executed once on 2026-12-07 and torn down the same day.** Results: [`aws-evidence.md`](aws-evidence.md). The text
> below is the plan as written before the run; the status line that follows is from that time.

Status (before the run): **local preparation done; no AWS resource has been created, and no AWS account has been accessed.**
Everything AWS-facing is scripted under `scripts/aws/` and runs in **dry-run mode by default**, printing commands
without contacting AWS. Running anything for real needs `CONFIRM_AWS=yes` **and** the developer's explicit approval of
the resource list and costs below. Prices were checked on 2026-12-06 (sources at the end) and must be re-checked on
the day of the run.

Goal: real evidence for **presigned upload → S3 ObjectCreated → AWS Lambda (Java 21) → Kafka (Strimzi on EKS) →
gallery-service → outbox → album.ready → notification-worker**, plus one rollout test on EKS, then teardown the same
day. Region: `us-east-1`. Every resource is tagged `project=photo-gallery`.

---

## 0. Local preparation: what was built and verified (free, 2026-12-06)

| Item | Where | Verified by |
|---|---|---|
| IRSA support: the AWS SDK default chain needs the `sts` module for web-identity tokens; it was **missing** (it would have failed on EKS with "To use web identity tokens, the 'sts' service module must be on the class path") | `gallery-service/pom.xml` | `IrsaCredentialsTest`: a fake STS on a local HTTP server, `DefaultCredentialsProvider` resolves session credentials, and the presigned URL carries `X-Amz-Security-Token`. The test fails when `sts` is removed |
| Real S3 returns **403, not 404**, for a missing key without `s3:ListBucket`. Before the change, `S3ObjectStore.head` turned that into a generic 500 | `S3ObjectStore`, `ObjectStoreAccessDeniedException` | `S3ObjectStoreHeadTest` (200 / 404 → empty / 403 → explicit error naming `s3:ListBucket` / 503 propagates). Both IAM policies grant `s3:ListBucket` |
| Presigned URLs signed with IRSA session credentials stop working when the session ends | EKS overlay: `S3_PRESIGN_PUT_TTL=PT5M`, `S3_PRESIGN_GET_TTL=PT5M` | config only |
| Kafka TLS + SCRAM for the Lambda: optional env vars `KAFKA_SECURITY_PROTOCOL` / `KAFKA_SASL_MECHANISM` / `KAFKA_SASL_USERNAME` / `KAFKA_SASL_PASSWORD` / `KAFKA_SSL_TRUSTSTORE_PEM` (inline PEM). The default stays PLAINTEXT. SASL_PLAINTEXT is refused, hostname verification stays on, and the password is masked in `toString` | `KafkaSecurity`, `KafkaProcessedEventPublisher`, `ImageLambdaFactory` | `KafkaSecurityTest` (5 tests, including building a real `KafkaProducer` with SASL_SSL + PEM) **and** the kind rehearsal below |
| Strimzi 1.3.1 / Kafka 4.3.2 manifests as a kustomize Component: KRaft node pool (1 node, ephemeral), internal SCRAM listener for the apps, TLS + SCRAM NodePort listener for the Lambda, 6 KafkaTopics, 3 KafkaUsers with per-topic ACLs | `deploy/k8s/strimzi/` | applied on kind; all CRs Ready |
| **Finding 1: Strimzi's broker certificate has only in-cluster DNS SANs.** A client that dials a node IP fails TLS hostname verification (`SSL handshake failed`, seen in the rehearsal). Fix: the deploy scripts set `bootstrap.alternativeNames` (all node InternalIPs) and `brokers[0].advertisedHost`, and Strimzi adds them as IP SANs | `scripts/kind-strimzi-up.sh`, `scripts/aws/40-k8s.sh` | `openssl s_client` showed `IP Address:<node IP>` on 32100 and 32101 after the patch |
| **Finding 2: without `auth-exception-retry-interval`, Spring Kafka permanently stops a listener container after an authorization error, while the pod stays Ready.** This happened after a broker restart: ephemeral KRaft metadata (SCRAM users, ACLs) is wiped until the Strimzi operators re-create it | `spring.kafka.listener.auth-exception-retry-interval: 10s` (gallery-service, notification-worker) | `KafkaPipelineIT` / `NotificationWorkerIT` assert it on every container. Kind: broker pod deleted, Ready after 28 s; the gallery-service pods logged 82 and 68 auth exceptions, 0 "stopping container", 0 restarts; the demo passed again 208 s after the delete |
| Kind Strimzi rehearsal: the apps use SCRAM on the internal listener; the image-lambda Job uses **SASL_SSL to `<node IP>:32100`** with the cluster CA, hostname verification on, and ACLs enforced | `scripts/kind-strimzi-up.sh` / `kind-strimzi-down.sh`, `scripts/kind-process.sh` | `scripts/kind-demo.sh` → DEMO PASSED (several runs, last 2026-12-06 after all changes) |
| EKS overlay: real S3 (no endpoint, virtual-hosted style), IRSA ServiceAccount, ephemeral Postgres, no LocalStack, Strimzi component, topology spread for gallery-service and gateway | `deploy/k8s/eks/` | rendered by `scripts/aws/40-k8s.sh` (dry run). `kubectl apply --dry-run=server` on the kind API accepted all 23 objects. The Postgres StatefulSet was checked under another name, because kind's existing one has an immutable PVC template |
| eksctl ClusterConfig (NAT disabled, 2 AZs, OIDC, IRSA role, 2 × m7i-flex.large (was t3.medium until 2026-12-07), 20 GiB gp3, IMDSv1 off, pod IMDS blocked, logging off, tags) | `deploy/aws/cluster.yaml.tpl` | rendered config validated against **eksctl 0.225.0's own JSON schema** (`eksctl utils schema`): 0 errors, and a deliberate typo is rejected. `eksctl --dry-run` was not usable offline: it calls STS first |
| IAM policies, Lambda trust policy, S3 notification | `deploy/aws/iam/`, `deploy/aws/s3/` | JSON parses after substitution |
| Deploy, connectivity, trigger, demo, teardown and verify scripts | `scripts/aws/00…99` | `scripts/aws/dry-run-all.sh` runs every step without errors; `bash -n`; shellcheck clean |
| `rollout-test.sh` takes `KUBE_CONTEXT` / `SECRETS_FILE` / `APPLY_DIR`; `demo.sh` labels step 5 correctly when an S3 event does the processing (`PROCESS_CMD=:`) and no longer uses a racy `grep -q` under pipefail | `scripts/` | kind demo passed; kind rollout test ran with the defaults |

Not verified locally (it can only be verified on AWS): the real IRSA token exchange, real S3 event delivery, Lambda
ENIs in a VPC, the S3 gateway endpoint, security group rules, ECR pulls, EKS node capacity, and eksctl's
CloudFormation run.

---

## 1. What changes from the kind setup

| Area | kind (MVP) | EKS (prepared) |
|---|---|---|
| Kafka | Plain `apache/kafka` StatefulSet, PLAINTEXT | Strimzi 1.3.1, Kafka 4.3.2 (KRaft, 1 combined node, RF 1, ephemeral), SCRAM + ACLs. The kafka-clients 3.9.2 apps work against the 4.3.2 broker (rehearsed) |
| Lambda's Kafka client | PLAINTEXT | SASL_SSL, SCRAM-SHA-512, PEM truststore (Strimzi cluster CA), hostname verification on |
| S3 | LocalStack, static dummy keys, path-style | Real S3; gallery-service uses IRSA; Lambda uses its execution role; 5-minute presigned URLs |
| Trigger | `kind-process.sh` Job | S3 `ObjectCreated` notification (`originals/` prefix) → Lambda (async, 2 retries, on-failure SQS) |
| Storage | local-path PVCs | `emptyDir` for Postgres and Kafka, so no EBS CSI driver and no orphaned volumes. A pod reschedule loses demo data (accepted) |
| Images | `kind load` | ECR (`IMMUTABLE` tags = git SHA); nodes pull with the managed node role |
| Entry point | NodePort 30080 → 127.0.0.1:8080 | NodePort 30080 on a node public IP; security group allows the developer's /32 only; plain HTTP (demo users only) |
| Node → pod IAM | n/a | `disablePodIMDS: true`: pods cannot use the node role; S3 only through IRSA |

---

## 2. Network design

```text
VPC 192.168.0.0/16 (eksctl), 2 AZs, NAT gateway DISABLED
 ├─ public subnets  (0.0.0.0/0 → IGW): EKS managed nodes, each with a public IPv4
 │     EKS cluster security group (used by the managed nodes), extra ingress:
 │        tcp 30080        from <developer IP>/32         gateway NodePort
 │        tcp 32100-32101  from sg photo-gallery-image-lambda   Kafka bootstrap + broker 0 NodePorts
 │        (Kafka is NOT reachable from the internet)
 ├─ private subnets (no default route): image-lambda ENIs, sg photo-gallery-image-lambda (no ingress)
 └─ S3 gateway VPC endpoint (free), on ALL route tables of the VPC
```

- **Lambda → Kafka:** the bootstrap is `<node A InternalIP>:32100`. The broker advertises `<node A InternalIP>:32101`
  (`advertisedHost`), and `externalTrafficPolicy: Cluster` lets any node forward the NodePort to the broker pod.
  The certificate has every node IP as a SAN. The Lambda dials an IP address, so it needs no DNS for Kafka.
- **Lambda has no internet access** (private subnets, no NAT). It doesn't need any: S3 goes through the gateway
  endpoint, while CloudWatch Logs and the on-failure destination are handled by the Lambda service, not the
  function's ENI. The default egress-all rule stays because there is no route out of the VPC anyway.
- **Demo-only limitation:** if node A is replaced, its IP changes. The Kafka patch and the Lambda env must then be
  re-applied (re-run `40-k8s.sh`, then `aws lambda update-function-configuration` with a regenerated env).
- **SCRAM password in Lambda env:** it is read live from the KafkaUser Secret into a mode-600 file and passed as
  `--environment file://…`. It is never printed or placed on a command line, and the file is deleted at teardown.
  Lambda encrypts env vars at rest with an AWS-managed key, but anyone with `lambda:GetFunctionConfiguration` can
  read them. In production I would use Secrets Manager, which needs an interface endpoint (~$0.02/h for 2 AZs)
  without NAT. It is not used here.
- **ACLs:** image-lambda may only `Write`/`Describe` `photo.processed` and `photo.rejected`. The idempotent producer
  needs no cluster `IdempotentWrite` ACL on Kafka ≥ 2.8 (rehearsed with `enable.idempotence=true`).

### IAM (least privilege)
- `photo-gallery-image-lambda` (execution role): `AWSLambdaVPCAccessExecutionRole` (ENIs + logs);
  `s3:GetObject` on `originals/*`; `s3:PutObject` on `processed/*` only; `s3:ListBucket` (so a missing key is a 404);
  `sqs:SendMessage` to `photo-gallery-image-lambda-failures`.
- `photo-gallery-gallery-service` (IRSA, created by eksctl, trusted only by `system:serviceaccount:photo-gallery:gallery-service`):
  `s3:PutObject` / `s3:GetObject` / `s3:DeleteObject` on `originals/*`, `s3:GetObject` on `processed/*`, and `s3:ListBucket`.
- `ListBucket` has no prefix condition: both roles can already read both prefixes, so listing keys reveals nothing
  more. Gateway, notification-worker, Postgres and Kafka get no AWS permissions.

---

## 3. Capacity check (2 × m7i-flex.large)

**Node type changed on 2026-12-07 from t3.medium to m7i-flex.large.** The Gate 2 read-only checks found three things:
- the account is on the AWS **Free plan**, and t3.medium is not free-tier eligible, so it may be refused (unconfirmed);
- m7i-flex.large **is** eligible (`aws ec2 describe-instance-types --filters Name=free-tier-eligible,Values=true`);
- the account's On-Demand standard vCPU quota is **5**, which rules out a 3rd node. The extra memory has to come
  from bigger nodes instead.

m7i-flex.large = 2 vCPU, 8 GiB; VPC CNI max pods = 29 per node (3 ENIs × (10 − 1) + 2). After the EKS AMI
reservations (kube-reserved 255 Mi + 11 Mi × 29 = 574 Mi, eviction 100 Mi, CPU ≈ 70 m), allocatable is about
**7.0 GiB and 1.93 vCPU per node**, ≈ 14 GiB / 3.86 vCPU / 58 pods for two nodes (confirm with
`kubectl describe node` after creation). For comparison, t3.medium allowed ≈ 3.3 GiB and 17 pods per node.

| Pod (count) | Memory request (limit) | CPU request | Working set measured on kind, 2026-12-06 |
|---|---|---|---|
| gallery-service (2) | 2 × 512 Mi (768 Mi) | 2 × 250 m | 422 / 478 MiB |
| gateway (2) | 2 × 256 Mi (512 Mi) | 2 × 200 m | 294 / 305 MiB (**above** the request, below the limit) |
| notification-worker (1) | 256 Mi (512 Mi) | 100 m | 272 MiB |
| Postgres (1) | 256 Mi (512 Mi) | 100 m | 91 MiB |
| Kafka broker+controller (1, heap 512 m) | 1 Gi (1 Gi) | 250 m | 734 MiB |
| Strimzi entity operator (topic + user) | 2 × 256 Mi (256 Mi) | 2 × 100 m | 167 + 176 MiB |
| Strimzi cluster operator (1) | 384 Mi (384 Mi, its default) | 200 m | 243 MiB |
| CoreDNS (2), aws-node + kube-proxy (DaemonSets ×2) | 2 × 70 Mi + ~ 2 × 50 Mi | ≈ 450 m | — |
| **Sum** | **≈ 4.0 GiB** | **≈ 2.2 vCPU** | ≈ 3.1 GiB (pods above, excl. system) |
| + rollout surge (one extra gallery-service) | +512 Mi | +250 m | |
| **Peak during a rollout** | **≈ 4.5 of 14 GiB (32 %)** | **≈ 2.45 of 3.86 vCPU (63 %)** | **16 of 58 pods** |

Verdict: memory **fits with ~68 % headroom on requests**. Even the limits (≈ 6.1 GiB including a surge pod) fit,
so the nodes are not overcommitted even if every JVM grew to its limit. The whole stack (≈ 4.5 GiB of requests)
would also fit on **one** node (7.0 GiB), so losing a node degrades the demo rather than stopping it. The topology
spread keeps both gallery-service replicas, and both gateway replicas, from landing on one node.

**CPU is the remaining risk:** 63 % of allocatable CPU is requested at peak. m7i-flex has no T3-style credit
billing, so unlike t3 there is no surplus-credit charge. AWS describes flex instances as reaching full CPU most
of the time rather than sustaining it; that is not measured here. On the 4-core laptop, single-node kind with Strimzi was already under pressure. The
latest kind rollout test (Strimzi mode, 4 threads) had 0 failed requests out of 9,215 and p99 147 ms. But 4
in-flight requests stalled together for ~60 s, while the Strimzi operator failed a liveness probe and the host was
using 835 MiB of swap. I attribute this to laptop resource pressure; it is not proven. On EKS, watch for the same
thing.

### Fallback (decide on observed symptoms)
1. **No 3rd node and no node-group swap:** the 5-vCPU quota allows only 4 vCPU in use (2 nodes), and swapping
   node groups would briefly need 8. A quota increase (Service Quotas, free) is a separate request that can take
   time, and I have not checked whether the Free plan grants it. The node group is pinned at `maxSize: 2`.
2. Memory pressure is unlikely (see above). If pods are OOMKilled, raise that Deployment's limit; the nodes have room.
3. CPU-starved start-up (no extra cost): gateway `replicas: 1` during bring-up, and start the Deployments one by one.
4. Free plan refuses m7i-flex.large or EKS: stop, run the teardown (section 7), and decide separately (Paid plan
   upgrade = developer decision only).
5. Lambda → Kafka cannot be made to work in the session: use the documented bridge Lambda → SQS → small EKS consumer
   → Kafka via `ProcessedEventPublisher` (**needs separate approval**).

---

## 4. Resource list (what `CONFIRM_AWS=yes` would create)

| # | Resource | Name / detail | Script |
|---|---|---|---|
| 1 | ECR repositories ×3 | `photo-gallery/{gallery-service,gateway,notification-worker}`, immutable tags | 10-base |
| 2 | S3 bucket | `photo-gallery-demo-<account>-us-east-1`, Block Public Access, SSE-S3, owner-enforced, 2-day expiry lifecycle (safety net) | 10-base |
| 3 | EKS cluster (standard support) + OIDC provider | `photo-gallery`, API endpoint public **only to MY_IP_CIDR** + private | 20-cluster |
| 4 | VPC, 2 public + 2 private subnets, IGW, route tables | eksctl CloudFormation, **no NAT gateway** | 20-cluster |
| 5 | Managed node group | `ng-m7i-flex-large`: 2 × m7i-flex.large, 20 GiB gp3 each, public IPv4 each | 20-cluster |
| 6 | IAM roles from eksctl | cluster role, node role, IRSA role `photo-gallery-gallery-service` | 20-cluster |
| 7 | S3 gateway VPC endpoint | all route tables | 30-network |
| 8 | Security group + 2 ingress rules | `photo-gallery-image-lambda`; rules on the cluster SG (32100-32101 from the Lambda SG, 30080 from MY_IP) | 30-network |
| 9 | In-cluster only | Strimzi operator, Kafka, Postgres, 3 services (**no LoadBalancer Services, no PVCs**) | 40-k8s |
| 10 | IAM role | `photo-gallery-image-lambda` (+ inline policy, + AWS managed VPC access policy) | 50-lambda |
| 11 | SQS queue | `photo-gallery-image-lambda-failures` (async on-failure destination) | 50-lambda |
| 12 | CloudWatch log group | `/aws/lambda/photo-gallery-image-lambda`, **1-day retention** | 50-lambda |
| 13 | Lambda function | `photo-gallery-image-lambda`, java21, x86_64, 1536 MB, 60 s, VPC private subnets | 50-lambda |
| 14 | Lambda permission + bucket notification | S3 → Lambda, `originals/` prefix only | 70-trigger |

Not created: NAT gateway, any load balancer, EBS volumes besides node root disks, RDS, MSK, Secrets Manager,
interface endpoints, Elastic IPs, Container Insights, control-plane logs.

---

## 5. Cost estimate (us-east-1, on-demand; m7i-flex.large price from the AWS Pricing API on 2026-12-07)

| Item | Quantity | Rate | $/hour |
|---|---|---|---|
| EKS control plane (standard support) | 1 | $0.10/h | 0.100 |
| EC2 m7i-flex.large | 2 | $0.0958/h | 0.192 |
| Public IPv4 (node addresses) | 2 | $0.005/h | 0.010 |
| EBS gp3 node root volumes | 2 × 20 GiB | $0.08/GB-month | 0.004 |
| NAT gateway / load balancers | none | — | 0 |
| S3 gateway endpoint, security groups, IAM, CloudFormation | — | free | 0 |
| **Hourly running cost** | | | **≈ $0.31** |

Usage-based, whole session (expected < $0.25 in total):
- Lambda: ~100 invocations × ~5 s × 1.5 GB ≈ 750 GB-s ≈ $0.013 (likely inside the free tier). Hyperplane ENIs are free.
- S3: a few MB and a few hundred requests: < $0.01. Gateway-endpoint traffic is free.
- ECR: ~1.2 GB of images for a few hours: < $0.01; same-region pulls are free.
- CloudWatch Logs: Lambda logs ≪ 1 GB ($0.50/GB, 5 GB/month free).
- SQS: free tier. Cross-AZ node traffic: $0.01/GB each way, tens of MB.
- Internet egress (presigned GETs, kubectl, image pulls of Strimzi/Postgres are inbound = free): ≪ 1 GB, free tier.

**Session estimate:** ~20 min cluster creation + ~3–4 h of work + ~30–45 min teardown (waiting for Lambda ENIs)
≈ 5 h → **≈ $1.55**, plus < $0.25 usage. Worst case for a slow 8-hour session: ≈ $2.45 + usage, still under the
$5 budget. All of it is paid from the Free plan credits ($120 at Gate 2). **A forgotten cluster costs ≈ $7.30 per
day.** That is why
the budget alarm, the teardown script and the verify script are mandatory.

---

## 6. Execution plan (each step a separate, approved command)

**Gate 1 — developer, before anything else (no Claude involvement needed):**
1. AWS console: create a **$5 monthly cost budget** with alerts at 50 % actual, 100 % actual and 100 % forecast to
   your email (optionally a zero-spend budget as a second tripwire). Budgets refresh a few times a day: a safety
   net, not a real-time stop.
2. Install AWS CLI v2, eksctl ≥ 0.225 and a kubectl within ±1 minor of `K8S_VERSION`.
3. Configure credentials locally (`aws configure sso` or a dedicated IAM user profile). **Never paste them into chat.**
4. `cp deploy/aws/config.env.example deploy/aws/config.env`; set `MY_IP_CIDR` (`curl -s https://checkip.amazonaws.com`)
   and a `K8S_VERSION` in standard support.
5. Build the release artifacts: `./mvnw -B clean verify && scripts/build-images.sh <tag>` from a **clean, committed**
   tree, so the tag is a git SHA.

**Gate 2 — read-only check (accesses the account read-only, creates nothing):**
`CONFIRM_AWS=yes scripts/aws/00-preflight.sh` checks identity, the EKS version support status, that the budget
exists and that nothing tagged `project=photo-gallery` is left over.

**Gate 3 — create (the first billable step; needs your explicit approval):**
```bash
CONFIRM_AWS=yes scripts/aws/10-base.sh         # ECR + push, S3 bucket                 (~3 min)
CONFIRM_AWS=yes scripts/aws/20-cluster.sh      # EKS + nodes + OIDC + IRSA role         (~20 min)  <- hourly cost starts
CONFIRM_AWS=yes scripts/aws/30-network.sh      # S3 gateway endpoint, Lambda SG, 2 rules (~1 min)
CONFIRM_AWS=yes scripts/aws/40-k8s.sh          # Strimzi, Kafka, Postgres, apps          (~10 min)
CONFIRM_AWS=yes scripts/aws/50-lambda.sh       # role, SQS, log group, function          (~2 min)
```

**Gate 4 — connectivity before wiring the trigger:** `CONFIRM_AWS=yes scripts/aws/60-connectivity.sh` invokes the
Lambda with a missing key. It passes if the Lambda publishes `photo.rejected(OBJECT_MISSING)` over SASL_SSL and
gallery-service logs "photo event discarded". That proves S3 via the endpoint, the 404 (not 403), TLS, SCRAM and
ACLs, with no database change. Only then: `CONFIRM_AWS=yes scripts/aws/70-trigger.sh`.

**Gate 5 — evidence:** `CONFIRM_AWS=yes scripts/aws/80-demo.sh` (demo.sh through the node public IP with the real S3
trigger, then one rollout test). Also capture `kubectl describe nodes`, the Lambda REPORT lines (duration, max
memory, init duration), and record everything in `docs/aws-evidence.md`.

**Gate 6 — teardown the same day:** `CONFIRM_AWS=yes scripts/aws/90-teardown.sh`, then
`CONFIRM_AWS=yes scripts/aws/99-verify-teardown.sh`, then Billing the next day.

`scripts/aws/dry-run-all.sh` prints every command of gates 2–6 without contacting AWS.

---

## 7. Teardown checklist (implemented in `90-teardown.sh`, verified by `99-verify-teardown.sh`)

Order matters. Hardened on 2026-12-07; behaviour is covered by `scripts/aws/test-teardown.sh` (12 scenarios, 56
checks, simulated AWS, no API calls; also run in CI):
- refuses to start unless the credentials' account equals `AWS_ACCOUNT_ID` in `config.env` (and the saved state);
- deletes only resources with this deployment's names **and** ownership tags (`project=photo-gallery`, or
  `alpha.eksctl.io/cluster-name` for eksctl stacks); untagged or foreign resources are reported, never deleted;
- never aborts early; "not found" counts as done, so it can be re-run after any partial failure;
- after `eksctl delete cluster` (even if it fails, e.g. when EKS creation never finished), deletes any remaining
  `eksctl-photo-gallery-*` stack directly: dependent stacks first, the cluster stack last, waiting and retrying once;
  `DELETE_FAILED` resources and their reasons are listed with safe recovery steps;
- ends with a read-only residual check and prints `TEARDOWN COMPLETE` (exit 0) only if no step failed and nothing
  billable remains; a failed lookup counts as "still there". `99-verify-teardown.sh` uses the same check (exit 1 if not clean).
1. [ ] Bucket notification removed (no new invocations), then the Lambda function, its log group and the SQS queue.
2. [ ] Strimzi CRs deleted; `LoadBalancer` Services listed and deleted (none expected); namespace deleted.
3. [ ] Ingress rule referencing the Lambda SG revoked; **wait until the Lambda's hyperplane ENIs are gone** (up to
       ~30 min, polled); Lambda SG deleted. A lingering ENI blocks the SG, subnet and VPC deletion.
4. [ ] S3 gateway endpoint deleted. It isn't part of eksctl's stacks, so it would block VPC deletion.
5. [ ] `eksctl delete cluster --wait`: node group, cluster, OIDC provider, IRSA role, VPC/subnets/IGW (CloudFormation).
6. [ ] S3 bucket emptied and deleted.
7. [ ] ECR repositories deleted with their images (`--force`).
8. [ ] Lambda execution role: managed policy detached, inline policy deleted, role deleted.
9. [ ] Local files holding secrets deleted (`deploy/aws/.generated/lambda-env.json`, `secrets.env`).
10. [ ] `99-verify-teardown.sh` prints nothing for: EKS clusters, eksctl stacks, instances, load balancers, target
        groups, unattached volumes, Elastic IPs, NAT gateways, eksctl VPCs, tagged endpoints, Lambda ENIs, function,
        log groups, queues, bucket (404), ECR repos, `photo-gallery*` roles, OIDC providers, tag search.
11. [ ] Next day: Billing → Bills; record the amount in `docs/aws-evidence.md`.

---

## 8. What the evidence will and will not prove
- Will prove: a real S3-triggered Java Lambda in a VPC producing to a private Kafka listener on EKS with TLS +
  SCRAM + ACLs; real presigned S3 URLs incl. `If-None-Match: *`; IRSA; one rollout on EKS.
- Will not prove: production readiness. It is a single Kafka broker without replication or persistence, ephemeral
  Postgres, no TLS on the gateway, no autoscaling, a Lambda bootstrap pinned to one node IP, and one run.

## Sources (checked 2026-12-06)
- EKS pricing (standard $0.10/h, extended $0.60/h): https://aws.amazon.com/eks/pricing/
- EC2 on-demand (m7i-flex.large $0.0958/h via the AWS Pricing API, 2026-12-07; t3.medium $0.0416/h for comparison): https://aws.amazon.com/ec2/pricing/on-demand/
- EC2 Free Tier eligible types for accounts created after 2025-07-15 (incl. m7i-flex.large): https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-free-tier-usage.html
- T3 unlimited mode: https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/burstable-performance-instances-unlimited-mode-concepts.html
- Public IPv4 $0.005/h: https://aws.amazon.com/blogs/aws/new-aws-public-ipv4-address-charge-public-ip-insights/
- EBS gp3 $0.08/GB-month: https://aws.amazon.com/ebs/pricing/
- CloudWatch pricing (5 GB free; $0.50/GB ingestion): https://aws.amazon.com/cloudwatch/pricing/
- Data transfer (100 GB/month free to internet): https://aws.amazon.com/about-aws/global-infrastructure/global-network/faqs
- eksctl VPC/NAT (default `Single`, set `Disable`): https://docs.aws.amazon.com/eks/latest/eksctl/vpc-configuration.html
- Strimzi 1.3.1 release (Kafka 4.3.x, v1 CRDs): https://github.com/strimzi/strimzi-kafka-operator/releases
- Strimzi listener configuration (`preferredNodePortAddressType`, `alternativeNames`, `advertisedHost`):
  https://docs.redhat.com/en/documentation/red_hat_streams_for_apache_kafka/3.0/html/streams_for_apache_kafka_api_reference/type-generickafkalistenerconfiguration-reference
