# MVP evidence

What was **actually run**, with results. Things that are simulated or not yet verified are labeled as such.

## Phase 1: repo foundation & backend (2026-11-20) — COMPLETE

### Re-verification (2026-11-25)
- No code changes since commit `a057bea`. Re-ran `./mvnw -B verify` on the same WSL2 machine (Docker Engine 29.1.3).
- Result: unit (surefire) **20 run, 0 failures, 0 errors**; integration (failsafe) **42 run, 0 failures, 0 errors**; `BUILD SUCCESS`. Per-class counts match the table below.
- Reviewed against spec §3.1–3.4, §4, §6, §8: no Phase 1 gaps found. The deferred items (pending-upload expiry, revoke endpoint, reconciliation) are unchanged and listed in the README.
- Phase 1 marked complete after the developer approved it on 2026-11-25.

### Environment
- WSL2 Ubuntu 24.04, OpenJDK 21.0.13.1 (Ubuntu build; Temurin 21 is planned for the Phase 5 container images).
- Docker Engine 29.1.3, Compose 2.40.3. Maven 3.9.16 via `./mvnw` (wrapper 3.3.4).
- The wrapper pins `distributionSha256Sum` for `apache-maven-3.9.16-bin.zip`; the same file passed Apache's published SHA-512. This needs `unzip` installed: without it, `mvnw` downloads the `.tar.gz` instead and the checksum can't match. A fresh download into an empty `MAVEN_USER_HOME` passed the checksum check, and `./mvnw clean verify` then passed (20 unit + 42 integration tests).

### Pinned versions (from the effective Spring Boot 3.5.16 BOM unless noted)
| Component | Version |
|---|---|
| Spring Boot | 3.5.16 (final OSS 3.x release; OSS support ended 2026-06-30) |
| Spring Security | 6.5.11 |
| Hibernate ORM | 6.6.53.Final |
| Flyway | 11.7.2 |
| PostgreSQL JDBC | 42.7.11 |
| Testcontainers | 1.21.4 |
| AWS SDK for Java v2 | 2.59.6 (pinned in root POM, not BOM-managed by Boot) |
| PostgreSQL image | `postgres:16.16` |
| LocalStack image | `localstack/localstack:4.14.0` |

### LocalStack 4.14.0 checks (run before writing code)
- Started with **no auth token**. The log shows `LocalStack version: 4.14.0`, `Ready.`, and a warning that the Community image is moving to a unified image.
- Raw `PUT` with `If-None-Match: *`: the first PUT returned 200, the second returned **412 PreconditionFailed**, and the original content was kept.

### `./mvnw verify` (final run)
```
Unit (surefire):        Tests run: 20, Failures: 0, Errors: 0
Integration (failsafe): Tests run: 42, Failures: 0, Errors: 0
BUILD SUCCESS
```
Integration test classes: AuthIT 6, AlbumIT 6, FinalizeIT 7, AlbumLockingIT 3, UploadIT 7, PhotoLifecycleIT 7, PhotoQueryIT 6.
Integration tests use real containers (Postgres 16.16, LocalStack 4.14.0 with `S3_SKIP_SIGNATURE_VALIDATION=0`). Docker access during this session went through `sg docker`, because the session started before the user was added to the `docker` group.

Two failures on the first run were fixed:
1. A test looked up signed header names in the wrong case. The SDK returns them in lower case.
2. A **real bug:** an out-of-range `size` query parameter returned **500**. `@Validated` on the controller routed it through AOP `ConstraintViolationException`. Removing it lets Spring MVC's built-in method validation return a 400 `VALIDATION_FAILED`, and there is now an explicit handler as a safety net.

### What the integration tests prove (against LocalStack, not AWS)
- **Presigned PUT**:
  - The bytes land at `originals/{albumId}/{photoId}/{uploadId}/source`.
  - A second PUT to the same URL gets **412**.
  - A PUT that **omits the signed `If-None-Match`** header gets **403**, because the signature no longer matches.
  - A body **larger than the declared size** gets **403**.
- **Presigned GET**: the owner's original URL downloads byte-identical content.
- **HeadObject verification**:
  - `/complete` on a missing object returns 409 `OBJECT_NOT_UPLOADED` (retryable).
  - An object of the wrong size, planted directly by an admin client, returns 409 `SIZE_MISMATCH`.
  - A late `/complete` on a PROCESSED photo returns PROCESSED; no regression.
- **Authorization**:
  - Another photographer, an ungranted client and a revoked client all get 404.
  - A client calling owner-only endpoints gets 403.
  - Unauthenticated requests and forged or garbage JWTs get 401.
  - Clients never receive `originals/` URLs or the original filename.
  - Clients see photos only when the album is READY and the photo is PROCESSED.
- **Finalize**:
  - An empty album is rejected.
  - A missing original is rejected and the response lists the photo IDs.
  - Success freezes the count, and photos whose `/complete` was skipped but whose object HeadObject verified are counted as UPLOADED.
  - Finalizing a second time returns 409.
- **Locking (deterministic)**: a separate JDBC connection holds `SELECT ... FOR UPDATE` on the album.
  - Upload creation is seen waiting on the lock (`pg_stat_activity.wait_event_type = 'Lock'`). After the holder freezes the album and commits, the upload returns 409 and inserts nothing.
  - Finalize commit also waits on the lock. After the holder inserts a photo and commits, finalize returns 409 `PHOTO_SET_CHANGED` (retryable) and the album stays DRAFT.
- **Locking (race)**: finalize and 4 upload requests race, with a random 0–40 ms stagger on the uploads, 30 iterations per run.
  - Invariant, checked every iteration: if finalize succeeded, no upload succeeded and `expected_photo_count == photo rows`. Otherwise the album is still DRAFT.
  - Outcomes over 4 separate runs: finalize won **13, 14, 13 and 10 of 30**, and the invariant held in all 120 iterations. Without the stagger, finalize won 0 of 15, so the first version of the test never exercised the winning branch.

### Manual smoke test (compose stack + `demo` profile + curl)
`deploy/compose.yaml` was started with a throwaway env file (Postgres on host port 55432, because a host Postgres already uses 5432). LocalStack's `init-s3.sh` hook logged `bucket photo-gallery-local ready (Block Public Access on, CORS origin http://localhost:5173)`. Flyway applied V1, and the demo seeder created 4 users.

| Step | Result |
|---|---|
| login alice/bob/carol | OK |
| create album | 201 |
| request upload | signed headers `content-length: 4096`, `if-none-match: *`, `content-type: image/jpeg` |
| curl PUT direct to S3 | 200 |
| second PUT (overwrite) | 412 |
| PUT without `if-none-match` | 403 |
| `/complete` | UPLOADED |
| bob GET album / carol before grant | 404 / 404 |
| carol after grant | 200 |
| finalize | FINALIZING |
| upload after finalize | `ALBUM_NOT_DRAFT` |
| carol lists photos (not READY) | empty list |
| owner downloads original via presigned GET | 200, bytes identical |
| unauthenticated | 401 |

On SIGTERM, the app shut down cleanly (JPA and Hikari closed).

### Real vs simulated in Phase 1
- **Real:** PostgreSQL and the Flyway migration, row locking, the JWT auth flow, and S3 API calls against LocalStack (presign, PUT, HeadObject, GET, conditional write, SigV4 validation).
- **Simulated:** the `PROCESSED` photo state and the `READY` album state are set with SQL in tests, standing in for the Phase 3 consumer. No Lambda, no Kafka.
- **Not verified:** real AWS S3 behaviour, and Block Public Access / CORS enforcement. The settings are configured in LocalStack but not tested.

## Phase 2: image pipeline (2026-11-25/26) — COMPLETE (approved 2026-11-26, with CMYK rejection added)

### What was built
- `common-events` (new): `PhotoProcessedEvent` (schema v1), `EventIds.stable(photoId, uploadId, eventType)` (name-based UUID), `Topics`. No runtime dependencies, no entities, no logic.
- `image-lambda` (new, plain Java 21, no Spring): `S3ObjectCreatedHandler` → `BatchProcessor` → `PhotoProcessor` → `ImageDecoder` / `ImageRenderer` / `Watermark` → `ObjectStorage` (S3) → `ProcessedEventPublisher`.
- `LoggingProcessedEventPublisher` is a **local placeholder only**. It logs the event with `"transport":"NONE: Phase 2 logging placeholder, not sent to Kafka"`. **No Kafka exists in Phase 2.**
- `scripts/run-image-lambda.sh` + the bundled `events/s3-object-created.template.json` (moved from `scripts/events/` into image-lambda resources in Phase 5): local invocation of the real handler class with a real-format S3 notification.
- `scripts/fixtures/generate_image_fixtures.py`: regenerates the committed fixtures and the watermark PNG (Pillow 11.3.0, dev-time only).
- Shaded jar `image-lambda/target/image-lambda-0.1.0-SNAPSHOT.jar` (≈18.7 MB) is **built, not deployed**.

### Pinned versions added (checked on Maven Central 2026-11-25)
| Component | Version |
|---|---|
| aws-lambda-java-core | 1.4.1 |
| aws-lambda-java-events | 3.16.1 |
| aws-lambda-java-serialization | 1.4.1 (the runtime's S3Event JSON deserializer; used by LocalRunner and tests) |
| Thumbnailator | 0.4.21 |
| maven-shade-plugin | 3.6.2 |
| AWS SDK v2 (`s3` + `url-connection-client`) | 2.59.6 (unchanged) |

### `./mvnw -B clean verify` (2026-11-26, all modules, final run after the CMYK change)
```
common-events    unit 8
gallery-service  unit 20, integration 42   (unchanged from Phase 1)
image-lambda     unit 98, integration 6
Total: 126 unit + 48 integration, 0 failures, 0 errors. BUILD SUCCESS
```
(The first Phase 2 run, before the CMYK change, was 119 unit + 48 integration, all passing.)
`ImageLambdaLocalStackIT` uses LocalStack 4.14.0 with `S3_SKIP_SIGNATURE_VALIDATION=0` and the production `S3Client` factory.

### What the tests prove
- **EXIF orientation with real JPEG fixtures.** The 8 fixtures `orientation-{1..8}.jpg` were written by Pillow with a real EXIF Orientation tag (big-endian TIFF). The expected upright size and corner position come from Pillow's `ImageOps.exif_transpose`, an independent implementation; they are not hand-written.
  - All 8 orientations match.
  - A separate test proves **plain `ImageIO.read` does NOT apply orientation**: `orientation-6.jpg` still decodes as 120×80 with the block top-left.
  - The little-endian EXIF parser path and truncated or lying segments are covered with bytes built in the tests. Malformed EXIF falls back to orientation 1 and never rejects the photo.
- **Limits before full decode.**
  - A 45-byte PNG declaring 100,000×100,000 pixels is rejected as `DIMENSIONS_TOO_LARGE` from IHDR alone, in under 2 s, with no out-of-memory error.
  - 9,000×9,000 is rejected as `PIXEL_LIMIT_EXCEEDED` (default 40 MP).
  - Object size is checked by HeadObject **and** again while reading, so a body larger than HeadObject claimed is still caught.
- **Format from bytes, not the declared type.** GIF, text and empty bodies give `UNSUPPORTED_FORMAT`. A PNG uploaded as `image/jpeg` is processed. Truncated JPEG and PNG files give `DECODE_FAILED`; ImageIO's "premature end" warnings are treated as corruption.
- **Outputs.**
  - Sizes: 400 and 2048 longest side, aspect ratio kept, never upscaled.
  - Both outputs carry the watermark (the pixel difference is measured in the watermark band and absent in the corners).
  - No EXIF/APP1 segment in the outputs, so GPS and camera data are stripped.
  - `Content-Type: image/jpeg`; written only under `processed/`; the original's ETag is unchanged.
- **Ordering.** The operation log is exactly `head → get → put preview → put watermarked → publish`. If either write fails, nothing is published.
- **Duplicates and retries.**
  - A duplicate event rewrites the same two keys (object count unchanged) and republishes the same `eventId`.
  - If the publish fails, the handler throws; the retry republishes the same `eventId`.
- **Batches with partial failure** (unit test with fakes, and IT against LocalStack with fault injection around the real S3 storage):
  - Setup: 3 records, with a transient failure injected on record 2's second write.
  - Attempt 1: records 1 and 3 are fully processed and published. Record 2 has only its preview and **no event**. The handler throws `RetryableBatchFailureException`; its message lists only record 2's key, for diagnosis. That list does **not** limit the retry: an S3 → Lambda asynchronous invocation is retried as a **whole event**, and there is no per-record partial retry (`ReportBatchItemFailures` exists only for SQS/Kinesis/DynamoDB event source mappings).
  - Attempt 2 (retry of the whole event): all 3 records are processed again. Records 1 and 3 rewrite the same keys and republish identical `eventId`s; record 2 completes. 6 processed objects in total.
- **Permanent rejections** never throw. A mixed batch is retried as a whole because of its transient record; on that retry the permanently rejected record is evaluated again and rejected again (one more log line). Each rejection writes one structured JSON line with `photoId`, `uploadId`, `albumId`, `reason`, `detail`, `key`, `retryable:false` and `albumImpact`.

### Manual smoke test (2026-11-26)
Run against an isolated compose project (`-p pgp-smoke`, Postgres on 55432) with gallery-service under the `demo` profile. Afterwards it was torn down with `down -v`.

| Step | Result |
|---|---|
| alice login, create album | 200, 201 |
| request upload ×2 (3000×2000 JPEG with EXIF orientation 6; 20-byte text file named `fake.jpg`) | 201; signed headers `content-length`, `content-type`, `if-none-match` |
| presigned PUT ×2 → LocalStack | 200, 200 |
| `/complete` ×2 | both `UPLOADED` (HeadObject can't see the content; expected) |
| `run-image-lambda.sh <real key>` | `photo.processed`: stored 3000x2000, `exifOrientation:6`, preview **267x400**, watermarked **1365x2048**; exit 0 |
| same key again (duplicate) | same `eventId` `638d5ba2-…` |
| `run-image-lambda.sh <fake key>` | `photo.rejected` `UNSUPPORTED_FORMAT` with photoId/uploadId; exit 0; no processed objects |
| `run-image-lambda.sh processed/…` | `NOT_AN_ORIGINALS_KEY`, no S3 calls |
| bucket listing | 2 originals + exactly 2 processed objects |
| downloaded `watermarked.jpg` (viewed) | upright portrait, red marker moved from stored top-left to top-right, centred watermark |
| DB `photos` | both still `UPLOADED`: nothing updates the DB until Phase 3 |

### CMYK JPEGs: observed behaviour and the decision
- **Observed:** the plan assumed ImageIO would fail on CMYK, but on JDK 21 it **decodes** the real Adobe CMYK fixture (a 4-band raster, no warnings). Converting to RGB gave (255,128,128) where Pillow gives (255,55,55), so the colours are approximate.
- **Decision (developer, 2026-11-26):** reject explicitly rather than show approximate colours.
  - `JpegHeader` reads the component count from the JPEG frame header (SOF) **before decoding**. Four components means CMYK or Adobe YCCK, which is rejected as **`UNSUPPORTED_COLOR_SPACE`**.
  - Tests:
    - the CMYK fixture is rejected
    - a separate test documents that plain ImageIO *would* decode it (so the rejection is a deliberate choice)
    - greyscale (1-component) and RGB JPEGs are still accepted
    - the processor writes a `photo.rejected` log line with `photoId`, `uploadId` and `UNSUPPORTED_COLOR_SPACE`
  - YCCK has no separate fixture. It is covered by the same 4-component rule, not tested on its own.

### Real vs simulated in Phase 2
- **Real:** image decoding, orientation, resizing, watermarking and encoding; S3 HeadObject, GetObject and PutObject against LocalStack; the event JSON format parsed by the Lambda runtime's serializer library; a presigned upload through the real gallery-service.
- **Local stand-ins:** `LocalRunner` invokes the handler in a plain JVM. Lambda's retry is simulated by invoking the handler again with the same event. The publisher is a logging placeholder (and a recording double in tests).
- **Not verified:** the AWS Lambda runtime, the S3 → Lambda trigger, the async retry count and on-failure destination, Lambda memory and timeout sizing, cold-start time, and real AWS S3. All of these belong to Phase 7-lite.

### Known gaps carried forward
- **To evaluate in Phase 3 (no architecture change without approval):** whether to add a `photo.rejected` event and a visible `FAILED` photo state, so an owner can see and fix a rejected photo instead of the album silently staying FINALIZING.
- **Rejected photos have no visible state.** A permanently rejected photo produces no event, so a finalized album that contains it **stays FINALIZING** until a recovery path exists: a FAILED state or `photo.rejected` event (Phase 3 or later), or reconciliation (deferred). The owner sees it only in logs today.
- **Persistent transient failures:** after Lambda's retries are exhausted, the **whole invocation event** (every record in it, including records that already succeeded) goes to the on-failure destination (Phase 7-lite). The photo can then have S3 outputs but no event. That gap belongs to reconciliation (deferred).
- **Memory: ESTIMATE ONLY, NOT MEASURED.** The estimated peak is about 7 bytes per pixel (3-byte JPEG raster plus one 4-byte RGB copy), so **about 280 MB for a 40 MP image**, plus the resized copies and JVM overhead. That figure is arithmetic, not a measurement. Before setting the Lambda's memory in Phase 7-lite, measure real peak heap and RSS for the largest allowed image locally, and the function's `Max Memory Used` in the Lambda REPORT log on AWS.
- **Output bytes:** keys and event IDs are deterministic. Output bytes were identical within one JVM in tests; that is not claimed across JDK versions.

## Phase 3: Kafka business events (2026-12-06) — COMPLETE

### What was built
- **Compose:** `apache/kafka:3.9.2` in KRaft mode (one combined broker+controller, **no replication**), listeners
  `EXTERNAL` (host, `localhost:${KAFKA_HOST_PORT}`) / `INTERNAL` (`kafka:29092`, other containers) / `CONTROLLER`,
  `auto.create.topics.enable=false`, and a one-shot `kafka-init` that creates `photo.processed`, `photo.rejected`,
  `album.ready` and their `.DLT` topics (3 partitions, RF 1). Postgres first-start hook creates a separate
  `notifications` database and role for notification-worker.
- **common-events:** `PhotoRejectedEvent`, `AlbumReadyEvent` (v1), `EventIds.forAlbum`, DLT naming.
- **image-lambda:** `KafkaProcessedEventPublisher` (key `albumId`, `acks=all`, idempotent producer, bounded
  `delivery.timeout.ms`; each publish blocks for the broker ack and throws otherwise). Permanent rejections of an
  identifiable upload now publish `photo.rejected`; a failed publish is transient (Lambda retries). The Phase 2
  logging placeholder was removed.
- **gallery-service:**
  - Flyway `V2`: `FAILED` photo state (+ `failure_reason`, `failed_at`), `processed_events` (dedupe),
    `outbox_events` (unique `(album_id, event_type)`, relay lease columns).
  - `PhotoStatus` is now an explicit transition table (the ordinal comparison would have allowed `PROCESSED -> FAILED`).
  - `PhotoEventService`: one transaction per event, in spec order: album `FOR UPDATE` → validate photo/upload
    identity (unknown/deleted/older upload → discard + ack) → `INSERT … ON CONFLICT DO NOTHING` dedupe → transition
    → READY decision + outbox insert. Contradicting keys / bad version / malformed JSON → `InvalidEventException`.
  - `AlbumReadiness`: the single READY rule, used by both finalize and the consumer (both arrival orders).
  - PROCESSED vs FAILED: mutually exclusive terminals; **"first wins" = first transition that commits under the album
    lock**, not the first event produced (two topics, no cross-topic ordering). Conflicts are logged with
    eventId/albumId/photoId/uploadId/current/attempted status/topic/partition/offset.
  - Finalize returns 409 `PHOTOS_FAILED` while a FAILED photo exists; `DELETE /api/photos/{id}` also accepts FAILED
    photos (DRAFT albums only). Owner-only `processedPhotoCount` / `failedPhotoCount` / `failureReason` in responses.
  - Kafka error handling: `DefaultErrorHandler` + `DeadLetterPublishingRecoverer` → `<topic>.DLT` (same partition).
    Retryable errors: bounded exponential backoff (prod 1s→8s, 4 retries). `InvalidEventException`: no retries.
    `failIfSendResultIsError` + bounded wait: **the offset is committed as recovered only after the DLT ack**; a
    failed DLT send re-seeks the record. Ack mode `record`: offset committed after the listener returned, i.e. after
    the DB commit.
  - `OutboxRelay`: lease-claim (`FOR UPDATE SKIP LOCKED`, short autocommit statement) → send with **no DB lock or
    transaction held** → `published_at` only after the broker ack. Failed sends keep the row; the lease expiry is the
    retry delay. At-least-once.
- **notification-worker** (new Spring Boot module, own database + Flyway): consumes `album.ready` (group
  `notification-album-ready`), dedupes on `(album_id, notification_type)` with `ON CONFLICT DO NOTHING`, commits,
  then logs `NOTIFICATION delivered …`. Same retry/DLT policy (`album.ready.DLT`).
- `scripts/replay-dlt.sh`: manual DLT → original-topic replay that keeps keys (one-time per replay group).

### `./mvnw -B clean verify` (2026-12-06, all modules)
```
common-events        unit 12
gallery-service      unit 22, integration 62
image-lambda         unit 100, integration 8
notification-worker  integration 2
Total: 134 unit + 72 integration, 0 failures, 0 errors, 0 skipped. BUILD SUCCESS
```
In that run `PhotoEventServiceIT` reported 605 s. Cause: the WSL2 VM was suspended for ~10 minutes (`systemd-resolved`
logged "Clock change detected" at the exact second logging resumed; every Kafka consumer simultaneously reported a
session timeout). Re-run of the class alone: 11/11 passed in 20.3 s.

New integration tests (real Postgres 16.16 + real `apache/kafka:3.9.2` with auto-create off, LocalStack):
- `PhotoEventServiceIT` (11): apply/duplicate/discard (unknown album, deleted photo, older uploadId), contradicting
  keys rolled back, processing-before-finalize and finalize-before-processing, FAILED in DRAFT (409 → delete →
  READY), FAILED after finalize (stays FINALIZING, owner counts, client sees nothing), first-committed-wins in both
  orders, late `/complete`, and a **concurrent finalize vs last event race** (20 iterations; READY and exactly one
  outbox row every iteration; finalize decided READY in 4, 10 and 6 of 20 iterations in three runs, so both branches ran).
- `KafkaPipelineIT` (7): events through Kafka → READY → `album.ready` on the topic (key = albumId) and
  `published_at` set; 4 duplicate deliveries → 1 dedupe row; `photo.rejected` → FAILED; malformed JSON → DLT with
  `kafka_dlt-*` headers and the next record on the same partition still processed; schema v2 and a
  bad `photo.rejected` → DLT; **real DB fault injection** (a trigger raising SQLSTATE 40001, attempt counter in a
  sequence because `nextval` survives rollback): 2 failures then success → applied, no DLT; persistent failure →
  exactly 3 attempts (1 + 2 test retries) → DLT, offset committed, nothing half-applied.
- `DeadLetterFailureIT` (1): the DLT topic is deleted (auto-create off), a poison record is sent with a valid record
  behind it on the same partition. For 8 s the committed offset stays ≤ the poison offset and the valid record is
  not processed (5 failed DLT attempts in the log, every ~2 s). After the DLT is recreated: the poison is
  dead-lettered **exactly once**, the valid record is processed, the offset moves past both.
- `OutboxRelayIT` (1): a row for a missing topic stays unpublished with `last_error`, then publishes once the topic exists.
- `KafkaProcessedEventPublisherIT` (2): both event types land on their topics keyed by albumId; an unreachable broker
  throws `EventPublishException` within the timeout instead of reporting success.
- `NotificationWorkerIT` (2): 3 copies of one `album.ready` → 1 row, 1 `NOTIFICATION delivered` line, group id is
  `notification-album-ready`; malformed record → `album.ready.DLT`.

### End-to-end smoke test on the compose stack (2026-12-06)
Isolated project `pgp-smoke` (Postgres on 55432, Kafka on 19092 because the host already uses 5432/9092), jars run
on the host (gallery-service `demo` profile on 8081, notification-worker on 8082), `scripts/demo.sh` with
`API=http://localhost:8081`. **DEMO PASSED** — every step:
login ×3; create album; grant; 401 unauthenticated / 401 garbage JWT / 404 other photographer / 403 client upload;
presigned PUT 200, overwrite 412; fake JPEG uploaded; `/complete` 200; local handler invocation published
`photo.processed` (good) and `photo.rejected UNSUPPORTED_FORMAT` (fake) to Kafka; consumer → PROCESSED and FAILED
(`failureReason=UNSUPPORTED_FORMAT`); client sees 0 photos; finalize 409 `PHOTOS_FAILED`; delete FAILED 204;
finalize 200 with status READY (all photos already processed); upload into finalized album 409; notification-worker
logged `NOTIFICATION delivered … albumId=<album>`; client lists 1 photo without `originalUrl`, downloads
`watermarked.jpg` (JPEG); other photographer 404.

DB afterwards: `processed_events` 1× processed + 1× rejected; one `album.ready` outbox row, published, `attempts=1`;
one `notification_deliveries` row; consumer lag 0 on every partition.

**Bug found by this check and fixed:** notification-worker's consumer group was `album-ready` (Spring Kafka uses the
listener `id` as the group id unless `groupId` is set). Fixed, and `NotificationWorkerIT` now asserts the group name.

**DLT replay verified:** an already-applied `photo.processed` record was copied into `photo.processed.DLT` and
`scripts/replay-dlt.sh photo.processed` replayed it: same key → same partition, gallery-service logged
`photo event duplicate` (no state change); a second replay found nothing new.

### Real vs simulated in Phase 3
- **Real:** Kafka broker (KRaft) in compose and Testcontainers, producer acks, consumer groups/offsets, DLT topics,
  Postgres row locks/dedupe/outbox, notification dedupe.
- **Local stand-in:** image processing still runs as a plain-JVM invocation of the Lambda handler
  (`run-image-lambda.sh`), now publishing to real Kafka.
- **Not verified:** multi-broker durability (single broker, RF 1), Lambda → Kafka networking on AWS (Phase 7-lite).

### Known gaps carried forward
- A FINALIZING album with a FAILED photo has no recovery path (documented; owner sees `failedPhotoCount`).
- Retries are blocking per partition; a DB outage longer than the retry budget (~15 s) dead-letters valid events,
  which then need `replay-dlt.sh` after the cause is fixed. No DLT monitoring/alerting yet.
- Notification order is "dedupe-commit, then log": a crash between the two loses one notification (never duplicates).
- Outbox relay is at-least-once (lease expiry or crash after the ack re-sends the same eventId).
- Reconciliation (S3 objects without events, exhausted Lambda retries) is still deferred.

## Phase 4: gateway and end-to-end demo (2026-12-06) — COMPLETE

### What was built
- **`gateway`** (Spring Cloud Gateway 4.3.x via the Spring Cloud **2025.0.3** BOM, the Boot 3.5.x train; reactive
  `spring-cloud-starter-gateway-server-webflux`):
  - routes `/api/**` to gallery-service (`GALLERY_SERVICE_URL`); anything else is 404 and never reaches upstream;
  - `X-Request-Id` on every request (a well-formed caller id is kept, otherwise a UUID), forwarded and returned;
  - connect timeout 2 s, response timeout 30 s (→ 504); connection refused → **503** problem JSON (was the default
    500 before a filter was added);
  - coarse login rate limit: in-memory token bucket per TCP peer IP (default 10/min, per instance);
    `X-Forwarded-For` is not trusted;
  - its own actuator readiness/liveness, independent of upstream health (no cascading failure).
  - **No JWT validation in the gateway** on purpose: gallery-service authenticates and authorizes every request,
    so a misrouted or direct call is still checked. The gateway is not a trust boundary in this design.
- **`scripts/demo.sh`**: the full journey with 30+ assertions (see the Phase 3 smoke list), exits non-zero on the
  first failed expectation. `PROCESS_CMD` and `NOTIFY_LOGS_CMD` make it work for host JVMs and for kind.

### Tests
`./mvnw -B clean verify` (2026-12-06): **134 unit + 80 integration, 0 failures, 0 errors, 0 skipped**, BUILD SUCCESS.
New: `GatewayIT` (7) against a recording JDK HttpServer upstream: method/path/query/body/`Authorization` pass
through unchanged; request id generated, kept or replaced; upstream 403/404 pass through; non-`/api` path → 404
with no upstream call; login limit 3 → 200 ×3 then 429 ×2, `X-Forwarded-For` does not bypass it, other routes
unaffected; slow upstream → 504; health endpoints. `UpstreamDownIT` (1): refused connection → 503
`UPSTREAM_UNAVAILABLE`, gateway readiness still 200.

### End-to-end through the gateway (2026-12-06)
Same compose stack as Phase 3 (`pgp-smoke`), gateway on 8080 → gallery-service on 8081, notification-worker on
8082: `API=http://localhost:8080 scripts/demo.sh` → **DEMO PASSED** (every step from the Phase 3 list, now through
the gateway). Manual checks: a 401 response through the gateway carries `X-Request-Id`; with gallery-service stopped
the gateway returned 500 in 35 ms, which led to the 503 filter above (re-verified by `UpstreamDownIT`).

### Real vs simulated
- **Real:** gateway routing over HTTP, every service as a separate JVM, Kafka/Postgres/LocalStack in compose.
- **Local stand-in:** image processing invoked by `run-image-lambda.sh` (plain JVM), not an S3-triggered Lambda.
- **Limitations:** the rate limit is per gateway instance and in memory; no TLS on the local gateway.

## Phase 5: containers and local Kubernetes (kind) (2026-12-06) — COMPLETE

### What was built
- **Images** (`deploy/docker/`): one Dockerfile for the three Spring Boot services (`--build-arg MODULE=…`), built
  from the jar Maven already tested (no rebuild inside Docker). Spring Boot `jarmode=tools extract --layers` gives
  cached dependency layers. Base `eclipse-temurin:21.0.13.1_2-jre-noble` (pinned), non-root uid 10001,
  exec-form `ENTRYPOINT` (java is PID 1 and receives SIGTERM), `-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError`.
  A separate `image-lambda.Dockerfile` runs the shaded jar through `LocalRunner` (a **local runner image, not an
  AWS Lambda container image**). `.dockerignore` whitelists only the four jars (so `.env` can never enter a build
  context). `scripts/build-images.sh [tag]` tags images with the git short SHA (`-dirty` for uncommitted trees).
  Sizes: gallery-service 594 MB, notification-worker 504 MB, gateway 487 MB, image-lambda 485 MB (JRE ~ 270 MB).
- **`LocalRunner --key <originalKey> [--bucket b]`**: builds the S3 notification from a template bundled in the jar
  (moved from `scripts/events/` to `image-lambda/src/main/resources/events/`), so a container needs no extra files.
  `LocalRunnerTest` (4 unit tests) covers the template, bucket override and key validation.
- **Kustomize manifests** (`deploy/k8s/`): `base/` = gallery-service ×2, gateway ×2, notification-worker ×1;
  `kind/infra/` = Postgres StatefulSet (PVC), single-broker KRaft Kafka StatefulSet (PVC) + topic Job, LocalStack;
  `kind/apps/` = kind overlay with the `app-config` ConfigMap (hash-suffixed, so a config change rolls the pods).
  - RollingUpdate `maxUnavailable: 0, maxSurge: 1`; PodDisruptionBudgets `minAvailable: 1`.
  - startup / readiness / liveness probes on Spring's `/actuator/health/{liveness,readiness}`; liveness does not
    check the DB (a DB outage must not restart every pod).
  - `preStop: sleep 5s` + Spring graceful shutdown + `terminationGracePeriodSeconds: 45` (measured below).
  - memory requests/limits, no CPU limits; `runAsNonRoot`, `readOnlyRootFilesystem` (+ `/tmp` emptyDir),
    all capabilities dropped, `seccompProfile: RuntimeDefault`, `enableServiceLinks: false` (otherwise the Service
    named `kafka` injects `KAFKA_PORT=tcp://…`, which the Kafka image would treat as broker config).
  - Secrets: `scripts/kind-up.sh` generates random values once into `deploy/k8s/kind/.generated/secrets.env`
    (git-ignored, mode 600) and creates the Secret `app-secrets`; values are never printed. Each Pod gets only the
    keys it needs (notification-worker cannot read the gallery DB password).
  - Networking: Kafka advertises `kafka:9092` (Service DNS); apps use `postgres`, `localstack`, `gallery-service`
    Service names. Only the gateway (NodePort 30080 → host 127.0.0.1:8080) and LocalStack (30566 → 127.0.0.1:4566,
    for presigned URLs, which are signed for `localhost:4566`) are reachable from the host. Kafka is not exposed.
- **Scripts:** `kind-up.sh [--build] [tag]`, `kind-down.sh`, `kind-process.sh <key>` (image-lambda as a one-off
  Kubernetes Job inside the cluster), `kind-demo.sh` (runs `demo.sh` against kind), `rollout-test.sh`.

### Environment
WSL2 (kernel 6.18), 16 vCPU, 7.4 GiB RAM, Docker 29.1.3 (legacy builder), kind v0.33.0 (node: Kubernetes
v1.37.0), kubectl v1.37.3. Single-node cluster: `replicas: 2` demonstrates rolling updates and readiness gating,
not node-failure tolerance.

### Results
- `scripts/kind-up.sh --build`: cluster create + image build/load + deploy in **2 min 49 s**; every pod Ready.
- `scripts/kind-demo.sh` → **DEMO PASSED** (all steps, 16 s), including image processing as an in-cluster Job,
  Kafka consumer updates, outbox → `album.ready` → notification-worker log, presigned GET of the watermarked image.
- After stopping and restarting the kind node container (`docker stop/start`): pods restarted, Postgres/Kafka data
  survived on their PVCs, and `kind-demo.sh` passed again. LocalStack's objects did not survive (in-memory).
- Graceful shutdown observed in a terminating gallery-service pod's log: Kafka consumers sent LeaveGroup → Tomcat
  "Commencing graceful shutdown … complete" → Hikari pool closed.
- Measured working set under load (`crictl stats`): gallery-service ~460 MiB each, gateway ~240 MiB,
  notification-worker ~230 MiB, Kafka ~360 MiB, LocalStack ~170 MiB, Postgres ~115 MiB, kube-apiserver ~320 MiB;
  kind node total 3.6 GiB. gallery-service's memory request was raised from 384 Mi to 512 Mi after this.

### Measured rollout test (`scripts/rollout-test.sh`, 2026-12-06)
Closed-loop load from the host through the gateway: 4 threads alternating `GET /api/albums/{id}` and
`POST …/photos/uploads` (DB insert + presign), each request on a new TCP connection (gateway → gallery-service uses
pooled keep-alive connections). 10 s steady state, `kubectl rollout restart`, wait for `rollout status`, 10 s more.
"Without preStop" removes the hook first and measures the restart of pods that have none.

| Restarted deployment | preStop | Requests | Failed | p50 / p95 / p99 / max | Rollout took |
|---|---|---|---|---|---|
| gallery-service | sleep 5s | 18,480 | **0** | 11 / 19 / 27 / 1036 ms | 37.6 s |
| gallery-service | none | 16,852 | **3** (500 ×2, 503 ×1) | 11 / 19 / 26 / 2010 ms | 32.3 s |
| gateway | sleep 5s | 15,292 | **0** | 10 / 16 / 21 / 830 ms | 21.8 s |
| gateway | none | 18,530 | **278** (connection reset / broken pipe) | 8 / 13 / 18 / 815 ms | 22.4 s |

Why the failures without preStop (from the logs): when a pod gets SIGTERM it stops accepting connections at once,
but removing it from the Service endpoints (kube-proxy rules, the gateway's connection pool) happens
asynchronously. gallery-service: the gateway reused pooled keep-alive connections that the stopping Tomcat had
closed (`PrematureCloseException: Connection prematurely closed BEFORE response` → 500) and one new connection hit
the 2 s connect timeout (→ 503). gateway: new host connections were still routed by kube-proxy to the stopping pod
for ~11 s (connection reset). With a 5 s preStop sleep the pod keeps serving until routing has converged.

What this does **not** show: zero loss in general. It is one run per row on one laptop, a single node, 4 client
threads (~320–440 req/s), no node failure, no retries in the client or gateway. A longer or busier upstream would
need a longer sleep or retries for idempotent requests.

### `./mvnw -B clean verify` (2026-12-06, all modules)
**138 unit + 80 integration tests, 0 failures, 0 errors, 0 skipped**, BUILD SUCCESS, 13 min 42 s (kind node paused
during the run to leave memory for Testcontainers).

### Real vs simulated in Phase 5
- **Real:** container images, a real Kubernetes API/scheduler/kube-proxy (kind), probes, rolling updates, PDBs,
  Secrets/ConfigMaps, StatefulSets with PVCs, in-cluster Service DNS, Kafka and Postgres in the cluster.
- **Local stand-ins:** kind instead of EKS; LocalStack instead of S3; image processing as a Kubernetes Job started by
  a script instead of an S3-triggered Lambda.
- **Demo-grade data tier:** one Postgres, one Kafka broker (RF 1), in-memory LocalStack. No backups.

### Rollback (kind)
`kubectl -n photo-gallery rollout undo deployment/<name>` returns to the previous ReplicaSet; or redeploy an older
image tag with `scripts/kind-up.sh <tag>` (images are tagged by git SHA, never `latest`). Flyway migrations are
forward-only, so a rollback across a schema change needs a backward-compatible migration (expand/contract).

## Phase 6 (MVP portion): CI (2026-12-06/07) — COMPLETE, VERIFIED ON GITHUB ACTIONS

### What was built
`.github/workflows/ci.yml`, one job on `ubuntu-24.04` (push to main/master, pull requests, manual):
1. `./mvnw -B -ntp verify`: the required gate (Testcontainers needs Docker, which GitHub-hosted Ubuntu runners have);
2. on failure, upload surefire/failsafe reports (7 days);
3. `scripts/build-images.sh <first 12 chars of the commit SHA>`: the four images, **not pushed**;
4. `kubectl kustomize` render of `deploy/k8s/kind/{infra,apps}` (catches broken manifests).

Hardening: `permissions: contents: read`, `persist-credentials: false`, no secrets, no registry or cloud access,
third-party actions pinned to commit SHAs (looked up with `git ls-remote` on 2026-12-06: checkout v7.0.1,
setup-java v6.3.0, upload-artifact v7.0.2), concurrency group cancels superseded runs.

### What was verified, and what was not
- YAML parses (SnakeYAML).
- The workflow's commands were run locally **from a clean `git clone` of commit d9332ee** (renamed `30f8fbe` by the later attribution-only history rewrite; same tree) (so nothing untracked or
  git-ignored could help): `./mvnw -B -ntp verify` → 138 unit + 80 IT, BUILD SUCCESS (1 min 59 s; the earlier
  13 min 42 s run in the working tree was the same suite, wall time on this WSL2 machine varies a lot);
  `build-images.sh d9332eedfb25` → 4 images; kustomize render OK.
- actionlint 1.7.12: no findings; every input used exists in the pinned actions' `action.yml`.
- **GitHub Actions run** (https://github.com/yumocheng970/photo-gallery-platform/actions/runs/47725159315), triggered by the first push of `main` (commit `371ce72`) to the private repository,
  2026-12-07 00:51–00:55 UTC, job `verify-and-build` on ubuntu-24.04: **conclusion success**.
  - `mvn verify (required gate)`: **138 unit + 80 integration tests, 0 failures, 0 errors, 0 skipped**, BUILD SUCCESS,
    3 min 40 s (per module: common-events 12, gallery-service 22 unit + 62 IT, image-lambda 104 unit + 8 IT,
    notification-worker 2 IT, gateway 8 IT). Integration tests ran against real PostgreSQL, Kafka and LocalStack
    containers started by Testcontainers on the runner.
  - `Build container images (not pushed)`: **4 images built**, `photo-gallery/{gallery-service,gateway,notification-worker,image-lambda}:371ce7281e3e`.
  - `Render Kubernetes manifests`: **kustomize render OK** for `deploy/k8s/kind/infra` and `deploy/k8s/kind/apps`.
  - `Upload test reports`: skipped (runs only on failure).
- Deferred (outside the MVP): pushing versioned images to a registry, a gated deployment workflow, GitHub OIDC.

## Phase 7 preparation (local and offline only) (2026-12-06) — NO AWS RESOURCES, NO AWS ACCOUNT ACCESS

> Later: the AWS run happened on 2026-12-07; see [`aws-evidence.md`](aws-evidence.md). This section records the
> offline preparation as it was.

Details, resource list, costs and gates: [`docs/aws-phase7-plan.md`](aws-phase7-plan.md). Everything below ran on
this laptop or in the kind cluster. The `aws` and `eksctl` CLIs are not even installed here.

### Code fixes for real AWS
- `gallery-service` gains `software.amazon.awssdk:sts`: without it, the default credentials chain cannot use IRSA web
  identity tokens. `IrsaCredentialsTest` resolves session credentials from a fake local STS and checks the presigned
  URL carries `X-Amz-Security-Token`; with `sts` removed the test fails.
- `S3ObjectStore.head`: 403 (real S3 for a missing key without `s3:ListBucket`, or a policy error) is now an explicit
  `ObjectStoreAccessDeniedException` instead of an opaque 500; 404 still means "not uploaded". `S3ObjectStoreHeadTest`.
- `image-lambda`: optional Kafka TLS + SCRAM (`KafkaSecurity`, env-driven, PEM truststore, SASL_PLAINTEXT refused,
  hostname verification kept, password masked). `KafkaSecurityTest` (5 tests).
- `spring.kafka.listener.auth-exception-retry-interval: 10s` in gallery-service and notification-worker, asserted by
  `KafkaPipelineIT` and `NotificationWorkerIT` (finding from the rehearsal, below).

### Strimzi rehearsal on kind (free)
Strimzi 1.3.1 operator (release YAML pinned by sha256), Kafka 4.3.2 KRaft, 1 combined node, ephemeral storage,
SCRAM-SHA-512 on both listeners, simple ACLs, TLS on the NodePort listener (`scripts/kind-strimzi-up.sh`, reversible
with `scripts/kind-strimzi-down.sh`; the plain Kafka StatefulSet is scaled to 0 with its PVC kept).
- **First attempt failed:** the image-lambda Job got `SSL handshake failed` connecting to `<node IP>:32100`.
  `openssl s_client … | openssl x509 -ext subjectAltName` showed only in-cluster DNS names. After adding
  `bootstrap.alternativeNames` + `brokers[0].advertisedHost` (node IPs), both ports presented `IP Address:172.19.0.2`
  and the Job published over SASL_SSL with hostname verification on.
- **Second finding:** after a broker restart, consumers logged `TOPIC_AUTHORIZATION_FAILED` and then
  "Fatal consumer exception; stopping container" (no `authExceptionRetryInterval`), and the pods stayed Ready
  while consuming nothing. Cause: ephemeral KRaft metadata (SCRAM credentials and ACLs) is lost on restart until the
  User Operator re-creates it. Fix: the retry interval above. Re-test: broker pod deleted → Ready after 28 s;
  gallery-service pods logged 82 and 68 auth exceptions, 0 "stopping container", 0 restarts; `scripts/kind-demo.sh`
  passed 208 s after the delete.
- Lesson recorded: rebuilding images under the same tag produced no rollout (old code kept running), so the
  rehearsal used a new tag (`b9300cd-p7a`). An old pod showing `Error` during a rollout was exit code 143
  (SIGTERM, graceful), which is normal.
- Final runs after all changes (2026-12-06): `scripts/kind-demo.sh` → **DEMO PASSED** (image-lambda via SASL_SSL
  NodePort). `scripts/rollout-test.sh gallery-service` (default kind parameters, Strimzi mode, 4 threads):
  **0 failed of 9,215 requests**, p50 27 ms, p99 147 ms, but **max 60.3 s**. 4 requests (all threads) stalled
  together at the same moment while the Strimzi operator failed a liveness probe, and the host showed 835 MiB of
  swap in use and CPU pressure (some avg60 14.6). Attributed to laptop resource pressure (single-node kind + Strimzi
  on 7.4 GiB / WSL2); **not proven**. The Phase 5 numbers (plain Kafka) stand as measured then.
- Working-set memory measured from the containers' cgroups on kind: Kafka broker 734 MiB, topic operator 167,
  user operator 176, cluster operator 243, gallery-service 422/478, gateway 294/305, notification-worker 272,
  Postgres 91 MiB. These feed the EKS capacity table.

### EKS / AWS configuration (validated offline only)
- `deploy/k8s/eks/` overlay + `deploy/aws/` templates + `scripts/aws/00…99`, dry-run by default (`CONFIRM_AWS=yes`
  required to run anything; dry-run never contacts AWS and needs no credentials).
- `scripts/aws/dry-run-all.sh`: all 11 steps run to completion, printing commands. `bash -n` and shellcheck
  (koalaman/shellcheck:stable, `-S warning`) are clean for every new or changed script. Shellcheck also found a
  real race in `demo.sh`: `grep -q` under `pipefail` can SIGPIPE its producer. Fixed with `grep -c`.
- Rendered EKS manifests: `kubectl apply --dry-run=server` against the kind API server (Strimzi CRDs installed)
  accepted all objects; nothing was persisted.
- Rendered eksctl ClusterConfig validated against eksctl 0.225.0's JSON schema (`eksctl utils schema`, run in a
  container with `--network none`): 0 errors; a deliberate typo is detected. `eksctl create cluster --dry-run` could
  not be used offline (it calls STS first) and was not run with credentials.

### Real vs not verified
- Real (local): Strimzi on kind, SASL_SSL/SCRAM/ACL client path, hostname verification with IP SANs, auth-retry
  behaviour after a broker restart, IRSA credential resolution against a *fake* STS.
- Not verified until the approved AWS run: real STS/IRSA, real S3 events, Lambda in a VPC, the gateway endpoint,
  security groups, ECR pulls, EKS capacity, eksctl's CloudFormation, costs.

### `./mvnw -B clean verify` (2026-12-06, all Phase 7 prep changes, kind cluster running alongside)
BUILD SUCCESS in 2 min 30 s: **148 unit + 82 integration tests, 0 failures, 0 errors, 0 skipped** (common-events 12;
gallery-service 27 unit + 63 IT; image-lambda 109 unit + 8 IT; notification-worker 3 IT; gateway 8 IT). The +10 unit
tests are `IrsaCredentialsTest` (1), `S3ObjectStoreHeadTest` (4) and `KafkaSecurityTest` (5); the +2 ITs are the
auth-retry assertions. The GitHub Actions numbers above (138 + 80) are for commit `b9300cd`, before these changes.
