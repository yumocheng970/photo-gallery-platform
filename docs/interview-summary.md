# Interview summary: what was actually built and verified

Three categories are kept strictly apart:
- **Implemented + tested**: code exists, covered by `./mvnw verify` (151 unit + 82 integration tests,
  Testcontainers with real PostgreSQL 16, Kafka 3.9.2, LocalStack 4.14.0).
- **Validated locally only**: ran end to end on Docker Compose or local Kubernetes (kind), measured on a laptop.
- **Demonstrated once on AWS (manual, torn down the same day)**: EKS 1.37, real S3, S3-triggered Java 21 Lambda →
  Strimzi Kafka → gallery-service → outbox → notification; `DEMO PASSED`, a rollout test, verified teardown.
  Evidence: `docs/aws-evidence.md`. CI builds and tests only. A manual, approval-gated CD workflow (OIDC → ECR → EKS,
  rollback) ran successfully **once** on a temporary EKS cluster (2026-12-08 UTC), then was torn down: `docs/cd.md`.

## 30-second pitch
A photo-delivery backend. Photographers upload straight to S3 through presigned URLs. An image handler resizes and
watermarks each original and publishes `photo.processed` to Kafka. `gallery-service` consumes the event
idempotently and updates PostgreSQL. When an album is finalized and every photo is processed, it marks the album
READY and writes `album.ready` to a transactional outbox. A notification worker consumes that once per album.
Five services in Java 21 / Spring Boot 3.5 behind Spring Cloud Gateway, containerized and deployed on local
Kubernetes with a measured rolling-restart test.

## Architecture (implemented + tested; validated locally)
- **gateway** (Spring Cloud Gateway): the only entry point; request IDs, connect/response timeouts (503/504),
  per-IP login rate limit. It does *not* validate JWTs: gallery-service authorizes every request itself.
- **gallery-service**: REST + JWT, per-album authorization (other people's albums return 404), presigned
  PUT/GET, `HeadObject` verification, album/photo state machines, Kafka consumer, outbox relay.
- **image-lambda** (Java 21 Lambda handler): magic-byte format detection, size/pixel limits before decoding,
  EXIF orientation, two watermarked JPEGs, publishes through a `ProcessedEventPublisher` interface.
  Locally a plain JVM or Kubernetes Job; on AWS (once) a real S3-triggered Lambda, entry point
  `S3ObjectCreatedStreamHandler`.
- **notification-worker**: its own database; one notification per album even with redelivery.
- **Storage**: S3 API on LocalStack (*not real S3*), prefixes `originals/` (owner only) and `processed/`.

## Kafka reliability (implemented + tested)
- **Producers**: `acks=all`, idempotence on, the Lambda blocks on the broker ack before reporting success; stable
  event IDs from `photoId + uploadId + eventType`, so a retried send carries the same ID.
- **Consumer**: at-least-once; offsets committed per record only after the DB transaction commits (`ack-mode
  record`, auto-commit off). Duplicates are expected and harmless.
- **Idempotency**: `INSERT … ON CONFLICT (event_id) DO NOTHING` and check the row count. A unique-violation is never
  caught inside a transaction, because Postgres aborts the whole transaction on any error.
- **Ordering**: key = albumId, 3 partitions, so one album's events stay ordered. Out-of-order or stale events
  (wrong uploadId, terminal photo) are discarded or logged as conflicts; states never regress.
- **Errors**: `DefaultErrorHandler` with exponential backoff (4 retries); malformed events skip retries. Exhausted
  or malformed records go to `<topic>.DLT`. The original offset is committed only after the DLT write is acked; if
  that write fails, the record stays and is retried. `replay-dlt.sh` re-publishes DLT records, which is safe
  because consumers are idempotent. Tested: retry recovery, exhaustion → DLT, DLT outage → no offset commit.
- **Outbox**: READY and the `album.ready` row commit in one transaction. The relay claims rows with a lease
  (`UPDATE … WHERE id IN (SELECT … FOR UPDATE SKIP LOCKED)`), sends with no transaction open, and marks the row
  published after the ack. This is at-least-once; downstream dedupes.

## PostgreSQL transactions (implemented + tested)
- **Album row lock first** (`SELECT … FOR UPDATE`) in every transaction that adds photos, changes photo state or
  decides READY. Fixed lock order album → photo → dedupe/outbox prevents deadlocks.
- **No network calls under a lock**: `HeadObject` runs before the transaction, then the state is re-checked under
  the lock.
- **Race test**: finalize runs concurrently with the last `photo.processed` event, 20 iterations per run. Exactly
  one side decides READY, exactly one outbox row is written, and both code paths were exercised.
- Fault injection: a Postgres trigger raises SQLSTATE 40001 to test retries (the attempt counter is a sequence,
  because `nextval` survives a rollback).
- Flyway migrations, Hibernate `validate`, DTOs separate from entities, RFC 7807 error JSON.

## Docker (validated locally)
- One multi-stage Dockerfile for the Spring services, built from the jar Maven already tested; Spring Boot layer
  extraction for cache reuse; pinned Temurin 21 JRE; non-root uid 10001; exec-form entrypoint, so the JVM receives
  SIGTERM.
- `-XX:MaxRAMPercentage=60`: heap sized from the container limit, leaving room for metaspace, threads and direct
  buffers; `ExitOnOutOfMemoryError` lets Kubernetes restart the pod.
- `.dockerignore` is an allow-list of the four jars, so `.env` can never enter a build context.

## Kubernetes (validated locally on kind, single node)
- gallery-service ×2, gateway ×2, notification-worker ×1; Postgres and Kafka StatefulSets with PVCs.
- RollingUpdate `maxUnavailable: 0, maxSurge: 1`, PDBs, startup/readiness/liveness probes. Liveness does not check
  the DB, so a DB outage does not restart every pod.
- `preStop` sleep 5 s + Spring graceful shutdown + 45 s grace period. Seen in a log: consumers leave the group →
  Tomcat drains → connection pool closes.
- Restricted security context (non-root, read-only root filesystem, no capabilities, seccomp).
- `enableServiceLinks: false`, because a Service named `kafka` injects `KAFKA_PORT`, which the Kafka image reads as
  broker config.
- Generated Secrets, never committed or printed. Service DNS names everywhere: `localhost` inside a Pod is the Pod
  itself.

## Measured rollout results (kind, one run each, 4 client threads, ~320–440 req/s)

| Restarted | preStop | Requests | Failed | Cause of failures |
|---|---|---|---|---|
| gallery-service | 5 s | 18,480 | 0 | — |
| gallery-service | none | 16,852 | 3 | gateway reused keep-alive connections the stopping Tomcat closed (500); one connect timeout (503) |
| gateway | 5 s | 15,292 | 0 | — |
| gateway | none | 18,530 | 278 | kube-proxy still routed new connections to the stopping pod (~11 s of resets) |

What to say: "On my setup the preStop drain removed every failure I measured. It is one run on a single-node
cluster, so I would not call it a zero-downtime guarantee. For a busier service I'd add retries for idempotent
requests and tune the sleep to the endpoint propagation time."

## Honest gaps
- AWS was two short, torn-down sessions, not an environment. CD deployed successfully once (manual trigger +
  approval); rollback was tested on kind, not EKS. Say "deployed to EKS for a demonstration". Lambda's async retries / on-failure destination never ran on AWS; no sustained load.
- CI passes on GitHub Actions (138 unit + 80 IT, 4 images, manifests render); it builds images but does not
  push or deploy them.
- Single Kafka broker (RF 1); demo-grade data tier; no reconciliation job; processing failure after finalize leaves
  the album FINALIZING; the rate limit is per gateway instance.

## Likely questions (short answers)
- **Why the outbox instead of publishing after commit?** A crash between commit and send loses the event, and
  sending before commit can publish an event for a transaction that then rolls back. The outbox makes the event
  part of the same commit.
- **Exactly-once?** No. At-least-once delivery plus idempotent consumers gives an effectively-once state change.
- **Why lock the album row and not use optimistic locking?** The READY decision depends on an aggregate over all
  photos. Serializing per album is simple and correct, and contention is per album only.
- **What if the DLT is down?** The offset is not committed; the record is retried after the backoff, and nothing is
  lost.
- **How does Lambda reach Kafka on EKS?** Rehearsed on kind, then verified in the AWS run: a Strimzi NodePort
  listener with TLS + SCRAM + per-topic ACLs, advertising a node InternalIP, with security groups that allow only
  the Lambda's SG; S3 through a gateway endpoint, so no NAT. The rehearsal found that Strimzi's certificate had no
  IP SANs, so hostname verification failed; I added the node IPs via `alternativeNames`/`advertisedHost` instead of
  turning verification off.
- **What did preparing for AWS find?** Three problems the local setup (LocalStack, unauthenticated Kafka) hid: (1) IRSA needs the SDK's `sts` module,
  otherwise the default credential chain cannot use the web identity token; (2) real S3 answers 403, not 404, for
  a missing key without `s3:ListBucket`; (3) after a broker restart wiped the ephemeral ACLs, Spring Kafka stopped
  the listener for good while the pod stayed Ready, so I set `auth-exception-retry-interval` and test for it.
- **What did the real AWS run find?** The typed `RequestHandler<S3Event, Void>` failed on the real Java 21 runtime
  before my code ran: the runtime's built-in serializer hit an AWS SDK v1 class that isn't on the classpath. No
  local test uses that serializer. I switched to a `RequestStreamHandler` that parses the three fields I need with
  Jackson, with tests that it maps events exactly like the typed handler. Lesson: some integration points only show
  up on the real platform, so a short real-cloud run is worth it even with good local tests.
