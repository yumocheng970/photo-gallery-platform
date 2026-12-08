# Photo Gallery Delivery Platform

A portfolio backend project. Photographers upload photos to private albums. Clients they invite see the finished
gallery, and only as watermarked images.

> **Status: MVP complete (Phases 1–5 + CI for Phase 6), plus a one-time AWS demonstration (Phase 7-lite).**
> Backend, image pipeline, Kafka events with a transactional outbox, notification worker, Spring Cloud Gateway,
> Docker images, and a local Kubernetes (kind) deployment with a measured rollout test.
> - **Automated (CI):** GitHub Actions runs `mvn verify`, builds the images and renders the manifests. It does
>   **not** push images or deploy anything.
> - **CD (manual, approval-gated; verified once on AWS):** a GitHub Actions workflow (OIDC → ECR → EKS, rollout
>   checks, automatic rollback) that runs only when started by hand and approved. On 2026-12-08 (UTC) one run pushed
>   the three images to ECR and rolled the EKS Deployments successfully, then everything was torn down. It is not
>   continuous deployment, and there is no environment to deploy to now. See [`docs/cd.md`](docs/cd.md).
> - **Manual, one time (AWS):** on 2026-12-07 the stack was deployed by hand with `scripts/aws/` to **EKS 1.37**,
>   with **real S3** and an **S3-triggered Java 21 AWS Lambda** publishing to Kafka (Strimzi) on the cluster. The
>   end-to-end demo and a rollout test passed, and everything was torn down the same day (verified clean). Nothing
>   runs on AWS now. Evidence: [`docs/aws-evidence.md`](docs/aws-evidence.md).
> - **Day-to-day setup:** local only: kind or Docker Compose, LocalStack instead of S3, and the Lambda handler run
>   as a local JVM / Kubernetes Job.
>
> Target design: [`CLAUDE.md`](CLAUDE.md), [`docs/spec.md`](docs/spec.md). Local claims are backed by runs recorded
> in [`docs/mvp-evidence.md`](docs/mvp-evidence.md).

## Architecture

```mermaid
flowchart LR
    C[Photographer / Client<br/>scripts/demo.sh] -->|REST + JWT| GW[Spring Cloud Gateway x2]
    GW -->|/api/**| G[gallery-service x2<br/>Spring Boot 3.5.16]
    G -->|JPA + Flyway, row locks| P[(PostgreSQL 16)]
    G -->|presign PUT/GET, HeadObject| S[(S3 API<br/>LocalStack 4.14.0)]
    C -->|direct presigned PUT / GET| S
    J[kind-process.sh / run-image-lambda.sh<br/>stands in for the S3 trigger] -->|S3 ObjectCreated event| L[image-lambda handler<br/>resize + watermark]
    L -->|read originals/, write processed/| S
    L -->|photo.processed / photo.rejected| K[(Kafka 3.9.2 KRaft)]
    K -->|idempotent consumer| G
    G -->|outbox relay: album.ready| K
    K --> N[notification-worker]
    N --> PN[(notifications DB)]
```

Request flow: the client asks gallery-service (through the gateway) for a presigned URL and uploads **directly to
S3**; the bytes never pass through Spring. The image handler reads the original, writes a preview and a watermarked
JPEG under `processed/`, and only then publishes `photo.processed` to Kafka. gallery-service consumes it, updates
the photo under the album row lock, and when the album is finalized and every photo is processed it marks the album
`READY` and writes `album.ready` to an outbox table **in the same transaction**. A relay publishes the outbox to
Kafka, and notification-worker logs one notification per album.

The diagram shows the local setup. In the one-time AWS run, S3 was real AWS S3, the trigger was the bucket's
`ObjectCreated` notification (filtered to `originals/`) invoking the Lambda, and the Lambda (in the cluster's private
subnets) reached Kafka through a Strimzi NodePort listener with TLS + SCRAM + ACLs. See
[`docs/aws-evidence.md`](docs/aws-evidence.md).

## What works

- **Auth and authorization:** demo login with JWTs; `PHOTOGRAPHER` owns albums, `CLIENT` sees only albums it was
  granted. gallery-service checks every request per album, even behind the gateway; other people's albums return
  `404` so IDs can't be probed. Consistent RFC 7807 error JSON with a machine-readable `code`.
- **Uploads:** short-lived presigned PUT with a fresh key per attempt
  (`originals/{albumId}/{photoId}/{uploadId}/source`), signed `If-None-Match: *` and exact `Content-Length`;
  the server re-checks with `HeadObject` instead of trusting the client.
- **Image pipeline (`image-lambda`, Java 21):** detects the real format from the bytes (JPEG/PNG only, CMYK
  rejected), enforces size/pixel limits before decoding, applies EXIF orientation, writes `preview.jpg` (400 px)
  and `watermarked.jpg` (2048 px) with metadata stripped, then publishes through a `ProcessedEventPublisher`
  interface (Kafka implementation, `acks=all`, idempotent producer, stable event IDs).
- **Kafka consumer:** at-least-once and idempotent: album row lock first, `INSERT … ON CONFLICT DO NOTHING` dedupe,
  offsets committed after the DB commit, states never regress (`PROCESSED`/`FAILED` are terminal). Bounded retries
  with backoff, dead-letter topics, and `scripts/replay-dlt.sh`.
- **Transactional outbox** for `album.ready` (lease-based relay with `FOR UPDATE SKIP LOCKED`), and a
  **notification-worker** with its own database that dedupes redelivered events.
- **Spring Cloud Gateway:** single entry point, `X-Request-Id`, timeouts (connect 2 s → 503, response 30 s → 504),
  per-IP login rate limit.
- **Containers and Kubernetes (kind):** layered non-root images; Deployments with startup/readiness/liveness probes,
  `maxUnavailable: 0`, PDBs, `preStop` + graceful shutdown; Postgres and Kafka StatefulSets; generated Secrets.
- **Measured rollout test:** rolling restarts under ~320–440 req/s of load: **0 failed requests with the preStop
  hook, 3 (gallery-service) and 278 (gateway) without it** (one run each, single-node kind; see the evidence doc).
- **Tests:** 151 unit + 82 integration tests (Testcontainers: real PostgreSQL, Kafka, LocalStack), including
  duplicate/out-of-order events, a finalize-vs-consumer race, DLT failure modes, and outbox redelivery.

## Run it

Requirements: JDK 21, Docker, Python 3, and for Kubernetes `kind` + `kubectl`. Maven comes with the repo
(`./mvnw`). All ports bind to 127.0.0.1.

### Option A: local Kubernetes (kind), the full stack

```bash
scripts/kind-up.sh --build     # mvn package, build 4 images, create cluster "photo-gallery", deploy (~3 min)
scripts/kind-demo.sh           # full end-to-end walkthrough; ends with "DEMO PASSED"
scripts/rollout-test.sh gallery-service                     # measured rolling restart under load
scripts/rollout-test.sh gateway --without-prestop           # same, without the preStop hook
scripts/kind-down.sh           # delete the cluster and its data
```

The gateway is at `http://localhost:8080`, LocalStack at `http://localhost:4566` (both must be free). Secrets are
generated into `deploy/k8s/kind/.generated/secrets.env` (git-ignored); `DEMO_PASSWORD` there is the demo users'
password.

### Option B: Docker Compose dependencies + services as host JVMs

```bash
cp .env.example .env
# Edit .env: JWT_SECRET (openssl rand -base64 32), DEMO_PASSWORD (min 8 chars), and change the ports if
# 5432 / 9092 / 4566 are taken (POSTGRES_HOST_PORT + DB_URL + NOTIFICATION_DB_URL, KAFKA_HOST_PORT + KAFKA_BOOTSTRAP_SERVERS).
docker compose --env-file .env -f deploy/compose.yaml up -d --wait   # Postgres, LocalStack, Kafka + topics
./mvnw -B -DskipTests package
set -a; . ./.env; set +a
java -jar gallery-service/target/gallery-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=demo &
java -jar notification-worker/target/notification-worker-0.1.0-SNAPSHOT.jar > /tmp/worker.log &
java -jar gateway/target/gateway-0.1.0-SNAPSHOT.jar &
NOTIFY_LOGS_CMD="cat /tmp/worker.log" scripts/demo.sh
```

The `demo` profile creates `alice`, `bob` (photographers) and `carol`, `dave` (clients), all with `DEMO_PASSWORD`.
`scripts/run-image-lambda.sh <originalKey>` processes one upload with the real handler in a plain JVM.

### Tests

```bash
./mvnw -B verify    # needs Docker: integration tests start PostgreSQL, Kafka and LocalStack containers (~14 min here)
```

### CI (GitHub Actions)

[`.github/workflows/ci.yml`](.github/workflows/ci.yml) runs `./mvnw -B verify` (the required gate), builds the
four images tagged with the commit SHA (not pushed anywhere), and renders the Kubernetes manifests. Actions are
pinned to commit SHAs; the workflow has read-only permissions and no secrets. It passes actionlint 1.7.12.

Verified on GitHub Actions ([run 47725159315](https://github.com/yumocheng970/photo-gallery-platform/actions/runs/47725159315), commit `371ce72`, 2026-12-07, ubuntu-24.04, ~4 min): **success**.
`mvn verify` ran **138 unit + 80 integration tests with 0 failures, 0 errors, 0 skipped** (integration tests against
real PostgreSQL, Kafka and LocalStack containers on the runner); **4 Docker images built** (gallery-service, gateway,
notification-worker, image-lambda; not pushed); **Kubernetes manifests rendered successfully** with `kubectl kustomize`.

CI does not deploy, and there are no cloud credentials in the repository.

### CD (GitHub Actions → ECR → EKS): manual, verified once

[`.github/workflows/cd.yml`](.github/workflows/cd.yml) runs **only by hand** (`workflow_dispatch` on `main`) and
waits for approval in the GitHub Environment `aws-demo`. It gets short-lived AWS credentials through **GitHub OIDC**
(a dedicated least-privilege role, no stored keys), pushes the three images to ECR tagged with the **commit SHA**,
and rolls the EKS Deployments with rollout checks, readiness verification and **automatic rollback**. Kubernetes
access is an EKS access entry plus a namespaced RBAC Role.

**Status: verified once on a temporary EKS cluster (2026-12-08 UTC).** Run 47982870997 assumed the role via OIDC,
pushed 3 SHA-tagged images to ECR, temporarily allowed the runner's /32 on the EKS API, rolled all 3 Deployments
(5/5 pods replaced and Ready, readiness `UP`) and removed the /32 again. The first attempt failed at OIDC because
the repository sends GitHub's immutable-ID token subject; the trust policy was fixed. Locally it also passes
actionlint and a policy check (both in CI), a fake-AWS test of the API-endpoint helper, and a deploy/rollback test
against kind with the CD RBAC enforced (17/17); rollback has been exercised on kind only. The AWS resources, the
deploy role and the GitHub secrets were deleted after the run.
Design, trade-offs (EKS API networking) and setup steps: [`docs/cd.md`](docs/cd.md).

### AWS demonstration (manual, one time; torn down)

`scripts/aws/00…99` deploy and remove the stack. They print commands without contacting AWS unless
`CONFIRM_AWS=yes` is set, and they were run by hand **once**, on 2026-12-07, with explicit approval:
EKS 1.37 (2 × m7i-flex.large), real S3, an S3-triggered Java 21 Lambda, Strimzi Kafka, in-cluster Postgres.
Results: `DEMO PASSED`; rolling restart of gallery-service with **0 failed requests out of 2,309** during the 42 s
rollout (1 timeout outside the rollout window in the whole run); Lambda cold start 2.4–3.1 s; then teardown with
`TEARDOWN COMPLETE` and `VERIFIED CLEAN`. Estimated cost about $0.50, paid from Free plan credits. The run found
two bugs that local tests had missed, both fixed. Details: [`docs/aws-evidence.md`](docs/aws-evidence.md); plan and
costs: [`docs/aws-phase7-plan.md`](docs/aws-phase7-plan.md).

Interview notes: [`docs/interview-summary.md`](docs/interview-summary.md).

## API

| Method | Endpoint | Who |
|---|---|---|
| POST | `/api/auth/login` | anyone (rate-limited per IP at the gateway) |
| POST | `/api/albums` | photographer |
| GET | `/api/albums/{albumId}` | owner or granted client |
| POST | `/api/albums/{albumId}/access` `{clientUsername}` | owner |
| POST | `/api/albums/{albumId}/photos/uploads` `{filename, contentType, sizeBytes}` | owner, DRAFT album |
| POST | `/api/photos/{photoId}/complete` | owner (optional, HeadObject-verified) |
| DELETE | `/api/photos/{photoId}` | owner; `PENDING_UPLOAD` or `FAILED` photo in a DRAFT album |
| POST | `/api/albums/{albumId}/finalize` | owner (`409 PHOTOS_FAILED` while a photo is FAILED) |
| GET | `/api/albums/{albumId}/photos?page=&size=` | owner (everything) / client (processed photos of READY albums only) |
| GET | `/api/photos/{photoId}/status` | owner / client (READY albums only) |

Album states: `DRAFT → FINALIZING → READY`. Photo states: `PENDING_UPLOAD → UPLOADED → PROCESSED | FAILED`.

## Known limitations (honest list)

- **AWS was a temporary demonstration, not an environment.** Two short sessions (the manual Phase 7-lite deploy,
  and one CD verification run), each torn down the same day. CD ran successfully once; it has no target now. On AWS, Lambda's async retries and its SQS on-failure destination never ran (no transient failure happened),
  only small images were processed, and there was no sustained load. Day-to-day S3 is LocalStack 4.14.0
  (signature validation on).
- **Demo-grade data tier** (single-node kind locally; the same shape on EKS): one Postgres, one Kafka broker
  (replication factor 1, ephemeral on EKS), in-memory LocalStack. `replicas: 2` shows rolling updates, not node-failure tolerance. The rollout numbers are one run each
  on one laptop, not a zero-downtime guarantee.
- **Spring Boot 3.5.x is past open-source support** (3.5.16 is the final OSS 3.x release); the spec pins Boot 3.x.
- **Blocking retries per partition.** A DB outage longer than the retry budget (~15 s) dead-letters valid events;
  replay with `scripts/replay-dlt.sh <topic>` after fixing the cause. No DLT alerting.
- **Processing failure after finalize** leaves the album `FINALIZING` (owner sees `failedPhotoCount`); no recovery
  path yet. In a DRAFT album the owner deletes the FAILED photo and re-uploads.
- **No reconciliation job** (deferred): an object uploaded after its photo was deleted, or an event lost after
  Lambda retries are exhausted, is not repaired automatically. Abandoned `PENDING_UPLOAD` rows don't expire.
- Notifications are log lines. The worker commits its dedupe row before logging, so a crash in between loses one
  notification rather than duplicating it. The outbox relay is at-least-once.
- The login rate limit is in memory, per gateway instance (2 replicas → up to 2× the limit). No TLS locally.
- CMYK JPEGs are rejected; no grant revocation endpoint; no album archive/delete; no web client (curl demo only).

## Resume bullet (draft, evidence-based)

> Built a photo-delivery backend in Java 21 / Spring Boot (Spring Cloud Gateway, PostgreSQL, Kafka) where clients
> upload directly to S3-compatible storage via presigned URLs and an image-processing handler publishes completion
> events to Kafka; made consumers idempotent (row locks, `ON CONFLICT` dedupe, post-commit offsets, DLT + replay)
> and used a transactional outbox for album-ready events, verified by 80 Testcontainers integration tests.
> Containerized 4 services and deployed them to local Kubernetes (kind) with probes, PDBs and graceful shutdown;
> a measured rolling-restart test went from 278 failed requests to 0 by adding a preStop drain.
> Demonstrated the full path once on AWS (EKS, S3-triggered Java 21 Lambda in a VPC publishing to Strimzi Kafka
> over TLS/SCRAM, IRSA), including a rolling restart with 0 failed requests, then tore it down and verified no
> resources were left; the run exposed and fixed a Lambda runtime deserialization bug that local tests had missed.

Say "deployed to AWS EKS for a demonstration" rather than "runs on AWS". For CD, say "a manual, approval-gated
GitHub Actions deploy (OIDC → ECR → EKS) verified once on a temporary cluster", not "CI/CD pipeline continuously
deploying to EKS".
