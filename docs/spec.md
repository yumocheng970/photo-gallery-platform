# Photo Gallery Platform — Detailed Spec

This file holds the detailed contract referenced by `/CLAUDE.md`. Section numbers match the original combined document. If anything here conflicts with `/CLAUDE.md`, stop and ask.

## 3. Canonical behavior and API contract

### 3.1 Upload and processing (single photo)

1. Photographer authenticates and calls `POST /api/albums/{albumId}/photos/uploads` with declared filename, content type, and size. In a **short PostgreSQL transaction**, acquire the album row lock **before** checking ownership / `DRAFT` status and inserting a `PENDING_UPLOAD` photo record. This serializes upload creation with album finalization. Assign a UUID `photoId` and unique `uploadId`; use an extension-independent original key such as `originals/{albumId}/{photoId}/{uploadId}/source` (MVP accepts JPEG/PNG after content validation). Return a **short-lived presigned S3 PUT URL**, required signed headers, and `photoId`. Do not perform S3/network calls while holding the album DB lock.
2. The browser uploads bytes **directly to the private S3 bucket**, not through Spring Boot. Configure S3 CORS only for approved development/demo origins (CORS is **not** authorization). Use a new `uploadId`/key for each new upload attempt; do not reuse existing keys. A presigned PUT URL can otherwise overwrite its target: for real AWS S3, prefer signing and requiring an `If-None-Match: *` conditional PUT header to reject overwrites; verify AWS SDK and LocalStack behavior and document any emulator limitation. Return any signed headers to the browser and allow them in CORS. Check the actual decoded file format, dimensions, and resource limits in Lambda; declared MIME type / size alone do not make uploaded bytes trustworthy.
3. Optional: the browser calls `POST /api/photos/{photoId}/complete` for fast UI feedback. The backend uses **S3 HeadObject outside the DB transaction** to check the expected key and plausible size/metadata, then performs a brief DB transaction that locks the album row first and conditionally advances `PENDING_UPLOAD -> UPLOADED` (never changes `PROCESSED` back to `UPLOADED`). A `HeadObject` check does not validate image bytes; Lambda performs actual decoding. Never trust a client-only completion message. The pipeline must work if this request is never sent.
4. S3 `ObjectCreated` notifications **only for `originals/`** invoke `image-lambda`. S3 events may be duplicated or out of order, so processing must be idempotent. Lambda validates the object and produces two derived images under `processed/` using deterministic names; it must never write to `originals/`:
   - `preview.jpg`: small thumbnail (e.g., longest side 400px) **with watermark**, for gallery grids.
   - `watermarked.jpg`: full-display size (e.g., longest side 2048px) **with watermark**, for single-photo view.
   Both derived images are watermarked. Clients only ever receive these two; the unwatermarked original is owner-only.
5. Only after both output writes succeed, Lambda publishes `photo.processed` (key `albumId`) to Kafka and waits for broker acknowledgment before reporting successful execution. A failed publish must be retried/recoverable; do not treat an unacknowledged event as success. If retries happen, regenerate the same deterministic outputs and stable event identity.
6. `gallery-service` consumes `photo.processed`, validates its `albumId`, `photoId`, `uploadId`, expected S3 object key and schema version against DB records. In **one short DB transaction, lock the album row FIRST**, then deduplicate the event, advance the matching photo to `PROCESSED`, and check whether the finalized album is ready. Never regress a later state to `UPLOADED`. Commit Kafka offsets **after** successful DB commit. Do not let Lambda or the notification worker write directly to the gallery database.
7. Gallery queries return photo metadata and **short-lived presigned GET URLs** for `preview.jpg` (grid) and `watermarked.jpg` (detail view) only after an authorization check. Original files are owner-only.

### 3.2 When does an entire album become READY?

A photographer uploads 1-N photos, then calls `POST /api/albums/{albumId}/finalize`:
- **Avoid remote S3 calls under a PostgreSQL row lock.** First take a snapshot of the candidate photo IDs / keys, then verify `PENDING_UPLOAD` objects with S3 `HeadObject` **outside any DB transaction**. Reject `409 Conflict` if an object is missing. In a short finalization transaction, lock the album row FIRST, re-check owner, `DRAFT` status and **the full photo set / upload IDs against the preflight snapshot**; if it changed, return a retryable `409` and redo preflight. Atomically transition `DRAFT -> FINALIZING` and freeze the expected photo set/count. Require at least one photo. Photo upload creation must use the same album-row lock so no new photo can be inserted between the final check and the freeze. Any already uploaded `PENDING_UPLOAD` photo remains eligible to finish processing even if the browser never called `/complete`.
- **Definition of READY (MVP):** an album is `READY` when `gallery-service` has received and validated a `photo.processed` event for **every photo in the frozen set**, matching each photo's current `photoId` + `uploadId` and expected processed keys. READY is decided from validated events in the DB, **not** by re-checking S3 at READY time.
  - Why this is sound: Lambda publishes `photo.processed` only after both `processed/` writes succeed (and waits for broker ack), so a valid event already implies the objects were written. Re-checking S3 at READY time would mean either an S3 call under the album lock (forbidden) or a check-then-act race outside it.
  - What it does not cover: objects deleted or corrupted **after** READY. That is a separate integrity concern, handled later by the reconciliation job (deferred), which may move an album out of READY with a visible error. Do not claim READY guarantees the objects still exist today.
- Handle both event-arrival orders: processing may finish before or after `finalize`.
- **Concurrency rule (required):** the READY check runs in both the `finalize` and `photo.processed` consumer transactions. **All transactions that modify the photo set, advance photo state, or decide album READY must acquire the album row lock FIRST** (`SELECT ... FOR UPDATE` / JPA `PESSIMISTIC_WRITE`), then read/update photo rows, under PostgreSQL `READ COMMITTED`. Use a consistent lock order (album -> photo -> dedupe/outbox rows) to minimize deadlocks. If the consumer updates a photo **before** locking its album, the stated concurrency guarantee no longer holds cleanly and can create lock-order problems. The unique outbox constraint prevents duplicate READY events but does **not** prevent a missed READY. Add concurrent tests for finalize vs last processed event and finalize vs new upload, and assert READY/outbox occur exactly once.
- In the same DB transaction that marks the album `READY`, insert one unique `album.ready` event into a **transactional outbox**. An outbox publisher sends it to Kafka and marks it sent only after broker acknowledgment. Retry on failure; duplicates are still possible.
- `notification-worker` consumes `album.ready`, deduplicates by `albumId + notificationType`, and writes a clear notification log for the MVP. Optional email (SES) is a later enhancement and should not be described as implemented until tested. Do not claim exactly-once email delivery.

### 3.3 Required state/authorization model

- Album: `DRAFT -> FINALIZING -> READY`. An album with failed/missing processing **must not** become READY. MVP may leave it in `FINALIZING` with a visible error/recovery instruction and a bounded manual replay script; document this limitation. A richer `FAILED` / automatic retry workflow is deferred, not claimed as already implemented. Owner archive/delete is separate and deferred.
- Photo: `PENDING_UPLOAD -> UPLOADED -> PROCESSED`, allowing `PENDING_UPLOAD -> PROCESSED` when `/complete` is skipped. Define `FAILED` and recovery behavior when implemented; do not set `FAILED` merely because one transient invocation failed, and never regress `PROCESSED` because a late `/complete` request arrived.
- `PHOTOGRAPHER` owns albums; `CLIENT` sees only explicitly granted galleries. Use Spring Security/JWT and server-side per-album authorization, not merely a client-provided user ID. The gallery-service must re-check authorization even when traffic passes through the gateway. Keep S3 Block Public Access enabled.
- Minimal tables: `users`, `albums`, `album_access` or revocable share grants, `photos`, `processed_events`, `outbox_events`, `notification_deliveries`. Add indexes and uniqueness constraints for event IDs, S3 keys, and one `album.ready` event per finalized album.
  - *Decision (Phase 1 plan):* `notification_deliveries` lives in a **separate database owned by `notification-worker`** (same Postgres instance, its own Flyway), because the worker must not write to the gallery database.
- Expire unused `PENDING_UPLOAD` rows/objects safely; implement safe deletion for originals and derived assets, including processing races.

### 3.4 Suggested API surface

| Method | Endpoint | Notes |
|---|---|---|
| POST | `/api/auth/login` | JWT for demo users; never hardcode production credentials |
| POST | `/api/albums` | Photographer only |
| GET | `/api/albums/{albumId}` | Owner or authorized client |
| POST | `/api/albums/{albumId}/photos/uploads` | Presigned PUT; album must be DRAFT |
| POST | `/api/photos/{photoId}/complete` | Optional, verify actual object with HeadObject |
| POST | `/api/albums/{albumId}/finalize` | Freeze album content and check readiness |
| GET | `/api/albums/{albumId}/photos` | Paginated; authorized, watermark URL only for clients |
| GET | `/api/photos/{photoId}/status` | Useful for UI polling |
| POST | `/api/albums/{albumId}/access` | Body `{clientUsername}`; owner only; grants a `CLIENT` read access (idempotent; re-activates a revoked grant). Added in Phase 1: the client-gallery journey needs a way to grant access. |
| DELETE | `/api/photos/{photoId}` | Owner only; only `PENDING_UPLOAD` photos in a `DRAFT` album. Added in Phase 1 so an abandoned upload cannot block `finalize` forever (expiry is deferred). |

Avoid inventing additional endpoints unless a feature or test requires them.

**Consequence of `DELETE /api/photos/{photoId}` for Phase 3 (required):** the deleted photo's presigned PUT URL stays usable until it expires, so its original can still land in S3 after the row is gone, and Lambda may process it. The `photo.processed` consumer **must discard (log + acknowledge, no DB change) events whose `photoId`/`uploadId` does not match an existing photo row**, including deleted photos. Those orphaned `originals/` and `processed/` objects are cleaned up by the (deferred) reconciliation job, not by the consumer.

## 4. Components and repository layout

```text
/gateway                  # Spring Cloud Gateway: routing + coarse-grained rate limits
/gallery-service          # Spring Security, REST APIs, JPA, album state,
                          # Kafka photo.processed consumer + outbox publisher
/notification-worker      # Kafka album.ready consumer; log-based MVP notifications
/image-lambda             # Java 21 AWS Lambda handler; resize, watermark,
                          # ProcessedEventPublisher (Kafka impl for MVP)
/common-events            # Versioned JSON event contracts and topic constants
/web                      # (Deferred) Small React/Vite demo: upload, finalize, client gallery
/deploy
  /compose.yaml           # Postgres, Kafka (KRaft), LocalStack (S3), apps
  /kind/                  # Local K8s manifests / overlays
  /k8s/                   # Base K8s manifests or Helm (choose ONE primary deployment path)
  /strimzi/               # EKS-only Kafka listener, security, and broker configuration
  /eksctl/                # EKS cluster definition (only with explicit approval)
/scripts                  # local event runner, burst test, rollout test, teardown
/.github/workflows        # CI and gated deployment
/docs                     # Architecture decisions, threat model, test evidence, costs
```

Choose Maven multi-module with a root `pom.xml`. `common-events` defines event schemas but must not share JPA entities or business logic across independent services. Do not add a separate statistics worker; the gallery-service can calculate album counts using PostgreSQL queries initially.

### Pinned baseline (verify compatible versions before coding)

- Java 21; Spring Boot 3.x with an explicitly pinned compatible minor/patch version; Maven.
- PostgreSQL 16; Flyway; Spring Data JPA; Spring Security.
- Kafka in KRaft mode; Spring for Apache Kafka; JSON events.
- AWS SDK for Java v2; AWS Java 21 Lambda runtime; Thumbnailator + Java2D for image processing.
- LocalStack for S3 API; Docker Compose for Kafka/PostgreSQL; Testcontainers for repeatable integration tests.
- Docker multi-stage builds; Eclipse Temurin 21 JRE runtime images.
- `kind` locally and **optional, approved** AWS EKS/EC2 deployment; Strimzi only for the cloud Kafka cluster.
- GitHub Actions -> Amazon ECR -> Kubernetes rolling update, with a deployment approval gate and AWS OIDC credentials.
- Record exact chosen versions in the parent POM and docs rather than writing `latest` or floating container tags.

## 5. Message contracts and delivery semantics

### Kafka topics

- `photo.processed`: key=`albumId`; produced by Lambda; consumed by gallery-service group `gallery-photo-status`.
- `album.ready`: key=`albumId`; produced by gallery-service outbox publisher; consumed by notification-worker group `notification-album-ready`.
- Each topic starts with **3 partitions** for the demo. Ordering is guaranteed only **within a partition**, not globally. A shared `albumId` key preserves **Kafka append order** for that album, **not original S3 upload or Lambda execution order**; late/duplicate events must still be handled correctly. Do not imply exactly-once external side effects.
- Each event JSON includes `eventId`, `eventType`, `schemaVersion`, `occurredAt`, `albumId`, and relevant `photoId`/`uploadId` and processed S3 keys.
- For retry-safe Lambda publishing, use a **stable event identity** derived from `photoId + uploadId + eventType`, not a new UUID on each retry. Add an event version if reprocessing intentionally produces a new logical event.

### Reliability rules

1. Expect **at-least-once delivery** from S3 events and Kafka consumer processing. Implement idempotence with DB constraints/transactional dedupe; do not promise exactly-once end-to-end delivery.
2. `gallery-service` processes a Kafka event with one DB transaction in this exact lock order: **(a) lock album row first, (b) validate photo and upload identity (unknown or deleted photo → discard, commit and acknowledge with no state change; see §3.4), (c) insert dedupe marker with `INSERT ... ON CONFLICT (event_id) DO NOTHING`; if 0 rows were inserted, the event is a duplicate: skip (d)–(e), commit, and acknowledge.** Never insert plainly and catch the unique-violation exception: PostgreSQL then aborts the whole transaction and every later statement fails. **Continue with (d) update photo, (e) check finalized album READY and insert unique outbox row if ready (also via `ON CONFLICT DO NOTHING`)**. Commit the Kafka offset only after DB commit. If the DB transaction fails, retry rather than acknowledge. Duplicate event IDs must cause a no-op, not suppress a different legitimate upload attempt.
3. Configure bounded retries/backoff and a dead-letter topic (`<topic>.DLT`) for poison records. Document replay and recovery procedures; DLT is not a substitute for fixing failed business operations.
4. Kafka producer should use strong delivery settings (`acks=all`, `enable.idempotence=true`, bounded delivery timeout). Track producer failures; a photo that is processed in S3 but never registered in the DB must be discoverable/reconcilable.
5. After MVP, implement a **reconciliation script/job**: identify photos whose original/processed S3 objects exist but DB status/events are missing, and safely replay/recover. This covers S3 notification gaps, Lambda retries, Kafka publishing failures, and client abandonment. During MVP, document this as a known reliability gap and provide a **manual local replay** procedure instead; do not claim automatic recovery from every lost event.
6. Notification delivery is also at-least-once in failure cases. Ensure duplicate events do not create repeated visible notifications in the log-based MVP.

## 6. S3 / Lambda / network security

- Create private buckets with Block Public Access enabled, least-privilege bucket policies and execution roles, and encryption at rest. Never embed long-term AWS keys in applications.
- S3 event filter must match `originals/` only. Lambda outputs only to `processed/`. Configure an async Lambda on-failure destination and bounded retry behavior for real AWS deployment; events can be duplicated/out of order or exhausted after retries. Avoid any claim that S3 events are exactly-once or guaranteed in order.
- Presigned upload URLs are short-lived and scoped to a single unique key. Prefer conditional no-overwrite PUT (`If-None-Match: *`) with correctly signed/allowed request headers; test it against actual S3 before claiming enforcement. Validate owner, acceptable declared size, decoded actual JPEG/PNG format, and image dimensions/decompression limits. Configure CORS narrowly; never treat CORS as an access control mechanism.
- Never give client users presigned URLs for `originals/`. Watermarked previews require per-gallery authorization. Consider revocation limits: already-issued URLs may remain usable until expiration.
- Lambda uses `HeadObject`/`GetObject`, outputs deterministic processed keys, and sends Kafka events only after successful S3 writes.
- **Cloud networking gate:** when Lambda produces to Strimzi Kafka on EKS, configure Lambda VPC access to the same/connected private network, a secure and privately reachable listener for bootstrap **and each broker**, advertised addresses, security groups, authentication/TLS, and required S3 connectivity (for example, an S3 VPC gateway endpoint). Test DNS + producer connectivity explicitly before declaring the AWS phase complete. Never expose anonymous/public Kafka brokers just to make Lambda connect.
- Avoid NAT Gateway or costly cloud network resources unless specifically reviewed and approved. Internal NLBs can also cost money. Do not assume EKS/Kafka can be run indefinitely for free.

## 7. Kubernetes and CI/CD

- Spring Boot Actuator: configure readiness and liveness endpoints on the **application port**. Test actual startup readiness; do not include transient external dependencies in liveness checks.
- For the HTTP-facing gateway/gallery Deployments: at least **2 replicas for rollout testing**, `maxUnavailable: 0`, `maxSurge: 1`, appropriate resource requests/limits, readiness/liveness probes, and tested graceful shutdown (`server.shutdown=graceful`, adequate termination grace period). Use preStop delay only if required by measured load-balancer endpoint propagation; it is not a magic zero-downtime setting.
- Implement rolling updates with rollout status and rollback instructions. Use a script that uploads repeatedly through real HTTP endpoints during rollout and reports total/success/failed requests, latency, and exact environment. **Target zero failed requests, but only claim what the measurement shows**; readiness probes alone do not guarantee it.
- Configure K8s Secrets or an external secrets integration for non-public config; use proper AWS workload identity (such as EKS Pod Identity or IRSA) instead of static credentials whenever supported. Never commit actual secrets.
- CI on pull requests: `mvn verify`, lint/format if configured, container build checks. On protected main + explicit approval: build versioned Docker images, push ECR, update deployments, verify rollout. Use GitHub Actions OIDC for AWS access, not stored long-term access keys.
- Keep Lambda deployment distinct from EKS Deployment (Lambda is not a Pod); deploy/version/test it with its own IaC or controlled script. Local tests may invoke the handler in a normal Java process, but must distinguish that from a real AWS Lambda execution.

## 8. Testing and acceptance evidence

Every phase requires tests and recorded evidence. For MVP, a single `/docs/mvp-evidence.md` covering completed phases is sufficient; after MVP, use `/docs/phase-XX.md` when a phase benefits from its own report:
- Unit tests: authorization checks, album finalization rules, photo state transitions, S3 key generation, watermark logic, failure mapping.
- Integration tests: PostgreSQL + Kafka with Testcontainers, transactional dedupe/outbox, retries, DLT, consumer restart, late/duplicate/out-of-order events.
- S3 integration: LocalStack (or an isolated test bucket). LocalStack's emulation may differ from AWS. **Do not assume that configuring LocalStack automatically invokes the production Lambda trigger**; add an explicit local event runner or verified end-to-end emulator path. Verify presigned PUT signed headers / conditional writes against the environment being claimed.
- End-to-end demo: create album -> request presigned URL -> upload -> invoke/trigger image handler -> processed images -> Kafka -> database status -> finalize -> `album.ready` -> notification log -> authorized client gallery.
- Security tests: photographer cannot access another photographer's originals, client cannot read private originals, unauthenticated requests fail, invalid/large images are rejected.
- Reliability tests: repeated/out-of-order S3 events, repeated Kafka messages, Kafka temporarily down, Lambda retry, finalize-before-processing and finalize-after-processing races, upload-vs-finalize concurrency, and late `/complete` calls. Include a test for the presigned URL overwrite policy and for a processing failure that must not mark an album READY.
- Optional cloud tests: real S3 event triggers real Lambda, Lambda->private Kafka TLS auth, EKS rollback tests, resource teardown and final cost review.
- `mvn verify` must pass before considering a phase complete. Report what was **actually** run and what is still mocked.

## 11. Reference docs / assumptions

These are grounding references, not proof that the project has been deployed:
- AWS S3 event notifications: https://docs.aws.amazon.com/AmazonS3/latest/userguide/EventNotifications.html
- S3 presigned URLs: https://docs.aws.amazon.com/AmazonS3/latest/userguide/using-presigned-url.html
- S3 conditional no-overwrite writes: https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html
- AWS Lambda asynchronous retries / on-failure handling: https://docs.aws.amazon.com/lambda/latest/dg/invocation-async-error-handling.html
- PostgreSQL explicit row locking: https://www.postgresql.org/docs/16/explicit-locking.html
- AWS Lambda S3 triggers: https://docs.aws.amazon.com/lambda/latest/dg/with-s3.html
- Lambda VPC networking: https://docs.aws.amazon.com/lambda/latest/dg/configuration-vpc.html
- Strimzi private Kafka listener concepts: https://strimzi.io/docs/operators/latest/full/deploying
- Spring Boot Actuator health probes: https://docs.spring.io/spring-boot/reference/actuator/endpoints.html
- Kubernetes pod termination / rollout: https://kubernetes.io/docs/concepts/workloads/pods/pod-lifecycle/
- Kafka delivery semantics: https://kafka.apache.org/documentation/#semantics
