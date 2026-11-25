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
