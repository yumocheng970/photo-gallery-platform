# Photo Gallery Delivery Platform

A portfolio backend project. Photographers upload photos to private albums. Clients they invite see the finished gallery, and only as watermarked images.

> **Status: Phase 1 of the MVP (backend foundation) is complete, re-verified 2026-11-25.** The image pipeline (Lambda), Kafka events, the gateway and Kubernetes are **not built yet**. The target design is described in [`CLAUDE.md`](CLAUDE.md) and [`docs/spec.md`](docs/spec.md). This README only describes what works today.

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

```mermaid
flowchart LR
    C[Photographer / Client<br/>curl for now] -->|REST + JWT| G[gallery-service<br/>Spring Boot 3.5.16]
    G -->|JPA + Flyway| P[(PostgreSQL 16.16)]
    G -->|presign PUT/GET, HeadObject| S[(S3 API<br/>LocalStack 4.14.0)]
    C -->|direct presigned PUT/GET| S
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
- **There is no image processing yet.** Albums currently stop at `FINALIZING`. `READY` arrives in Phase 3, driven by validated `photo.processed` events.
- **S3 behaviour has only been checked on LocalStack 4.14.0**, with signature validation on. That covers conditional PUT, signed headers and presigned GET. Real AWS S3 has not been tested yet. LocalStack may not enforce Block Public Access or CORS exactly the way AWS does.
- 4.14.0 is pinned because it is the last LocalStack release that starts without an auth token.
- A presigned PUT can't enforce a maximum size the way a POST policy can. The exact declared `Content-Length` is signed instead, and `HeadObject` re-checks the size. **Decoding the bytes to prove they are a real image is Lambda's job (Phase 2).** Until then, any bytes with a matching declared size and type are accepted.
- A deleted pending photo's presigned URL keeps working until it expires (10 min). An object uploaded after the delete is orphaned until reconciliation exists, which is deferred.
- Abandoned `PENDING_UPLOAD` rows don't expire on their own yet. The owner has to delete them before finalizing.
- No endpoint for revoking a grant yet (the schema supports it). No album archive/delete. No reconciliation job.
- Logging in with a username that doesn't exist still runs a bcrypt check, so both failure paths take similar time. There is no rate limiting yet; that's planned at the gateway in Phase 4.
