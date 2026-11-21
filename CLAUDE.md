# CLAUDE.md — Photo Gallery Delivery Platform

## Purpose
A **personal portfolio project**: photographers upload images to private albums; clients view finished, watermarked galleries. It must support honest, concrete SWE/backend interview explanations.

Priorities: (1) working end-to-end journey, (2) correctness, permissions, failure recovery, readable code, (3) clear demonstration of the stack, (4) performance/polish backed by measurements.

**Clarity beats cleverness.** Don't add services to inflate the stack. Don't invent usage, load numbers, or zero-downtime claims. This file describes the TARGET design, not what is already built.

**Detailed spec:** `docs/spec.md` (API contract, state machine, event contracts, security, K8s/CI, tests). **Before planning each phase, read the spec sections relevant to it** and list which ones you read.

## Architecture (do not silently change)
Gateway is **Spring Cloud Gateway**, not AWS API Gateway.

```text
Photographer / Client
       |
       v
Spring Cloud Gateway --> gallery-service ----------------> PostgreSQL
                             |  (albums, access, metadata, states, outbox)
                             |
     request presigned URL --+
                             v
Client -- direct presigned PUT --> S3: originals/{albumId}/{photoId}/{uploadId}/source
                                   |
                                   | ObjectCreated event filtered to originals/
                                   v
                             AWS Lambda (Java)
                             resize + watermark
                                   |
                                   +--> S3: processed/{albumId}/{photoId}/{uploadId}/...
                                   |
                                   +--> Kafka: photo.processed
                                              |
                                              v
                                     gallery-service consumer
                                     (idempotent DB update)
                                              |
                                    album finalized AND all
                                    photos processed?
                                              |
                                              v
                                        DB outbox
                                              |
                                              v
                                      Kafka: album.ready
                                              |
                                              v
                                    notification-worker
                                    (log notification in MVP)
```

- Lambda does image processing; Kafka carries completed-work events; `gallery-service` owns the DB and business state; `notification-worker` only delivers album-ready notifications.
- **No** `album-stats-worker`, **no** Lambda HTTP callback.
- `image-lambda` publishes through a `ProcessedEventPublisher` interface (Kafka impl for MVP) so the cloud transport can be swapped without touching image code.
- Lambda cannot reach a Kafka `ClusterIP` in EKS by default. Cloud Lambda→Kafka networking is an explicit, approval-gated milestone (spec §6). Never make Kafka public.

## Modules
`gateway`, `gallery-service` (REST, Security, JPA, album state, `photo.processed` consumer, outbox publisher), `notification-worker`, `image-lambda`, `common-events` (event schemas only, no shared entities/logic), `deploy/`, `scripts/`, `docs/`. Full layout and pinned versions: spec §4.

## Must-follow rules
1. **One phase at a time.** Plan → wait for approval → build → report. No deploys or AWS resources without explicit approval.
2. **Album row lock first.** Every transaction that adds photos, advances photo state, or decides READY locks the album row (`SELECT ... FOR UPDATE`) before touching photo/dedupe/outbox rows. Lock order: album → photo → dedupe/outbox.
3. **No S3/network calls while holding a DB lock.** Do `HeadObject` etc. outside the transaction, then re-check under the lock.
4. **At-least-once everywhere.** S3 events and Kafka messages can be duplicated or out of order. Consumers are idempotent.
5. **Dedupe with `INSERT ... ON CONFLICT DO NOTHING`** and check the row count. Never catch a unique-violation inside a Postgres transaction (it aborts the transaction).
6. **Commit Kafka offsets only after the DB commit.** Producers use `acks=all`, idempotence on. Stable event IDs derived from `photoId + uploadId + eventType`.
7. **S3 prefixes:** Lambda triggers only on `originals/`, writes only to `processed/`. Bucket private; clients get short-lived presigned GETs for watermarked images only; originals are owner-only.
8. **Never trust the client.** Verify uploads server-side; authorize per album in `gallery-service` even behind the gateway.
9. **States never regress** (e.g., `PROCESSED` never goes back to `UPLOADED`). An album with failed/missing processing never becomes READY.
10. **Only claim what was run and measured.** `mvn verify` must pass before a phase is done. Report what is real vs mocked.

## 9. Scope and build phases (one phase at a time)

### MVP scope (build this first)

The MVP is the fastest version that is complete and honestly demoable:
- **In MVP:** Phases **1, 2, 3, 4 and 5** (including the gateway, a `scripts/demo.sh` walkthrough, kind + probes + a measured rollout test). From Phase 6, include only CI for `mvn verify` + image build. No cloud provisioning.
- **Deferred until MVP works end to end:**
  - Reconciliation script/job (Reliability rule 5). Document it as a known gap.
  - React/Vite `web` client. Use `scripts/demo.sh` (curl) for the walkthrough instead.
  - Separate per-phase `/docs/phase-XX.md` reports. Keep a single `docs/mvp-evidence.md` for the MVP.
  - Threat model doc, GitHub OIDC deployment, and the full Phase 7.
- **After the MVP works:** run **Phase 7-lite** once (see below), with explicit approval.
  - Expiry of abandoned `PENDING_UPLOAD` rows and album archive/delete.
- Do not start deferred items unless the developer explicitly asks. The MVP exercises the full **local** architecture (Spring Cloud Gateway, S3-compatible storage, local Lambda handler invocation, Kafka, PostgreSQL, and Kubernetes); it does **not** claim actual AWS S3-triggered Lambda or EKS until the cloud phase is demonstrated.

### Full phase order

Implement in this order, showing a plan and awaiting approval before each phase:

1. **Repo foundation & backend:** Maven modules, PostgreSQL/Flyway, seeded demo auth, albums/photos model, strict authorization, presigned S3 URLs, and basic API tests. Docker Compose + LocalStack. No Kafka yet.
2. **Image pipeline:** `image-lambda` with tested resize and watermark; S3 event handler; safe deterministic output keys; local runner with fake S3 event; integrate real/LocalStack S3 where verified.
3. **Kafka business events:** `photo.processed` producer in Lambda (via `ProcessedEventPublisher`), consumer in gallery-service, idempotent photo updates, album finalization with the album row-lock rule, transactional outbox, `album.ready`, notification worker, retries/DLT. Reconciliation is deferred (see MVP scope). Prove end-to-end locally. **Do not** add an album-stats-worker.
4. **Demo UX & gateway:** `scripts/demo.sh` walkthrough (React/Vite client deferred); Spring Cloud Gateway; authorization negative tests; complete local walkthrough and README architecture diagram. Test Docker Compose and kind connectivity explicitly: configure Kafka `advertised.listeners`, LocalStack endpoint names, and service URLs for host vs containers vs kind; `localhost` inside a container/Pod is **not** the host.
5. **Containerization & local Kubernetes:** Docker images, `kind`, manifests or Helm, probes, replica strategy, graceful shutdown, and measured rollout test. Document failures; never claim universal zero-loss behavior.
6. **CI/CD:** GitHub Actions tests/builds; versioned images; deployment workflow (gated); pinned versions and rollback docs. `mvn verify` is a required gate.
7. **Optional AWS demonstration — explicit budget/approval gate:** check projected costs and teardown; create EKS/EC2 + ECR + private S3 + Lambda; design private Strimzi broker access from Lambda and test it; deploy, demonstrate, capture evidence, and destroy resources. No unexpected cloud creation or recurring charges.

### Phase 7-lite: one-time AWS demonstration (run once after MVP; approval required)

Goal: produce real, honest evidence for the S3 → Lambda → Kafka → EKS path, then destroy everything. Not a long-running environment.

**Before creating anything:**
- Confirm an AWS budget alarm exists (developer sets it up in the console).
- Show the developer the exact resource list, the estimated hourly cost (check current AWS pricing; itemized: EKS control plane + each node + **every** load balancer + EBS volumes), and the teardown commands. Wait for approval.
- **Capacity check before choosing nodes:** sum the CPU/memory **requests** of every pod (Strimzi operator, Kafka, Postgres, gateway ×2, gallery-service ×2, notification-worker, system add-ons such as CoreDNS/VPC CNI/kube-proxy) **plus rollout surge** (`maxSurge: 1` means one extra pod per Deployment during a rollout). Compare against node **allocatable** memory/CPU and the per-node **max pods** limit (VPC CNI). Set JVM heap via `-XX:MaxRAMPercentage` so containers stay inside their limits. Show this table to the developer and pick the node size/count from it.
- Tag every resource `project=photo-gallery` so leftovers can be found.

**Resources (minimal):**
- ECR repositories for the service images.
- Private S3 bucket (Block Public Access on, encryption on) with an `ObjectCreated` notification filtered to `originals/` → `image-lambda`.
- `image-lambda` (Java 21) attached to the EKS VPC private subnets, with an **S3 gateway VPC endpoint** (no NAT gateway) and an async on-failure destination.
- EKS via `eksctl`: start from 2× t3.medium **only if the capacity table fits with headroom**; otherwise use t3.large or a third node. Nodes in public subnets to avoid a NAT gateway; no public Kafka.
- Strimzi Kafka for the demo: **1 combined controller+broker node** (KafkaNodePool `replicas: 1`, topic replication factor 1). State honestly that this demo cluster has no broker replication.
- Lambda-reachable listener, preferred option: Strimzi **`nodeport`** listener with TLS + SCRAM auth, advertising node **InternalIP** addresses (`preferredNodePortAddressType: InternalIP`). Security groups allow the NodePort range only from the Lambda's security group. This creates **no load balancers**.
- Alternative (approval needed): a `loadbalancer` listener. Strimzi creates **one load balancer for bootstrap plus one per broker**, so with 1 broker that is 2 internal NLBs; with N brokers, N+1. Include all of them in the cost estimate.
- Postgres in-cluster (StatefulSet) for the demo. No RDS.

**Run:**
1. Deploy services to EKS; verify readiness and rollout.
2. Test Lambda → Kafka connectivity explicitly (DNS + produce) before the full demo.
3. Run `scripts/demo.sh` against the real stack: upload via presigned URL → real S3 event → real Lambda → Kafka → DB → finalize → `album.ready` → notification log.
4. Run the rollout test once on EKS.
5. Record evidence in `docs/aws-evidence.md`: commands, screenshots/log excerpts, rollout results, actual run duration, and the bill amount once visible.

**Fallback (needs approval):** if Lambda → Kafka networking can't be made to work within the session, use a documented bridge (Lambda → SQS → small EKS consumer → Kafka) via the `ProcessedEventPublisher` seam, and record exactly what was used.

**Teardown checklist (same day, always):**
- [ ] Remove the S3 event notification, then delete the Lambda function and its log group.
- [ ] Delete Strimzi Kafka and any `LoadBalancer` Services first (so all NLBs, including per-broker ones, are released), then `eksctl delete cluster`.
- [ ] Confirm no leftover load balancers, target groups, EBS volumes, ENIs, or Elastic IPs.
- [ ] Delete the VPC endpoint and any VPC/subnets eksctl did not remove.
- [ ] Empty and delete the S3 bucket and ECR repositories (or keep ECR images only if storage cost is accepted).
- [ ] Delete demo IAM roles/policies.
- [ ] Search by tag `project=photo-gallery` across regions; report anything remaining.
- [ ] Check the billing console the next day.

A smaller working MVP is preferable to seven partially completed phases. Resume and README may claim AWS S3-triggered Lambda and EKS deployment **only after Phase 7-lite evidence exists**. Until then they must accurately say **local Kubernetes / AWS-compatible integration** instead of claiming EKS deployment.

## 10. Collaboration instructions for Claude Code

- Treat this file as technical guidance, **not permission** to deploy or incur costs. Do one build phase at a time. Before coding: provide a brief plan, affected modules, tests, and risks; wait for approval.
- After each phase: summarize what was implemented, files changed, commands run, test results, remaining gaps, and the next suggested phase. Never claim tests passed if they were not run.
- Explain **3-5 important design decisions** in concise interview-ready English **followed by detailed Chinese explanations** (技术原理、为什么这么设计、替代方案、失败场景), and include likely follow-up questions with model answers.
- Prefer constructor injection, thin controllers, DTOs separate from JPA entities, clear transaction boundaries, Flyway migrations, consistent error JSON, small abstractions, and meaningful tests.
- If a new design conflicts with this architecture or adds substantial cost/complexity, explicitly explain the trade-off and request approval; do not quietly substitute AWS API Gateway for Spring Cloud Gateway, or swap Kafka for another queue.
- Provide exact commands that the developer must run locally and separately list any steps requiring AWS Console, credentials, domain setup, or human approval. Never request secrets in chat or print them into logs.
- Add a plain-language `README.md`, a Mermaid architecture diagram, setup steps, known limitations, and an evidence-based resume bullet draft only after the relevant feature works.
