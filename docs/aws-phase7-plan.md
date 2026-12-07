# Phase 7-lite: one-time AWS demonstration — deployment plan (NOT EXECUTED)

Status: **plan only.** No AWS resource has been created. Nothing here may be run without the developer's explicit
approval of the resource list and cost table below. Prices were checked on 2026-12-06 (sources at the end) and
must be re-checked on the day.

Goal: real evidence for **presigned upload → S3 ObjectCreated → AWS Lambda (Java 21) → Kafka (Strimzi on EKS) →
gallery-service → outbox → album.ready → notification-worker**, plus one rollout test on EKS, then same-day
teardown. Region: `us-east-1`. Every resource tagged `project=photo-gallery`.

---

## 1. What has to change from the kind setup (the kind manifests do NOT work unchanged)

| Area | kind (today) | EKS (required change) | Work |
|---|---|---|---|
| Kafka | Plain `apache/kafka` StatefulSet, PLAINTEXT `kafka:9092`, topic Job | Strimzi operator + `Kafka` / `KafkaNodePool` (1 combined node, RF 1) / `KafkaTopic` / `KafkaUser` CRs. Two listeners: internal plain `9092` for in-cluster apps, `nodeport` TLS + SCRAM-SHA-512 for Lambda | new manifests |
| Kafka version | 3.9.2 broker = 3.9.2 clients | Current Strimzi (1.2.0) runs Kafka 4.2/4.3 only. kafka-clients 3.9.2 can talk to 4.x brokers (4.0 removed only pre-2.1 protocol versions), but this must be re-tested in the kind rehearsal. Alternatively pin an older Strimzi that still offers 3.9 (check its Kubernetes support range) | test |
| Kafka client in Lambda | bootstrap only, PLAINTEXT | `security.protocol=SASL_SSL`, `sasl.mechanism=SCRAM-SHA-512`, JAAS config, `ssl.truststore.type=PEM` with the Strimzi cluster CA as an inline PEM string. **Code change** in `KafkaProcessedEventPublisher` + `ImageLambdaFactory` (optional env vars; default stays PLAINTEXT so local tests are unchanged) + a Testcontainers IT against a SASL_SSL broker | code + test |
| S3 | LocalStack, static dummy keys, path-style, presign host `localhost:4566` | Real S3: `S3_ENDPOINT`/`S3_PRESIGN_ENDPOINT` empty, path-style false, no static keys; gallery-service uses **IRSA** (ServiceAccount → IAM role) through the default credential chain | overlay + IAM |
| S3 permissions | LocalStack returns 404 for a missing key | Real S3 returns **403** for a missing key unless the caller has `s3:ListBucket`. `S3ObjectStore.head` maps only 404 → "not uploaded", so without ListBucket `/complete` and finalize would return 500. Grant `s3:ListBucket` with an `s3:prefix` condition (`originals/*`) to gallery-service and the Lambda | IAM policy |
| Image processing trigger | `kind-process.sh` starts a Job | Real S3 event notification (`originals/` prefix) → Lambda (async). `demo.sh` runs with `PROCESS_CMD=:` (no-op) and simply waits for PROCESSED | config only |
| Storage | kind `standard` (local-path) PVCs | EKS has no working default StorageClass without the EBS CSI driver add-on (+ IAM role + 3 extra pods). **Plan: ephemeral storage** (`emptyDir` for Postgres, Strimzi `type: ephemeral`) for a single-session demo: nothing to orphan, less memory. Honest consequence: a Postgres/Kafka pod reschedule loses demo data | overlay |
| Images | `kind load` | ECR repositories; kustomize `images:` → `<acct>.dkr.ecr.us-east-1.amazonaws.com/photo-gallery/<svc>:<git-sha>`; nodes pull with the node role's `AmazonEC2ContainerRegistryReadOnly` | overlay |
| Entry point | NodePort 30080 mapped to 127.0.0.1:8080 | NodePort 30080 on a node **public IP**, security group open to the developer's `/32` only. No load balancer. Plain HTTP (demo users only; documented) | SG rule |
| LocalStack | Deployment + NodePort | removed | overlay |
| Scripts | `--context kind-photo-gallery` hard-coded | `KUBE_CONTEXT` env var in `rollout-test.sh`, `kind-demo.sh` equivalent (`eks-demo.sh`) | small change |
| Pod → node IAM | n/a | `disablePodIMDS: true` (IMDSv2 hop limit 1) so pods cannot borrow the node role; only IRSA | eksctl config |
| kubectl | v1.37.3 | must be within ±1 minor of the EKS version (e.g. install kubectl 1.35 if the cluster is 1.35) | tool |
| EKS version | n/a | pick a version in **standard** support on the day (`aws eks describe-cluster-versions`). Extended support costs $0.60/h instead of $0.10/h | config |

Rehearsal (free, before any AWS spend): deploy the Strimzi CRs, the SASL_SSL listener and the new Lambda client
configuration on **kind** first, and run the producer IT against it. This catches CR, certificate and client-config
mistakes at zero cost.

---

## 2. Network design

```text
VPC 192.168.0.0/16 (eksctl), 2 AZs, NAT gateway DISABLED
 ├─ public subnets  (route 0.0.0.0/0 → IGW): EKS managed nodes, each with a public IPv4
 │     node SG (EKS cluster SG):
 │        in  tcp 30080        from <developer IP>/32         (gateway NodePort)
 │        in  tcp 32100-32101  from sg-lambda                 (Kafka bootstrap + broker 0 NodePorts)
 │        (no other public ingress; Kafka is NOT reachable from the internet)
 ├─ private subnets (no default route at all): image-lambda ENIs
 │     sg-lambda:  no ingress
 │        out tcp 32100-32101 → node SG
 │        out tcp 443         → prefix list com.amazonaws.us-east-1.s3 (S3 gateway endpoint)
 └─ S3 gateway VPC endpoint (free), associated with the private AND public route tables
```

### Lambda → Kafka (Strimzi `nodeport` listener)
- Listener: `name: external, port: 9094, type: nodeport, tls: true, authentication: {type: scram-sha-512}`,
  `configuration.preferredNodePortAddressType: InternalIP`, fixed node ports: bootstrap `32100`, broker 0 `32101`.
- Flow: the Lambda connects to `bootstrap = <nodeA-InternalIP>:32100,<nodeB-InternalIP>:32100`; kube-proxy forwards
  the NodePort on any node to the broker pod; the broker's metadata response advertises
  `<InternalIP of the node running the broker>:32101`, which the Lambda can reach privately inside the VPC.
- The Lambda uses IP addresses, so it needs no DNS for Kafka. It has no internet access at all (private subnets,
  no NAT), which is fine: S3 goes through the gateway endpoint, CloudWatch Logs are written by the Lambda service
  (not through the function's ENI), and the async on-failure destination is invoked by the Lambda service too.
- **Open risk (test first): TLS hostname verification.** Kafka clients verify the broker certificate against the
  address they dialled. Whether Strimzi's broker certificate contains the node InternalIPs for a nodeport listener
  is **not confirmed**. Test: `openssl s_client -connect <nodeIP>:32100 </dev/null | openssl x509 -noout -ext subjectAltName`
  from a pod. If missing, set `configuration.bootstrap.alternativeNames` and per-broker `advertisedHost` to the node
  IPs (Strimzi adds these to the certificate SANs, per its docs; verify again with openssl). Do **not** disable
  hostname verification.
- If a node is replaced, its IP changes and the Lambda's bootstrap list must be updated (demo-only design).
- Credentials: Strimzi `KafkaUser` (SCRAM) creates a Secret with the password; it is copied into the Lambda's
  environment by piping `kubectl get secret … | aws lambda update-function-configuration --environment file://…`
  without printing it. Lambda env vars are encrypted at rest with the AWS-managed key. Trade-off: anyone with
  `lambda:GetFunctionConfiguration` can read it. The production alternative is Secrets Manager, which from a
  private subnet without NAT needs an interface endpoint (~$0.01/h per AZ, ≈ $0.02/h) — optional, not in the base cost.
- ACLs: the `KafkaUser` may only `Write`/`Describe` `photo.processed` and `photo.rejected` (plus
  `IdempotentWrite` on the cluster, required by the idempotent producer).

### S3 access without NAT
- Gateway endpoint for S3 in the private route tables gives the Lambda S3 access; associating it with the public
  route tables too keeps node → S3 traffic (HeadObject, presigning needs no traffic) on the AWS network.
- Bucket: Block Public Access on, SSE-S3 default encryption, versioning off, event notification
  `s3:ObjectCreated:*` with prefix `originals/` → image-lambda. The Lambda writes only `processed/` (no recursion).
- Optional hardening: bucket policy denying `originals/*` writes from anything except presigned requests is out of
  scope; IAM least privilege is used instead.

### IAM (least privilege)
- `image-lambda` role: `AWSLambdaVPCAccessExecutionRole` (ENIs + logs); `s3:GetObject` on `originals/*`,
  `s3:PutObject` on `processed/*`, `s3:ListBucket` with `s3:prefix` `originals/` and `processed/`;
  `sqs:SendMessage` to the on-failure queue.
- gallery-service (IRSA): `s3:PutObject` (presigned upload) + `s3:GetObject` (HeadObject) + `s3:DeleteObject` on
  `originals/*`; `s3:GetObject` on `processed/*` (presigned GET); `s3:ListBucket` with prefix conditions.
- No IAM for gateway, notification-worker, Postgres, Kafka.

---

## 3. Capacity check (2 × t3.medium)

Node facts (to be confirmed with `kubectl describe node` after creation): t3.medium = 2 vCPU, 4 GiB. VPC CNI
max pods = 17 per node (3 ENIs × (6 − 1) + 2). EKS AMI reservations: kube-reserved memory = 255 Mi + 11 Mi × 17 =
442 Mi, eviction threshold 100 Mi, CPU reserved ≈ 70 m. **Allocatable ≈ 3.3 GiB memory and 1.93 vCPU per node**,
≈ 6.6 GiB / 3.86 vCPU / 34 pods for two nodes.

| Pod (count) | Memory request | CPU request | Measured on kind (working set) |
|---|---|---|---|
| gallery-service (2) | 2 × 512 Mi | 2 × 250 m | ~460 MiB each |
| gateway (2) | 2 × 256 Mi | 2 × 200 m | ~240 MiB each |
| notification-worker (1) | 256 Mi | 100 m | ~230 MiB |
| Postgres (1) | 256 Mi | 100 m | ~115 MiB |
| Kafka broker+controller (1, Strimzi, heap 512 m) | 1 Gi | 250 m | ~360 MiB (plain image) |
| Strimzi cluster operator (1) | 384 Mi (its default) | 200 m | not measured |
| Strimzi entity operator (topic + user operator) | 2 × 256 Mi (set explicitly) | 2 × 100 m | not measured |
| CoreDNS (2) | 2 × 70 Mi | 2 × 100 m | — |
| aws-node, kube-proxy (DaemonSets, 2 each) | — | 2 × 25 m + 2 × 100 m | — |
| **Sum** | **≈ 4.0 GiB** | **≈ 2.2 vCPU** | |
| + rollout surge (one extra gallery-service) | +512 Mi | +250 m | |
| **Peak during a rollout** | **≈ 4.5 GiB of ~6.6 (68 %)** | **≈ 2.45 of 3.86 vCPU (63 %)** | **16 of 34 pods** |

Verdict: **fits with ~30 % memory headroom**, provided no single node gets both gallery-service pods plus Kafka
(a topology spread constraint on gallery-service/gateway avoids that). Heap: images already use
`-XX:MaxRAMPercentage=60` of the container limit.

CPU caveat: t3 is burstable. Baseline is 20 % per vCPU (0.4 vCPU per node sustained). Starting 7 JVMs and the rollout
test exceed that. In the default **unlimited** mode this does not throttle but bills surplus credits at
$0.05 per vCPU-hour (included in the cost table as a range).

### Fallback if the nodes are insufficient (decide on observed symptoms)
1. Pods `Pending` with `Insufficient memory`, or OOMKilled: `eksctl scale nodegroup --nodes 3 --nodes-max 3`
   (+$0.0416 + $0.005 IPv4 ≈ **+$0.047/h**).
2. CPU-bound start-up or surplus charges climbing: add a `t3.large` nodegroup (8 GiB, 35 pods; $0.0832/h each), cordon
   and drain the t3.medium group, delete it. Or `m6i.large` (non-burstable) — re-check the price first.
3. Temporary degradation (no extra cost): gateway `replicas: 1` during bring-up; run the rollout test on
   gallery-service only.
4. Lambda → Kafka cannot be made to work in the session: the documented bridge
   Lambda → SQS → small EKS consumer → Kafka via the `ProcessedEventPublisher` seam (**needs separate approval**;
   record exactly what was used).

---

## 4. Cost estimate (us-east-1, on-demand, checked 2026-12-06)

| Item | Quantity | Rate | $/hour |
|---|---|---|---|
| EKS control plane (standard support) | 1 cluster | $0.10/h | 0.100 |
| EC2 t3.medium | 2 | $0.0416/h | 0.083 |
| Public IPv4 (node addresses) | 2 | $0.005/h | 0.010 |
| EBS gp3 node root volumes | 2 × 20 GiB (set `volumeSize: 20`; do not keep a larger default) | $0.08/GB-month | 0.004 |
| T3 unlimited surplus CPU credits | 0 – 3.2 surplus vCPU | $0.05/vCPU-h | 0.00 – 0.16 |
| NAT gateway | **none** (disabled) — would be $0.045/h + $0.045/GB | — | 0 |
| Load balancers | **none** (NodePort only) | — | 0 |
| S3 gateway endpoint | 1 | free | 0 |
| **Hourly running cost** | | | **≈ $0.20 – $0.36** |

Usage-based, whole session (expected well under $0.25 in total):
- Lambda: ~100 invocations × ~5 s × 1 GB ≈ 500 GB-s ≈ $0.01 (likely inside the free tier).
- S3: a few MB stored, a few hundred requests: < $0.01.
- ECR: ~1.5 GB of images, deleted the same day: storage prorated ≈ $0.01; same-region pulls are free.
- CloudWatch Logs: Lambda logs ≪ 1 GB at $0.50/GB ingestion (5 GB/month free tier). EKS control-plane logging and
  Container Insights stay **off**.
- SQS on-failure queue: free tier.
- Data transfer: cross-AZ node ↔ node traffic at $0.01/GB each way (the rollout test moves tens of MB);
  internet egress (presigned GETs, kubectl) ≪ 1 GB, inside the 100 GB/month free tier; inbound and image pushes free.
- CloudFormation (eksctl stacks), IAM, KMS AWS-managed keys: free.

**Session estimate:** cluster creation (~20 min) + work (~4 h) + teardown (~30 min, including waiting for Lambda
ENIs) ≈ 5 h → **≈ $1.00 – $1.80**, plus < $0.25 usage. A forgotten cluster costs ≈ $4.80–8.60 per day, which is
why the budget alarm and the teardown verification below are mandatory.

---

## 5. Budget alerts (developer, AWS console, before anything else)
1. Billing and Cost Management → Budgets → Create budget → *Cost budget*, monthly, **$5**.
2. Alerts: actual cost > 50 % ($2.50), actual > 100 %, forecasted > 100 %, all to the developer's email.
3. Optional: a *zero-spend* budget template as a second tripwire.
4. Note: budget data refreshes a few times a day, so it is a safety net, not a real-time stop. Teardown
   discipline is the primary control.

---

## 6. Execution plan with gates

**Gate 0 — local, no cost (needs approval to start the code work):**
1. Lambda SASL_SSL/SCRAM/PEM-truststore configuration + IT (Testcontainers broker with SASL_SSL).
2. `deploy/k8s/eks/` overlay: ECR images, app-config for real S3, IRSA ServiceAccount, ephemeral storage, Strimzi
   CRs (Kafka, KafkaNodePool, KafkaTopic ×6, KafkaUser), no LocalStack, topology spread.
3. Rehearse Strimzi + the nodeport TLS/SCRAM listener on kind; produce with the Lambda's client config.
4. `deploy/aws/`: eksctl `ClusterConfig` (NAT disabled, 2 AZs, managed nodegroup 2 × t3.medium, `volumeSize: 20`,
   `disablePodIMDS`, `withOIDC`, tags), IAM policy JSON, a teardown-verify script.
5. `./mvnw -B verify` and kustomize render pass.

**Gate 1 — developer:** budget alarm created; AWS CLI v2, eksctl and a matching kubectl installed; credentials
configured locally (`aws configure sso` or a dedicated IAM user) — **never pasted into chat**; explicit approval
of this resource list and cost.

**Gate 2 — create (≈ 25 min):** ECR repos + push images; S3 bucket (BPA, encryption); `eksctl create cluster`;
S3 gateway endpoint on all route tables; security group rules; Strimzi + apps deployed; all pods Ready.

**Gate 3 — connectivity before the full demo:** deploy the Lambda (VPC config, env, on-failure SQS), invoke it
with a test event for an object that exists → check `photo.processed` arrives (consumer log / topic offsets).
Only then add the S3 event notification.

**Gate 4 — evidence:** `scripts/demo.sh` with `API=http://<node-public-ip>:30080 PROCESS_CMD=:`, rollout test
once on EKS, `kubectl top`/describe for real memory, Lambda duration and max memory from its REPORT log lines.
Record in `docs/aws-evidence.md`.

**Gate 5 — teardown the same day**, then verification (section 7), then the bill the next day.

---

## 7. Teardown (order matters) and verification

1. Remove the S3 event notification (`aws s3api put-bucket-notification-configuration --notification-configuration '{}'`).
2. Delete the Lambda function, its log group, the SQS queue.
3. **Wait for the Lambda's hyperplane ENIs to disappear** (`aws ec2 describe-network-interfaces --filters
   Name=group-id,Values=<sg-lambda>`). This can take tens of minutes; a lingering ENI blocks deletion of the
   security group, subnets and VPC.
4. Remove the node-SG ingress rule that references `sg-lambda`, then delete `sg-lambda`.
5. `kubectl delete` the Strimzi Kafka resources and confirm no `Service` of type `LoadBalancer` exists.
6. Delete the S3 gateway endpoint.
7. `eksctl delete cluster --name photo-gallery --wait` (CloudFormation removes nodes, VPC, subnets, IGW, roles).
8. Empty and delete the S3 bucket; delete the ECR repositories (`--force`).
9. Delete the Lambda execution role, the IRSA role/policy (if not removed by eksctl).

Verification (all must be empty; run in us-east-1 and, for the tag search, every region used):
```bash
aws resourcegroupstaggingapi get-resources --tag-filters Key=project,Values=photo-gallery
aws eks list-clusters
aws ec2 describe-instances --filters Name=tag:project,Values=photo-gallery Name=instance-state-name,Values=pending,running,stopping,stopped
aws ec2 describe-volumes --filters Name=status,Values=available,in-use --query 'Volumes[?Tags[?Key==`project`]]'
aws ec2 describe-addresses
aws ec2 describe-nat-gateways --filter Name=state,Values=available,pending
aws elbv2 describe-load-balancers; aws elb describe-load-balancers
aws ec2 describe-network-interfaces --filters Name=tag:project,Values=photo-gallery
aws ec2 describe-vpc-endpoints --filters Name=tag:project,Values=photo-gallery
aws ec2 describe-vpcs --filters Name=tag:project,Values=photo-gallery
aws cloudformation list-stacks --stack-status-filter CREATE_COMPLETE UPDATE_COMPLETE DELETE_FAILED
aws lambda list-functions --query 'Functions[?starts_with(FunctionName,`photo-gallery`)]'
aws logs describe-log-groups --log-group-name-prefix /aws/lambda/photo-gallery
aws s3 ls | grep photo-gallery; aws ecr describe-repositories
aws iam list-roles --query 'Roles[?contains(RoleName,`photo-gallery`)].RoleName'
```
Next day: Billing → Bills, confirm charges stopped; record the amount in `docs/aws-evidence.md`.

---

## 8. What the evidence will and will not prove
- Will prove: a real S3-triggered Java Lambda in a VPC producing to a private Kafka listener on EKS with TLS+SCRAM;
  real presigned S3 URLs incl. `If-None-Match: *`; IRSA; one rollout on EKS.
- Will not prove: production readiness — single Kafka broker without replication, ephemeral Postgres, no TLS on the
  gateway, no autoscaling, one run.

## Sources (checked 2026-12-06)
- EKS pricing (standard $0.10/h, extended $0.60/h): https://aws.amazon.com/eks/pricing/
- EC2 on-demand (t3.medium $0.0416/h, t3.large $0.0832/h; CPU credits $0.05/vCPU-h): https://aws.amazon.com/ec2/pricing/on-demand/
- T3 unlimited mode: https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/burstable-performance-instances-unlimited-mode-concepts.html
- Public IPv4 $0.005/h: https://aws.amazon.com/blogs/aws/new-aws-public-ipv4-address-charge-public-ip-insights/
- EBS gp3 $0.08/GB-month: https://aws.amazon.com/ebs/pricing/
- CloudWatch pricing (5 GB free; $0.50/GB Standard ingestion per secondary source): https://aws.amazon.com/cloudwatch/pricing/
- Data transfer (100 GB/month free to internet): https://aws.amazon.com/about-aws/global-infrastructure/global-network/faqs
- eksctl VPC/NAT (default `Single`, set `Disable`): https://docs.aws.amazon.com/eks/latest/eksctl/vpc-configuration.html
- Strimzi releases (1.2.0, Kafka 4.2–4.3; v1 CRDs only since 1.0): https://github.com/strimzi/strimzi-kafka-operator/releases
- Strimzi listener configuration (`preferredNodePortAddressType`, `alternativeNames`, `advertisedHost`):
  https://docs.redhat.com/en/documentation/red_hat_streams_for_apache_kafka/3.0/html/streams_for_apache_kafka_api_reference/type-generickafkalistenerconfiguration-reference
