# Photo Gallery Delivery Platform

A portfolio backend project. Photographers upload photos to private albums. Clients they invite see the finished gallery, and only as watermarked images.

> **Status: Phases 1–5 are complete** (backend, image pipeline, Kafka events + outbox + notification worker, Spring Cloud Gateway + scripted end-to-end demo, Docker images + local Kubernetes on kind with a measured rollout test), verified locally. Nothing runs on AWS: the stack is **local Kubernetes / AWS-compatible integration** (LocalStack S3, Lambda handler run locally), not EKS. The target design is described in [`CLAUDE.md`](CLAUDE.md) and [`docs/spec.md`](docs/spec.md); evidence is in [`docs/mvp-evidence.md`](docs/mvp-evidence.md).

## What works today

- Demo login with JWTs. Two roles: `PHOTOGRAPHER` (owns albums) and `CLIENT` (sees only albums they were granted).
- Albums: create, read, grant a client access, and finalize (`DRAFT → FINALIZING`).
- Uploads go **straight from the client to S3** through a short-lived presigned PUT. The bytes never pass through Spring Boot.
  - Each upload attempt gets a fresh key: `originals/{albumId}/{photoId}/{uploadId}/source`.
  - The PUT is signed with `If-None-Match: *`, so a leaked URL cannot overwrite an uploaded original. This was verified against LocalStack, not yet against real AWS.
- The optional `/complete` call and `finalize` check the real object with S3 `HeadObject` instead of trusting the client.
- Per-album authorization on every request. Asking about someone else's album returns `404`, so callers can't learn which album IDs exist.
- Concurrency: creating an upload, deleting a photo and finalizing all lock the album row first, so a photo can't sneak into or out of an album while it is being frozen. Tests cover this.
- Consistent error JSON (RFC 7807 `application/problem+json`, plus a machine-readable `code`).
- **Image pipeline (`image-lambda`, Phase 2):** a Java 21 Lambda handler for S3 `ObjectCreated` events on `originals/`.
  - Detects the real format from the bytes and accepts only JPEG and PNG. CMYK/YCCK JPEGs are rejected as `UNSUPPORTED_COLOR_SPACE`.
  - Enforces byte, side and pixel limits **before** decoding (a "decompression bomb" is rejected from its header).
  - Applies EXIF orientation, which ImageIO does not.
  - Writes two watermarked JPEGs, `processed/{albumId}/{photoId}/{uploadId}/preview.jpg` (400px) and `watermarked.jpg` (2048px), with original metadata stripped.
  - Only after **both** writes succeed does it publish `photo.processed` (stable `eventId`) to Kafka and wait for the broker ack. A permanently rejected upload publishes `photo.rejected`.
  - Runs locally through `scripts/run-image-lambda.sh`, a plain-JVM invocation of the same handler. That is **not** AWS Lambda.

- **Kafka events (Phase 3):** gallery-service consumes `photo.processed` / `photo.rejected` idempotently (album row lock first, `INSERT … ON CONFLICT DO NOTHING` dedupe, offsets committed after the DB commit), marks photos `PROCESSED` / `FAILED`, and decides `READY` in the same transaction that writes an `album.ready` row to a **transactional outbox**. A relay publishes the outbox to Kafka; `notification-worker` (own database) delivers one log notification per album even if the event is redelivered. Bounded retries, dead-letter topics (`<topic>.DLT`) and a replay script handle poison records and outages.

```mermaid
flowchart LR
    C[Photographer / Client<br/>scripts/demo.sh] -->|REST + JWT| GW[Spring Cloud Gateway]
    GW -->|/api/**| G[gallery-service<br/>Spring Boot 3.5.16]
    G -->|JPA + Flyway| P[(PostgreSQL 16.16)]
    G -->|presign PUT/GET, HeadObject| S[(S3 API<br/>LocalStack 4.14.0)]
    C -->|direct presigned PUT/GET| S
    R[run-image-lambda.sh<br/>fake S3 event, local JVM] -->|invokes| L[image-lambda handler]
    L -->|HeadObject/GetObject originals/<br/>PutObject processed/| S
    L -->|photo.processed / photo.rejected| K[(Kafka 3.9.2 KRaft)]
    K -->|consumer, idempotent| G
    G -->|outbox relay: album.ready| K
    K --> N[notification-worker]
    N --> PN[(notifications DB)]
```

## Run it locally

Requirements: JDK 21 and Docker with the compose plugin. Maven comes with the repo (`./mvnw`).

```bash
cp .env.example .env
# Edit .env: set JWT_SECRET (openssl rand -base64 32) and DEMO_PASSWORD (min 8 chars).
# If a Postgres on the host already uses port 5432, set POSTGRES_HOST_PORT=55432 and update DB_URL to match.

docker compose --env-file .env -f deploy/compose.yaml up -d --wait   # Postgres + LocalStack (S3)
./mvnw -DskipTests install
set -a; . ./.env; set +a
java -jar gallery-service/target/gallery-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=demo
```

The `demo` profile creates the users `alice` and `bob` (photographers) and `carol` and `dave` (clients), all with `DEMO_PASSWORD`.

Process an uploaded original locally (the key is `originals/{albumId}/{photoId}/{uploadId}/source`, built from the upload response):

```bash
./mvnw -pl image-lambda -am -DskipTests package
scripts/run-image-lambda.sh originals/<albumId>/<photoId>/<uploadId>/source
# JSON log lines: photo.processed (with the event it WOULD publish) or photo.rejected (with a reason code)
```

Run the tests. They need Docker, because the integration tests start real Postgres and LocalStack containers:

```bash
./mvnw verify
```

## API (Phase 1)

| Method | Endpoint | Who |
|---|---|---|
| POST | `/api/auth/login` | anyone |
| POST | `/api/albums` | photographer |
| GET | `/api/albums/{albumId}` | owner or granted client |
| POST | `/api/albums/{albumId}/access` `{clientUsername}` | owner |
| POST | `/api/albums/{albumId}/photos/uploads` `{filename, contentType, sizeBytes}` | owner, DRAFT album |
| POST | `/api/photos/{photoId}/complete` | owner (optional) |
| DELETE | `/api/photos/{photoId}` | owner, PENDING_UPLOAD photo in DRAFT album |
| POST | `/api/albums/{albumId}/finalize` | owner |
| GET | `/api/albums/{albumId}/photos?page=&size=` | owner (everything) / client (processed photos of READY albums only) |
| GET | `/api/photos/{photoId}/status` | owner / client (READY albums only) |

## Known limitations (honest list)

- **Spring Boot 3.5.x is past open-source support.** 3.5.16 (2026-06-25) is the final OSS 3.x release, and OSS support ended 2026-06-30. The project spec pins Boot 3.x, so it stays on 3.5.16. Moving to Boot 4.x would be a separate, deliberate migration.
- **Single local Kafka broker, replication factor 1.** Fine for a demo; no broker-failure durability is claimed.
- **Blocking retries per partition.** A database outage longer than the retry budget (~15 s) sends valid events to the DLT; replay them with `scripts/replay-dlt.sh <topic>` after fixing the cause. No DLT alerting yet.
- **A permanently rejected image** becomes a `FAILED` photo (`failureReason` visible to the owner). In a DRAFT album the owner deletes it and re-uploads; finalize returns `409 PHOTOS_FAILED` until then. If processing fails **after** finalize, the album stays `FINALIZING` (owner sees `failedPhotoCount`) and there is no recovery path yet.
- Notifications are log lines. The worker commits its dedupe row before logging, so a crash in between loses one notification rather than duplicating it.
- **The image pipeline has never run on AWS Lambda.** The trigger, retry policy, memory sizing and cold start are only verified in the optional Phase 7-lite. Peak memory (about 280 MB for a 40 MP image) is an **estimate, not a measurement**; it must be measured before the Lambda memory size is set.
- **CMYK JPEGs are rejected** (`UNSUPPORTED_COLOR_SPACE`). The JDK can decode them, but only with approximate colours. Photographers need to export sRGB.
- **S3 behaviour has only been checked on LocalStack 4.14.0**, with signature validation on. That covers conditional PUT, signed headers and presigned GET. Real AWS S3 has not been tested yet. LocalStack may not enforce Block Public Access or CORS exactly the way AWS does.
- 4.14.0 is pinned because it is the last LocalStack release that starts without an auth token.
- A presigned PUT can't enforce a maximum size the way a POST policy can. The exact declared `Content-Length` is signed instead, and `HeadObject` re-checks the size. gallery-service itself never decodes the bytes: `/complete` and `finalize` accept any object whose size and type match the declaration. `image-lambda` is what rejects non-images.
- A deleted pending photo's presigned URL keeps working until it expires (10 min). An object uploaded after the delete is orphaned until reconciliation exists, which is deferred.
- Abandoned `PENDING_UPLOAD` rows don't expire on their own yet. The owner has to delete them before finalizing.
- No endpoint for revoking a grant yet (the schema supports it). No album archive/delete. No reconciliation job.
- Logging in with a username that doesn't exist still runs a bcrypt check, so both failure paths take similar time. There is no rate limiting yet; that's planned at the gateway in Phase 4.
