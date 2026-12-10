# API Contract

The generated OpenAPI document is the machine-readable reference for the running API:

- Swagger UI: `/swagger-ui.html`
- OpenAPI JSON: `/v3/api-docs`

Both documentation endpoints are public. OpenAPI operations are tagged by domain, show whether bearer authentication is required, and list the common error responses. `/api/v1/admin/**` requires a valid bearer token whose account role is `admin`; `/api/v1/lessons/**` and learner operations require `ROLE_LEARNER`. Public operations are registration, login, refresh, password recovery, and topic/band lookup. All other API operations require bearer authentication.

## Pagination

Paginated collection operations accept zero-based `page` (default `0`) and `size` (default `50`, range `1` to `100`). Their existing collection field remains in the response and they add:

```json
{
  "pagination": {
    "page": 0,
    "size": 50,
    "total_elements": 123,
    "total_pages": 3
  }
}
```

This applies to:

- `GET /api/v1/lessons`
- `GET /api/v1/me/catalog` (`lessons` collection)
- `GET /api/v1/me/learning/history`
- `GET /api/v1/me/ranking`
- `GET /api/v1/me/review-history`
- `GET /api/v1/admin/lessons`
- `GET /api/v1/admin/progress/name-reports`
- `GET /api/v1/admin/topics/{topicId}/events`
- `GET /api/v1/admin/lessons/{lessonId}/events`

The admin anomaly endpoint keeps `limit` (default `100`, range `1` to `500`). Fixed lookup lists are not paginated.

## Error response

API errors use the existing envelope. `fields` and endpoint-specific metadata appear only when relevant.

```json
{
  "error": {
    "code": "VALIDATION_ERROR",
    "message": "Vui lòng kiểm tra thông tin đã nhập.",
    "request_id": "req_..."
  }
}
```

The server uses stable error codes for client behavior. A `401` indicates missing or invalid authentication; a `403` indicates that the authenticated account lacks the required role. Validation errors generally return `400`; resource and business-state errors use the status defined by that endpoint. `X-Request-Id` is returned for API errors to support log correlation.

## Registration throttling

This contract does not add a dedicated rate limit to `POST /api/v1/users`. Existing authentication and OTP protections remain unchanged.

`DELETE /api/v1/me` requires a learner bearer token and `{ "current_password":"..." }`.
It removes the public ranking profile and learner-specific history, clears
contact/profile PII, revokes sessions, and disables the account. The pseudonymous
account row remains to preserve references. The public web deletion flow is
served at `/delete-account.html` and logs in before calling this endpoint.

`POST /api/v1/auth/login` allows at most 20 requests per IP per 10 minutes and
blocks a username for 15 minutes after five failed attempts. Password-reset
and email OTP sends enforce a 60-second resend interval, at most five sends per
account/contact per hour, and an IP hourly ceiling configured by
`OTP_IP_HOUR_LIMIT` (default `20`). OTP verification expires after five minutes
and allows at most five wrong attempts. `POST /api/v1/me/public-name/reports`
allows five new reports per learner per hour; duplicate open reports for the
same profile return the existing report without creating another.

Submission idempotency uses a UUID `idempotency_key` **in the JSON request body**
on lesson listening submissions, lesson writing submissions, and review
submissions. It is not an `Idempotency-Key` HTTP header.

## External delivery jobs

Email OTP requests now enqueue delivery in the same PostgreSQL transaction as the OTP challenge. The worker stores only an AES-GCM encrypted OTP, retries SMTP delivery with bounded backoff, and updates the OTP send record when delivery succeeds or permanently fails. SMTP connect, read, and write timeouts are each 10 seconds.

Admin audio upload accepts the complete WAV as multipart form data and returns `202 Accepted` with a `job_id`; poll `GET /api/v1/admin/audio-upload-jobs/{jobId}` for `queued`, `processing`, `succeeded`, or `failed`. WAV validation, storage, and draft asset update run in the background. Transient processing errors are retried up to three times.

Upload size is capped at 20 MB by the HTTP multipart configuration and storage
service. The worker parses the actual WAV data; it does not trust the request's
`Content-Type`. At most two upload jobs run concurrently across instances by
default (`AUDIO_UPLOAD_MAX_CONCURRENT`). Job polling is admin-only; any admin
can inspect a job.

## Media storage

`CONTENT_STORAGE_PROVIDER=local` remains the default and stores admin media under `CONTENT_ADMIN_MEDIA_DIR`. Set it to `s3` to store admin uploads in a shared S3-compatible bucket. On startup, the lesson importer copies dataset WAVs to content-addressed S3 keys and updates learning/review audio snapshots to those keys. The JSON dataset directory is still needed by the importer.

Configure `CONTENT_S3_BUCKET` and `CONTENT_S3_REGION`; for R2 or another compatible endpoint, set `CONTENT_S3_ENDPOINT`, `CONTENT_S3_ACCESS_KEY`, and `CONTENT_S3_SECRET_KEY`. `CONTENT_S3_PATH_STYLE=true` is the default. Set `CONTENT_CDN_BASE_URL` to redirect published learner audio to a CDN backed by the bucket. Admin audio previews stay behind the authenticated API and stream from object storage.

CDN redirects currently use ordinary object URLs without signatures or expiry.
Anyone holding such a CDN URL can fetch that published audio directly. Leave
`CONTENT_CDN_BASE_URL` unset to stream audio through the authenticated API.

## Route migration aliases

New resource-focused routes are available while the previous paths remain as deprecated compatibility aliases. OpenAPI marks the old paths deprecated and points to their replacement:

- `GET/PATCH /api/v1/me` → `GET/PATCH /api/v1/me/profile`
- `/api/v1/me/contact-changes/**` → `/api/v1/me/contacts/changes/**`
- `/api/v1/me/email-verifications/**` → `/api/v1/me/contacts/email-verifications/**`
- `/api/v1/me/password-change` → `/api/v1/me/security/password-change`
- `POST /api/v1/auth/activity` → `POST /api/v1/me/activity`
- `/api/v1/admin/progress/**` → `/api/v1/admin/public-names/**`

`POST /api/v1/me/activity` exists and updates the current session's last-activity timestamp.
Old aliases remain until the Android client has migrated; this workspace contains
no Android source, so it cannot yet verify client migration or set a safe removal date.
